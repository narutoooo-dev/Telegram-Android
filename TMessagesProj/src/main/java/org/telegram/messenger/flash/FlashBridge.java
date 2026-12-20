package org.telegram.messenger.flash;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.tgnet.tl.TL_stories;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Transport bridge: original Telegram screens stay exactly as they are;
 * their TL requests are answered here from Naruto's own Supabase server
 * instead of Telegram MTProto. Anything not wired yet fails closed with
 * FLASH_UNSUPPORTED (never dials Telegram; native DC list is empty too).
 *
 * Login: original phone screen -> reverse Telegram-bot verification
 * (app opens bot with digits-only code, user sends code + shares phone
 * number once, server matches, original code screen completes) ->
 * original register (name) screen for new accounts -> chat list.
 * Bot username server-configured (app_config, no rebuild); token only in
 * Edge Function secrets. Until the bot is configured, email fallback:
 * original add-email -> email code screen (6-digit PIN password).
 */
public final class FlashBridge {
    private static String pendingPhone = "";
    private static String pendingEmail = "";
    private static String pendingSessionId = "";
    private static String pendingCode = "";

    private FlashBridge() {}

    // Realtime caches: chat uuid -> peer/type/other, populated from dialogs.
    private static final Map<String, TLRPC.Peer> peerCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, String> chatTypeCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Set<String> seenMessageIds =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    private static void cachePeer(String chatUuid, String type, TLRPC.Peer peer) {
        if (chatUuid == null || peer == null) return;
        peerCache.put(chatUuid, peer);
        if (type != null) chatTypeCache.put(chatUuid, type);
        FlashRealtimeTransport.joinChat(chatUuid);
    }

    private static void startRealtime() {
        FlashRealtimeTransport.start(client(), new FlashRealtimeTransport.Listener() {
            @Override public void onPostgresChange(String table, String event,
                    JSONObject record, JSONObject oldRecord) {
                handleRealtimeChange(table, event, record, oldRecord);
            }
            @Override public void onTyping(String chatId, String userId, boolean typing) {
                handleTyping(chatId, userId, typing);
            }
            @Override public void onReconnectResync() {
                // Reload dialogs from server; dedup set prevents duplicates.
                loadDialogs(null);
            }
        });
    }

