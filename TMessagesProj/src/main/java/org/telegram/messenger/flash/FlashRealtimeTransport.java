package org.telegram.messenger.flash;

import com.neovisionaries.ws.client.WebSocket;
import com.neovisionaries.ws.client.WebSocketAdapter;
import com.neovisionaries.ws.client.WebSocketFactory;
import com.neovisionaries.ws.client.WebSocketFrame;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Supabase Realtime WebSocket transport (Phoenix protocol) using the
 * nv-websocket-client already bundled in the fork. One socket per account:
 * an RLS-filtered inbox subscription covering every server table that backs
 * a visible surface, plus per-chat topics for typing broadcast/presence.
 * Heartbeat, exponential-backoff reconnect and resync callback on reconnect
 * (caller reloads dialogs/history; message-id dedup prevents duplicates).
 */
public final class FlashRealtimeTransport {
    public interface Listener {
        void onPostgresChange(String table, String event, JSONObject record, JSONObject oldRecord);
        void onTyping(String chatId, String userId, boolean typing, String action);
        void onReconnectResync();
    }

    // Narrow subscription (server v53): WAL/RLS checking for 51
    // tables was the #1 server cost. Only tables that drive the
    // chat list, an open chat, badges or live rollout stay
    // subscribed; admin/marketplace/feed/community/sticker screens
    // reload their own data on open (sticker packs are session-
    // cached with a 1 h TTL instead of realtime-invalidated).
    private static final String[] TABLES = {
            "messages", "message_reactions", "message_receipts",
            "polls", "poll_votes", "stories", "story_audience_events", "story_albums",
            "story_album_items", "chat_members", "chats",
            "chat_permission_exceptions",
            "profiles", "user_presence", "announcements",
            "feature_flags", "app_limits", "app_config",
            "gift_ownership", "stars_balances", "stars_ledger", "call_signals",
            "chat_folders", "blocks", "contacts", "pinned_messages",
            "user_settings", "forum_topics",
            "message_deletions", "freezes", "premium_usernames",
            "saved_music", "chat_boosts", "wallet_accounts",
            // Secret chats (v56): RLS limits rows to the two
            // participants; delivery is ordered qts sync, realtime
            // is only the trigger (+ typing/read events).
            "secret_chats", "secret_messages", "secret_events"
    };

    // One socket per account slot: every signed-in account stays
    // live (badges, notifications) like original Telegram, and each
    // socket's events are bound to its own account context.
    private static final FlashRealtimeTransport[] instances =
            new FlashRealtimeTransport[FlashSupabaseClient.MAX_ACCOUNTS];

    private final FlashSupabaseClient client;
    private final Listener listener;
    private final Set<String> joinedChats = ConcurrentHashMap.newKeySet();
    // Chats whose phx_join the server acked, join ref -> chat, and the
    // latest typing payload queued while joining. Broadcasting before
    // the join ack was silently dropped by Realtime, so the first
    // typing in a chat never reached the peer.
    private final Set<String> ackedChats = ConcurrentHashMap.newKeySet();
    private final Map<String, String> joinRefChat =
            new ConcurrentHashMap<>();
    private final Map<String, JSONObject> pendingTyping =
            new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor();
    private volatile WebSocket socket;
    private volatile boolean running;
    private volatile boolean everConnected;
    private int ref;
    private int backoffSeconds = 1;
    private volatile boolean connecting;
    private volatile java.util.concurrent.ScheduledFuture<?> reconnectFuture;

    private FlashRealtimeTransport(FlashSupabaseClient client, Listener listener) {
        this.client = client;
        this.listener = listener;
    }

