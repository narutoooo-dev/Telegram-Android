package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Supabase Realtime (Phoenix protocol) payload builders + event parsing.
 *
 * Server side is LIVE: v3 added messages, chat_members, chats,
 * message_reactions, poll_votes, stories, message_receipts, user_presence,
 * pinned_messages, profiles to the supabase_realtime publication, with
 * replica identity full on messages/reactions/receipts/members.
 *
 * Transport note (honest): Android has no built-in WebSocket client and the
 * original Telegram codebase does not bundle one for this. The build
 * workstream must add ONE dependency (OkHttp, which also gives a proper
 * HTTP stack) or reuse the polling fallback in FlashChatRepository
 * (loadNewerThan) for the first integrated build. This class is
 * transport-agnostic: feed it raw text frames, send what it returns.
 */
public final class FlashRealtime {
    public interface Listener {
        /** table: messages/message_reactions/...; event: INSERT/UPDATE/DELETE */
        void onPostgresChange(String table, String event, JSONObject record, JSONObject oldRecord);
        void onBroadcast(String topic, String event, JSONObject payload);
        void onPresence(String topic, JSONObject payload);
    }

    private final FlashSupabaseClient client;
    private final Listener listener;
    private int ref = 0;

    public FlashRealtime(FlashSupabaseClient client, Listener listener) {
        this.client = client;
        this.listener = listener;
    }

    /** Join frame subscribing to one chat's messages + reactions + receipts,
     *  plus typing broadcast/presence on the same topic. Send after WS open. */
    public String joinChatFrame(String chatId) throws Exception {
        client.ensureFreshSession();
        JSONArray changes = new JSONArray()
                .put(change("messages", "chat_id=eq." + chatId))
                .put(change("message_reactions", "chat_id=eq." + chatId))
                .put(change("message_receipts", "chat_id=eq." + chatId))
                .put(change("poll_votes", null));
        JSONObject config = new JSONObject()
                .put("broadcast", new JSONObject().put("self", false))
                .put("presence", new JSONObject().put("key", client.getUserId()))
                .put("postgres_changes", changes);
        return frame("realtime:chat:" + chatId, "phx_join",
                new JSONObject().put("config", config)
                        .put("access_token", client.getAccessToken()));
    }

    /** Join frame for the chat-list screen: any message/member change for me. */
    public String joinInboxFrame() throws Exception {
        client.ensureFreshSession();
        JSONArray changes = new JSONArray()
                .put(change("messages", null))
                .put(change("chat_members", "user_id=eq." + client.getUserId()))
                .put(change("stories", null))
                .put(change("user_presence", null));
        JSONObject config = new JSONObject().put("postgres_changes", changes);
        return frame("realtime:inbox:" + client.getUserId(), "phx_join",
                new JSONObject().put("config", config)
                        .put("access_token", client.getAccessToken()));
    }

    /** Typing indicator via ephemeral broadcast (never stored). */
    public String typingFrame(String chatId, boolean typing) throws Exception {
        JSONObject payload = new JSONObject()
                .put("user_id", client.getUserId())
                .put("typing", typing)
                .put("at", System.currentTimeMillis());
        return frame("realtime:chat:" + chatId, "broadcast",
                new JSONObject().put("type", "broadcast")
                        .put("event", "typing").put("payload", payload));
    }

    public String heartbeatFrame() throws Exception {
        return frame("phoenix", "heartbeat", new JSONObject());
    }

    /** Parse one incoming text frame; returns true if it was dispatched. */
    public boolean handleFrame(String text) {
        try {
            JSONObject json = FlashSupabaseClient.stripNulls(new JSONObject(text));
            String topic = json.optString("topic");
            String event = json.optString("event");
            JSONObject payload = json.optJSONObject("payload");
            if (payload == null) return false;
            if ("postgres_changes".equals(event)) {
                JSONObject data = payload.optJSONObject("data");
                if (data == null) return false;
                listener.onPostgresChange(
                        data.optString("table"),
                        data.optString("type"),
                        data.optJSONObject("record"),
                        data.optJSONObject("old_record"));
                return true;
            }
            if ("broadcast".equals(event)) {
                listener.onBroadcast(topic, payload.optString("event"),
                        payload.optJSONObject("payload"));
                return true;
            }
            if ("presence_state".equals(event) || "presence_diff".equals(event)) {
                listener.onPresence(topic, payload);
                return true;
            }
        } catch (Exception ignored) {
            // Non-JSON / unknown frames are ignored by design.
        }
        return false;
    }

    private JSONObject change(String table, String filter) throws Exception {
        JSONObject c = new JSONObject()
                .put("event", "*").put("schema", "public").put("table", table);
        if (filter != null) c.put("filter", filter);
        return c;
    }

    private String frame(String topic, String event, JSONObject payload) throws Exception {
        return new JSONObject()
                .put("topic", topic)
                .put("event", event)
                .put("payload", payload)
                .put("ref", String.valueOf(++ref))
                .toString();
    }
}