    private static void pushUpdates(TL_update.TL_updates updates) {
        AndroidUtilitiesRun(() -> {
            try {
                MessagesController.getInstance(UserConfig.selectedAccount)
                        .processUpdates(updates, false);
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
    }

    private static void AndroidUtilitiesRun(Runnable r) {
        org.telegram.messenger.AndroidUtilities.runOnUIThread(r);
    }

    private static void handleTyping(String chatId, String userId, boolean typing) {
        if (chatId == null || userId == null || userId.equals(client().getUserId())) return;
        TLRPC.Peer peer = peerCache.get(chatId);
        if (peer == null) return;
        TL_update.TL_updates updates = new TL_update.TL_updates();
        TLRPC.SendMessageAction action = typing
                ? new TLRPC.TL_sendMessageTypingAction()
                : new TLRPC.TL_sendMessageCancelAction();
        if (peer instanceof TLRPC.TL_peerUser) {
            TL_update.TL_updateUserTyping update = new TL_update.TL_updateUserTyping();
            update.user_id = longId(userId);
            update.action = action;
            updates.updates.add(update);
        } else if (peer instanceof TLRPC.TL_peerChat) {
            TL_update.TL_updateChatUserTyping update = new TL_update.TL_updateChatUserTyping();
            update.chat_id = peer.chat_id;
            TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
            from.user_id = longId(userId);
            update.from_id = from;
            update.action = action;
            updates.updates.add(update);
        } else {
            TL_update.TL_updateChannelUserTyping update = new TL_update.TL_updateChannelUserTyping();
            update.channel_id = peer.channel_id;
            TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
            from.user_id = longId(userId);
            update.from_id = from;
            update.action = action;
            updates.updates.add(update);
        }
        pushUpdates(updates);
    }

    private static void handleRealtimeChange(String table, String event,
            JSONObject record, JSONObject oldRecord) {
        try {
            if ("messages".equals(table)) {
                JSONObject msg = record != null ? record : oldRecord;
                if (msg == null) return;
                String chatUuid = msg.optString("chat_id", null);
                String sender = msg.optString("sender_id", null);
                if ("INSERT".equals(event) && sender != null
                        && sender.equals(client().getUserId())) return;
                if ("INSERT".equals(event)
                        && !seenMessageIds.add(msg.optString("id"))) return;
                TLRPC.Peer peer = peerCache.get(chatUuid);
                if (peer == null) {
                    // Unknown chat (new group/channel/direct): resync dialogs,
                    // which caches the peer and surfaces unread/last message.
                    loadDialogs(null);
                    return;
                }
                TL_update.TL_updates updates = new TL_update.TL_updates();
                String type = chatTypeCache.get(chatUuid);
                if ("DELETE".equals(event)) {
                    if ("channel".equals(type)) {
                        TL_update.TL_updateDeleteChannelMessages update =
                                new TL_update.TL_updateDeleteChannelMessages();
                        update.channel_id = peer.channel_id;
                        update.messages.add(intId(msg.optString("id")));
                        updates.updates.add(update);
                    } else {
                        TL_update.TL_updateDeleteMessages update =
                                new TL_update.TL_updateDeleteMessages();
                        update.messages.add(intId(msg.optString("id")));
                        updates.updates.add(update);
                    }
                } else if ("UPDATE".equals(event)) {
                    TLRPC.TL_message message = toMessage(msg, peer);
                    if ("channel".equals(type)) {
                        TL_update.TL_updateEditChannelMessage update =
                                new TL_update.TL_updateEditChannelMessage();
                        update.message = message;
                        updates.updates.add(update);
                    } else {
                        TL_update.TL_updateEditMessage update =
                                new TL_update.TL_updateEditMessage();
                        update.message = message;
                        updates.updates.add(update);
                    }
                } else {
                    TLRPC.TL_message message = toMessage(msg, peer);
                    message.unread = true;
                    if ("channel".equals(type)) {
                        TL_update.TL_updateNewChannelMessage update =
                                new TL_update.TL_updateNewChannelMessage();
                        update.message = message;
                        updates.updates.add(update);
                    } else {
                        TL_update.TL_updateNewMessage update =
                                new TL_update.TL_updateNewMessage();
                        update.message = message;
                        updates.updates.add(update);
                    }
                }
                pushUpdates(updates);
            } else if ("profiles".equals(table) && record != null) {
                TL_update.TL_updates updates = new TL_update.TL_updates();
                TLRPC.TL_user user = toUser(record,
                        record.optString("id").equals(client().getUserId()));
                updates.users.add(user);
                TL_update.TL_updateUserName update = new TL_update.TL_updateUserName();
                update.user_id = user.id;
                update.first_name = user.first_name;
                update.last_name = "";
                updates.updates.add(update);
                pushUpdates(updates);
            } else if ("user_presence".equals(table) && record != null) {
                TL_update.TL_updates updates = new TL_update.TL_updates();
                TL_update.TL_updateUserStatus update = new TL_update.TL_updateUserStatus();
                update.user_id = longId(record.optString("user_id"));
                if (record.optBoolean("is_online", false)) {
                    TLRPC.TL_userStatusOnline status = new TLRPC.TL_userStatusOnline();
                    status.expires = (int) (System.currentTimeMillis() / 1000) + 300;
                    update.status = status;
                } else {
                    TLRPC.TL_userStatusOffline status = new TLRPC.TL_userStatusOffline();
                    status.was_online = (int) epochSeconds(
                            record.optString("last_seen_at", null));
                    update.status = status;
                }
                updates.updates.add(update);
                pushUpdates(updates);
            } else if ("chat_members".equals(table) || "chats".equals(table)
                    || "message_receipts".equals(table)) {
                // Membership/title/pin/mute/read state: resync dialogs so
                // unread counts, ordering and titles update instantly.
                loadDialogs(null);
            }
            // reactions/polls/stories/gifts/stars/usernames/announcements/flags:
            // subscribed on the socket; their original-screen UI wiring is the
            // remaining gap (see WIRING ledger) — events arrive, no polling.
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static FlashSupabaseClient client() {
        return FlashSupabaseClient.get(ApplicationLoader.applicationContext);
    }

    private static SharedPreferences idMap() {
        return ApplicationLoader.applicationContext
                .getSharedPreferences("flash_id_map", Context.MODE_PRIVATE);
    }

    /** Deterministic positive 53-bit id for a Supabase UUID; mapping persisted. */
    static long longId(String uuid) {
        if (uuid == null) return 0;
        try {
            UUID u = UUID.fromString(uuid);
            long id = (u.getMostSignificantBits() ^ u.getLeastSignificantBits())
                    & ((1L << 53) - 1);
            if (id == 0) id = 1;
            idMap().edit().putString("l" + id, uuid).apply();
            return id;
        } catch (Exception e) {
            return 0;
        }
    }

    static int intId(String uuid) {
        long id = longId(uuid) & 0x7fffffffL;
        if (id == 0) id = 1;
        idMap().edit().putString("i" + id, uuid).apply();
        return (int) id;
    }

    static String uuidForLong(long id) {
        return idMap().getString("l" + id, null);
    }

    static String uuidForInt(int id) {
        return idMap().getString("i" + id, null);
    }

    private static void ok(RequestDelegate cb, TLObject res) {
        if (cb != null) cb.run(res, null);
    }

    private static void err(RequestDelegate cb, int code, String text) {
        if (cb == null) return;
        TLRPC.TL_error e = new TLRPC.TL_error();
        e.code = code;
        e.text = text;
        cb.run(null, e);
    }

    /** Returns true always: every TL request is handled here or fails closed. */
    public static boolean handle(TLObject object, RequestDelegate cb) {
        try {
            if (object instanceof TLRPC.TL_auth_sendCode) {
                pendingPhone = ((TLRPC.TL_auth_sendCode) object).phone_number;
                startPhoneVerification(cb);
            } else if (object instanceof TLRPC.TL_auth_signIn) {
                TLRPC.TL_auth_signIn req = (TLRPC.TL_auth_signIn) object;
                if (req.email_verification instanceof TLRPC.TL_emailVerificationCode) {
                    signInOrUp(pendingEmail,
                            ((TLRPC.TL_emailVerificationCode) req.email_verification).code, cb);
                } else {
                    claimPhoneVerification(req.phone_code, cb, 0);
                }
            } else if (object instanceof TL_account.sendVerifyEmailCode) {
                pendingEmail = ((TL_account.sendVerifyEmailCode) object).email;
                TL_account.sentEmailCode res = new TL_account.sentEmailCode();
                res.email_pattern = pendingEmail;
                res.length = 6;
                ok(cb, res);
            } else if (object instanceof TL_account.verifyEmail) {
                TL_account.verifyEmail req = (TL_account.verifyEmail) object;
                String pin = "";
                if (req.verification instanceof TLRPC.TL_emailVerificationCode) {
                    pin = ((TLRPC.TL_emailVerificationCode) req.verification).code;
                }
                signInOrUp(pendingEmail, pin, cb);
            } else if (object instanceof TLRPC.TL_auth_signUp) {
                TLRPC.TL_auth_signUp req = (TLRPC.TL_auth_signUp) object;
                String name = ((req.first_name == null ? "" : req.first_name) + " "
                        + (req.last_name == null ? "" : req.last_name)).trim();
                updateProfileName(name, cb);
            } else if (object instanceof TLRPC.TL_auth_logOut) {
                FlashRealtimeTransport.stop();
                new FlashAuth(client()).signOut();
                ok(cb, new TLRPC.TL_auth_loggedOut());
            } else if (object instanceof TLRPC.TL_messages_getDialogs) {
                loadDialogs(cb);
            } else if (object instanceof TLRPC.TL_messages_getHistory) {
                TLRPC.TL_messages_getHistory req = (TLRPC.TL_messages_getHistory) object;
                loadHistory(req.peer, req.limit <= 0 ? 50 : req.limit, cb);
            } else if (object instanceof TLRPC.TL_messages_sendMessage) {
                TLRPC.TL_messages_sendMessage req = (TLRPC.TL_messages_sendMessage) object;
                sendMessage(req.peer, req.message, cb);
            } else if (object instanceof TLRPC.TL_messages_readHistory) {
                TLRPC.TL_messages_readHistory req = (TLRPC.TL_messages_readHistory) object;
                readHistory(req.peer, req.max_id, cb);
            } else if (object instanceof TLRPC.TL_contacts_search) {
                search(((TLRPC.TL_contacts_search) object).q, cb);
            } else if (object instanceof TLRPC.TL_contacts_getContacts) {
                TLRPC.TL_contacts_contacts res = new TLRPC.TL_contacts_contacts();
                ok(cb, res);
            } else if (object instanceof TLRPC.TL_users_getUsers) {
                getUsers(((TLRPC.TL_users_getUsers) object).id, cb);
            } else if (object instanceof TLRPC.TL_messages_createChat) {
                TLRPC.TL_messages_createChat req = (TLRPC.TL_messages_createChat) object;
                createGroup(req.title, req.users, cb);
            } else if (object instanceof TLRPC.TL_channels_createChannel) {
                TLRPC.TL_channels_createChannel req = (TLRPC.TL_channels_createChannel) object;
                createChannel(req.title, req.broadcast, cb);
            } else if (object instanceof TLRPC.TL_messages_setTyping) {
                TLRPC.TL_messages_setTyping req = (TLRPC.TL_messages_setTyping) object;
                resolveChat(req.peer, new ChatResolver() {
                    @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                        FlashRealtimeTransport.sendTyping(chatUuid,
                                !(req.action instanceof TLRPC.TL_sendMessageCancelAction));
                    }
                    @Override public void onError() {}
                });
                ok(cb, new TLRPC.TL_boolTrue());
            } else if (object instanceof TLRPC.TL_messages_sendReaction) {
                TLRPC.TL_messages_sendReaction req =
                        (TLRPC.TL_messages_sendReaction) object;
                String emoji = "";
                if (req.reaction != null) {
                    for (TLRPC.Reaction r : req.reaction) {
                        if (r instanceof TLRPC.TL_reactionEmoji) {
                            emoji = ((TLRPC.TL_reactionEmoji) r).emoticon;
                        }
                    }
                }
                String messageUuid = uuidForInt(req.msg_id);
                resolveChat(req.peer, new ChatResolver() {
                    @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                        if (messageUuid == null) { ok(cb, new TLRPC.TL_updates()); return; }
                        new FlashChatRepository(client()).react(chatUuid, messageUuid,
                                emoji, new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray rows) {
                                        ok(cb, new TLRPC.TL_updates());
                                    }
                                    @Override public void onError(int code, String msg) {
                                        ok(cb, new TLRPC.TL_updates());
                                    }
                                });
                    }
                    @Override public void onError() { ok(cb, new TLRPC.TL_updates()); }
                });
            } else if (object instanceof TLRPC.TL_messages_getAllStickers
                    || object instanceof TLRPC.TL_messages_getEmojiStickers) {
                // No sticker packs published yet: empty original set list,
                // never Telegram's sticker server.
                TLRPC.TL_messages_allStickers res = new TLRPC.TL_messages_allStickers();
                res.hash = 0;
                ok(cb, res);
            } else if (object instanceof TL_stories.TL_stories_getAllStories) {
                TL_stories.TL_stories_allStories res =
                        new TL_stories.TL_stories_allStories();
                res.count = 0;
                res.state = "";
                ok(cb, res);
            } else {
                FileLog.d("FlashBridge unsupported TL request: "
                        + object.getClass().getSimpleName());
                err(cb, 501, "FLASH_UNSUPPORTED");
            }
        } catch (Exception e) {
            FileLog.e(e);
            err(cb, 500, "FLASH_ERROR");
        }
        return true;
    }

    // ---------- auth ----------

    private static void startPhoneVerification(RequestDelegate cb) {
        try {
            client().rpc("start_phone_verification",
                    new JSONObject().put("p_phone", pendingPhone),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject r = rows.length() > 0 ? rows.optJSONObject(0) : null;
                            if (r == null || r.has("error")) {
                                // Bot not configured yet: email fallback screens.
                                TLRPC.TL_auth_sentCode res = new TLRPC.TL_auth_sentCode();
                                res.phone_code_hash = "flash";
                                TLRPC.TL_auth_sentCodeTypeSetUpEmailRequired type =
                                        new TLRPC.TL_auth_sentCodeTypeSetUpEmailRequired();
                                type.google_signin_allowed = false;
                                type.apple_signin_allowed = false;
                                res.type = type;
                                res.timeout = 60;
                                ok(cb, res);
                                return;
                            }
                            pendingSessionId = r.optString("session_id", "");
                            pendingCode = r.optString("code", "");
                            String bot = r.optString("bot_username", "");
                            try {
                                android.content.Intent intent = new android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        android.net.Uri.parse("https://t.me/" + bot
                                                + "?start=" + pendingCode));
                                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                                ApplicationLoader.applicationContext.startActivity(intent);
                            } catch (Exception e) {
                                FileLog.e(e);
                            }
                            TLRPC.TL_auth_sentCode res = new TLRPC.TL_auth_sentCode();
                            res.phone_code_hash = pendingSessionId;
                            TLRPC.TL_auth_sentCodeTypeSms type =
                                    new TLRPC.TL_auth_sentCodeTypeSms();
                            type.length = 6;
                            res.type = type;
                            res.timeout = 60;
                            ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            err(cb, 500, "FLASH_ERROR");
        }
    }

    /** Poll until the bot verification lands, then exchange for a session. */
    private static void claimPhoneVerification(String typedCode, RequestDelegate cb, int attempt) {
        if (pendingSessionId.isEmpty() || typedCode == null
                || !typedCode.equals(pendingCode)) {
            err(cb, 400, "PHONE_CODE_INVALID");
            return;
        }
        try {
            client().rpc("check_phone_verification",
                    new JSONObject().put("p_session", pendingSessionId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject r = rows.length() > 0 ? rows.optJSONObject(0) : null;
                            String status = r == null ? "" : r.optString("status", "");
                            if ("verified".equals(status)) {
                                exchangePhoneSession(cb);
                            } else if ("pending".equals(status) && attempt < 60) {
                                new android.os.Handler(android.os.Looper.getMainLooper())
                                        .postDelayed(() -> claimPhoneVerification(
                                                typedCode, cb, attempt + 1), 3000);
                            } else {
                                err(cb, 400, "PHONE_CODE_EXPIRED");
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void exchangePhoneSession(RequestDelegate cb) {
        try {
            JSONObject body = new JSONObject()
                    .put("session_id", pendingSessionId)
                    .put("code", pendingCode);
            client().request("POST", FlashServerConfig.FUNCTIONS_URL + "/phone-login",
                    body, false, new FlashSupabaseClient.Callback<JSONObject>() {
                        @Override public void onSuccess(JSONObject json) {
                            new FlashAuth(client()).acceptSession(json,
                                    new FlashSupabaseClient.Callback<JSONObject>() {
                                        @Override public void onSuccess(JSONObject s) {
                                            afterSession(cb);
                                        }
                                        @Override public void onError(int c, String m) {
                                            err(cb, 500, "FLASH_ERROR");
                                        }
                                    });
                        }
                        @Override public void onError(int code, String msg) {
                            err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void signInOrUp(String email, String pin, RequestDelegate cb) {
        if (email == null || email.isEmpty() || pin == null || pin.length() < 6) {
            err(cb, 400, "PHONE_CODE_INVALID");
            return;
        }
        FlashAuth auth = new FlashAuth(client());
        auth.signInEmail(email, pin, new FlashSupabaseClient.Callback<JSONObject>() {
            @Override public void onSuccess(JSONObject json) {
                afterSession(cb);
            }
            @Override public void onError(int code, String msg) {
                auth.signUpEmail(email, pin, "", new FlashSupabaseClient.Callback<JSONObject>() {
                    @Override public void onSuccess(JSONObject json) {
                        if (json.has("access_token")) {
                            afterSession(cb);
                        } else {
                            err(cb, 400, "PHONE_CODE_INVALID");
                        }
                    }
                    @Override public void onError(int c, String m) {
                        err(cb, 400, "PHONE_CODE_INVALID");
                    }
                });
            }
        });
    }

    private static void afterSession(RequestDelegate cb) {
        String uid = client().getUserId();
        client().select("profiles", "id=eq." + uid + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        FlashPush.registerCurrent();
                        startRealtime();
                        JSONObject profile = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        String name = profile == null ? "" : profile.optString("display_name", "");
                        if (name == null || name.trim().isEmpty()) {
                            ok(cb, new TLRPC.TL_auth_authorizationSignUpRequired());
                        } else {
                            TLRPC.TL_auth_authorization res = new TLRPC.TL_auth_authorization();
                            res.user = toUser(profile, true);
                            ok(cb, res);
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void updateProfileName(String name, RequestDelegate cb) {
        String uid = client().getUserId();
        try {
            JSONObject row = new JSONObject().put("display_name", name);
            client().update("profiles", "id=eq." + uid, row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            afterSession(cb);
                        }
                        @Override public void onError(int code, String msg) {
                            err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            err(cb, 500, "FLASH_ERROR");
        }
    }

    // ---------- conversion ----------

    static TLRPC.TL_user toUser(JSONObject profile, boolean self) {
        TLRPC.TL_user user = new TLRPC.TL_user();
        if (profile == null) {
            user.id = longId(client().getUserId());
            user.first_name = "";
            user.self = self;
            user.photo = new TLRPC.TL_userProfilePhotoEmpty();
            user.status = new TLRPC.TL_userStatusOffline();
            return user;
        }
        user.id = longId(profile.optString("id"));
        String name = profile.optString("display_name", "");
        user.first_name = name == null ? "" : name;
        String username = profile.optString("username", null);
        if (username != null && !username.isEmpty() && !"null".equals(username)) {
            user.username = username;
        }
        user.verified = profile.optBoolean("is_verified", false);
        user.premium = profile.optBoolean("is_premium", false);
        user.scam = profile.optBoolean("is_scam", false);
        user.fake = profile.optBoolean("is_fake", false);
        user.self = self;
        user.access_hash = user.id;
        user.photo = new TLRPC.TL_userProfilePhotoEmpty();
        user.status = new TLRPC.TL_userStatusOffline();
        return user;
    }

    private static TLRPC.Chat toChat(JSONObject chat, int participants) {
        String type = chat.optString("type", "group");
        TLRPC.Chat result;
        if ("channel".equals(type)) {
            TLRPC.TL_channel channel = new TLRPC.TL_channel();
            channel.broadcast = true;
            channel.megagroup = false;
            result = channel;
        } else {
            result = new TLRPC.TL_chat();
        }
        result.id = longId(chat.optString("id"));
        result.title = chat.optString("title", "");
        result.participants_count = participants;
        result.verified = chat.optBoolean("is_verified", false);
        result.access_hash = result.id;
        String username = chat.optString("username", null);
        if (username != null && !username.isEmpty() && !"null".equals(username)) {
            result.username = username;
        }
        result.photo = new TLRPC.TL_chatPhotoEmpty();
        result.date = (int) (System.currentTimeMillis() / 1000);
        return result;
    }

    private static TLRPC.Peer peerFor(String type, String chatUuid, String otherUserUuid) {
        if ("direct".equals(type) && otherUserUuid != null) {
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = longId(otherUserUuid);
            return peer;
        }
        if ("channel".equals(type)) {
            TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
            peer.channel_id = longId(chatUuid);
            return peer;
        }
        TLRPC.TL_peerChat peer = new TLRPC.TL_peerChat();
        peer.chat_id = longId(chatUuid);
        return peer;
    }

    private static long epochSeconds(String iso) {
        if (iso == null || iso.isEmpty() || "null".equals(iso)) {
            return System.currentTimeMillis() / 1000;
        }
        try {
            return Instant.parse(iso.replace(" ", "T").replace("+00:00", "Z")).getEpochSecond();
        } catch (Exception e) {
            try {
                return Instant.parse(iso).getEpochSecond();
            } catch (Exception e2) {
                return System.currentTimeMillis() / 1000;
            }
        }
    }

    private static TLRPC.TL_message toMessage(JSONObject msg, TLRPC.Peer peer) {
        TLRPC.TL_message message = new TLRPC.TL_message();
        message.id = intId(msg.optString("id"));
        String sender = msg.optString("sender_id", null);
        if (sender != null && !sender.isEmpty() && !"null".equals(sender)) {
            TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
            from.user_id = longId(sender);
            message.from_id = from;
        }
        message.peer_id = peer;
        message.date = (int) epochSeconds(msg.optString("created_at", null));
        String kind = msg.optString("kind", "text");
        String text = msg.optString("text", "");
        message.message = "text".equals(kind) ? text : (text == null ? "" : text);
        message.out = sender != null && sender.equals(client().getUserId());
        message.unread = false;
        message.views = (int) msg.optLong("views_count", 0);
        return message;
    }

    // ---------- dialogs / history / send ----------

    private static void loadDialogs(RequestDelegate cb) {
        client().rpc("get_dialogs_full", new JSONObject(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        try {
                            JSONArray dialogs = rows;
                            if (rows.length() == 1 && rows.opt(0) instanceof JSONArray) {
                                dialogs = rows.optJSONArray(0);
                            } else if (rows.length() == 1 && rows.opt(0) instanceof String) {
                                dialogs = new JSONArray((String) rows.opt(0));
                            }
                            TLRPC.TL_messages_dialogs res = new TLRPC.TL_messages_dialogs();
                            String me = client().getUserId();
                            Map<Long, TLRPC.User> users = new HashMap<>();
                            for (int i = 0; i < dialogs.length(); i++) {
                                JSONObject entry = dialogs.optJSONObject(i);
                                if (entry == null) continue;
                                JSONObject chat = entry.optJSONObject("chat");
                                if (chat == null) continue;
                                String type = chat.optString("type", "group");
                                JSONArray members = entry.optJSONArray("members");
                                String other = null;
                                if (members != null) {
                                    for (int j = 0; j < members.length(); j++) {
                                        JSONObject member = members.optJSONObject(j);
                                        if (member == null) continue;
                                        JSONObject profile = member.optJSONObject("profile");
                                        if (profile != null) {
                                            TLRPC.TL_user user = toUser(profile,
                                                    me != null && me.equals(profile.optString("id")));
                                            users.put(user.id, user);
                                        }
                                        String memberId = member.optString("user_id", null);
                                        if (memberId != null && !memberId.equals(me)) {
                                            other = memberId;
                                        }
                                    }
                                }
                                TLRPC.Peer peer = peerFor(type, chat.optString("id"), other);
                                cachePeer(chat.optString("id"), type, peer);
                                TLRPC.TL_dialog dialog = new TLRPC.TL_dialog();
                                dialog.peer = peer;
                                dialog.pinned = entry.optBoolean("is_pinned", false);
                                dialog.unread_count = (int) entry.optLong("unread_count", 0);
                                dialog.notify_settings = new TLRPC.TL_peerNotifySettings();
                                JSONObject last = entry.optJSONObject("last_message");
                                if (last != null) {
                                    TLRPC.TL_message top = toMessage(last, peer);
                                    dialog.top_message = top.id;
                                    res.messages.add(top);
                                }
                                res.dialogs.add(dialog);
                                if (!"direct".equals(type)) {
                                    res.chats.add(toChat(chat,
                                            members == null ? 0 : members.length()));
                                }
                            }
                            res.users.addAll(users.values());
                            res.count = res.dialogs.size();
                            ok(cb, res);
                        } catch (Exception e) {
                            FileLog.e(e);
                            err(cb, 500, "FLASH_ERROR");
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    /** Resolve an InputPeer to a Supabase chat UUID (creating direct chat). */
    private interface ChatResolver {
        void onChat(String chatUuid, TLRPC.Peer peer);
        void onError();
    }

    private static void resolveChat(TLRPC.InputPeer input, ChatResolver resolver) {
        if (input == null) {
            resolver.onError();
            return;
        }
        if (input instanceof TLRPC.TL_inputPeerUser) {
            String other = uuidForLong(input.user_id);
            if (other == null) {
                resolver.onError();
                return;
            }
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = input.user_id;
            try {
                client().rpc("create_direct_chat",
                        new JSONObject().put("p_other", other),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                String chatUuid = rows.length() > 0
                                        ? String.valueOf(rows.opt(0)).replace("\"", "") : null;
                                if (chatUuid == null || chatUuid.isEmpty()) {
                                    resolver.onError();
                                } else {
                                    longId(chatUuid);
                                    resolver.onChat(chatUuid, peer);
                                }
                            }
                            @Override public void onError(int code, String msg) {
                                resolver.onError();
                            }
                        });
            } catch (Exception e) {
                resolver.onError();
            }
        } else if (input instanceof TLRPC.TL_inputPeerChat) {
            String chatUuid = uuidForLong(input.chat_id);
            TLRPC.TL_peerChat peer = new TLRPC.TL_peerChat();
            peer.chat_id = input.chat_id;
            if (chatUuid == null) resolver.onError(); else resolver.onChat(chatUuid, peer);
        } else if (input instanceof TLRPC.TL_inputPeerChannel) {
            String chatUuid = uuidForLong(input.channel_id);
            TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
            peer.channel_id = input.channel_id;
            if (chatUuid == null) resolver.onError(); else resolver.onChat(chatUuid, peer);
        } else if (input instanceof TLRPC.TL_inputPeerSelf) {
            String me = client().getUserId();
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = longId(me);
            try {
                client().rpc("create_direct_chat", new JSONObject().put("p_other", me),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                String chatUuid = rows.length() > 0
                                        ? String.valueOf(rows.opt(0)).replace("\"", "") : null;
                                if (chatUuid == null) resolver.onError();
                                else resolver.onChat(chatUuid, peer);
                            }
                            @Override public void onError(int code, String msg) {
                                resolver.onError();
                            }
                        });
            } catch (Exception e) {
                resolver.onError();
            }
        } else {
            resolver.onError();
        }
    }

    private static void loadHistory(TLRPC.InputPeer input, int limit, RequestDelegate cb) {
        resolveChat(input, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                FlashChatRepository repo = new FlashChatRepository(client());
                repo.loadHistory(chatUuid, null, limit,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                TLRPC.TL_messages_messages res =
                                        new TLRPC.TL_messages_messages();
                                Set<String> senderIds = new HashSet<>();
                                for (int i = 0; i < rows.length(); i++) {
                                    JSONObject msg = rows.optJSONObject(i);
                                    if (msg == null) continue;
                                    res.messages.add(toMessage(msg, peer));
                                    String sender = msg.optString("sender_id", null);
                                    if (sender != null && !"null".equals(sender)) {
                                        senderIds.add(sender);
                                    }
                                }
                                res.count = res.messages.size();
                                loadProfiles(new ArrayList<>(senderIds), users -> {
                                    res.users.addAll(users);
                                    ok(cb, res);
                                });
                            }
                            @Override public void onError(int code, String msg) {
                                err(cb, 500, "FLASH_ERROR");
                            }
                        });
            }
            @Override public void onError() {
                err(cb, 400, "PEER_ID_INVALID");
            }
        });
    }

    private interface UsersCallback {
        void onUsers(ArrayList<TLRPC.User> users);
    }

    private static void loadProfiles(ArrayList<String> ids, UsersCallback callback) {
        ArrayList<TLRPC.User> result = new ArrayList<>();
        if (ids.isEmpty()) {
            callback.onUsers(result);
            return;
        }
        StringBuilder in = new StringBuilder("id=in.(");
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) in.append(",");
            in.append(ids.get(i));
        }
        in.append(")&select=*");
        client().select("profiles", in.toString(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        String me = client().getUserId();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject profile = rows.optJSONObject(i);
                            if (profile != null) {
                                result.add(toUser(profile,
                                        me != null && me.equals(profile.optString("id"))));
                            }
                        }
                        callback.onUsers(result);
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onUsers(result);
                    }
                });
    }

    private static void sendMessage(TLRPC.InputPeer input, String text, RequestDelegate cb) {
        resolveChat(input, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                FlashChatRepository repo = new FlashChatRepository(client());
                repo.sendText(chatUuid, text == null ? "" : text, null,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject msg = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                TL_update.TL_updateShortSentMessage res =
                                        new TL_update.TL_updateShortSentMessage();
                                res.out = true;
                                res.id = msg == null
                                        ? (int) (System.currentTimeMillis() & 0x7fffffff)
                                        : intId(msg.optString("id"));
                                res.date = (int) (System.currentTimeMillis() / 1000);
                                res.pts = res.id;
                                res.pts_count = 1;
                                ok(cb, res);
                            }
                            @Override public void onError(int code, String msg) {
                                err(cb, 403, "CHAT_WRITE_FORBIDDEN");
                            }
                        });
            }
            @Override public void onError() {
                err(cb, 400, "PEER_ID_INVALID");
            }
        });
    }

    private static void readHistory(TLRPC.InputPeer input, int maxId, RequestDelegate cb) {
        resolveChat(input, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                String messageUuid = uuidForInt(maxId);
                if (messageUuid == null) {
                    ok(cb, new TLRPC.TL_messages_affectedHistory());
                    return;
                }
                FlashChatRepository repo = new FlashChatRepository(client());
                repo.markRead(chatUuid, messageUuid,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                ok(cb, new TLRPC.TL_messages_affectedHistory());
                            }
                            @Override public void onError(int code, String msg) {
                                ok(cb, new TLRPC.TL_messages_affectedHistory());
                            }
                        });
            }
            @Override public void onError() {
                ok(cb, new TLRPC.TL_messages_affectedHistory());
            }
        });
    }

    // ---------- search / users / create ----------

    private static void search(String query, RequestDelegate cb) {
        String q = query == null ? "" : query.replace("@", "").trim();
        FlashChatRepository repo = new FlashChatRepository(client());
        TLRPC.TL_contacts_found res = new TLRPC.TL_contacts_found();
        repo.searchUsers(q, new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray rows) {
                String me = client().getUserId();
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject profile = rows.optJSONObject(i);
                    if (profile == null) continue;
                    TLRPC.TL_user user = toUser(profile,
                            me != null && me.equals(profile.optString("id")));
                    res.users.add(user);
                    TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
                    peer.user_id = user.id;
                    res.results.add(peer);
                }
                repo.searchPublicChats(q, new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray chats) {
                        for (int i = 0; i < chats.length(); i++) {
                            JSONObject chat = chats.optJSONObject(i);
                            if (chat == null) continue;
                            TLRPC.Chat tlChat = toChat(chat, 0);
                            res.chats.add(tlChat);
                            res.results.add(peerFor(chat.optString("type", "group"),
                                    chat.optString("id"), null));
                        }
                        ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        ok(cb, res);
                    }
                });
            }
            @Override public void onError(int code, String msg) {
                ok(cb, res);
            }
        });
    }

    private static void getUsers(ArrayList<TLRPC.InputUser> input, RequestDelegate cb) {
        ArrayList<String> ids = new ArrayList<>();
        if (input != null) {
            for (TLRPC.InputUser user : input) {
                String uuid = uuidForLong(user.user_id);
                if (uuid != null) ids.add(uuid);
            }
        }
        loadProfiles(ids, users -> {
            org.telegram.tgnet.Vector<TLRPC.User> res =
                    new org.telegram.tgnet.Vector<>(TLRPC.User::TLdeserialize);
            res.objects.addAll(users);
            ok(cb, res);
        });
    }

    private static void createGroup(String title, ArrayList<TLRPC.InputUser> members,
                                    RequestDelegate cb) {
        FlashChatRepository repo = new FlashChatRepository(client());
        repo.createChat("group", title == null ? "" : title, null, false,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        if (chat == null) {
                            err(cb, 500, "FLASH_ERROR");
                            return;
                        }
                        String chatUuid = chat.optString("id");
                        joinSelf(chatUuid, "owner", () -> {
                            if (members != null) {
                                for (TLRPC.InputUser member : members) {
                                    String uuid = uuidForLong(member.user_id);
                                    if (uuid != null) addMember(chatUuid, uuid, "member");
                                }
                            }
                            TL_update.TL_updates res = new TL_update.TL_updates();
                            res.chats.add(toChat(chat, 1));
                            res.date = (int) (System.currentTimeMillis() / 1000);
                            ok(cb, res);
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void createChannel(String title, boolean broadcast, RequestDelegate cb) {
        FlashChatRepository repo = new FlashChatRepository(client());
        repo.createChat(broadcast ? "channel" : "group", title == null ? "" : title,
                null, true, new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        if (chat == null) {
                            err(cb, 500, "FLASH_ERROR");
                            return;
                        }
                        String chatUuid = chat.optString("id");
                        joinSelf(chatUuid, "owner", () -> {
                            TL_update.TL_updates res = new TL_update.TL_updates();
                            res.chats.add(toChat(chat, 1));
                            res.date = (int) (System.currentTimeMillis() / 1000);
                            ok(cb, res);
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void joinSelf(String chatUuid, String role, Runnable done) {
        addMember(chatUuid, client().getUserId(), role, done);
    }

    private static void addMember(String chatUuid, String userUuid, String role) {
        addMember(chatUuid, userUuid, role, null);
    }

    private static void addMember(String chatUuid, String userUuid, String role, Runnable done) {
        try {
            JSONObject row = new JSONObject()
                    .put("chat_id", chatUuid)
                    .put("user_id", userUuid)
                    .put("role", role);
            client().insert("chat_members", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            if (done != null) done.run();
                        }
                        @Override public void onError(int code, String msg) {
                            if (done != null) done.run();
                        }
                    });
        } catch (Exception e) {
            if (done != null) done.run();
        }
    }
}