    public static synchronized void start(FlashSupabaseClient client, Listener listener) {
        FlashRealtimeTransport instance = instances[client.account];
        if (instance != null && instance.running) {
            // Foreground/reopen while a backoff (up to 30 s) is still
            // pending: the old code returned here and the app sat on
            // "Connecting" with no socket until the timer fired.
            // Reconnect NOW unless a connect is already in flight or
            // the socket is open.
            FlashRealtimeTransport t = instance;
            if (!t.connecting && (t.socket == null || !t.socket.isOpen())) {
                java.util.concurrent.ScheduledFuture<?> pending =
                        t.reconnectFuture;
                if (pending != null) pending.cancel(false);
                t.reconnectScheduled.set(false);
                t.backoffSeconds = 1;
                t.connect();
            }
            return;
        }
        instance = new FlashRealtimeTransport(client, listener);
        instances[client.account] = instance;
        instance.running = true;
        instance.connect();
        instance.scheduler.scheduleWithFixedDelay(instance::heartbeat,
                30, 30, TimeUnit.SECONDS);
    }

    public static synchronized void stop() {
        stop(FlashBridge.currentAccount());
    }

    public static synchronized void stop(int account) {
        int slot = FlashSupabaseClient.clampAccount(account);
        FlashRealtimeTransport instance = instances[slot];
        if (instance == null) return;
        instances[slot] = null;
        instance.running = false;
        try {
            if (instance.socket != null) instance.socket.disconnect();
        } catch (Exception ignored) {}
        instance.scheduler.shutdownNow();
        FlashConnection.onRealtimeClosed(slot);
    }

    public static void joinChat(String chatId) {
        FlashRealtimeTransport t =
                instances[FlashBridge.currentAccount()];
        if (t == null || chatId == null) return;
        if (t.joinedChats.add(chatId)) t.sendJoinChat(chatId);
    }

    public static void sendTyping(String chatId, boolean typing) {
        sendTyping(chatId, typing, null);
    }

    public static void sendTyping(String chatId, boolean typing,
                                  String action) {
        FlashRealtimeTransport t =
                instances[FlashBridge.currentAccount()];
        if (t == null || chatId == null) return;
        joinChat(chatId);
        try {
            JSONObject payload = new JSONObject()
                    .put("user_id", t.client.getUserId())
                    .put("chat_id", chatId)
                    .put("typing", typing)
                    .put("action", action == null ? "" : action)
                    .put("at", System.currentTimeMillis());
            if (!t.ackedChats.contains(chatId)
                    || t.socket == null || !t.socket.isOpen()) {
                // Queue latest only; flushed on join ack / reconnect.
                t.pendingTyping.put(chatId, payload);
                if (t.socket == null || !t.socket.isOpen()) {
                    FlashRealtimeTransport.start(t.client, t.listener);
                }
                return;
            }
            t.sendTypingFrame(chatId, payload);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private void sendTypingFrame(String chatId, JSONObject payload) {
        try {
            payload.put("at", System.currentTimeMillis());
            send(frame("realtime:chat:" + chatId, "broadcast",
                    new JSONObject().put("type", "broadcast")
                            .put("event", "typing").put("payload", payload)));
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private void connect() {
        if (!running || connecting) return;
        connecting = true;
        new Thread(() -> {
            try {
                String url = FlashServerConfig.SUPABASE_URL
                        .replace("https://", "wss://")
                        + "/realtime/v1/websocket?apikey="
                        + FlashServerConfig.SUPABASE_ANON_KEY + "&vsn=1.0.0";
                WebSocket ws = new WebSocketFactory()
                        .setConnectionTimeout(5000)
                        .createSocket(url);
                ws.addHeader("apikey", FlashServerConfig.SUPABASE_ANON_KEY);
                ws.addListener(new WebSocketAdapter() {
                    @Override public void onConnected(WebSocket websocket,
                            Map<String, List<String>> headers) {
                        // WebSocket thread: an uncaught throw here kills
                        // the process right after reopen/reconnect.
                        try {
                            FlashConnection.onRealtimeOpen(client.account);
                            backoffSeconds = 1;
                            sendJoinInbox();
                            for (String chatId : joinedChats) sendJoinChat(chatId);
                            if (everConnected) {
                                FlashSupabaseClient.withAccount(
                                        client.account,
                                        listener::onReconnectResync);
                            }
                            everConnected = true;
                        } catch (Exception e) {
                            org.telegram.messenger.FileLog.e(e);
                        }
                    }

                    @Override public void onTextMessage(WebSocket websocket, String text) {
                        FlashSupabaseClient.withAccount(client.account,
                                () -> handleFrame(text));
                    }

                    @Override public void onDisconnected(WebSocket websocket,
                            WebSocketFrame serverCloseFrame,
                            WebSocketFrame clientCloseFrame, boolean closedByServer) {
                        ackedChats.clear();
                        joinRefChat.clear();
                        FlashConnection.onRealtimeClosed(client.account);
                        scheduleReconnect();
                    }

                    @Override public void onError(WebSocket websocket,
                            com.neovisionaries.ws.client.WebSocketException cause) {
                        FileLog.e(cause);
                    }
                });
                socket = ws;
                ws.connect();
            } catch (Exception e) {
                FileLog.e(e);
                FlashConnection.onRealtimeClosed(client.account);
                scheduleReconnect();
            } finally {
                connecting = false;
            }
        }, "flash-realtime").start();
    }

    private final java.util.concurrent.atomic.AtomicBoolean
            reconnectScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private void scheduleReconnect() {
        if (!running || !reconnectScheduled.compareAndSet(false, true)) {
            return;
        }
        // Cap 15 s + jitter: a 30 s silent gap read as "internet
        // off" after a network blip; foreground start() already
        // reconnects immediately, this bounds the background case.
        int delay = backoffSeconds
                + java.util.concurrent.ThreadLocalRandom.current()
                        .nextInt(2);
        backoffSeconds = Math.min(backoffSeconds * 2, 8);
        try {
            reconnectFuture = scheduler.schedule(() -> {
                reconnectScheduled.set(false);
                connect();
            }, delay, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            reconnectScheduled.set(false);
        }
    }

    private volatile String lastSentToken;

    private void heartbeat() {
        try {
            FlashSupabaseClient.withAccount(client.account,
                    FlashBridge::presenceHeartbeatTick);
            send(frame("phoenix", "heartbeat", new JSONObject()));
            // Access tokens expire (~1h): without pushing the refreshed
            // token, Realtime silently drops the subscription and live
            // messages/receipts stop until restart (BotFather replies
            // then only appear on re-entry). Push on change.
            client.ensureFreshSession();
            String token = client.getAccessToken();
            if (token != null && !token.equals(lastSentToken)) {
                lastSentToken = token;
                send(frame("realtime:inbox:" + client.getUserId(),
                        "access_token",
                        new JSONObject().put("access_token", token)));
                for (String chatId : joinedChats) {
                    send(frame("realtime:chat:" + chatId, "access_token",
                            new JSONObject().put("access_token", token)));
                }
            }
        } catch (Exception ignored) {
        } catch (Error e) {
            // scheduleWithFixedDelay cancels ALL future runs if the task
            // throws: an Error here silently killed heartbeat/token
            // push for the process. Log and keep the schedule alive;
            // VirtualMachineError still propagates.
            if (e instanceof VirtualMachineError) throw e;
            FileLog.e(e);
        }
    }

    /** A rejected join / channel error must reconnect, not sit silent:
     *  previously phx_reply errors were ignored, so one failed join
     *  (expired token, table not published) killed all live delivery
     *  for the session with the socket still "open". */
    private void reconnectAfterChannelError(String what) {
        FileLog.e("FlashRealtime channel error: " + what);
        FlashConnection.onRealtimeClosed(client.account);
        try {
            WebSocket ws = socket;
            if (ws != null) ws.disconnect();
        } catch (Exception ignored) {}
        // onDisconnected schedules the reconnect; if the socket was
        // already closed, schedule directly.
        if (socket == null || !socket.isOpen()) {
            scheduleReconnect();
        }
    }

    private void sendJoinInbox() {
        try {
            client.ensureFreshSession();
            lastSentToken = client.getAccessToken();
            JSONArray changes = new JSONArray();
            for (String table : TABLES) {
                changes.put(new JSONObject().put("event", "*")
                        .put("schema", "public").put("table", table));
            }
            JSONObject config = new JSONObject().put("postgres_changes", changes);
            send(frame("realtime:inbox:" + client.getUserId(), "phx_join",
                    new JSONObject().put("config", config)
                            .put("access_token", client.getAccessToken())));
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private void sendJoinChat(String chatId) {
        try {
            JSONObject config = new JSONObject()
                    .put("broadcast", new JSONObject().put("self", false))
                    .put("presence", new JSONObject().put("key", client.getUserId()));
            String joinFrame = frame("realtime:chat:" + chatId, "phx_join",
                    new JSONObject().put("config", config)
                            .put("access_token", client.getAccessToken()));
            // frame() just bumped ref; remember it for the ack.
            joinRefChat.put(String.valueOf(ref), chatId);
            send(joinFrame);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private String frame(String topic, String event, JSONObject payload) throws Exception {
        return new JSONObject().put("topic", topic).put("event", event)
                .put("payload", payload).put("ref", String.valueOf(++ref)).toString();
    }

    private void send(String text) {
        WebSocket ws = socket;
        if (ws != null && ws.isOpen()) ws.sendText(text);
    }

    private void handleFrame(String text) {
        try {
            JSONObject json = FlashSupabaseClient.stripNulls(new JSONObject(text));
            String topic = json.optString("topic");
            String event = json.optString("event");
            JSONObject payload = json.optJSONObject("payload");
            if (payload == null) return;
            if ("phx_reply".equals(event)) {
                if ("error".equals(payload.optString("status"))) {
                    reconnectAfterChannelError(topic + " "
                            + payload.optJSONObject("response"));
                    return;
                }
                String ackedChat = joinRefChat.remove(
                        json.optString("ref"));
                if (ackedChat == null && topic.startsWith("realtime:chat:")) {
                    ackedChat = topic.substring("realtime:chat:".length());
                }
                if (ackedChat != null) {
                    ackedChats.add(ackedChat);
                    JSONObject queued = pendingTyping.remove(ackedChat);
                    if (queued != null
                            && System.currentTimeMillis()
                                    - queued.optLong("at", 0) < 10_000) {
                        sendTypingFrame(ackedChat, queued);
                    }
                }
                return;
            }
            if ("phx_error".equals(event) || "phx_close".equals(event)) {
                reconnectAfterChannelError(topic + " " + event);
                return;
            }
            if ("postgres_changes".equals(event)) {
                JSONObject data = payload.optJSONObject("data");
                if (data == null) return;
                listener.onPostgresChange(data.optString("table"),
                        data.optString("type"),
                        data.optJSONObject("record"),
                        data.optJSONObject("old_record"));
            } else if ("broadcast".equals(event)
                    && "typing".equals(payload.optString("event"))) {
                JSONObject p = payload.optJSONObject("payload");
                if (p != null) {
                    String chatId = p.optString("chat_id", null);
                    if (chatId == null && topic.startsWith("realtime:chat:")) {
                        chatId = topic.substring("realtime:chat:".length());
                    }
                    // Drop stale replays: typing older than 10s is
                    // not live typing anymore.
                    long at = p.optLong("at", 0);
                    if (at > 0 && Math.abs(System.currentTimeMillis()
                            - at) > 10_000) return;
                    listener.onTyping(chatId, p.optString("user_id"),
                            p.optBoolean("typing", true),
                            p.optString("action", null));
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        } catch (Error e) {
            // Listener/storage Errors on the socket thread must not
            // exit the app; VirtualMachineError still propagates.
            if (e instanceof VirtualMachineError) throw e;
            FileLog.e(e);
        }
    }
}











