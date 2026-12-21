package org.telegram.messenger.flash;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.tgnet.tl.TL_stories;
import org.telegram.tgnet.tl.TL_feed;
import org.telegram.tgnet.tl.TL_phone;
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.tgnet.tl.TL_keyboard;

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
 * Edge Function secrets. Phone + bot verification ONLY (Naruto
 * 2026-12-20): no email registration/login anywhere.
 */
public final class FlashBridge {
    private static String pendingPhone = "";
    private static String pendingSessionId = "";
    private static String pendingCode = "";
    private static String pendingRecoveryEmail = "";
    private static boolean viewerIsOwner = false;
    private static String viewerRoleUid = null;
    static JSONObject selfProfile;

    // BotFather pencil root cause: the original profile screen shows the
    // edit pencil for a bot only when user.bot && user.bot_can_edit
    // (ProfileActivity.createActionBarMenu), and bot_can_edit was never
    // set anywhere; a user.self hack on the profile path could not help
    // because BotFather is a bots-table row built by botUser(), and
    // self=true also swapped the whole menu to the own-profile menu
    // (hiding Share/Privacy/Report/Delete-and-Block). Owner identity is
    // therefore tracked here, refreshed from the server profile whenever
    // it is seen, cached per-uid for cold start, and the server RPC/RLS
    // (migration v41) remains the real gate: appointed admins and
    // ordinary users never get the flag and cannot edit even directly.
    static boolean viewerIsOwner() {
        String me = client().getUserId();
        if (me == null) return false;
        if (me.equals(viewerRoleUid)) return viewerIsOwner;
        if (selfProfile != null && me.equals(selfProfile.optString("id"))) {
            rememberViewerRole(selfProfile);
            return viewerIsOwner;
        }
        // Cold start before any profile load: per-uid cache only, so an
        // account switch can never inherit the previous owner's pencil.
        viewerIsOwner = idMap().getBoolean("role_owner_" + me, false);
        viewerRoleUid = me;
        return viewerIsOwner;
    }

    static void rememberViewerRole(JSONObject profile) {
        if (profile == null) return;
        String me = client().getUserId();
        if (me == null || !me.equals(profile.optString("id"))) return;
        selfProfile = profile;
        viewerIsOwner = "owner".equals(profile.optString("role"));
        viewerRoleUid = me;
        idMap().edit().putBoolean("role_owner_" + me, viewerIsOwner).apply();
    }

    /** Load the signed-in profile once if role is still unknown. */
    static void ensureSelfProfile(Runnable done) {
        String me = client().getUserId();
        if (me == null || (selfProfile != null
                && me.equals(selfProfile.optString("id")))) {
            if (done != null) done.run();
            return;
        }
        client().select("profiles", "id=eq." + me + "&select=" + PROFILE_SELECT,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        if (rows.length() > 0) {
                            rememberViewerRole(rows.optJSONObject(0));
                        }
                        if (done != null) done.run();
                    }
                    @Override public void onError(int code, String msg) {
                        if (done != null) done.run();
                    }
                });
    }
    static String selfPhone = "";
    private static String profileLinkBase = "https://flash.deltadev.me/";
    // Min-version / forced update (Admin: admin_set_min_version_v2, v24).
    static volatile int minAppVersionCode = 0;
    static volatile String minVersionName = "";
    static volatile String updateUrl = "";
    static volatile String forceUpdateMessage = "";
    static volatile boolean forceUpdate = false;
    static final Map<String, String> phoneByUser =
            new java.util.concurrent.ConcurrentHashMap<>();
    static final Map<String, Integer> storiesMaxByUser =
            new java.util.concurrent.ConcurrentHashMap<>();

    private FlashBridge() {}

    // Realtime caches: chat uuid -> peer/type/other, populated from dialogs.
    private static final Map<String, TLRPC.Peer> peerCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, String> chatTypeCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Set<String> seenMessageIds =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    // Sender identity caches (labels/anonymous/signatures). Populated from
    // dialogs members, full-chat participants, getParticipants and a
    // one-per-chat chat_members load before history is built, so a bubble
    // header is the sender (Naruto) with their exact custom label, never
    // the chat title and never the literal text "null" (2026-12-21).
    static final class MemberInfo {
        String role = "member";
        String rank;          // custom_title only; null = no custom label
        boolean anonymous;
    }
    private static final Map<String, MemberInfo> memberCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Set<String> memberChatsLoaded =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    private static final Map<String, String> nameByUser =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, Boolean> signaturesByChat =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Null for missing/empty/literal-null text; trimmed value otherwise. */
    static String cleanText(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        if (trimmed.isEmpty() || "null".equals(trimmed)
                || "undefined".equals(trimmed)) return null;
        return trimmed;
    }

    static String labelOf(JSONObject member) {
        return member == null ? null
                : cleanText(member.optString("custom_title", null));
    }

    static void registerMember(String chatUuid, JSONObject member) {
        if (chatUuid == null || member == null) return;
        String userId = cleanText(member.optString("user_id", null));
        if (userId == null) return;
        MemberInfo info = new MemberInfo();
        String role = cleanText(member.optString("role", null));
        info.role = role == null ? "member" : role;
        info.rank = labelOf(member);
        JSONObject rights = member.optJSONObject("admin_rights");
        info.anonymous = rights != null && rights.optBoolean("anonymous", false);
        memberCache.put(chatUuid + "|" + userId, info);
    }

    static void registerMembers(String chatUuid, JSONArray members) {
        if (chatUuid == null || members == null) return;
        for (int i = 0; i < members.length(); i++) {
            registerMember(chatUuid, members.optJSONObject(i));
        }
        memberChatsLoaded.add(chatUuid);
    }

    static void markMembersLoaded(String chatUuid) {
        if (chatUuid != null) memberChatsLoaded.add(chatUuid);
    }

    static MemberInfo memberInfo(String chatUuid, String userId) {
        if (chatUuid == null || userId == null) return null;
        return memberCache.get(chatUuid + "|" + userId);
    }

    static void invalidateMembers(String chatUuid) {
        if (chatUuid == null) return;
        memberChatsLoaded.remove(chatUuid);
        String prefix = chatUuid + "|";
        memberCache.keySet().removeIf(key -> key.startsWith(prefix));
    }

    /** Load chat_members once per chat so history bubbles carry the exact
     *  sender label / anonymous flag; failure still builds history. */
    static void ensureMembers(String chatUuid, Runnable done) {
        if (chatUuid == null || memberChatsLoaded.contains(chatUuid)) {
            done.run();
            return;
        }
        client().select("chat_members",
                "chat_id=eq." + chatUuid
                        + "&select=user_id,role,custom_title,admin_rights",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        registerMembers(chatUuid, rows);
                        done.run();
                    }
                    @Override public void onError(int code, String msg) {
                        done.run();
                    }
                });
    }

    static String chatTypeOf(String chatUuid) {
        return chatUuid == null ? null : chatTypeCache.get(chatUuid);
    }

    static void cachePeer(String chatUuid, String type, TLRPC.Peer peer) {
        if (chatUuid == null || peer == null) return;
        peerCache.put(chatUuid, peer);
        if (type != null) {
            String old = chatTypeCache.get(chatUuid);
            // A generic peer-shape guess ("channel" for every
            // TL_peerChannel) must never overwrite the real server type:
            // that guess is what turned megagroup messages into channel
            // posts headed by the group title.
            boolean downgrade = ("megagroup".equals(old) || "forum".equals(old))
                    && ("channel".equals(type) || "group".equals(type));
            if (!downgrade) chatTypeCache.put(chatUuid, type);
        }
        FlashRealtimeTransport.joinChat(chatUuid);
    }

    private static boolean labelsHealChecked;
    private static boolean seqHealChecked;

    /**
     * One-time local cache heal: rows cached by older builds carry the
     * literal rank "null", megagroup messages flagged as channel posts,
     * and hash message ids (random order, some in the ephemeral id
     * range). Clearing only the message/dialog/participant cache tables
     * lets the server rebuild them; account, chats, users, contacts and
     * settings stay. Runs once for the label fix and once more when the
     * server seq column (v38) first appears, since ids change then too.
     */
    static void healIdentityCache(boolean seqSeen) {
        if (labelsHealChecked && (!seqSeen || seqHealChecked)) return;
        try {
            SharedPreferences prefs = idMap();
            boolean need = false;
            if (!labelsHealChecked) {
                labelsHealChecked = true;
                if (!prefs.getBoolean("heal_labels_v1", false)) {
                    prefs.edit().putBoolean("heal_labels_v1", true).apply();
                    need = true;
                }
            }
            if (seqSeen && !seqHealChecked) {
                seqHealChecked = true;
                if (!prefs.getBoolean("heal_seq_v1", false)) {
                    prefs.edit().putBoolean("heal_seq_v1", true).apply();
                    need = true;
                }
            }
            if (need) {
                MessagesStorage.getInstance(UserConfig.selectedAccount)
                        .flashResetMessageIdentityCache();
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /**
     * Server message seq (v38 messages.seq, monotonic) is the TL message
     * id: original screens sort history, read markers, pts and paging by
     * id, so the old UUID-hash id scrambled chronological order and
     * could land in the ephemeral id range ("Only visible to @").
     * Returns the seq id, or 0 when the row predates v38.
     */
    static int registerMessageRow(JSONObject msg) {
        if (msg == null) return 0;
        String uuid = cleanText(msg.optString("id", null));
        long seq = msg.optLong("seq", 0);
        if (uuid == null || seq <= 0 || seq > Integer.MAX_VALUE) return 0;
        if (idMap().getInt("m" + uuid, 0) != (int) seq) {
            idMap().edit().putInt("m" + uuid, (int) seq)
                    .putString("i" + seq, uuid).apply();
        }
        healIdentityCache(true);
        return (int) seq;
    }

    static int messageIdOf(JSONObject msg) {
        int seq = registerMessageRow(msg);
        return seq > 0 ? seq : intId(msg.optString("id"));
    }

    /** Deduped message rows, newest first by seq then created_at. */
    static ArrayList<JSONObject> sortMessageRows(JSONArray rows) {
        ArrayList<JSONObject> list = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                String uuid = cleanText(row.optString("id", null));
                if (uuid != null && !seen.add(uuid)) continue;
                registerMessageRow(row);
                list.add(row);
            }
        }
        list.sort((a, b) -> {
            long seqA = a.optLong("seq", 0);
            long seqB = b.optLong("seq", 0);
            if (seqA != seqB) return Long.compare(seqB, seqA);
            String dateA = a.optString("created_at", "");
            String dateB = b.optString("created_at", "");
            return dateB.compareTo(dateA);
        });
        return list;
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

    static void pushUpdates(TLRPC.TL_updates updates) {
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
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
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
                String chatUuid = cleanText(msg.optString("chat_id", null));
                String sender = cleanText(msg.optString("sender_id", null));
                registerMessageRow(msg);
                // Own messages sent from another device/session are real
                // new messages here; the old sender==me skip hid them
                // until a history reload. Dedup is by message id (the
                // send response registers its id too), and original
                // processUpdates dedups by the same seq id.
                if ("INSERT".equals(event)
                        && !seenMessageIds.add(msg.optString("id"))) return;
                TLRPC.Peer peer = peerCache.get(chatUuid);
                if (peer == null) {
                    // Unknown chat (joined after start, dialogs not yet
                    // loaded, News-only channel): resync dialogs, and if
                    // this is a channel we belong to, still deliver the
                    // post so News Added inserts it live (original
                    // didReceiveNewMessages path). Non-member public
                    // channels are not pushed: that would create a Chats
                    // dialog for a For-you recommendation.
                    loadDialogs(null);
                    if ("INSERT".equals(event)) {
                        deliverRealtimeChannelPost(chatUuid, msg);
                    }
                    return;
                }
                TLRPC.TL_updates updates = new TLRPC.TL_updates();
                String type = chatTypeCache.get(chatUuid);
                if ("DELETE".equals(event)) {
                    if ("channel".equals(type)) {
                        TL_update.TL_updateDeleteChannelMessages update =
                                new TL_update.TL_updateDeleteChannelMessages();
                        update.channel_id = peer.channel_id;
                        update.messages.add(messageIdOf(msg));
                        updates.updates.add(update);
                    } else {
                        TL_update.TL_updateDeleteMessages update =
                                new TL_update.TL_updateDeleteMessages();
                        update.messages.add(messageIdOf(msg));
                        updates.updates.add(update);
                    }
                } else if ("UPDATE".equals(event)) {
                    TLRPC.Message message = toMessage(msg, peer);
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
                    TLRPC.Message message = toMessage(msg, peer);
                    message.unread = sender == null
                            || !sender.equals(client().getUserId());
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
                // The bubble header needs the sender user object and
                // their member label; load both before delivering, or a
                // first live message from a member rendered with a
                // blank/chat-title header.
                final TLRPC.TL_updates finalUpdates = updates;
                ensureMembers(chatUuid, () -> {
                    if (sender == null) {
                        pushUpdates(finalUpdates);
                        return;
                    }
                    ArrayList<String> senderIds = new ArrayList<>();
                    senderIds.add(sender);
                    loadProfiles(senderIds, users -> {
                        finalUpdates.users.addAll(users);
                        pushUpdates(finalUpdates);
                    });
                });
            } else if ("profiles".equals(table) && record != null) {
                TLRPC.TL_updates updates = new TLRPC.TL_updates();
                TLRPC.TL_user user = toUser(record,
                        record.optString("id").equals(client().getUserId()));
                updates.users.add(user);
                TL_update.TL_updateUserName update = new TL_update.TL_updateUserName();
                update.user_id = user.id;
                update.first_name = user.first_name;
                update.last_name = user.last_name == null ? "" : user.last_name;
                updates.updates.add(update);
                // profile-emoji: status set/clear/timer moves beside
                // the name on other devices without a dialog reload.
                TL_update.TL_updateUserEmojiStatus statusUpdate =
                        new TL_update.TL_updateUserEmojiStatus();
                statusUpdate.user_id = user.id;
                statusUpdate.emoji_status = user.emoji_status != null
                        ? user.emoji_status
                        : new TLRPC.TL_emojiStatusEmpty();
                updates.updates.add(statusUpdate);
                if (user.self) rememberViewerRole(record);
                pushUpdates(updates);
            } else if ("bots".equals(table) && record != null) {
                // BotFather (and any bot) profile edits reach a second
                // account live: name/photo/username/verified refresh in
                // the original profile + chat list without a reload.
                // botUser() recomputes bot_can_edit for THIS viewer, so
                // the pencil never leaks to appointed/ordinary accounts.
                ensureSelfProfile(() -> {
                    TLRPC.TL_updates updates = new TLRPC.TL_updates();
                    TLRPC.TL_user user = botUser(record);
                    updates.users.add(user);
                    TL_update.TL_updateUserName update =
                            new TL_update.TL_updateUserName();
                    update.user_id = user.id;
                    update.first_name = user.first_name;
                    update.last_name = "";
                    updates.updates.add(update);
                    pushUpdates(updates);
                    loadDialogs(null);
                });
            } else if ("user_presence".equals(table) && record != null) {
                TLRPC.TL_updates updates = new TLRPC.TL_updates();
                TL_update.TL_updateUserStatus update = new TL_update.TL_updateUserStatus();
                update.user_id = longId(record.optString("user_id"));
                if (record.optBoolean("is_online", false)) {
                    TLRPC.TL_userStatusOnline status = new TLRPC.TL_userStatusOnline();
                    status.expires = (int) (System.currentTimeMillis() / 1000) + 300;
                    update.status = status;
                } else {
                    TLRPC.TL_userStatusOffline status = new TLRPC.TL_userStatusOffline();
                    update.status = status;
                }
                updates.updates.add(update);
                pushUpdates(updates);
            } else if ("message_reactions".equals(table)) {
                JSONObject rec = record != null ? record : oldRecord;
                if (rec == null) return;
                String chatUuid = rec.optString("chat_id", null);
                String messageUuid = rec.optString("message_id", null);
                TLRPC.Peer peer = peerCache.get(chatUuid);
                if (peer == null || messageUuid == null) return;
                loadReactions(chatUuid, messageUuid, reactions -> {
                    TL_update.TL_updateMessageReactions update =
                            new TL_update.TL_updateMessageReactions();
                    update.peer = peer;
                    update.msg_id = intId(messageUuid);
                    update.reactions = reactions;
                    TLRPC.TL_updates updates = new TLRPC.TL_updates();
                    updates.updates.add(update);
                    pushUpdates(updates);
                });
            } else if ("stories".equals(table) || "story_views".equals(table)
                    || "story_reactions".equals(table)) {
                FlashStories.realtime(table, event, record, oldRecord);
            } else if ("polls".equals(table) || "poll_votes".equals(table)) {
                loadDialogs(null);
            } else if ("chats".equals(table) && record != null) {
                // Settings/theme/background changed on another device or
                // by another admin: push the chat object + the original
                // wallpaper/theme updates so an OPEN chat repaints now,
                // not only after a dialog reload. (Dialog reload alone
                // never touched chatFull theme/wallpaper, so the other
                // side kept the old theme until re-entry - and re-entry
                // then cleared it, see FlashChats.buildFullChat.)
                TLRPC.TL_updates updates = new TLRPC.TL_updates();
                TLRPC.Chat chat = toChat(record, 0);
                updates.chats.add(chat);
                String type = record.optString("type", "group");
                if ("channel".equals(type) || "megagroup".equals(type)
                        || "forum".equals(type)) {
                    TL_update.TL_updateChannel update =
                            new TL_update.TL_updateChannel();
                    update.channel_id = chat.id;
                    updates.updates.add(update);
                } else if (!"direct".equals(type)) {
                    TL_update.TL_updateChat update =
                            new TL_update.TL_updateChat();
                    update.chat_id = chat.id;
                    updates.updates.add(update);
                }
                JSONObject storedWallpaper = record.optJSONObject("wallpaper");
                TL_update.TL_updatePeerWallpaper wallpaperUpdate =
                        new TL_update.TL_updatePeerWallpaper();
                wallpaperUpdate.peer = peerFor(type,
                        record.optString("id"), null);
                if (storedWallpaper != null) {
                    wallpaperUpdate.wallpaper =
                            FlashThemes.wallpaperFromJson(storedWallpaper);
                    wallpaperUpdate.flags |= 1;
                    wallpaperUpdate.wallpaper_overridden = true;
                }
                updates.updates.add(wallpaperUpdate);
                pushUpdates(updates);
                String emoticon = record.optString("chat_theme_emoticon", "");
                String oldEmoticon = oldRecord == null ? null
                        : oldRecord.optString("chat_theme_emoticon", "");
                if (!emoticon.equals(oldEmoticon == null ? "" : oldEmoticon)) {
                    final long dialogId = -chat.id;
                    final TLRPC.ChatTheme theme = emoticon.isEmpty()
                            || "null".equals(emoticon) ? null
                            : FlashThemes.themeForEmoticon(emoticon);
                    AndroidUtilitiesRun(() -> {
                        try {
                            org.telegram.messenger.ChatThemeController
                                    .getInstance(UserConfig.selectedAccount)
                                    .setDialogTheme(dialogId, theme, false);
                        } catch (Exception e) { FileLog.e(e); }
                    });
                }
                loadDialogs(null);
            } else if ("chat_members".equals(table)
                    || "chat_invites".equals(table)
                    || "chat_join_requests".equals(table)
                    || "forum_topics".equals(table)
                    || "message_receipts".equals(table) || "contacts".equals(table)
                    || "blocks".equals(table) || "chat_folders".equals(table)
                    || "pinned_messages".equals(table)) {
                JSONObject changed = record != null ? record : oldRecord;
                if (changed != null) {
                    String changedChat = "chats".equals(table)
                            ? cleanText(changed.optString("id", null))
                            : cleanText(changed.optString("chat_id", null));
                    // Role/label/anonymous/signatures may have changed:
                    // drop the cached member identity so the next
                    // history/bubble uses the exact new label.
                    invalidateMembers(changedChat);
                    if ("chats".equals(table) && changedChat != null) {
                        String newType = cleanText(
                                changed.optString("type", null));
                        if (newType != null) {
                            chatTypeCache.put(changedChat, newType);
                        }
                        if (changed.has("signatures")) {
                            signaturesByChat.put(changedChat,
                                    changed.optBoolean("signatures", false));
                        }
                    }
                }
                loadDialogs(null);
            } else if ("stars_balances".equals(table) && record != null) {
                TLRPC.TL_updates updates = new TLRPC.TL_updates();
                TL_update.TL_updateStarsBalance update =
                        new TL_update.TL_updateStarsBalance();
                TL_stars.TL_starsAmount amount = new TL_stars.TL_starsAmount();
                amount.amount = record.optLong("balance", 0);
                update.balance = amount;
                updates.updates.add(update);
                pushUpdates(updates);
            } else if ("call_signals".equals(table)) {
                FlashEconomy.realtimeCall(record);
            } else if ("announcements".equals(table) && record != null) {
                loadDialogs(null);
            } else if ("gift_ownership".equals(table)
                    || "gifts_catalog".equals(table)
                    || "gift_transfers".equals(table)) {
                // Gift received/listed/pinned or catalog edited in
                // Admin: profile gift tabs and the store reload from
                // server on open; dialogs resync so a gift service
                // message in an unknown chat still surfaces.
                loadDialogs(null);
            }
            // usernames/flags/limits/bots/stickers/settings: subscribed;
            // affected original screens reload from server on open, and
            // dialogs/profile/story surfaces above update instantly.
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void deliverRealtimeChannelPost(String chatUuid,
                                                   JSONObject msg) {
        String me = client().getUserId();
        if (chatUuid == null || me == null) return;
        client().select("chat_members",
                "chat_id=eq." + chatUuid + "&user_id=eq." + me
                        + "&select=chat_id,in_news",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        if (rows.length() == 0) return;
                        ArrayList<String> ids = new ArrayList<>();
                        ids.add(chatUuid);
                        loadChats(ids, chats -> {
                            if (chats.isEmpty()) return;
                            TLRPC.Chat chat = chats.get(0);
                            if (!(chat instanceof TLRPC.TL_channel)
                                    || !((TLRPC.TL_channel) chat).broadcast) {
                                return;
                            }
                            chat.in_news = rows.optJSONObject(0) != null
                                    && rows.optJSONObject(0)
                                            .optBoolean("in_news", false);
                            chat.left = false;
                            TLRPC.Peer peer = peerFor("channel", chatUuid,
                                    null);
                            cachePeer(chatUuid, "channel", peer);
                            TLRPC.Message message = toMessage(msg, peer);
                            message.unread = true;
                            TL_update.TL_updateNewChannelMessage update =
                                    new TL_update
                                            .TL_updateNewChannelMessage();
                            update.message = message;
                            TLRPC.TL_updates updates =
                                    new TLRPC.TL_updates();
                            updates.updates.add(update);
                            updates.chats.add(chat);
                            String sender = msg.optString("sender_id", null);
                            if (sender == null || sender.isEmpty()
                                    || "null".equals(sender)) {
                                pushUpdates(updates);
                                return;
                            }
                            ArrayList<String> senderIds =
                                    new ArrayList<>();
                            senderIds.add(sender);
                            loadProfiles(senderIds, users -> {
                                updates.users.addAll(users);
                                pushUpdates(updates);
                            });
                        });
                    }
                    @Override public void onError(int code, String message) {
                        // Dialog resync above already covers recovery.
                    }
                });
    }

    static FlashSupabaseClient client() {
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
        if (uuid != null) {
            int seq = idMap().getInt("m" + uuid, 0);
            if (seq > 0) return seq;
        }
        // Fallback for rows without a server seq yet (pre-v38) and for
        // non-message ids (stories/filters): keep the hash in
        // 0x10000000..0x1fffffff, clear of the reserved/ephemeral id
        // bits (0x60000000 mask) that made ordinary messages render
        // "Only visible to @" with a blank recipient.
        long id = 0x10000000L | (longId(uuid) & 0x0fffffffL);
        idMap().edit().putString("i" + id, uuid).apply();
        return (int) id;
    }

    static String uuidForLong(long id) {
        return idMap().getString("l" + id, null);
    }

    static String uuidForInt(int id) {
        return idMap().getString("i" + id, null);
    }

    static void ok(RequestDelegate cb, TLObject res) {
        if (cb == null) return;
        // A throwing original-screen callback must not kill the process
        // (pool/UI thread), but it must not vanish either: log it and show
        // the original error bulletin so the user sees a failure + can
        // retry, instead of a silently stuck screen. Session untouched.
        try { cb.run(res, null); } catch (VirtualMachineError e) { throw e; }
        catch (Throwable e) {
            FileLog.e("FlashBridge ok callback");
            FileLog.e(e);
            FlashGuard.ui("ok-callback", () ->
                    org.telegram.ui.Components.BulletinFactory.showError("FLASH_ERROR"));
        }
    }

    static void err(RequestDelegate cb, int code, String text) {
        if (cb == null) return;
        TLRPC.TL_error e = new TLRPC.TL_error();
        e.code = code;
        e.text = text;
        try { cb.run(null, e); } catch (VirtualMachineError t) { throw t; }
        catch (Throwable t) {
            FileLog.e("FlashBridge err callback " + text);
            FileLog.e(t);
        }
    }

    /**
     * One request = exactly one callback delivery. Async Flash paths could
     * answer twice (retry + late success, error after success); original
     * screens assume a single answer and a second one can crash them
     * (double fragment finish / cast on a consumed state), exiting the
     * whole app. Extra deliveries are logged and dropped, never hidden
     * silently and never re-delivered.
     */
    private static RequestDelegate once(RequestDelegate cb, TLObject object) {
        if (cb == null) return null;
        final java.util.concurrent.atomic.AtomicBoolean delivered =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final String what = object == null ? "null"
                : object.getClass().getSimpleName();
        return (res, error) -> {
            if (!delivered.compareAndSet(false, true)) {
                FileLog.e("FlashBridge duplicate callback dropped: " + what);
                return;
            }
            cb.run(res, error);
        };
    }

    /** Returns true always: every TL request is handled here or fails closed. */
    public static boolean handle(TLObject object, RequestDelegate rawCb) {
        final RequestDelegate cb = once(rawCb, object);
        if (object == null) {
            err(cb, 400, "FLASH_ERROR");
            return true;
        }
        FlashConnection.refresh();
        healIdentityCache(false);
        try {
            if (object instanceof TLRPC.TL_auth_sendCode) {
                pendingPhone = ((TLRPC.TL_auth_sendCode) object).phone_number;
                startPhoneVerification(cb);
            } else if (object instanceof TLRPC.TL_auth_signIn) {
                TLRPC.TL_auth_signIn req = (TLRPC.TL_auth_signIn) object;
                claimPhoneVerification(req.phone_code, cb, 0);
} else if (object instanceof TLRPC.TL_auth_signUp) {
                TLRPC.TL_auth_signUp req = (TLRPC.TL_auth_signUp) object;
                String name = ((req.first_name == null ? "" : req.first_name) + " "
                        + (req.last_name == null ? "" : req.last_name)).trim();
                updateProfileName(name, cb);
            } else if (object instanceof TLRPC.TL_auth_logOut) {
                String me = client().getUserId();
                if (me != null) {
                    idMap().edit().remove("role_owner_" + me).apply();
                }
                viewerIsOwner = false;
                viewerRoleUid = null;
                selfProfile = null;
                FlashRealtimeTransport.stop();
                new FlashAuth(client()).signOut();
                ok(cb, new TLRPC.TL_auth_loggedOut());
            } else if (object instanceof TLRPC.TL_messages_getDialogs) {
                loadDialogs((TLRPC.TL_messages_getDialogs) object, cb);
            } else if (object instanceof TLRPC.TL_messages_getHistory) {
                TLRPC.TL_messages_getHistory req = (TLRPC.TL_messages_getHistory) object;
                loadHistory(req.peer, req.limit <= 0 ? 50 : req.limit,
                        req.offset_id, cb);
            } else if (FlashBusiness.handleQuickReplySend(object, cb)) {
                // quick-reply template creation (shortcut set)
            } else if (object instanceof TLRPC.TL_messages_sendMessage) {
                TLRPC.TL_messages_sendMessage req = (TLRPC.TL_messages_sendMessage) object;
                sendMessageFull(req.peer, req.message, req.reply_to, req.entities,
                        req.silent, req.schedule_date, req.random_id,
                        req.effect, cb);
            } else if (object instanceof TLRPC.TL_messages_getBotCallbackAnswer) {
                // Inline keyboard taps (BotFather menus, bot buttons).
                FlashEconomy.botCallback(
                        (TLRPC.TL_messages_getBotCallbackAnswer) object, cb);
            } else if (object instanceof TLRPC.TL_messages_readHistory) {
                TLRPC.TL_messages_readHistory req = (TLRPC.TL_messages_readHistory) object;
                readHistory(req.peer, req.max_id, cb);
            } else if (object instanceof TLRPC.TL_contacts_search) {
                search(((TLRPC.TL_contacts_search) object).q, cb);
            } else if (object instanceof TLRPC.TL_contacts_getContacts) {
                FlashChats.getContacts(cb);
            } else if (object instanceof TLRPC.TL_users_getUsers) {
                getUsers(((TLRPC.TL_users_getUsers) object).id, cb);
            } else if (object instanceof TLRPC.TL_messages_createChat) {
                TLRPC.TL_messages_createChat req = (TLRPC.TL_messages_createChat) object;
                createGroup(req.title, req.users, req.ttl_period, cb);
            } else if (object instanceof TLRPC.TL_channels_createChannel) {
                TLRPC.TL_channels_createChannel req = (TLRPC.TL_channels_createChannel) object;
                createChannel(req.title, req.about, req.broadcast, req.megagroup,
                        req.forum, cb);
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
            } else if (object instanceof TL_account.sendVerifyEmailCode) {
                // Original Telegram email surface (recovery/login email in
                // settings) preserved exactly; NOT registration/login
                // (phone + bot login unchanged). REAL send: the server
                // (flash-email-verify Edge Function) mails a 6-digit code
                // via the configured provider and stores only its hash.
                // Previously this returned sentEmailCode without sending
                // anything, so no code ever reached Gmail.
                TL_account.sendVerifyEmailCode req =
                        (TL_account.sendVerifyEmailCode) object;
                sendEmailCode(req.email, emailPurpose(req.purpose), cb);
            } else if (object instanceof TL_account.verifyEmail) {
                // Server checks the typed code (hash, expiry, attempts)
                // and only then stores recovery_email. Previously any
                // code was accepted and the unverified address stored.
                TL_account.verifyEmail req = (TL_account.verifyEmail) object;
                verifyEmailCode(emailCodeOf(req), emailPurpose(req.purpose), cb);
            } else if (object instanceof TLRPC.TL_messages_sendReaction) {
                TLRPC.TL_messages_sendReaction req =
                        (TLRPC.TL_messages_sendReaction) object;
                ArrayList<String> emojis = new ArrayList<>();
                if (req.reaction != null) {
                    for (TLRPC.Reaction r : req.reaction) {
                        if (r instanceof TLRPC.TL_reactionEmoji) {
                            emojis.add(FlashThemes.normalizeReaction(
                                    ((TLRPC.TL_reactionEmoji) r)
                                            .emoticon));
                        } else if (r instanceof TLRPC.TL_reactionCustomEmoji) {
                            // profile-emoji: custom/premium reactions
                            // were dropped (empty = clear). Same
                            // "custom:<id>" encoding as story reactions.
                            emojis.add("custom:" + ((TLRPC.TL_reactionCustomEmoji) r).document_id);
                        }
                    }
                }
                String messageUuid = uuidForInt(req.msg_id);
                resolveChat(req.peer, new ChatResolver() {
                    @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                        if (messageUuid == null) { ok(cb, new TLRPC.TL_updates()); return; }
                        // req.reaction is the FULL desired set (original
                        // semantics). The old loop only added, in
                        // parallel: deselecting one of several never
                        // removed it and the limit check raced.
                        // Clear first, then add sequentially; the
                        // server enforces free 1 / Premium 3 and chat
                        // restrictions on every set_reaction call.
                        ArrayList<String> steps = new ArrayList<>();
                        steps.add("");
                        steps.addAll(emojis);
                        sendReactionStep(chatUuid, messageUuid, steps, 0,
                                cb);
                    }
                    @Override public void onError() { ok(cb, new TLRPC.TL_updates()); }
                });
            } else if (object instanceof TLRPC.TL_messages_editMessage) {
                TLRPC.TL_messages_editMessage req =
                        (TLRPC.TL_messages_editMessage) object;
                String messageUuid = uuidForInt(req.id);
                if (messageUuid == null) { err(cb, 400, "MESSAGE_ID_INVALID"); return true; }
                try {
                    client().update("messages", "id=eq." + messageUuid,
                            new JSONObject().put("text", req.message == null ? "" : req.message),
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    ok(cb, new TLRPC.TL_updates());
                                }
                                @Override public void onError(int code, String msg) {
                                    err(cb, 403, "MESSAGE_EDIT_FORBIDDEN");
                                }
                            });
                } catch (Exception e) { err(cb, 500, "FLASH_ERROR"); }
            } else if (object instanceof TLRPC.TL_messages_deleteMessages
                    || object instanceof TLRPC.TL_channels_deleteMessages) {
                ArrayList<Integer> ids = object instanceof TLRPC.TL_messages_deleteMessages
                        ? ((TLRPC.TL_messages_deleteMessages) object).id
                        : ((TLRPC.TL_channels_deleteMessages) object).id;
                deleteMessages(ids, cb);
            } else if (object instanceof TLRPC.TL_messages_updatePinnedMessage) {
                TLRPC.TL_messages_updatePinnedMessage req =
                        (TLRPC.TL_messages_updatePinnedMessage) object;
                String messageUuid = uuidForInt(req.id);
                resolveChat(req.peer, new ChatResolver() {
                    @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                        if (messageUuid == null) { ok(cb, new TLRPC.TL_updates()); return; }
                        FlashSupabaseClient.Callback<JSONArray> done =
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray rows) {
                                        ok(cb, new TLRPC.TL_updates());
                                    }
                                    @Override public void onError(int code, String msg) {
                                        err(cb, 403, "PIN_FORBIDDEN");
                                    }
                                };
                        try {
                            if (req.unpin) {
                                client().delete("pinned_messages",
                                        "chat_id=eq." + chatUuid
                                                + "&message_id=eq." + messageUuid, done);
                            } else {
                                client().insert("pinned_messages", new JSONObject()
                                        .put("chat_id", chatUuid)
                                        .put("message_id", messageUuid)
                                        .put("pinned_by", client().getUserId()), done);
                            }
                        } catch (Exception e) { err(cb, 500, "FLASH_ERROR"); }
                    }
                    @Override public void onError() { err(cb, 400, "PEER_ID_INVALID"); }
                });
            } else if (object instanceof TLRPC.TL_messages_sendVote) {
                TLRPC.TL_messages_sendVote req = (TLRPC.TL_messages_sendVote) object;
                String messageUuid = uuidForInt(req.msg_id);
                int option = -1;
                if (req.options != null && !req.options.isEmpty()
                        && req.options.get(0) != null && req.options.get(0).length > 0) {
                    option = req.options.get(0)[0] & 0xff;
                }
                if (messageUuid == null || option < 0) {
                    err(cb, 400, "POLL_OPTION_INVALID"); return true;
                }
                final int chosenOption = option;
                client().select("polls", "message_id=eq." + messageUuid + "&select=id",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject poll = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                if (poll == null) { err(cb, 400, "POLL_INVALID"); return; }
                                try {
                                    client().insert("poll_votes", new JSONObject()
                                            .put("poll_id", poll.optString("id"))
                                            .put("user_id", client().getUserId())
                                            .put("option_index", chosenOption),
                                            new FlashSupabaseClient.Callback<JSONArray>() {
                                                @Override public void onSuccess(JSONArray r) {
                                                    ok(cb, new TLRPC.TL_updates());
                                                }
                                                @Override public void onError(int c, String m) {
                                                    err(cb, 403, "POLL_VOTE_FORBIDDEN");
                                                }
                                            });
                                } catch (Exception e) { err(cb, 500, "FLASH_ERROR"); }
                            }
                            @Override public void onError(int code, String msg) {
                                err(cb, 500, "FLASH_ERROR");
                            }
                        });
            } else if (object instanceof TLRPC.TL_updates_getState) {
                // Was FLASH_UNSUPPORTED: loadCurrentState retries on any
                // non-401 error, so startup spun on this request and the
                // chat list never got its sync trigger. Answer a real
                // state and run a full dialog sync behind it.
                TLRPC.TL_updates_state state = new TLRPC.TL_updates_state();
                state.pts = 1;
                state.qts = 0;
                state.seq = 0;
                state.date = (int) (System.currentTimeMillis() / 1000);
                state.unread_count = 0;
                ok(cb, state);
                if (client().isLoggedIn()) {
                    // Reopen/restart/update: silently re-mint an expired
                    // access token from the stored refresh token.
                    client().ensureFreshSession();
                    loadDialogs(null);
                }
            } else if (object instanceof TLRPC.TL_updates_getDifference) {
                TLRPC.TL_updates_getDifference req =
                        (TLRPC.TL_updates_getDifference) object;
                if (req.pts <= 1) {
                    // No pts log on our server: first sync is a full
                    // resetDialogs (getPinnedDialogs + getDialogs), which
                    // replaces the local list with the server list. This
                    // is what unsticks a Welcome/empty list whose local
                    // cache and load offset were poisoned by an earlier
                    // empty page.
                    TLRPC.TL_updates_differenceTooLong tooLong =
                            new TLRPC.TL_updates_differenceTooLong();
                    tooLong.pts = 2;
                    ok(cb, tooLong);
                } else {
                    TLRPC.TL_updates_differenceEmpty empty =
                            new TLRPC.TL_updates_differenceEmpty();
                    empty.date = (int) (System.currentTimeMillis() / 1000);
                    empty.seq = 0;
                    ok(cb, empty);
                    if (client().isLoggedIn()) loadDialogs(null);
                }
            } else if (FlashFiles.handle(object, cb)) {
                // upload/download parts
            } else if (FlashStories.handle(object, cb)) {
                // original Stories UI
            } else if (FlashExtra.handle(0, object, cb)) {
                // profile/account/news/settings/chats/contacts/media/stickers/
                // economy/botfather/calls/transcription/translation/help
            } else {
                FileLog.d("FlashBridge unsupported TL request: "
                        + object.getClass().getSimpleName());
                err(cb, 500, "FLASH_ERROR");
            }
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable e) {
            // Local failure (bad server shape, cast, NPE in one handler)
            // fails ONLY this request with the original TL_error surface;
            // the screen keeps its retry and the session is preserved.
            // Logged with the request type so the bug stays visible.
            FileLog.e("FlashBridge handle " + object.getClass().getSimpleName());
            FileLog.e(e);
            err(cb, 500, "FLASH_ERROR");
        }
        return true;
    }

    // ---------- account email (original settings surface) ----------

    private static String emailPurpose(Object purpose) {
        // TL purpose class name (LoginSetup/LoginChange/Passport); sent as
        // a plain string so a TL rename cannot break compilation here.
        return purpose == null ? "" : purpose.getClass().getSimpleName();
    }

    private static String emailCodeOf(TL_account.verifyEmail req) {
        // verification is TL_emailVerificationCode{String code}; read by
        // reflection for the same compile-safety reason as emailPurpose.
        try {
            if (req == null || req.verification == null) return "";
            Object code = req.verification.getClass()
                    .getField("code").get(req.verification);
            return code == null ? "" : String.valueOf(code).trim();
        } catch (Exception e) {
            FileLog.e(e);
            return "";
        }
    }

    private static void emailError(RequestDelegate cb, int http, String msg) {
        String m = msg == null ? "" : msg;
        if (m.contains("FLASH_EMAIL_NOT_CONFIGURED")) {
            err(cb, 503, "FLASH_EMAIL_NOT_CONFIGURED");
        } else if (m.contains("EMAIL_CODE_EXPIRED")) {
            err(cb, 400, "EMAIL_CODE_EXPIRED");
        } else if (m.contains("EMAIL_CODE_INVALID")) {
            err(cb, 400, "EMAIL_CODE_INVALID");
        } else if (m.contains("EMAIL_INVALID")) {
            err(cb, 400, "EMAIL_INVALID");
        } else if (m.contains("FLOOD_WAIT")) {
            err(cb, 420, "FLOOD_WAIT_60");
        } else if (http == 401 || http == 403) {
            // Session problem is reported, never "fixed" by logging out.
            err(cb, 401, "AUTH_KEY_UNREGISTERED");
        } else {
            FileLog.e("FlashBridge email http=" + http);
            err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void sendEmailCode(String email, String purpose,
            RequestDelegate cb) {
        if (client().getUserId() == null) {
            err(cb, 401, "AUTH_KEY_UNREGISTERED");
            return;
        }
        String addr = email == null ? "" : email.trim();
        if (addr.isEmpty() || !addr.contains("@")) {
            err(cb, 400, "EMAIL_INVALID");
            return;
        }
        pendingRecoveryEmail = addr;
        try {
            JSONObject body = new JSONObject()
                    .put("action", "send")
                    .put("email", addr)
                    .put("purpose", purpose);
            client().request("POST",
                    FlashServerConfig.FUNCTIONS_URL + "/flash-email-verify",
                    body, true, new FlashSupabaseClient.Callback<JSONObject>() {
                        @Override public void onSuccess(JSONObject json) {
                            TL_account.sentEmailCode res =
                                    new TL_account.sentEmailCode();
                            res.email_pattern = FlashGuard.str(json, "email_pattern");
                            if (res.email_pattern.isEmpty()) {
                                res.email_pattern = addr;
                            }
                            res.length = json == null ? 6
                                    : json.optInt("length", 6);
                            ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            emailError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
            err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void verifyEmailCode(String code, String purpose,
            RequestDelegate cb) {
        if (client().getUserId() == null) {
            err(cb, 401, "AUTH_KEY_UNREGISTERED");
            return;
        }
        if (code == null || code.isEmpty() || pendingRecoveryEmail.isEmpty()) {
            err(cb, 400, "EMAIL_CODE_INVALID");
            return;
        }
        try {
            JSONObject body = new JSONObject()
                    .put("action", "verify")
                    .put("email", pendingRecoveryEmail)
                    .put("code", code)
                    .put("purpose", purpose);
            client().request("POST",
                    FlashServerConfig.FUNCTIONS_URL + "/flash-email-verify",
                    body, true, new FlashSupabaseClient.Callback<JSONObject>() {
                        @Override public void onSuccess(JSONObject json) {
                            TL_account.TL_emailVerified res =
                                    new TL_account.TL_emailVerified();
                            res.email = pendingRecoveryEmail;
                            ok(cb, res);
                        }
                        @Override public void onError(int code2, String msg) {
                            emailError(cb, code2, msg);
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
            err(cb, 500, "FLASH_ERROR");
        }
    }

    // ---------- auth ----------

    private static void startPhoneVerification(RequestDelegate cb) {
        startPhoneVerification(cb, 0);
    }

    // Anon RPC (never a stale saved session token: PostgREST 401s before
    // the function runs and no session is created) + retries, because a
    // lost/truncated response is safe to retry: a new start cancels the
    // previous pending session for the same number server-side.
    private static void startPhoneVerification(RequestDelegate cb, int attempt) {
        try {
            client().rpcAnon("start_phone_verification",
                    new JSONObject().put("p_phone", pendingPhone),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject r = rows.length() > 0 ? rows.optJSONObject(0) : null;
                            if (r == null || r.has("error")) {
                                String e = r == null ? "" : r.optString("error", "");
                                if ("flood_wait".equals(e)) {
                                    err(cb, 420, "FLOOD_WAIT_3600");
                                } else if ("phone_invalid".equals(e)) {
                                    err(cb, 400, "PHONE_NUMBER_INVALID");
                                } else {
                                    err(cb, 500, "BOT_NOT_CONFIGURED");
                                }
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
                            // Bot verification, NOT SMS: original code screen
                            // auto-completes behind itself once the bot
                            // session is verified (pollBotVerification).
                            TLRPC.TL_auth_sentCodeTypeApp type =
                                    new TLRPC.TL_auth_sentCodeTypeApp();
                            type.length = 6;
                            res.type = type;
                            res.timeout = 60;
                            ok(cb, res);
                            pollBotVerification(pendingSessionId, pendingCode, 0);
                        }
                        @Override public void onError(int code, String msg) {
                            retryStartPhoneVerification(cb, attempt);
                        }
                    });
        } catch (Exception e) {
            retryStartPhoneVerification(cb, attempt);
        }
    }

    private static void retryStartPhoneVerification(RequestDelegate cb, int attempt) {
        if (attempt >= 4) {
            err(cb, 500, "FLASH_ERROR");
            return;
        }
        FlashGuard.delayed("retry-start-phone", 1500L * (attempt + 1),
                () -> startPhoneVerification(cb, attempt + 1));
    }

    /** Poll until the bot verification lands, then exchange for a session. */
    private static void claimPhoneVerification(String typedCode, RequestDelegate cb, int attempt) {
        if (pendingSessionId.isEmpty() || typedCode == null
                || !typedCode.equals(pendingCode)) {
            err(cb, 400, "PHONE_CODE_INVALID");
            return;
        }
        try {
            client().rpcAnon("check_phone_verification",
                    new JSONObject().put("p_session", pendingSessionId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject r = rows.length() > 0 ? rows.optJSONObject(0) : null;
                            String status = r == null ? "" : r.optString("status", "");
                            if ("verified".equals(status)) {
                                exchangePhoneSession(cb);
                            } else if ("pending".equals(status) && attempt < 60) {
                                FlashGuard.delayed("claim-phone", 3000,
                                        () -> claimPhoneVerification(
                                                typedCode, cb, attempt + 1));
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
        exchangePhoneSession(cb, 0);
    }

    // The server exchange is idempotent until the verification session
    // expires, so a lost/truncated response (server consumed the session
    // and signed in, app never received it: 2026-12-20 device FLASH_ERROR)
    // is retried instead of failing the original code screen.
    private static void exchangePhoneSession(RequestDelegate cb, int attempt) {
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
                                            afterSession(cb, 0);
                                        }
                                        @Override public void onError(int c, String m) {
                                            retryExchange(cb, attempt);
                                        }
                                    });
                        }
                        @Override public void onError(int code, String msg) {
                            retryExchange(cb, attempt);
                        }
                    });
        } catch (Exception e) {
            retryExchange(cb, attempt);
        }
    }

    private static void retryExchange(RequestDelegate cb, int attempt) {
        if (attempt >= 4) {
            err(cb, 500, "FLASH_ERROR");
            return;
        }
        FlashGuard.delayed("retry-exchange", 1500L * (attempt + 1),
                () -> exchangePhoneSession(cb, attempt + 1));
    }

    private static void afterSession(RequestDelegate cb) {
        afterSession(cb, 0);
    }

    private static void afterSession(RequestDelegate cb, int attempt) {
        String uid = client().getUserId();
        client().select("profiles", "id=eq." + uid + "&select=" + PROFILE_SELECT,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject profile = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        rememberViewerRole(profile);
                        try { FlashPush.registerCurrent(); } catch (Exception e) { FileLog.e(e); }
                        try { startRealtime(); } catch (Exception e) { FileLog.e(e); }
                        loadAppConfig();
                        syncSelfPhone(() -> {
                            setPresence(true);
                            String name = profile == null ? ""
                                    : profile.optString("display_name", "");
                            String first = profile == null ? ""
                                    : profile.optString("first_name", "");
                            if ((name == null || name.trim().isEmpty()
                                    || "Telegram".equals(name.trim()))
                                    && (first == null || first.trim().isEmpty())) {
                                ok(cb, new TLRPC.TL_auth_authorizationSignUpRequired());
                            } else {
                                TLRPC.TL_auth_authorization res =
                                        new TLRPC.TL_auth_authorization();
                                res.user = toUser(profile, true);
                                ok(cb, res);
                            }
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        if (attempt >= 4) {
                            err(cb, 500, "FLASH_ERROR");
                        } else {
                            FlashGuard.delayed("retry-after-session",
                                    1500L * (attempt + 1),
                                    () -> afterSession(cb, attempt + 1));
                        }
                    }
                });
    }

    static final String PROFILE_SELECT =
            "id,username,display_name,first_name,last_name,bio,avatar_url,"
            + "is_verified,is_official,is_premium,premium_until,role,is_banned,"
            + "is_scam,is_fake,last_seen_at,birthday,color_index,profile_color_index,"
            + "emoji_status_document_id,background_emoji_id,"
            + "profile_background_emoji_id,personal_channel_id,"
            + "business,collectible_style,emoji_status_until,created_at,updated_at";

    static String profileLinkBase() { return profileLinkBase; }

    private static void loadAppConfig() {
        client().select("app_config", "select=key,value",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            String configKey = row.optString("key");
                            if ("min_app_version".equals(configKey)) {
                                minAppVersionCode = row.optInt("value", 0);
                            } else if ("min_version_name".equals(configKey)) {
                                minVersionName = row.optString("value", "");
                            } else if ("update_url".equals(configKey)) {
                                updateUrl = row.optString("value", "");
                            } else if ("force_update_message".equals(configKey)) {
                                forceUpdateMessage = row.optString("value", "");
                            } else if ("force_update".equals(configKey)) {
                                forceUpdate = row.optBoolean("value", false);
                            } else if ("profile_link_base".equals(configKey)) {
                                String value = row.optString("value", "");
                                if (!value.isEmpty() && !"null".equals(value)) {
                                    profileLinkBase = value.endsWith("/")
                                            ? value : value + "/";
                                }
                            }
                        }
                    }
                    @Override public void onError(int code, String msg) {}
                });
    }

    private static void syncSelfPhone(Runnable done) {
        String uid = client().getUserId();
        SharedPreferences prefs = ApplicationLoader.applicationContext
                .getSharedPreferences("flash_profile", Context.MODE_PRIVATE);
        String local = prefs.getString("phone_" + uid, "");
        if (local != null && !local.isEmpty()) {
            selfPhone = local;
            if (uid != null) phoneByUser.put(uid, local);
        }
        Runnable finish = () -> {
            if (done != null) done.run();
        };
        try {
            if (pendingPhone != null && !pendingPhone.isEmpty()) {
                String digits = pendingPhone.replaceAll("[^0-9]", "");
                client().rpc("set_my_phone_from_login",
                        new JSONObject().put("p_phone", digits),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                selfPhone = digits;
                                if (uid != null) {
                                    phoneByUser.put(uid, digits);
                                    prefs.edit().putString("phone_" + uid, digits).apply();
                                }
                                finish.run();
                            }
                            @Override public void onError(int code, String msg) {
                                loadSelfPhone(prefs, finish);
                            }
                        });
            } else {
                loadSelfPhone(prefs, finish);
            }
        } catch (Exception e) {
            finish.run();
        }
    }

    private static void loadSelfPhone(SharedPreferences prefs, Runnable done) {
        String uid = client().getUserId();
        client().rpc("get_my_phone", new JSONObject(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        String phone = rows.length() > 0
                                ? String.valueOf(rows.opt(0)).replace("\"", "") : "";
                        if (!phone.isEmpty() && !"null".equals(phone)) {
                            selfPhone = phone;
                            if (uid != null) {
                                phoneByUser.put(uid, phone);
                                prefs.edit().putString("phone_" + uid, phone).apply();
                            }
                        }
                        done.run();
                    }
                    @Override public void onError(int code, String msg) { done.run(); }
                });
    }

    static void setPresence(boolean online) {
        String uid = client().getUserId();
        if (uid == null) return;
        try {
            client().upsert("user_presence", "user_id",
                    new JSONObject().put("user_id", uid)
                            .put("is_online", online)
                            .put("last_seen_at", Instant.now().toString())
                            .put("updated_at", Instant.now().toString()),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {}
                        @Override public void onError(int code, String msg) {}
                    });
        } catch (Exception ignored) {}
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
            user.last_name = "";
            user.self = self;
            user.photo = new TLRPC.TL_userProfilePhotoEmpty();
            user.status = new TLRPC.TL_userStatusOffline();
            user.access_hash = user.id;
            if (self && selfPhone != null && !selfPhone.isEmpty()) user.phone = selfPhone;
            applyUserFlags(user);
            return user;
        }
        String uid = profile.optString("id");
        user.id = longId(uid);
        String first = cleanText(profile.optString("first_name", null));
        String last = cleanText(profile.optString("last_name", null));
        String display = cleanText(profile.optString("display_name", null));
        if (first == null && display != null && !"Telegram".equals(display)) {
            String[] parts = display.split("\\s+", 2);
            first = parts[0];
            if (last == null && parts.length > 1) last = parts[1];
        }
        String username = cleanText(profile.optString("username", null));
        if (first == null) {
            first = "owner".equals(profile.optString("role")) ? "Naruto"
                    : username != null ? username : "";
        }
        user.first_name = first;
        user.last_name = last == null ? "" : last;
        if (uid != null && !uid.isEmpty()) {
            String fullName = (user.first_name + " " + user.last_name).trim();
            if (!fullName.isEmpty()) nameByUser.put(uid, fullName);
        }
        if (username != null) {
            user.username = username;
            TLRPC.TL_username active = new TLRPC.TL_username();
            active.username = username;
            active.active = true;
            active.editable = self
                    || (viewerIsOwner() && "botfather".equals(username));
            user.usernames.add(active);
        }
        // Original verified badge (artwork/position from original UI
        // everywhere) driven by server is_verified; official accounts
        // always carry it too.
        user.verified = profile.optBoolean("is_verified", false)
                || profile.optBoolean("is_official", false);
        boolean premium = profile.optBoolean("is_premium", false);
        String premiumUntil = profile.optString("premium_until", "");
        if (premium && premiumUntil != null && !premiumUntil.isEmpty()
                && !"null".equals(premiumUntil)) {
            premium = epochSeconds(premiumUntil) > System.currentTimeMillis() / 1000;
        }
        user.premium = premium;
        user.scam = profile.optBoolean("is_scam", false);
        user.fake = profile.optBoolean("is_fake", false);
        // Never mark BotFather self: that swapped the original bot
        // profile menu for the own-profile menu and still showed no
        // pencil (myProfile is dialog-id based). The pencil is
        // bot_can_edit, owner-only, exactly as upstream bots.
        user.self = self;
        user.bot = "botfather".equals(username)
                || profile.optBoolean("is_bot", false);
        user.bot_can_edit = user.bot && viewerIsOwner();
        user.contact = self || profile.optBoolean("_contact", false);
        user.mutual_contact = profile.optBoolean("_mutual_contact", false);
        user.close_friend = profile.optBoolean("_close_friend", false);
        user.access_hash = user.id;
        user.photo = FlashFiles.userPhoto(profile.optString("avatar_url", null), uid);
        String phone = phoneByUser.get(uid);
        if (self && (phone == null || phone.isEmpty())) phone = selfPhone;
        if (phone != null && !phone.isEmpty()) user.phone = phone;
        user.color = peerColor(profile, "color_index", "background_emoji_id",
                "name");
        user.profile_color = peerColor(profile, "profile_color_index",
                "profile_background_emoji_id", "profile");
        user.emoji_status = emojiStatusOf(profile);
        Integer storyMax = storiesMaxByUser.get(uid);
        if (storyMax != null && storyMax > 0) {
            TLRPC.TL_recentStory recent = new TLRPC.TL_recentStory();
            recent.max_id = storyMax;
            recent.flags |= 1 << 1;
            user.stories_max_id = recent;
        }
        String lastSeen = profile.optString("last_seen_at", "");
        if (self) {
            TLRPC.TL_userStatusOnline status = new TLRPC.TL_userStatusOnline();
            status.expires = (int) (System.currentTimeMillis() / 1000) + 300;
            user.status = status;
        } else if (lastSeen != null && !lastSeen.isEmpty() && !"null".equals(lastSeen)) {
            TLRPC.TL_userStatusOffline status = new TLRPC.TL_userStatusOffline();
            status.expires = (int) epochSeconds(lastSeen);
            user.status = status;
        } else {
            user.status = new TLRPC.TL_userStatusOffline();
        }
        applyUserFlags(user);
        return user;
    }

    /** Name/profile color + reply/profile background emoji icon.
     *  Background columns arrive via dialogs RPC (to_jsonb) after the
     *  v28 migration; absent keys simply mean no icon yet. */
    static TLRPC.PeerColor peerColor(JSONObject row, String colorKey,
                                        String backgroundKey,
                                        String styleKey) {
        // Applied collectible style (My Gifts > Apply Style) wins over
        // the plain color/icon, exactly as the original screen treats
        // a TL_peerColorCollectible as the whole name/profile style.
        JSONObject style = row.optJSONObject("collectible_style");
        JSONObject applied = style == null ? null : style.optJSONObject(styleKey);
        if (applied != null && applied.optLong("collectible_id", 0) != 0) {
            TLRPC.TL_peerColorCollectible collectible =
                    new TLRPC.TL_peerColorCollectible();
            collectible.collectible_id = applied.optLong("collectible_id", 0);
            collectible.gift_emoji_id = applied.optLong("gift_emoji_id", 0);
            // profile-emoji: accent/background/dark flags were unset,
            // so name/link colour rendered black on other accounts.
            collectible.background_emoji_id =
                    applied.optLong("background_emoji_id",
                            collectible.gift_emoji_id);
            collectible.accent_color = applied.optInt("accent_color",
                    applied.optInt("center_color", 0));
            collectible.colors = intList(applied.optJSONArray("colors"));
            if (collectible.accent_color == 0 && !collectible.colors.isEmpty()) {
                collectible.accent_color = collectible.colors.get(0);
            }
            collectible.dark_accent_color =
                    applied.optInt("dark_accent_color",
                            applied.optInt("edge_color",
                                    collectible.accent_color));
            collectible.dark_colors = intList(applied.optJSONArray("dark_colors"));
            if (collectible.dark_colors.isEmpty()) {
                collectible.dark_colors = new ArrayList<>(collectible.colors);
            }
            collectible.flags |= 1;      // dark_accent_color
            collectible.flags |= 1 << 1; // dark_colors
            if (!collectible.colors.isEmpty()) return collectible;
        }
        boolean hasColor = row.has(colorKey) && !row.isNull(colorKey);
        String background = row.optString(backgroundKey, "");
        boolean hasBackground = background != null && !background.isEmpty()
                && !"null".equals(background) && !"0".equals(background);
        if (!hasColor && !hasBackground) return null;
        TLRPC.TL_peerColor color = new TLRPC.TL_peerColor();
        if (hasColor) {
            color.color = row.optInt(colorKey, 0);
            color.flags |= 1;
        }
        if (hasBackground) {
            try {
                color.background_emoji_id = Long.parseLong(background);
                if (color.background_emoji_id != 0) color.flags |= 2;
            } catch (Exception ignored) {}
        }
        return color.flags == 0 ? null : color;
    }

    private static ArrayList<Integer> intList(JSONArray array) {
        ArrayList<Integer> result = new ArrayList<>();
        if (array != null) {
            for (int i = 0; i < array.length(); i++) result.add(array.optInt(i, 0));
        }
        return result;
    }

    /** Emoji status: collectible form when a gift style is applied. */
    static TLRPC.EmojiStatus emojiStatusOf(JSONObject row) {
        // profile-emoji: long-tap timer (until). Expired status is
        // not shown beside the name anywhere.
        long until = row.optLong("emoji_status_until", 0);
        if (until > 0 && until <= System.currentTimeMillis() / 1000) {
            return null;
        }
        JSONObject style = row.optJSONObject("collectible_style");
        JSONObject applied = style == null ? null
                : style.optJSONObject("emoji_status");
        if (applied != null && applied.optLong("collectible_id", 0) != 0) {
            TLRPC.TL_emojiStatusCollectible status =
                    new TLRPC.TL_emojiStatusCollectible();
            status.collectible_id = applied.optLong("collectible_id", 0);
            status.document_id = applied.optLong("document_id", 0);
            status.pattern_document_id =
                    applied.optLong("pattern_document_id", status.document_id);
            status.center_color = applied.optInt("center_color", 0);
            status.edge_color = applied.optInt("edge_color", status.center_color);
            status.pattern_color =
                    applied.optInt("pattern_color", status.center_color);
            status.text_color = applied.optInt("text_color", 0xFFFFFF);
            status.title = applied.optString("title", "");
            status.slug = applied.optString("slug", "");
            if (until > 0) {
                status.until = (int) until;
                status.flags |= 1;
            }
            return status;
        }
        String emojiStatus = row.optString("emoji_status_document_id", "");
        if (emojiStatus != null && !emojiStatus.isEmpty()
                && !"null".equals(emojiStatus)) {
            try {
                TLRPC.TL_emojiStatus status = new TLRPC.TL_emojiStatus();
                status.document_id = Long.parseLong(emojiStatus);
                if (until > 0) {
                    status.until = (int) until;
                    status.flags |= 1; // until present (timer)
                }
                return status;
            } catch (Exception ignored) {}
        }
        return null;
    }

    /**
     * TL_user optional fields are serialized ONLY when their flag bit is
     * set. Without these bits the local DB round-trip (MessagesStorage
     * putUsers -> getUser) silently dropped first/last name, username,
     * phone, photo and status, and original screens then dereferenced
     * null user.photo / first_name when entering private, bot and group
     * chats. Set every flag for every field we populated.
     */
    static void applyUserFlags(TLRPC.TL_user user) {
        if (user.first_name == null) user.first_name = "";
        if (user.last_name == null) user.last_name = "";
        if (user.photo == null) user.photo = new TLRPC.TL_userProfilePhotoEmpty();
        if (user.status == null) user.status = new TLRPC.TL_userStatusOffline();
        user.flags |= 1;          // access_hash
        user.flags |= 1 << 1;     // first_name
        user.flags |= 1 << 2;     // last_name
        if (user.username != null && !user.username.isEmpty()) {
            user.flags |= 1 << 3; // username
        }
        if (user.phone != null && !user.phone.isEmpty()) {
            user.flags |= 1 << 4; // phone
        }
        user.flags |= 1 << 5;     // photo (never null: empty photo object)
        user.flags |= 1 << 6;     // status (never null)
        if (user.emoji_status != null) user.flags |= 1 << 30;
        if (user.usernames != null && !user.usernames.isEmpty()) {
            user.flags2 |= 1;     // usernames vector
        }
        // flags2 bit 1 is bot_can_edit on the wire: without it the
        // local DB round-trip dropped the flag and the original
        // profile pencil vanished when served from cache.
        if (user.bot_can_edit) user.flags2 |= 1 << 1;
        if (user.stories_max_id != null) user.flags2 |= 1 << 5;
        if (user.color != null) user.flags2 |= 1 << 8;
        if (user.profile_color != null) user.flags2 |= 1 << 9;
    }


    // ---------- bots as original user peers (v24 server: bots/bot_open_chat) ----------
    // is_system (migration v41) is BotFather's stable identity: it
    // survives an owner username change, unlike the old
    // username='botfather' checks scattered through client + server.
    // owner_id drives the original pencil for a user's own bots;
    // commands_text is the Admin-edited command list (the commands
    // jsonb was never seeded, so the profile showed no commands).
    static final String BOT_SELECT =
            "id,owner_id,username,display_name,description,about_text,"
            + "photo_url,is_verified,is_official,is_scam,is_fake,"
            + "supports_inline,inline_placeholder,commands,commands_text,"
            + "can_join_groups,is_system,menu_button,photo_media,"
            + "description_photo_media,inline_feedback_percent,domain";
    private static final String BOT_SELECT_LEGACY =
            "id,owner_id,username,display_name,description,about_text,"
            + "photo_url,is_verified,is_official,is_scam,is_fake,"
            + "supports_inline,inline_placeholder,commands,commands_text,"
            + "can_join_groups";

    /**
     * Select bots with BOT_SELECT, retrying without is_system when the
     * server predates migration v41 so bots never vanish pre-migration
     * (username='botfather' still identifies the system bot then).
     * The filter must not contain its own select= part.
     */
    static void selectBots(String filter,
                           FlashSupabaseClient.Callback<JSONArray> callback) {
        client().select("bots", filter + "&select=" + BOT_SELECT,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        callback.onSuccess(rows);
                    }
                    @Override public void onError(int code, String msg) {
                        client().select("bots",
                                filter.replace("is_system.eq.true",
                                                "username.eq.botfather")
                                        + "&select=" + BOT_SELECT_LEGACY,
                                callback);
                    }
                });
    }

    static boolean isSystemBot(JSONObject bot) {
        return bot != null && (bot.optBoolean("is_system", false)
                || "botfather".equals(bot.optString("username", "")));
    }

    static void rememberBot(String botUuid, String username) {
        if (botUuid == null || username == null || username.isEmpty()) return;
        longId(botUuid);
        idMap().edit().putString("bot" + longId(botUuid), username).apply();
    }

    static String botUsernameForLong(long id) {
        return idMap().getString("bot" + id, null);
    }

    static TLRPC.TL_user botUser(JSONObject bot) {
        TLRPC.TL_user user = new TLRPC.TL_user();
        String botId = bot.optString("id");
        user.id = longId(botId);
        String botName = cleanText(bot.optString("display_name", null));
        String username = cleanText(bot.optString("username", null));
        user.first_name = botName != null ? botName
                : username != null ? username : "";
        user.last_name = "";
        if (botId != null && !user.first_name.isEmpty()) {
            nameByUser.put(botId, user.first_name);
        }
        boolean system = isSystemBot(bot);
        String me = client().getUserId();
        user.bot_can_edit = system ? viewerIsOwner()
                : me != null && me.equals(bot.optString("owner_id", ""));
        if (username != null) {
            user.username = username;
            TLRPC.TL_username active = new TLRPC.TL_username();
            active.username = username;
            active.active = true;
            active.editable = user.bot_can_edit;
            user.usernames.add(active);
            rememberBot(botId, username);
        }
        user.bot = true;
        user.self = false;
        user.bot_chat_history = true;
        // BotFather cannot be added to groups/channels (original);
        // this hides the Add-to-group row instead of offering a flow
        // the server cannot honour for the system bot.
        user.bot_nochats = system
                || !bot.optBoolean("can_join_groups", false);
        user.verified = bot.optBoolean("is_verified", false)
                || bot.optBoolean("is_official", false);
        user.scam = bot.optBoolean("is_scam", false);
        user.fake = bot.optBoolean("is_fake", false);
        user.access_hash = user.id;
        JSONObject photoMedia = bot.optJSONObject("photo_media");
        user.photo = photoMedia != null
                && !photoMedia.optString("path", "").isEmpty()
                ? FlashFiles.userPhotoMedia(photoMedia)
                : FlashFiles.userPhoto(bot.optString("photo_url", null), botId);
        user.status = new TLRPC.TL_userStatusOffline();
        String placeholder = bot.optString("inline_placeholder", "");
        if (bot.optBoolean("supports_inline", false)
                && placeholder != null && !placeholder.isEmpty()
                && !"null".equals(placeholder)) {
            user.bot_inline_placeholder = placeholder;
            user.flags |= 1 << 19;
        }
        applyUserFlags(user);
        return user;
    }

    static void loadBots(ArrayList<String> ids, UsersCallback callback) {
        ArrayList<TLRPC.User> result = new ArrayList<>();
        if (ids == null || ids.isEmpty()) { callback.onUsers(result); return; }
        StringBuilder in = new StringBuilder("id=in.(");
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) in.append(",");
            in.append(ids.get(i));
        }
        in.append(")&is_active=eq.true");
        // Role must be known before botUser() decides the pencil.
        ensureSelfProfile(() -> selectBots(in.toString(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject bot = rows.optJSONObject(i);
                            if (bot != null) result.add(botUser(bot));
                        }
                        callback.onUsers(result);
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onUsers(result);
                    }
                }));
    }

    /** Push a fresh bot row into the original UI (profile/chat list). */
    static void pushBotRow(JSONObject bot) {
        if (bot == null) return;
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        TLRPC.TL_user user = botUser(bot);
        updates.users.add(user);
        TL_update.TL_updateUserName update = new TL_update.TL_updateUserName();
        update.user_id = user.id;
        update.first_name = user.first_name;
        update.last_name = "";
        updates.updates.add(update);
        pushUpdates(updates);
        loadDialogs(null);
    }

    public interface BotRenameCallback {
        void onResult(boolean ok, String error);
    }

    /**
     * Username save from the original ChangeUsernameActivity bot mode.
     * Upstream has no bots.updateUsername TL (bot usernames change via
     * BotFather there); here the owner edits BotFather in the original
     * screen and the server RPC enforces owner-only + safeguards.
     */
    public static void renameBotUsername(long botLongId, String username,
                                         BotRenameCallback callback) {
        String botId = uuidForLong(botLongId);
        if (botId == null) {
            callback.onResult(false, "USERNAME_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_bot", botId)
                    .put("p_username", username == null ? ""
                            : username.trim().toLowerCase().replace("@", ""));
            client().rpc("owner_edit_bot_profile", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject bot = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            pushBotRow(bot);
                            callback.onResult(true, null);
                        }
                        @Override public void onError(int code, String msg) {
                            String m = msg == null ? "" : msg;
                            callback.onResult(false,
                                    m.contains("username_taken")
                                            ? "USERNAME_OCCUPIED"
                                            : m.contains("owner_only")
                                                    ? "USERNAME_INVALID"
                                                    : "USERNAME_INVALID");
                        }
                    });
        } catch (Exception e) {
            callback.onResult(false, "USERNAME_INVALID");
        }
    }

    static TLRPC.Chat toChat(JSONObject chat, int participants) {
        String type = chat.optString("type", "group");
        TLRPC.Chat result;
        if ("channel".equals(type) || "megagroup".equals(type) || "forum".equals(type)) {
            TLRPC.TL_channel channel = new TLRPC.TL_channel();
            channel.broadcast = "channel".equals(type);
            channel.megagroup = !"channel".equals(type);
            channel.forum = "forum".equals(type);
            result = channel;
        } else {
            result = new TLRPC.TL_chat();
        }
        String chatId = chat.optString("id");
        result.id = longId(chatId);
        String title = cleanText(chat.optString("title", null));
        result.title = title == null ? "" : title;
        // Authoritative server type/signatures for message identity:
        // megagroup/forum messages are user messages, only broadcast
        // channel messages are posts.
        if (chatId != null && !chatId.isEmpty()) {
            chatTypeCache.put(chatId, type);
            if (chat.has("signatures")) {
                signaturesByChat.put(chatId,
                        chat.optBoolean("signatures", false));
            }
        }
        result.participants_count = participants;
        result.verified = chat.optBoolean("is_verified", false)
                || chat.optBoolean("is_official", false);
        result.scam = chat.optBoolean("is_scam", false);
        result.fake = chat.optBoolean("is_fake", false);
        result.access_hash = result.id;
        String viewerRole = chat.optString("_role", "");
        if (viewerRole.isEmpty()) viewerRole = chat.optString("_my_role", "");
        result.creator = (client().getUserId() != null
                && client().getUserId().equals(chat.optString("owner_id", "")))
                || "owner".equals(viewerRole);
        result.moderator = chat.optBoolean("_is_admin", false) || result.creator
                || "admin".equals(viewerRole);
        result.left = chat.optBoolean("_left", false);
        result.in_news = chat.optBoolean("_in_news", false);
        result.join_to_send = chat.optBoolean("join_to_send", false);
        result.join_request = chat.optBoolean("join_request", false);
        result.noforwards = chat.optBoolean("noforwards", false);
        result.slowmode_enabled = chat.optInt("slow_mode_seconds", 0) > 0;
        String username = cleanText(chat.optString("username", null));
        if (username != null) {
            result.username = username;
            TLRPC.TL_username active = new TLRPC.TL_username();
            active.username = username;
            active.active = true;
            active.editable = result.creator;
            result.usernames.add(active);
        }
        result.photo = FlashFiles.chatPhoto(chat.optString("avatar_url", null), chatId);
        result.date = (int) epochSeconds(chat.optString("created_at", null));
        result.color = peerColor(chat, "color_index", "background_emoji_id",
                "name");
        result.profile_color = peerColor(chat, "profile_color_index",
                "profile_background_emoji_id", "profile");
        result.emoji_status = emojiStatusOf(chat);
        // Real stored rights: an admin holds exactly what was granted
        // (empty jsonb = historical full set), a restricted member
        // carries their banned rights. All-or-nothing here made the
        // original edit screens offer settings the server then refused
        // (or hide settings the admin actually holds).
        JSONObject viewerAdmin = chat.optJSONObject("_admin_rights");
        result.admin_rights = result.creator ? adminRights(true)
                : result.moderator ? adminRightsFromJson(viewerAdmin)
                : adminRights(false);
        result.admin_rights.anonymous =
                chat.optBoolean("_my_anonymous", false)
                || (viewerAdmin != null && viewerAdmin.optBoolean("anonymous", false));
        result.banned_rights = bannedRightsFromJson(
                chat.optJSONObject("_banned_rights"));
        if ("banned".equals(viewerRole)) {
            result.banned_rights.view_messages = true;
            result.kicked = true;
        }
        result.has_link = chat.optBoolean("is_public", false)
                || (result.username != null && !result.username.isEmpty());
        result.has_geo = chat.optJSONObject("location") != null;
        result.signature_profiles =
                chat.optBoolean("signature_profiles", false);
        result.autotranslation =
                !chat.optBoolean("translations_disabled", false);
        result.forum_tabs = chat.optBoolean("forum_tabs", false);
        result.forum_sidebar = chat.optBoolean("forum_sidebar", false);
        result.default_banned_rights =
                bannedRightsFromJson(chat.optJSONObject("permissions"));
        if (result instanceof TLRPC.TL_channel) {
            ((TLRPC.TL_channel) result).signatures =
                    chat.optBoolean("signatures", false);
            JSONObject perms = chat.optJSONObject("permissions");
            ((TLRPC.TL_channel) result).gigagroup = perms != null
                    && perms.optBoolean("gigagroup", false);
        }
        if (result.photo == null) result.photo = new TLRPC.TL_chatPhotoEmpty();
        // Optional TL_chat/TL_channel fields serialize only with their
        // flag bits; without them the DB round-trip dropped username,
        // access_hash, admin/banned/default rights, participants_count,
        // usernames, color and emoji status (null rights/photo fields
        // then crashed original group/channel screens on re-entry).
        if (result instanceof TLRPC.TL_channel) {
            result.flags |= 1 << 13; // access_hash
            if (result.username != null) result.flags |= 1 << 6;
            result.flags |= 1 << 14; // admin_rights
            result.flags |= 1 << 15; // banned_rights
            result.flags |= 1 << 18; // default_banned_rights
            result.flags |= 1 << 17; // participants_count
            if (!result.usernames.isEmpty()) result.flags2 |= 1;
            if (result.stories_max_id != null) result.flags2 |= 1 << 4;
            if (result.color != null) result.flags2 |= 1 << 7;
            if (result.profile_color != null) result.flags2 |= 1 << 8;
            if (result.emoji_status != null) result.flags2 |= 1 << 9;
        } else {
            if (result.admin_rights != null) result.flags |= 1 << 14;
            if (result.default_banned_rights != null) result.flags |= 1 << 18;
            // TL_chat has no banned_rights/access_hash/username fields
            // on the wire; migrated_to stays null with flag 6 clear.
        }
        return result;
    }

    static TLRPC.TL_chatAdminRights adminRights(boolean all) {
        TLRPC.TL_chatAdminRights rights = new TLRPC.TL_chatAdminRights();
        rights.change_info = all;
        rights.post_messages = all;
        rights.edit_messages = all;
        rights.delete_messages = all;
        rights.ban_users = all;
        rights.invite_users = all;
        rights.pin_messages = all;
        rights.add_admins = all;
        rights.anonymous = false;
        rights.manage_call = all;
        rights.other = all;
        rights.manage_topics = all;
        rights.post_stories = all;
        rights.edit_stories = all;
        rights.delete_stories = all;
        rights.manage_direct_messages = all;
        return rights;
    }

    static TLRPC.TL_chatAdminRights adminRightsFromJson(JSONObject json) {
        if (json == null || json.length() == 0) return adminRights(true);
        TLRPC.TL_chatAdminRights rights = adminRights(false);
        rights.change_info = json.optBoolean("change_info", false);
        rights.post_messages = json.optBoolean("post_messages", false);
        rights.edit_messages = json.optBoolean("edit_messages", false);
        rights.delete_messages = json.optBoolean("delete_messages", false);
        rights.ban_users = json.optBoolean("ban_users", false);
        rights.invite_users = json.optBoolean("invite_users", false);
        rights.pin_messages = json.optBoolean("pin_messages", false);
        rights.add_admins = json.optBoolean("add_admins", false);
        rights.anonymous = json.optBoolean("anonymous", false);
        rights.manage_call = json.optBoolean("manage_call", false);
        rights.other = json.optBoolean("other", false);
        rights.manage_topics = json.optBoolean("manage_topics", false);
        rights.post_stories = json.optBoolean("post_stories", false);
        rights.edit_stories = json.optBoolean("edit_stories", false);
        rights.delete_stories = json.optBoolean("delete_stories", false);
        rights.manage_direct_messages =
                json.optBoolean("manage_direct_messages", false);
        return rights;
    }

    static TLRPC.TL_chatBannedRights bannedRights(boolean banned) {
        TLRPC.TL_chatBannedRights rights = new TLRPC.TL_chatBannedRights();
        rights.view_messages = banned;
        rights.send_messages = banned;
        rights.send_media = banned;
        rights.send_stickers = banned;
        rights.send_gifs = banned;
        rights.send_games = banned;
        rights.send_inline = banned;
        rights.embed_links = banned;
        rights.send_polls = banned;
        rights.change_info = banned;
        rights.invite_users = banned;
        rights.pin_messages = banned;
        rights.manage_topics = banned;
        rights.send_photos = banned;
        rights.send_videos = banned;
        rights.send_roundvideos = banned;
        rights.send_audios = banned;
        rights.send_voices = banned;
        rights.send_docs = banned;
        rights.send_plain = banned;
        rights.until_date = banned ? Integer.MAX_VALUE : 0;
        return rights;
    }

    static TLRPC.TL_chatBannedRights bannedRightsFromJson(JSONObject json) {
        TLRPC.TL_chatBannedRights rights = bannedRights(false);
        if (json == null) return rights;
        rights.view_messages = json.optBoolean("view_messages", false);
        rights.send_messages = json.optBoolean("send_messages", false);
        rights.send_media = json.optBoolean("send_media", false);
        rights.send_stickers = json.optBoolean("send_stickers", false);
        rights.send_gifs = json.optBoolean("send_gifs", false);
        rights.send_games = json.optBoolean("send_games", false);
        rights.send_inline = json.optBoolean("send_inline", false);
        rights.embed_links = json.optBoolean("embed_links", false);
        rights.send_polls = json.optBoolean("send_polls", false);
        rights.change_info = json.optBoolean("change_info", false);
        rights.invite_users = json.optBoolean("invite_users", false);
        rights.pin_messages = json.optBoolean("pin_messages", false);
        rights.manage_topics = json.optBoolean("manage_topics", false);
        rights.send_photos = json.optBoolean("send_photos", false);
        rights.send_videos = json.optBoolean("send_videos", false);
        rights.send_roundvideos = json.optBoolean("send_roundvideos", false);
        rights.send_audios = json.optBoolean("send_audios", false);
        rights.send_voices = json.optBoolean("send_voices", false);
        rights.send_docs = json.optBoolean("send_docs", false);
        rights.send_plain = json.optBoolean("send_plain", false);
        return rights;
    }

    static JSONObject jsonFromBannedRights(TLRPC.TL_chatBannedRights rights) {
        JSONObject json = new JSONObject();
        if (rights == null) return json;
        try {
            json.put("view_messages", rights.view_messages)
                .put("send_messages", rights.send_messages)
                .put("send_media", rights.send_media)
                .put("send_stickers", rights.send_stickers)
                .put("send_gifs", rights.send_gifs)
                .put("send_games", rights.send_games)
                .put("send_inline", rights.send_inline)
                .put("embed_links", rights.embed_links)
                .put("send_polls", rights.send_polls)
                .put("change_info", rights.change_info)
                .put("invite_users", rights.invite_users)
                .put("pin_messages", rights.pin_messages)
                .put("manage_topics", rights.manage_topics)
                .put("send_photos", rights.send_photos)
                .put("send_videos", rights.send_videos)
                .put("send_roundvideos", rights.send_roundvideos)
                .put("send_audios", rights.send_audios)
                .put("send_voices", rights.send_voices)
                .put("send_docs", rights.send_docs)
                .put("send_plain", rights.send_plain);
        } catch (Exception ignored) {}
        return json;
    }

    static TLRPC.Peer peerFor(String type, String chatUuid, String otherUserUuid) {
        if ("direct".equals(type) && otherUserUuid != null) {
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = longId(otherUserUuid);
            return peer;
        }
        if ("channel".equals(type) || "megagroup".equals(type)
                || "forum".equals(type)) {
            // toChat() builds a TL_channel for these types; the dialog /
            // message peer must be TL_peerChannel too, or original code
            // looks up a basic chat that does not exist.
            TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
            peer.channel_id = longId(chatUuid);
            return peer;
        }
        TLRPC.TL_peerChat peer = new TLRPC.TL_peerChat();
        peer.chat_id = longId(chatUuid);
        return peer;
    }

    static long epochSeconds(String iso) {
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

    static TLRPC.Message toMessage(JSONObject msg, TLRPC.Peer peer) {
        // Star-gift service message (v40): original gift tile in chat,
        // history and realtime, rebuilt from the media snapshot.
        JSONObject giftMedia = msg.optJSONObject("media");
        if ("service".equals(msg.optString("kind", ""))
                && giftMedia != null
                && "star_gift".equals(giftMedia.optString("type", ""))) {
            try {
                JSONObject own = new JSONObject()
                        .put("id", giftMedia.optString("ownership_id", ""))
                        .put("owner_id", giftMedia.optString("owner_id", ""))
                        .put("owner_chat_id",
                                giftMedia.optString("owner_chat_id", ""))
                        .put("acquired_from",
                                giftMedia.optString("from_id", ""))
                        .put("message", giftMedia.optString("message", ""))
                        .put("name_hidden",
                                giftMedia.optBoolean("name_hidden", false))
                        .put("is_displayed",
                                giftMedia.optBoolean("is_displayed", true))
                        .put("created_at", msg.optString("created_at", ""));
                if (!giftMedia.isNull("serial_number")) {
                    own.put("serial_number",
                            giftMedia.optInt("serial_number", 0));
                }
                JSONObject catalog = new JSONObject()
                        .put("id", giftMedia.optString("gift_id", ""))
                        .put("slug", giftMedia.optString("slug", ""))
                        .put("name", giftMedia.optString("name", ""))
                        .put("stars_price",
                                giftMedia.optLong("stars_price", 0))
                        .put("animation_url",
                                giftMedia.optString("animation_url", ""))
                        .put("animation_type",
                                giftMedia.optString("animation_type", ""))
                        .put("animation_size",
                                giftMedia.optLong("animation_size", 0))
                        .put("rarity",
                                giftMedia.optString("rarity", "common"));
                if (!giftMedia.isNull("convert_stars")) {
                    catalog.put("convert_stars",
                            giftMedia.optLong("convert_stars", 0));
                }
                if (!giftMedia.isNull("upgrade_stars")) {
                    catalog.put("upgrade_stars",
                            giftMedia.optLong("upgrade_stars", 0));
                }
                if (!giftMedia.isNull("supply_total")) {
                    catalog.put("supply_total",
                            giftMedia.optInt("supply_total", 0));
                    catalog.put("supply_minted",
                            giftMedia.optInt("supply_minted", 0));
                }
                TLRPC.Peer giftPeer = peer != null ? peer
                        : peerFor("group", msg.optString("chat_id", ""),
                                null);
                TLRPC.TL_messageService service =
                        FlashEconomy.giftServiceMessage(own, catalog,
                                msg.optString("id"),
                                msg.optString("sender_id", null),
                                giftPeer, giftMedia);
                service.post = giftPeer instanceof TLRPC.TL_peerChannel;
                return service;
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        if (peer == null) {
            // peer_id serializes unconditionally; a null peer crashed
            // storage/UI. Fall back to the chat peer from the row.
            peer = peerFor("group", msg.optString("chat_id", ""), null);
        }
        TLRPC.TL_message message = new TLRPC.TL_message();
        message.id = messageIdOf(msg);
        String chatUuid = cleanText(msg.optString("chat_id", null));
        String sender = cleanText(msg.optString("sender_id", null));
        if (sender == null) {
            sender = cleanText(msg.optString("sender_bot_id", null));
        }
        // Identity by real server chat type, never by peer shape alone:
        // a megagroup peer is TL_peerChannel, and flagging its messages
        // post=true made the original bubble head them with the group
        // title + Owner and foot them with the sender signature
        // (Flash Team chat / Naruto, 2026-12-21). Only broadcast
        // channel messages are posts; group/forum/direct messages are
        // from the sender user with their exact custom label.
        String type = chatTypeOf(chatUuid);
        boolean broadcast = "channel".equals(type);
        boolean groupLike = "megagroup".equals(type) || "forum".equals(type)
                || "group".equals(type)
                || (type == null && !(peer instanceof TLRPC.TL_peerUser));
        MemberInfo member = memberInfo(chatUuid, sender);
        boolean anonymousAdmin = groupLike && member != null
                && member.anonymous
                && ("owner".equals(member.role) || "admin".equals(member.role))
                && !(peer instanceof TLRPC.TL_peerUser);
        if (anonymousAdmin) {
            // Original anonymous admin: message is from the group
            // itself, labelled with the admin custom title (or the
            // default role), sender user never exposed in the bubble.
            message.from_id = peer;
            message.post_author = member.rank != null ? member.rank
                    : "owner".equals(member.role) ? "Owner" : "Admin";
        } else if (sender != null) {
            TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
            from.user_id = longId(sender);
            message.from_id = from;
        }
        if (groupLike && !anonymousAdmin && member != null
                && member.rank != null) {
            // Exact custom label/tag; no label stays null so original
            // code shows Owner/Admin defaults for admins and no chip
            // for ordinary members.
            message.from_rank = member.rank;
        }
        if (broadcast && chatUuid != null
                && Boolean.TRUE.equals(signaturesByChat.get(chatUuid))
                && sender != null) {
            // Channel signatures on: footer is the author name, exactly
            // as the original channel post surface renders post_author.
            String author = cleanText(nameByUser.get(sender));
            if (author != null) message.post_author = author;
        }
        message.peer_id = peer;
        message.date = (int) epochSeconds(msg.optString("created_at", null));
        String edited = msg.optString("edited_at", "");
        if (edited != null && !edited.isEmpty() && !"null".equals(edited)) {
            message.edit_date = (int) epochSeconds(edited);
        }
        String kind = cleanText(msg.optString("kind", null));
        if (kind == null) kind = "text";
        String text = msg.optString("text", "");
        message.message = text == null ? "" : text;
        message.out = sender != null && sender.equals(client().getUserId());
        message.unread = false;
        message.views = (int) msg.optLong("views_count", 0);
        message.forwards = (int) msg.optLong("forwards_count", 0);
        // Channel posts always carry views+forwards (shared FLAG_10):
        // with views=0 the flag stayed clear, so the original eye/share
        // counters vanished from the cell and shifted its bottom row.
        if (message.post) message.flags |= 1 << 10;
        message.silent = msg.optBoolean("silent", false);
        message.post = broadcast;
        String grouped = msg.optString("grouped_id", "");
        if (grouped != null && !grouped.isEmpty() && !"null".equals(grouped)) {
            try { message.grouped_id = Long.parseLong(grouped); } catch (Exception ignored) {}
        }
        int ttl = msg.optInt("ttl_seconds", 0);
        if (ttl > 0) {
            message.ttl_period = ttl;
            message.expire_date = message.date + ttl;
        }
        JSONObject media = msg.optJSONObject("media");
        if ("poll".equals(kind) && media != null) {
            message.media = pollMedia(msg, media);
        } else if (media != null
                && cleanText(media.optString("path", null)) != null) {
            if (!media.has("kind")) {
                try { media.put("kind", kind); } catch (Exception ignored) {}
            }
            message.media = FlashFiles.messageMedia(media, kind);
        } else if ("location".equals(kind) && media != null) {
            TLRPC.TL_messageMediaGeo geo = new TLRPC.TL_messageMediaGeo();
            TLRPC.TL_geoPoint point = new TLRPC.TL_geoPoint();
            point.lat = media.optDouble("lat", 0);
            point._long = media.optDouble("long", media.optDouble("lng", 0));
            point.access_hash = message.id;
            geo.geo = point;
            message.media = geo;
        } else if ("contact".equals(kind) && media != null) {
            TLRPC.TL_messageMediaContact contact = new TLRPC.TL_messageMediaContact();
            String phone = cleanText(media.optString("phone_number", null));
            String cFirst = cleanText(media.optString("first_name", null));
            String cLast = cleanText(media.optString("last_name", null));
            String vcard = cleanText(media.optString("vcard", null));
            contact.phone_number = phone == null ? "" : phone;
            contact.first_name = cFirst == null ? "" : cFirst;
            contact.last_name = cLast == null ? "" : cLast;
            contact.vcard = vcard == null ? "" : vcard;
            String contactUser = cleanText(media.optString("user_id", null));
            if (contactUser != null) contact.user_id = longId(contactUser);
            message.media = contact;
        }
        if (media != null && media.optLong("effect", 0) != 0) {
            message.effect = media.optLong("effect", 0);
            message.flags2 |= 1 << 2;
        }
        String replyTo = cleanText(msg.optString("reply_to_id", null));
        String replyStory = cleanText(msg.optString("reply_to_story_id", null));
        if (replyStory != null) {
            TLRPC.TL_messageReplyStoryHeader header =
                    new TLRPC.TL_messageReplyStoryHeader();
            header.story_id = intId(replyStory);
            header.peer = peer;
            message.reply_to = header;
        } else if (replyTo != null) {
            TLRPC.TL_messageReplyHeader header = new TLRPC.TL_messageReplyHeader();
            header.reply_to_msg_id = intId(replyTo);
            header.reply_to_peer_id = peer;
            // Inner optional fields need their own flag bits or the DB
            // round-trip drops them (reply target became 0/null).
            header.flags |= 1 << 4; // reply_to_msg_id
            header.flags |= 1;      // reply_to_peer_id
            message.reply_to = header;
        }
        JSONArray entities = msg.optJSONArray("entities");
        if (entities != null) {
            for (int i = 0; i < entities.length(); i++) {
                JSONObject entity = entities.optJSONObject(i);
                TLRPC.MessageEntity parsed = parseEntity(entity);
                // Out-of-range entities crash original text layout.
                if (parsed != null && parsed.offset >= 0
                        && parsed.length > 0
                        && parsed.offset + parsed.length
                                <= message.message.length()) {
                    message.entities.add(parsed);
                }
            }
        }
        if (media != null) {
            message.reply_markup = parseReplyMarkup(
                    media.optJSONObject("reply_markup"));
        }
        if (message.reply_markup != null) message.flags |= 1 << 6;
        if (message.from_id != null) message.flags |= 1 << 8;
        if (message.post_author != null) message.flags |= 1 << 16;
        if (message.reply_to != null) message.flags |= 1 << 3;
        if (message.media != null) message.flags |= 1 << 9;
        if (!message.entities.isEmpty()) message.flags |= 1 << 7;
        if (message.views > 0 || message.forwards > 0) {
            message.flags |= 1 << 10;
        }
        if (message.edit_date > 0) message.flags |= 1 << 15;
        if (message.grouped_id != 0) message.flags |= 1 << 17;
        if (message.ttl_period > 0) message.flags |= 1 << 25;
        return message;
    }

    /**
     * Bot inline/reply keyboards stored by the server in
     * messages.media.reply_markup (Bot API shape). Rendered by the
     * original chat; callback taps return via getBotCallbackAnswer.
     */
    static TLRPC.ReplyMarkup parseReplyMarkup(JSONObject markup) {
        if (markup == null) return null;
        try {
            JSONArray inline = markup.optJSONArray("inline_keyboard");
            if (inline != null && inline.length() > 0) {
                TLRPC.TL_replyInlineMarkup result =
                        new TLRPC.TL_replyInlineMarkup();
                for (int r = 0; r < inline.length(); r++) {
                    JSONArray rowJson = inline.optJSONArray(r);
                    if (rowJson == null) continue;
                    TL_keyboard.TL_keyboardInlineButtonRow row =
                            new TL_keyboard.TL_keyboardInlineButtonRow();
                    for (int b = 0; b < rowJson.length(); b++) {
                        JSONObject btn = rowJson.optJSONObject(b);
                        if (btn == null) continue;
                        TL_keyboard.TL_keyboardInlineButton button =
                                new TL_keyboard.TL_keyboardInlineButton();
                        button.text = btn.optString("text", "");
                        String url = btn.optString("url", "");
                        if (!url.isEmpty()) {
                            TL_keyboard.TL_inlineButtonTypeUrl type =
                                    new TL_keyboard.TL_inlineButtonTypeUrl();
                            type.url = url;
                            button.type = type;
                        } else {
                            TL_keyboard.TL_inlineButtonTypeCallback type =
                                    new TL_keyboard.TL_inlineButtonTypeCallback();
                            type.data = btn.optString("callback_data", "")
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            button.type = type;
                        }
                        row.buttons.add(button);
                    }
                    if (!row.buttons.isEmpty()) result.rows.add(row);
                }
                return result.rows.isEmpty() ? null : result;
            }
            JSONArray keyboard = markup.optJSONArray("keyboard");
            if (keyboard != null && keyboard.length() > 0) {
                TLRPC.TL_replyKeyboardMarkup result =
                        new TLRPC.TL_replyKeyboardMarkup();
                result.resize = markup.optBoolean("resize_keyboard", true);
                result.single_use = markup.optBoolean("one_time_keyboard", false);
                result.selective = markup.optBoolean("selective", false);
                result.is_persistent = markup.optBoolean("is_persistent", false);
                for (int r = 0; r < keyboard.length(); r++) {
                    JSONArray rowJson = keyboard.optJSONArray(r);
                    if (rowJson == null) continue;
                    TL_keyboard.KeyboardButtonRow row =
                            new TL_keyboard.KeyboardButtonRow();
                    for (int b = 0; b < rowJson.length(); b++) {
                        JSONObject btn = rowJson.optJSONObject(b);
                        if (btn == null) continue;
                        TL_keyboard.TL_keyboardButton button =
                                new TL_keyboard.TL_keyboardButton();
                        button.text = btn.optString("text", "");
                        button.type = new TL_keyboard.TL_buttonTypeDefault();
                        row.buttons.add(button);
                    }
                    if (!row.buttons.isEmpty()) result.rows.add(row);
                }
                return result.rows.isEmpty() ? null : result;
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return null;
    }

    static TLRPC.MessageEntity parseEntity(JSONObject entity) {
        if (entity == null) return null;
        String type = entity.optString("type", "");
        TLRPC.MessageEntity result;
        switch (type) {
            case "bold": result = new TLRPC.TL_messageEntityBold(); break;
            case "italic": result = new TLRPC.TL_messageEntityItalic(); break;
            case "underline": result = new TLRPC.TL_messageEntityUnderline(); break;
            case "strike": result = new TLRPC.TL_messageEntityStrike(); break;
            case "spoiler": result = new TLRPC.TL_messageEntitySpoiler(); break;
            case "code": result = new TLRPC.TL_messageEntityCode(); break;
            case "pre": result = new TLRPC.TL_messageEntityPre(); break;
            case "blockquote": result = new TLRPC.TL_messageEntityBlockquote(); break;
            case "url": result = new TLRPC.TL_messageEntityUrl(); break;
            case "email": result = new TLRPC.TL_messageEntityEmail(); break;
            case "phone": result = new TLRPC.TL_messageEntityPhone(); break;
            case "mention": result = new TLRPC.TL_messageEntityMention(); break;
            case "hashtag": result = new TLRPC.TL_messageEntityHashtag(); break;
            case "cashtag": result = new TLRPC.TL_messageEntityCashtag(); break;
            case "bot_command": result = new TLRPC.TL_messageEntityBotCommand(); break;
            case "text_url": {
                TLRPC.TL_messageEntityTextUrl textUrl =
                        new TLRPC.TL_messageEntityTextUrl();
                textUrl.url = entity.optString("url", "");
                result = textUrl;
                break;
            }
            case "mention_name": {
                TLRPC.TL_messageEntityMentionName mention =
                        new TLRPC.TL_messageEntityMentionName();
                String userId = entity.optString("user_id", "");
                if (!userId.isEmpty()) mention.user_id = longId(userId);
                result = mention;
                break;
            }
            case "custom_emoji": {
                TLRPC.TL_messageEntityCustomEmoji custom =
                        new TLRPC.TL_messageEntityCustomEmoji();
                custom.document_id = entity.optLong("document_id", 0);
                result = custom;
                break;
            }
            default: return null;
        }
        result.offset = entity.optInt("offset", 0);
        result.length = entity.optInt("length", 0);
        return result;
    }

    static JSONArray entitiesJson(ArrayList<TLRPC.MessageEntity> entities) {
        JSONArray result = new JSONArray();
        if (entities == null) return result;
        for (TLRPC.MessageEntity entity : entities) {
            try {
                JSONObject row = new JSONObject()
                        .put("offset", entity.offset)
                        .put("length", entity.length);
                if (entity instanceof TLRPC.TL_messageEntityBold) row.put("type", "bold");
                else if (entity instanceof TLRPC.TL_messageEntityItalic) row.put("type", "italic");
                else if (entity instanceof TLRPC.TL_messageEntityUnderline) row.put("type", "underline");
                else if (entity instanceof TLRPC.TL_messageEntityStrike) row.put("type", "strike");
                else if (entity instanceof TLRPC.TL_messageEntitySpoiler) row.put("type", "spoiler");
                else if (entity instanceof TLRPC.TL_messageEntityCode) row.put("type", "code");
                else if (entity instanceof TLRPC.TL_messageEntityPre) row.put("type", "pre");
                else if (entity instanceof TLRPC.TL_messageEntityBlockquote) row.put("type", "blockquote");
                else if (entity instanceof TLRPC.TL_messageEntityUrl) row.put("type", "url");
                else if (entity instanceof TLRPC.TL_messageEntityEmail) row.put("type", "email");
                else if (entity instanceof TLRPC.TL_messageEntityPhone) row.put("type", "phone");
                else if (entity instanceof TLRPC.TL_messageEntityMention) row.put("type", "mention");
                else if (entity instanceof TLRPC.TL_messageEntityHashtag) row.put("type", "hashtag");
                else if (entity instanceof TLRPC.TL_messageEntityCashtag) row.put("type", "cashtag");
                else if (entity instanceof TLRPC.TL_messageEntityBotCommand) row.put("type", "bot_command");
                else if (entity instanceof TLRPC.TL_messageEntityTextUrl) {
                    row.put("type", "text_url")
                       .put("url", ((TLRPC.TL_messageEntityTextUrl) entity).url);
                } else if (entity instanceof TLRPC.TL_messageEntityMentionName) {
                    row.put("type", "mention_name");
                    String uuid = uuidForLong(
                            ((TLRPC.TL_messageEntityMentionName) entity).user_id);
                    if (uuid != null) row.put("user_id", uuid);
                } else if (entity instanceof TLRPC.TL_messageEntityCustomEmoji) {
                    row.put("type", "custom_emoji").put("document_id",
                            ((TLRPC.TL_messageEntityCustomEmoji) entity).document_id);
                } else continue;
                result.put(row);
            } catch (Exception ignored) {}
        }
        return result;
    }

    static TLRPC.TL_messageMediaPoll pollMedia(JSONObject msg, JSONObject media) {
        TLRPC.TL_messageMediaPoll result = new TLRPC.TL_messageMediaPoll();
        TLRPC.TL_poll poll = new TLRPC.TL_poll();
        String pollId = media.optString("poll_id", msg.optString("id"));
        poll.id = longId(pollId);
        poll.question = textWithEntities(media.optString("question", ""));
        poll.public_voters = !media.optBoolean("is_anonymous", true);
        poll.multiple_choice = media.optBoolean("allows_multiple", false);
        poll.quiz = media.optBoolean("is_quiz", false);
        poll.closed = media.optBoolean("is_closed", false);
        JSONArray options = media.optJSONArray("options");
        JSONArray votes = media.optJSONArray("votes");
        TLRPC.TL_pollResults results = new TLRPC.TL_pollResults();
        int total = 0;
        if (options != null) {
            for (int i = 0; i < options.length(); i++) {
                TLRPC.TL_pollAnswer answer = new TLRPC.TL_pollAnswer();
                answer.text = textWithEntities(options.optString(i, ""));
                answer.option = new byte[]{(byte) i};
                poll.answers.add(answer);
                TLRPC.TL_pollAnswerVoters voters = new TLRPC.TL_pollAnswerVoters();
                voters.option = new byte[]{(byte) i};
                voters.voters = votes == null ? 0 : votes.optInt(i, 0);
                JSONArray chosen = media.optJSONArray("chosen");
                if (chosen != null) {
                    for (int j = 0; j < chosen.length(); j++) {
                        if (chosen.optInt(j, -1) == i) voters.chosen = true;
                    }
                }
                if (poll.quiz && media.optInt("correct_option", -1) == i) {
                    voters.correct = true;
                }
                total += voters.voters;
                results.results.add(voters);
            }
        }
        results.total_voters = total;
        String solution = media.optString("explanation", "");
        results.solution = solution == null || "null".equals(solution)
                ? "" : solution;
        // TL_pollResults optional fields serialize only with flag bits.
        if (!results.results.isEmpty()) results.flags |= 1 << 1;
        results.flags |= 1 << 2; // total_voters
        if (!results.solution.isEmpty()) results.flags |= 1 << 4;
        result.poll = poll;
        result.results = results;
        return result;
    }

    static TLRPC.TL_textWithEntities textWithEntities(String text) {
        TLRPC.TL_textWithEntities result = new TLRPC.TL_textWithEntities();
        result.text = text == null ? "" : text;
        return result;
    }

    // ---------- dialogs / history / send ----------

    /** Original creation service message for a group/channel with no
     *  message yet. The server stores no service row, so the dialog had
     *  top_message=0 and a blank preview: a brand-new "Flash Team" group
     *  looked like a duplicate of the verified "Flash Team" channel.
     *  Synthesised from the chat row (same on every account/device, no
     *  data written): chatCreate for groups, channelCreate for
     *  channels/megagroups, dated at creation, from the owner. */
    static TLRPC.TL_messageService serviceCreateMessage(JSONObject chat,
            String type, TLRPC.Peer peer) {
        if (chat == null || peer == null || "direct".equals(type)) return null;
        TLRPC.TL_messageService message = new TLRPC.TL_messageService();
        String chatUuid = chat.optString("id", "");
        // Deterministic id without registering an int->uuid mapping:
        // uuidForInt must keep resolving real messages only.
        int id = (int) (longId(chatUuid) & 0x7fffffffL);
        message.id = id == 0 ? 1 : id;
        message.peer_id = peer;
        message.date = (int) epochSeconds(chat.optString("created_at", null));
        String owner = chat.optString("owner_id", "");
        if (owner != null && !owner.isEmpty() && !"null".equals(owner)) {
            TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
            from.user_id = longId(owner);
            message.from_id = from;
            message.flags |= 1 << 8;
            message.out = owner.equals(client().getUserId());
        }
        String title = chat.optString("title", "");
        if ("channel".equals(type) || "megagroup".equals(type)
                || "forum".equals(type)) {
            TLRPC.TL_messageActionChannelCreate action =
                    new TLRPC.TL_messageActionChannelCreate();
            action.title = title == null || "null".equals(title) ? "" : title;
            message.action = action;
            message.post = "channel".equals(type);
        } else {
            TLRPC.TL_messageActionChatCreate action =
                    new TLRPC.TL_messageActionChatCreate();
            action.title = title == null || "null".equals(title) ? "" : title;
            if (message.from_id != null) {
                action.users.add(message.from_id.user_id);
            }
            message.action = action;
        }
        message.message = "";
        return message;
    }

    static void loadDialogs(RequestDelegate cb) {
        loadDialogs(null, cb);
    }

    static void loadDialogs(TLRPC.TL_messages_getDialogs req, RequestDelegate cb) {
        client().rpc("get_dialogs_full", new JSONObject(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        try {
                            JSONArray dialogs = rows;
                            if (rows.length() == 1 && rows.opt(0) instanceof JSONArray) {
                                dialogs = rows.optJSONArray(0);
                            } else if (rows.length() == 1 && rows.opt(0) instanceof String) {
                                dialogs = FlashSupabaseClient.stripNulls(
                                        new JSONArray((String) rows.opt(0)));
                            }
                            TLRPC.TL_messages_dialogs res = new TLRPC.TL_messages_dialogs();
                            String me = client().getUserId();
                            Map<Long, TLRPC.User> users = new HashMap<>();
                            ArrayList<String> botIds = new ArrayList<>();
                            Set<Long> seenDialogIds = new HashSet<>();
                            for (int i = 0; i < dialogs.length(); i++) {
                                JSONObject entry = dialogs.optJSONObject(i);
                                if (entry == null) continue;
                                JSONObject chat = entry.optJSONObject("chat");
                                if (chat == null) continue;
                                String type = cleanText(
                                        chat.optString("type", null));
                                if (type == null) type = "group";
                                String chatUuid = cleanText(
                                        chat.optString("id", null));
                                JSONArray members = entry.optJSONArray("members");
                                String other = null;
                                boolean membersComplete = false;
                                if (members != null) {
                                    for (int j = 0; j < members.length(); j++) {
                                        JSONObject member = members.optJSONObject(j);
                                        if (member == null) continue;
                                        if (member.has("custom_title")) {
                                            membersComplete = true;
                                        }
                                        registerMember(chatUuid, member);
                                        JSONObject profile = member.optJSONObject("profile");
                                        if (profile != null) {
                                            TLRPC.TL_user user = toUser(profile,
                                                    me != null && me.equals(profile.optString("id")));
                                            users.put(user.id, user);
                                        }
                                        String memberId = cleanText(
                                                member.optString("user_id", null));
                                        if (memberId != null && memberId.equals(me)) {
                                            try {
                                                String myRole = cleanText(member
                                                        .optString("role", null));
                                                if (myRole != null) {
                                                    chat.put("_my_role", myRole);
                                                }
                                                JSONObject myRights = member
                                                        .optJSONObject("admin_rights");
                                                chat.put("_my_anonymous",
                                                        myRights != null
                                                        && myRights.optBoolean(
                                                                "anonymous", false));
                                            } catch (Exception ignored) {}
                                        } else if (memberId != null) {
                                            other = memberId;
                                        }
                                    }
                                }
                                if (membersComplete && chatUuid != null) {
                                    memberChatsLoaded.add(chatUuid);
                                }
                                String botId = cleanText(
                                        chat.optString("bot_id", null));
                                if ("direct".equals(type) && botId != null) {
                                    other = botId;
                                    if (!botIds.contains(botId)) botIds.add(botId);
                                }
                                TLRPC.Peer peer = peerFor(type, chat.optString("id"),
                                        other == null && "direct".equals(type) ? me : other);
                                cachePeer(chat.optString("id"), type, peer);
                                TLRPC.TL_dialog dialog = new TLRPC.TL_dialog();
                                dialog.peer = peer;
                                // Original code keys dialogs by dialog.id
                                // everywhere; leaving it 0 collapsed every
                                // dialog onto one entry until initDialog
                                // happened to run on that exact object.
                                dialog.id = peer instanceof TLRPC.TL_peerUser
                                        ? peer.user_id
                                        : peer instanceof TLRPC.TL_peerChannel
                                                ? -peer.channel_id
                                                : -peer.chat_id;
                                if (dialog.id == 0
                                        || !seenDialogIds.add(dialog.id)) {
                                    continue;
                                }
                                dialog.pinned = entry.optBoolean("is_pinned", false);
                                dialog.unread_mark =
                                        entry.optBoolean("is_unread_marked", false);
                                dialog.unread_count = (int) entry.optLong("unread_count", 0);
                                // Archived is folder 1 in the original
                                // list; is_archived was ignored, so
                                // archived chats stayed in All chats and
                                // the archive folder never appeared.
                                dialog.folder_id = entry.optBoolean(
                                        "is_archived", false)
                                        ? 1 : entry.optInt("folder_id", 0);
                                String lastReadId = cleanText(entry.optString(
                                        "last_read_message_id", null));
                                long lastReadSeq = entry.optLong(
                                        "last_read_seq", 0);
                                if (lastReadId != null && lastReadSeq > 0
                                        && lastReadSeq <= Integer.MAX_VALUE) {
                                    idMap().edit()
                                            .putInt("m" + lastReadId,
                                                    (int) lastReadSeq)
                                            .putString("i" + lastReadSeq,
                                                    lastReadId).apply();
                                    dialog.read_inbox_max_id =
                                            (int) lastReadSeq;
                                } else if (lastReadId != null) {
                                    dialog.read_inbox_max_id = intId(lastReadId);
                                }
                                dialog.notify_settings = new TLRPC.TL_peerNotifySettings();
                                if (entry.optBoolean("is_muted", false)) {
                                    dialog.notify_settings.mute_until =
                                            Integer.MAX_VALUE;
                                    dialog.notify_settings.flags |= 1 << 2;
                                }
                                if (dialog.folder_id != 0) {
                                    dialog.flags |= 1 << 4;
                                }
                                String draft = entry.has("draft_text")
                                        ? entry.optString("draft_text", "") : "";
                                if (draft != null && !draft.isEmpty()) {
                                    TLRPC.TL_draftMessage draftMessage =
                                            new TLRPC.TL_draftMessage();
                                    draftMessage.message = draft;
                                    draftMessage.date =
                                            (int) (System.currentTimeMillis() / 1000);
                                    dialog.draft = draftMessage;
                                    dialog.flags |= 1 << 1;
                                }
                                JSONObject last = entry.optJSONObject("last_message");
                                if (last != null) {
                                    TLRPC.Message top = toMessage(last, peer);
                                    dialog.top_message = top.id;
                                    dialog.last_message_date = top.date;
                                    if (top.out) {
                                        dialog.read_outbox_max_id = top.id;
                                        dialog.read_inbox_max_id =
                                                Math.max(dialog.read_inbox_max_id,
                                                        top.id);
                                    }
                                    res.messages.add(top);
                                } else {
                                    // Dialog with no message yet (new
                                    // group/channel): original creation
                                    // service message as preview/top, so
                                    // it reads "You created the group"
                                    // (distinct from a same-titled
                                    // channel) and sorts by creation.
                                    TLRPC.TL_messageService service =
                                            serviceCreateMessage(chat, type,
                                                    peer);
                                    if (service != null) {
                                        dialog.top_message = service.id;
                                        dialog.last_message_date =
                                                service.date;
                                        dialog.read_inbox_max_id =
                                                Math.max(
                                                        dialog.read_inbox_max_id,
                                                        service.id);
                                        res.messages.add(service);
                                    } else {
                                        String lastAt = entry.optString(
                                                "last_message_at", "");
                                        dialog.last_message_date =
                                                (int) epochSeconds(
                                                        lastAt == null
                                                                || lastAt.isEmpty()
                                                                || "null".equals(lastAt)
                                                                ? chat.optString("created_at", null)
                                                                : lastAt);
                                    }
                                }
                                if (peer instanceof TLRPC.TL_peerChannel) {
                                    // DialogObject.isChannel() is flags&1
                                    // (pts present); without it channel
                                    // dialogs were sorted/typed as basic
                                    // chats and channel difference never ran.
                                    dialog.flags |= 1;
                                    dialog.pts = Math.max(1, dialog.top_message);
                                }
                                res.dialogs.add(dialog);
                                if (!"direct".equals(type)) {
                                    try {
                                        chat.put("_in_news",
                                                entry.optBoolean("in_news", false));
                                        if (members != null) {
                                            for (int j = 0; j < members.length(); j++) {
                                                JSONObject m = members.optJSONObject(j);
                                                if (m != null && me != null
                                                        && me.equals(m.optString("user_id"))) {
                                                    chat.put("_role", m.optString("role", ""));
                                                    if (m.optJSONObject("admin_rights") != null) {
                                                        chat.put("_admin_rights",
                                                                m.optJSONObject("admin_rights"));
                                                    }
                                                    if (m.optJSONObject("banned_rights") != null) {
                                                        chat.put("_banned_rights",
                                                                m.optJSONObject("banned_rights"));
                                                    }
                                                }
                                            }
                                        }
                                    } catch (Exception ignored) {}
                                    res.chats.add(toChat(chat,
                                            members == null ? 0 : members.length()));
                                }
                            }
                            res.users.addAll(users.values());
                            res.count = res.dialogs.size();
                            loadBots(botIds, bots -> {
                                res.users.addAll(bots);
                                // Every TL_peerUser dialog must have a
                                // matching user object in the same
                                // response, even if the profile/bot row
                                // is missing or inactive.
                                ArrayList<String> peerUserIds =
                                        new ArrayList<>();
                                for (TLRPC.Dialog dialog : res.dialogs) {
                                    if (dialog.peer
                                            instanceof TLRPC.TL_peerUser) {
                                        String uuid = uuidForLong(
                                                dialog.peer.user_id);
                                        if (uuid != null) {
                                            peerUserIds.add(uuid);
                                        }
                                    }
                                }
                                ArrayList<TLRPC.User> allUsers =
                                        new ArrayList<>(res.users);
                                ensureUsers(allUsers, peerUserIds);
                                res.users.clear();
                                res.users.addAll(allUsers);
                                if (req != null) {
                                    // Honor the original request shape:
                                    // getDialogs(exclude_pinned=true) must
                                    // not repeat pinned dialogs (they come
                                    // from getPinnedDialogs), folder loads
                                    // must not leak other folders, and a
                                    // page limit is a limit.
                                    if (req.exclude_pinned) {
                                        res.dialogs.removeIf(d -> d.pinned);
                                    }
                                    if ((req.flags & 2) != 0) {
                                        res.dialogs.removeIf(
                                                d -> d.folder_id != req.folder_id);
                                    }
                                    if (req.limit > 0
                                            && res.dialogs.size() > req.limit) {
                                        res.dialogs.subList(req.limit,
                                                res.dialogs.size()).clear();
                                    }
                                    res.count = res.dialogs.size();
                                }
                                if (cb == null) {
                                    // Internal refresh (create/join/leave/
                                    // realtime resync/startup): feed the
                                    // response through the original
                                    // processLoadedDialogs so dialogs are
                                    // actually inserted into dialogs_dict/
                                    // allDialogs/storage. The previous
                                    // putUsers+dialogsNeedReload only
                                    // repainted the existing (possibly
                                    // empty Welcome) list: new chats never
                                    // appeared until a manual restart with
                                    // a clean cache.
                                    AndroidUtilitiesRun(() -> {
                                        try {
                                            // Un-poison the load offset: an
                                            // earlier empty/no-message page
                                            // set it to Integer.MAX_VALUE,
                                            // after which the original
                                            // loadDialogs(false) returns
                                            // early forever and never asks
                                            // the server again.
                                            UserConfig.getInstance(
                                                    UserConfig.selectedAccount)
                                                    .setDialogsLoadOffset(
                                                            0, -1, 0, 0, 0, 0, 0);
                                            MessagesController controller =
                                                    MessagesController.getInstance(
                                                            UserConfig.selectedAccount);
                                            controller.processLoadedDialogs(
                                                    res, null, null, 0, 0,
                                                    Math.max(1, res.dialogs.size()),
                                                    0, false, false, false);
                                            NotificationCenter.getInstance(
                                                    UserConfig.selectedAccount)
                                                    .postNotificationName(
                                                            NotificationCenter
                                                                    .dialogsNeedReload);
                                        } catch (Exception e) {
                                            FileLog.e(e);
                                        }
                                    });
                                } else {
                                    ok(cb, res);
                                }
                            });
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
    interface ChatResolver {
        void onChat(String chatUuid, TLRPC.Peer peer);
        void onError();
    }

    static void resolveChat(TLRPC.InputPeer input, ChatResolver resolver) {
        if (input == null) {
            resolver.onError();
            return;
        }
        String me = client().getUserId();
        // Saved Messages arrives as TL_inputPeerSelf from getInputPeer(self)
        // and as a plain TL_inputPeerUser(self) when opened from the dialog
        // list / contacts. Both must land in the one-member self chat; the
        // server RPC now returns/creates it (v29). Before that,
        // create_direct_chat(p_other = me) raised 'invalid direct chat
        // peer', so every Saved Messages send failed red and its history
        // never loaded.
        boolean selfPeer = input instanceof TLRPC.TL_inputPeerSelf
                || (input.user_id != 0 && me != null
                        && me.equals(uuidForLong(input.user_id)));
        if (selfPeer) {
            if (me == null) {
                resolver.onError();
                return;
            }
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = longId(me);
            try {
                client().rpc("create_direct_chat", new JSONObject().put("p_other", me),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                String chatUuid = rows.length() > 0
                                        ? String.valueOf(rows.opt(0)).replace("\"", "") : null;
                                if (chatUuid == null || chatUuid.isEmpty()
                                        || "null".equals(chatUuid)) {
                                    resolver.onError();
                                } else {
                                    longId(chatUuid);
                                    cachePeer(chatUuid, "direct", peer);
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
            return;
        }
        // TL_inputPeerUserFromMessage / TL_inputPeerChannelFromMessage are
        // NOT subclasses of TL_inputPeerUser/TL_inputPeerChannel; keying off
        // the id fields covers every original variant instead of failing
        // PEER_ID_INVALID on entry from a forwarded message / mention.
        if (input.user_id != 0) {
            String other = uuidForLong(input.user_id);
            if (other == null) {
                resolver.onError();
                return;
            }
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = input.user_id;
            String botUsername = botUsernameForLong(input.user_id);
            if (botUsername != null && !botUsername.isEmpty()) {
                openBotChat(botUsername, peer, resolver);
                return;
            }
            try {
                client().rpc("create_direct_chat",
                        new JSONObject().put("p_other", other),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                String chatUuid = rows.length() > 0
                                        ? String.valueOf(rows.opt(0)).replace("\"", "") : null;
                                if (chatUuid == null || chatUuid.isEmpty()
                                        || "null".equals(chatUuid)) {
                                    resolver.onError();
                                } else {
                                    longId(chatUuid);
                                    cachePeer(chatUuid, "direct", peer);
                                    resolver.onChat(chatUuid, peer);
                                }
                            }
                            @Override public void onError(int code, String msg) {
                                // Not a profile: may be a bot peer seen
                                // before the username cache existed.
                                client().select("bots",
                                        "id=eq." + other + "&select=username",
                                        new FlashSupabaseClient.Callback<JSONArray>() {
                                            @Override public void onSuccess(JSONArray bots) {
                                                JSONObject bot = bots.length() > 0
                                                        ? bots.optJSONObject(0) : null;
                                                String name = bot == null ? ""
                                                        : bot.optString("username", "");
                                                if (name.isEmpty()) resolver.onError();
                                                else {
                                                    rememberBot(other, name);
                                                    openBotChat(name, peer, resolver);
                                                }
                                            }
                                            @Override public void onError(int c, String m) {
                                                resolver.onError();
                                            }
                                        });
                            }
                        });
            } catch (Exception e) {
                resolver.onError();
            }
        } else if (input.chat_id != 0) {
            String chatUuid = uuidForLong(input.chat_id);
            TLRPC.TL_peerChat peer = new TLRPC.TL_peerChat();
            peer.chat_id = input.chat_id;
            if (chatUuid == null) resolver.onError();
            else resolveGroupPeer(chatUuid, peer, "group", resolver);
        } else if (input.channel_id != 0) {
            String chatUuid = uuidForLong(input.channel_id);
            TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
            peer.channel_id = input.channel_id;
            if (chatUuid == null) resolver.onError();
            else resolveGroupPeer(chatUuid, peer, "channel", resolver);
        } else {
            resolver.onError();
        }
    }

    /**
     * Resolve a group/channel peer with its REAL server type. Guessing
     * "channel" from TL_peerChannel shape poisoned the type cache, so
     * megagroup history/realtime messages were built as channel posts
     * (group-title header) and delivered as channel updates.
     */
    private static void resolveGroupPeer(String chatUuid, TLRPC.Peer peer,
                                         String fallbackType,
                                         ChatResolver resolver) {
        String cached = chatTypeCache.get(chatUuid);
        if (cached != null) {
            cachePeer(chatUuid, cached, peer);
            resolver.onChat(chatUuid, peer);
            return;
        }
        client().select("chats",
                "id=eq." + chatUuid + "&select=type,signatures",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        String type = chat == null ? null
                                : cleanText(chat.optString("type", null));
                        if (chat != null && chat.has("signatures")) {
                            signaturesByChat.put(chatUuid,
                                    chat.optBoolean("signatures", false));
                        }
                        cachePeer(chatUuid,
                                type == null ? fallbackType : type, peer);
                        resolver.onChat(chatUuid, peer);
                    }
                    @Override public void onError(int code, String msg) {
                        cachePeer(chatUuid, fallbackType, peer);
                        resolver.onChat(chatUuid, peer);
                    }
                });
    }

    private static void openBotChat(String botUsername, TLRPC.TL_peerUser peer,
                                    ChatResolver resolver) {
        try {
            client().rpc("bot_open_chat",
                    new JSONObject().put("p_bot_username", botUsername),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            String chatUuid = row == null ? ""
                                    : row.optString("chat_id", "");
                            if (chatUuid.isEmpty()) {
                                resolver.onError();
                            } else {
                                longId(chatUuid);
                                cachePeer(chatUuid, "direct", peer);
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
    }

    static void loadHistory(TLRPC.InputPeer input, int limit, RequestDelegate cb) {
        loadHistory(input, limit, 0, cb);
    }

    static void loadHistory(TLRPC.InputPeer input, int limit, int offsetId,
                            RequestDelegate cb) {
        resolveChat(input, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                String offsetUuid = offsetId == 0 ? null : uuidForInt(offsetId);
                if (offsetUuid == null) {
                    // offsetId may itself be a server seq whose uuid was
                    // never mapped on this device: page by seq directly.
                    loadHistoryPage(chatUuid, peer, limit,
                            offsetId > 0 ? (long) offsetId : 0, null, null, cb);
                    return;
                }
                // Paging up: strictly older than the offset message, by
                // server seq (created_at ties dropped same-second
                // messages and hash ids scrambled the page order).
                client().select("messages",
                        "id=eq." + offsetUuid + "&select=created_at,seq",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject row = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                long beforeSeq = row == null ? 0
                                        : row.optLong("seq", 0);
                                String before = row == null ? null
                                        : row.optString("created_at", null);
                                loadHistoryPage(chatUuid, peer, limit,
                                        beforeSeq, before, offsetUuid, cb);
                            }
                            @Override public void onError(int code, String msg) {
                                // Pre-v38 server has no seq column yet.
                                client().select("messages",
                                        "id=eq." + offsetUuid
                                                + "&select=created_at",
                                        new FlashSupabaseClient
                                                .Callback<JSONArray>() {
                                            @Override public void onSuccess(
                                                    JSONArray rows) {
                                                JSONObject row =
                                                        rows.length() > 0
                                                        ? rows.optJSONObject(0)
                                                        : null;
                                                loadHistoryPage(chatUuid, peer,
                                                        limit, 0,
                                                        row == null ? null
                                                                : row.optString(
                                                                        "created_at",
                                                                        null),
                                                        offsetUuid, cb);
                                            }
                                            @Override public void onError(
                                                    int c, String m) {
                                                loadHistoryPage(chatUuid, peer,
                                                        limit, 0, null,
                                                        offsetUuid, cb);
                                            }
                                        });
                            }
                        });
            }
            @Override public void onError() {
                err(cb, 400, "PEER_ID_INVALID");
            }
        });
    }

    private static void loadHistoryPage(String chatUuid, TLRPC.Peer peer,
                                        int limit, long beforeSeq,
                                        String beforeIso,
                                        String excludeUuid,
                                        RequestDelegate cb) {
        // History visibility: with history_hidden on, a non-admin only
        // sees messages from when they joined (original prehistory).
        client().select("chats",
                "id=eq." + chatUuid + "&select=history_hidden,type",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (chat == null
                                || !chat.optBoolean("history_hidden", false)) {
                            loadHistoryPageFiltered(chatUuid, peer, limit,
                                    beforeIso, excludeUuid, null, cb);
                            return;
                        }
                        client().select("chat_members",
                                "chat_id=eq." + chatUuid + "&user_id=eq."
                                        + client().getUserId()
                                        + "&select=role,joined_at",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(
                                            JSONArray members) {
                                        JSONObject member = members.length() > 0
                                                ? members.optJSONObject(0)
                                                : null;
                                        String role = member == null ? ""
                                                : member.optString("role", "");
                                        String joined = member == null
                                                || "owner".equals(role)
                                                || "admin".equals(role)
                                                ? null : member.optString(
                                                        "joined_at", null);
                                        loadHistoryPageFiltered(chatUuid, peer,
                                                limit, beforeIso, excludeUuid,
                                                joined, cb);
                                    }
                                    @Override public void onError(
                                            int code, String msg) {
                                        loadHistoryPageFiltered(chatUuid, peer,
                                                limit, beforeIso, excludeUuid,
                                                null, cb);
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        loadHistoryPageFiltered(chatUuid, peer, limit,
                                beforeIso, excludeUuid, null, cb);
                    }
                });
    }

    private static void loadHistoryPageFiltered(String chatUuid,
                                                TLRPC.Peer peer, int limit,
                                                String beforeIso,
                                                String excludeUuid,
                                                String joinedIso,
                                                RequestDelegate cb) {
        FlashChatRepository repo = new FlashChatRepository(client());
        repo.loadHistory(chatUuid, beforeSeq, beforeIso, limit,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ensureMembers(chatUuid, () ->
                                buildHistoryResult(chatUuid, peer, rows,
                                        excludeUuid, cb));
                    }
                    @Override public void onError(int code, String msg) {
                        err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void buildHistoryResult(String chatUuid, TLRPC.Peer peer,
                                           JSONArray rows,
                                           String excludeUuid,
                                           RequestDelegate cb) {
        ArrayList<JSONObject> sorted = sortMessageRows(rows);
        // Reply targets outside this page: register their seq ids so
        // reply headers point at the real message, not a hash fallback.
        Set<String> missingReplyIds = new HashSet<>();
        for (JSONObject msg : sorted) {
            String replyTo = cleanText(msg.optString("reply_to_id", null));
            if (replyTo != null && idMap().getInt("m" + replyTo, 0) == 0) {
                missingReplyIds.add(replyTo);
            }
        }
        if (!missingReplyIds.isEmpty()) {
            client().select("messages",
                    "id=in.(" + String.join(",", missingReplyIds)
                            + ")&select=id,seq",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray found) {
                            for (int i = 0; i < found.length(); i++) {
                                registerMessageRow(found.optJSONObject(i));
                            }
                            finishHistoryResult(chatUuid, peer, sorted,
                                    excludeUuid, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            finishHistoryResult(chatUuid, peer, sorted,
                                    excludeUuid, cb);
                        }
                    });
            return;
        }
        finishHistoryResult(chatUuid, peer, sorted, excludeUuid, cb);
    }

    private static void finishHistoryResult(String chatUuid, TLRPC.Peer peer,
                                            ArrayList<JSONObject> sorted,
                                            String excludeUuid,
                                            RequestDelegate cb) {
        // Channels/megagroups must answer TL_messages_channelMessages
        // (pts-bearing); a plain TL_messages_messages made the original
        // channel entry path skip dialog/pts setup.
        boolean channelPeer = peer instanceof TLRPC.TL_peerChannel;
        TLRPC.messages_Messages res = channelPeer
                ? new TLRPC.TL_messages_channelMessages()
                : new TLRPC.TL_messages_messages();
        Set<String> senderIds = new HashSet<>();
        for (JSONObject msg : sorted) {
            if (excludeUuid != null
                    && excludeUuid.equals(msg.optString("id"))) {
                continue;
            }
            String sender = cleanText(msg.optString("sender_id", null));
            if (sender == null) {
                sender = cleanText(msg.optString("sender_bot_id", null));
            }
            if (sender != null) senderIds.add(sender);
        }
        // Sender profiles first: bubble names and channel-signature
        // authors come from the name cache toUser fills.
        if (peer instanceof TLRPC.TL_peerUser) {
            String peerUuid = uuidForLong(peer.user_id);
            if (peerUuid != null) senderIds.add(peerUuid);
            String me = client().getUserId();
            if (me != null) senderIds.add(me);
        }
        loadProfiles(new ArrayList<>(senderIds), users -> {
            res.users.addAll(users);
            for (JSONObject msg : sorted) {
                if (excludeUuid != null
                        && excludeUuid.equals(msg.optString("id"))) {
                    continue;
                }
                res.messages.add(toMessage(msg, peer));
            }
            res.count = res.messages.size();
            if (channelPeer) {
                res.pts = res.messages.isEmpty() ? 0
                        : res.messages.get(0).id;
            }
            if (peer instanceof TLRPC.TL_peerChat
                    || peer instanceof TLRPC.TL_peerChannel) {
                ArrayList<String> chatIds = new ArrayList<>();
                chatIds.add(chatUuid);
                loadChats(chatIds, chats -> {
                    res.chats.addAll(chats);
                    attachReactions(chatUuid, res,
                            () -> attachPolls(sorted, res, peer,
                                    () -> ok(cb, res)));
                });
            } else {
                attachReactions(chatUuid, res,
                        () -> attachPolls(sorted, res, peer,
                                () -> ok(cb, res)));
            }
        });
    }

    interface UsersCallback {
        void onUsers(ArrayList<TLRPC.User> users);
    }

    /** Minimal non-null user for a missing/deleted/bot row. Original
     *  screens dereference user.photo/first_name; a peer with no user
     *  object at all is a crash class in private/bot/group entry. */
    static TLRPC.TL_user placeholderUser(String uuid) {
        TLRPC.TL_user user = new TLRPC.TL_user();
        user.id = longId(uuid);
        user.access_hash = user.id;
        user.first_name = "";
        user.last_name = "";
        user.photo = new TLRPC.TL_userProfilePhotoEmpty();
        user.status = new TLRPC.TL_userStatusOffline();
        applyUserFlags(user);
        return user;
    }

    private static void ensureUsers(ArrayList<TLRPC.User> result,
                                    ArrayList<String> ids) {
        if (ids == null) return;
        for (String id : ids) {
            if (id == null || id.isEmpty() || "null".equals(id)) continue;
            long longId = longId(id);
            boolean present = false;
            for (TLRPC.User user : result) {
                if (user != null && user.id == longId) {
                    present = true;
                    break;
                }
            }
            if (!present) result.add(placeholderUser(id));
        }
    }

    static void loadProfiles(ArrayList<String> ids, UsersCallback callback) {
        loadProfiles(ids, callback, true);
    }

    /** Like loadProfiles but WITHOUT placeholder users: for lists that
     *  render one row per returned user (Contacts, Blocked) a placeholder
     *  for a deleted/missing profile is a blank tappable row whose chat
     *  entry has no real user behind it. */
    static void loadProfilesExisting(ArrayList<String> ids,
                                     UsersCallback callback) {
        loadProfiles(ids, callback, false);
    }

    private static void loadProfiles(ArrayList<String> ids,
                                     UsersCallback callback, boolean ensure) {
        ArrayList<TLRPC.User> result = new ArrayList<>();
        if (ids == null || ids.isEmpty()) {
            callback.onUsers(result);
            return;
        }
        StringBuilder in = new StringBuilder("id=in.(");
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) in.append(",");
            in.append(ids.get(i));
        }
        in.append(")&select=" + PROFILE_SELECT);
        client().select("profiles", in.toString(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        loadVisiblePhones(ids, () -> {
                            String me = client().getUserId();
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject profile = rows.optJSONObject(i);
                                if (profile != null) {
                                    result.add(toUser(profile,
                                            me != null && me.equals(
                                                    profile.optString("id"))));
                                }
                            }
                            loadBots(ids, bots -> {
                                for (TLRPC.User bot : bots) {
                                    boolean present = false;
                                    for (TLRPC.User u : result) {
                                        if (u.id == bot.id) { present = true; break; }
                                    }
                                    if (!present) result.add(bot);
                                }
                                if (ensure) ensureUsers(result, ids);
                                callback.onUsers(result);
                            });
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        loadBots(ids, bots -> {
                            result.addAll(bots);
                            if (ensure) ensureUsers(result, ids);
                            callback.onUsers(result);
                        });
                    }
                });
    }

    static void sendMessage(TLRPC.InputPeer input, String text, RequestDelegate cb) {
        resolveChat(input, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                FlashChatRepository repo = new FlashChatRepository(client());
                repo.sendText(chatUuid, text == null ? "" : text, null,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject msg = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                TLRPC.TL_updateShortSentMessage res =
                                        new TLRPC.TL_updateShortSentMessage();
                                res.out = true;
                                if (msg != null) {
                                    seenMessageIds.add(msg.optString("id"));
                                }
                                res.id = msg == null
                                        ? (int) (0x10000000L
                                                | (System.currentTimeMillis()
                                                        & 0x0fffffffL))
                                        : messageIdOf(msg);
                                res.date = msg == null
                                        ? (int) (System.currentTimeMillis() / 1000)
                                        : (int) epochSeconds(msg.optString(
                                                "created_at", null));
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

    static void readHistory(TLRPC.InputPeer input, int maxId, RequestDelegate cb) {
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

    static void search(String query, RequestDelegate cb) {
        // Strip PostgREST or=() metacharacters: a query with a comma,
        // parenthesis, % or * broke the whole or-filter and search
        // returned nothing (Arabic names with spaces included).
        String q = query == null ? ""
                : query.replace("@", "").replaceAll("[,()*%\\\\]", " ").trim();
        FlashChatRepository repo = new FlashChatRepository(client());
        TLRPC.TL_contacts_found res = new TLRPC.TL_contacts_found();
        if (q.isEmpty()) {
            ok(cb, res);
            return;
        }
        String me = client().getUserId();
        // Contacts first so found people land in my_results (original
        // "Chats and contacts" section) with contact=true, not only in
        // the global section as strangers.
        client().select("contacts", "owner_id=eq." + me + "&select=contact_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray contacts) {
                        Set<String> contactIds = new HashSet<>();
                        for (int i = 0; i < contacts.length(); i++) {
                            JSONObject row = contacts.optJSONObject(i);
                            if (row != null) {
                                contactIds.add(row.optString("contact_id"));
                            }
                        }
                        searchUsers(repo, q, contactIds, res, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        searchUsers(repo, q, new HashSet<>(), res, cb);
                    }
                });
    }

    private static void searchUsers(FlashChatRepository repo, String q,
                                    Set<String> contactIds,
                                    TLRPC.TL_contacts_found res,
                                    RequestDelegate cb) {
        String me = client().getUserId();
        repo.searchUsers(q, new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray rows) {
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject profile = rows.optJSONObject(i);
                    if (profile == null) continue;
                    String profileId = profile.optString("id");
                    TLRPC.TL_user user = toUser(profile,
                            me != null && me.equals(profileId));
                    user.contact = contactIds.contains(profileId);
                    res.users.add(user);
                    TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
                    peer.user_id = user.id;
                    if (user.contact || user.self) res.my_results.add(peer);
                    else res.results.add(peer);
                }
                String botQ = q.replaceAll("[^A-Za-z0-9_ ]", "").trim();
                if (botQ.isEmpty()) {
                    searchChats(repo, q, res, cb);
                    return;
                }
                selectBots("is_active=eq.true&or=(username.ilike.*" + botQ
                                + "*,display_name.ilike.*" + botQ
                                + "*)&limit=30",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray bots) {
                        for (int i = 0; i < bots.length(); i++) {
                            JSONObject bot = bots.optJSONObject(i);
                            if (bot == null) continue;
                            TLRPC.TL_user botUser = botUser(bot);
                            boolean present = false;
                            for (TLRPC.User existing : res.users) {
                                if (existing.id == botUser.id) present = true;
                            }
                            if (present) continue;
                            res.users.add(botUser);
                            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
                            peer.user_id = botUser.id;
                            res.my_results.add(peer);
                        }
                        searchChats(repo, q, res, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        searchChats(repo, q, res, cb);
                    }
                });
            }
            @Override public void onError(int code, String msg) {
                searchChats(repo, q, res, cb);
            }
        });
    }

    private static void searchChats(FlashChatRepository repo, String q,
                                    TLRPC.TL_contacts_found res,
                                    RequestDelegate cb) {
        // Public chats (global) AND chats I am a member of (my_results):
        // searching my own private group/channel by title used to find
        // nothing because only is_public chats were queried.
        repo.searchPublicChats(q, new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray chats) {
                Set<String> seenChatIds = new HashSet<>();
                for (int i = 0; i < chats.length(); i++) {
                    JSONObject chat = chats.optJSONObject(i);
                    if (chat == null) continue;
                    seenChatIds.add(chat.optString("id"));
                    res.chats.add(toChat(chat, 0));
                    res.results.add(peerFor(chat.optString("type", "group"),
                            chat.optString("id"), null));
                }
                searchMyChats(q, seenChatIds, res, cb);
            }
            @Override public void onError(int code, String msg) {
                searchMyChats(q, new HashSet<>(), res, cb);
            }
        });
    }

    private static void searchMyChats(String q, Set<String> seenChatIds,
                                      TLRPC.TL_contacts_found res,
                                      RequestDelegate cb) {
        String me = client().getUserId();
        client().select("chat_members",
                "user_id=eq." + me + "&select=chat_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray members) {
                        ArrayList<String> ids = new ArrayList<>();
                        for (int i = 0; i < members.length(); i++) {
                            JSONObject row = members.optJSONObject(i);
                            if (row != null) {
                                String chatId = row.optString("chat_id");
                                if (!chatId.isEmpty()
                                        && !seenChatIds.contains(chatId)) {
                                    ids.add(chatId);
                                }
                            }
                        }
                        if (ids.isEmpty()) {
                            ok(cb, res);
                            return;
                        }
                        client().select("chats",
                                "id=in.(" + String.join(",", ids) + ")&select=*",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray chats) {
                                        String needle = q.toLowerCase();
                                        for (int i = 0; i < chats.length(); i++) {
                                            JSONObject chat =
                                                    chats.optJSONObject(i);
                                            if (chat == null) continue;
                                            String title = chat.optString(
                                                    "title", "").toLowerCase();
                                            String username = chat.optString(
                                                    "username", "").toLowerCase();
                                            if (!title.contains(needle)
                                                    && !username.contains(needle)) {
                                                continue;
                                            }
                                            res.chats.add(toChat(chat, 0));
                                            res.my_results.add(peerFor(
                                                    chat.optString("type", "group"),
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

    static void getUsers(ArrayList<TLRPC.InputUser> input, RequestDelegate cb) {
        ArrayList<String> ids = new ArrayList<>();
        if (input != null) {
            for (TLRPC.InputUser user : input) {
                String uuid = user instanceof TLRPC.TL_inputUserSelf
                        ? client().getUserId() : uuidForLong(user.user_id);
                if (uuid != null && !ids.contains(uuid)) ids.add(uuid);
            }
        }
        // Existing profiles, then bots, then placeholders only for truly
        // unknown ids: a bot peer used to come back as a blank placeholder
        // user, so its profile/chat entry rendered nameless.
        loadProfilesExisting(ids, users -> {
            ArrayList<String> missing = new ArrayList<>();
            for (String id : ids) {
                boolean present = false;
                for (TLRPC.User user : users) {
                    if (user.id == longId(id)) present = true;
                }
                if (!present) missing.add(id);
            }
            loadBots(missing, bots -> {
                ArrayList<TLRPC.User> all = new ArrayList<>(users);
                all.addAll(bots);
                ensureUsers(all, ids);
                org.telegram.tgnet.Vector<TLRPC.User> res =
                        new org.telegram.tgnet.Vector<>(TLRPC.User::TLdeserialize);
                res.objects.addAll(all);
                ok(cb, res);
            });
        });
    }

    private static void createGroup(String title, ArrayList<TLRPC.InputUser> members,
                                    int ttlPeriod, RequestDelegate cb) {
        ArrayList<String> memberIds = new ArrayList<>();
        if (members != null) {
            for (TLRPC.InputUser member : members) {
                String uuid = member instanceof TLRPC.TL_inputUserSelf
                        ? client().getUserId() : uuidForLong(member.user_id);
                if (uuid != null && !memberIds.contains(uuid)) memberIds.add(uuid);
            }
        }
        createChatRpc("group", title, "", null, false, memberIds,
                ttlPeriod > 0 ? ttlPeriod : null, chat -> {
                    TLRPC.TL_messages_invitedUsers res =
                            new TLRPC.TL_messages_invitedUsers();
                    res.updates = updatesForChat(chat, memberIds.size() + 1);
                    loadProfiles(memberIds, users -> {
                        res.updates.users.addAll(users);
                        if (selfProfile != null) {
                            res.updates.users.add(toUser(selfProfile, true));
                        }
                        ok(cb, res);
                        loadDialogs(null);
                    });
                }, cb);
    }

    private static void createChannel(String title, String about, boolean broadcast,
                                      boolean megagroup, boolean forum,
                                      RequestDelegate cb) {
        String type = broadcast ? "channel" : forum ? "forum" : "megagroup";
        createChatRpc(type, title, about == null ? "" : about, null, true,
                new ArrayList<>(), null, chat -> {
                    TLRPC.TL_updates res = updatesForChat(chat, 1);
                    if (selfProfile != null) res.users.add(toUser(selfProfile, true));
                    ok(cb, res);
                    loadDialogs(null);
                }, cb);
    }

    interface ChatCallback { void onChat(JSONObject chat); }

    static void createChatRpc(String type, String title, String about, String username,
                              boolean isPublic, ArrayList<String> memberIds,
                              Integer ttlPeriod, ChatCallback callback,
                              RequestDelegate cb) {
        try {
            JSONArray members = new JSONArray();
            if (memberIds != null) {
                for (String member : memberIds) members.put(member);
            }
            JSONObject args = new JSONObject()
                    .put("p_type", type)
                    .put("p_title", title == null ? "" : title)
                    .put("p_about", about == null ? "" : about)
                    .put("p_is_public", isPublic)
                    .put("p_members", members);
            if (username != null && !username.isEmpty()) args.put("p_username", username);
            if (ttlPeriod != null) args.put("p_ttl_period", ttlPeriod);
            client().rpc("create_chat_with_members", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject chat = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (chat == null) {
                                err(cb, 500, "FLASH_ERROR");
                            } else {
                                String chatUuid = chat.optString("id");
                                // Trust the returned row type so peer and
                                // TL object agree (v29 stores megagroup/
                                // forum as themselves).
                                String rowType = chat.optString("type", type);
                                TLRPC.Peer peer = peerFor(rowType,
                                        chatUuid, null);
                                cachePeer(chatUuid, rowType, peer);
                                callback.onChat(chat);
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            err(cb, 403, "CHAT_CREATE_FORBIDDEN");
                        }
                    });
        } catch (Exception e) {
            err(cb, 500, "FLASH_ERROR");
        }
    }

    static TLRPC.TL_updates updatesForChat(JSONObject chat, int participants) {
        TLRPC.TL_updates res = new TLRPC.TL_updates();
        res.chats.add(toChat(chat, participants));
        res.date = (int) (System.currentTimeMillis() / 1000);
        // Original create response carries the creation service message;
        // without it the new dialog was created locally with no top
        // message/preview until the next full dialog reload.
        String type = chat.optString("type", "group");
        TLRPC.Peer peer = peerFor(type, chat.optString("id"), null);
        TLRPC.TL_messageService service =
                serviceCreateMessage(chat, type, peer);
        if (service != null) {
            if (peer instanceof TLRPC.TL_peerChannel) {
                TL_update.TL_updateNewChannelMessage update =
                        new TL_update.TL_updateNewChannelMessage();
                update.message = service;
                update.pts = service.id;
                update.pts_count = 1;
                res.updates.add(update);
            } else {
                TL_update.TL_updateNewMessage update =
                        new TL_update.TL_updateNewMessage();
                update.message = service;
                update.pts = service.id;
                update.pts_count = 1;
                res.updates.add(update);
            }
        }
        return res;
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

    private interface ReactionsCallback {
        void onReactions(TLRPC.TL_messageReactions reactions);
    }

    private static void sendReactionStep(String chatUuid,
                                         String messageUuid,
                                         ArrayList<String> steps,
                                         int index,
                                         RequestDelegate cb) {
        if (index >= steps.size()) {
            ok(cb, new TLRPC.TL_updates());
            return;
        }
        try {
            client().rpc("set_reaction", new JSONObject()
                    .put("p_chat", chatUuid)
                    .put("p_message", messageUuid)
                    .put("p_emoji", steps.get(index)),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            sendReactionStep(chatUuid, messageUuid,
                                    steps, index + 1, cb);
                        }
                        @Override public void onError(int code,
                                                      String msg) {
                            // Limit/restriction rejection: stop, the
                            // realtime refresh shows the real state.
                            ok(cb, new TLRPC.TL_updates());
                        }
                    });
        } catch (Exception e) {
            ok(cb, new TLRPC.TL_updates());
        }
    }

    /** Stored reaction value -> original TL reaction. Custom pack
     *  reactions are stored "custom:<document_id>" and were read back
     *  as a literal emoticon, so they rendered blank in bubbles. */
    static TLRPC.Reaction reactionFromStored(String stored) {
        if (stored != null && stored.startsWith("custom:")) {
            try {
                TLRPC.TL_reactionCustomEmoji custom =
                        new TLRPC.TL_reactionCustomEmoji();
                custom.document_id =
                        Long.parseLong(stored.substring(7));
                return custom;
            } catch (Exception ignored) {
                return null;
            }
        }
        TLRPC.TL_reactionEmoji emoji = new TLRPC.TL_reactionEmoji();
        emoji.emoticon = FlashThemes.normalizeReaction(stored);
        return emoji;
    }

    static String storedReactionKey(String stored) {
        return stored != null && stored.startsWith("custom:")
                ? stored : FlashThemes.normalizeReaction(stored);
    }

    private static String storedKeyOf(TLRPC.Reaction reaction) {
        if (reaction instanceof TLRPC.TL_reactionCustomEmoji) {
            return "custom:" + ((TLRPC.TL_reactionCustomEmoji) reaction)
                    .document_id;
        }
        if (reaction instanceof TLRPC.TL_reactionEmoji) {
            return FlashThemes.normalizeReaction(
                    ((TLRPC.TL_reactionEmoji) reaction).emoticon);
        }
        return "";
    }

    /** Aggregate message_reactions rows into the original TL shape.
     *  Premium 3 / free 1 is enforced server-side by set_reaction (v12). */
    /** Stored reaction -> original Reaction. Custom-emoji reactions are
     *  stored as "custom:<document_id>"; rendering that string as an
     *  emoticon showed raw text on the bubble. */
    static TLRPC.Reaction reactionOf(String stored) {
        if (stored != null && stored.startsWith("custom:")) {
            TLRPC.TL_reactionCustomEmoji custom =
                    new TLRPC.TL_reactionCustomEmoji();
            try {
                custom.document_id = Long.parseLong(
                        stored.substring("custom:".length()));
            } catch (Exception ignored) {}
            return custom;
        }
        TLRPC.TL_reactionEmoji reaction = new TLRPC.TL_reactionEmoji();
        reaction.emoticon = stored == null ? "" : stored;
        return reaction;
    }

    static boolean sameReaction(TLRPC.Reaction reaction, String stored) {
        if (reaction instanceof TLRPC.TL_reactionCustomEmoji) {
            return stored != null && stored.equals("custom:"
                    + ((TLRPC.TL_reactionCustomEmoji) reaction).document_id);
        }
        return reaction instanceof TLRPC.TL_reactionEmoji
                && stored != null && stored.equals(
                        ((TLRPC.TL_reactionEmoji) reaction).emoticon);
    }

    static void loadReactions(String chatUuid, String messageUuid,
                                      ReactionsCallback callback) {
        client().select("message_reactions",
                "message_id=eq." + messageUuid + "&select=emoji,user_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLRPC.TL_messageReactions res = new TLRPC.TL_messageReactions();
                        Map<String, TLRPC.TL_reactionCount> byEmoji = new HashMap<>();
                        String me = client().getUserId();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            String cleaned = cleanText(row.optString("emoji", null));
                            if (cleaned == null) continue;
                            String emoji = storedReactionKey(cleaned);
                            if (emoji.isEmpty()) continue;
                            TLRPC.TL_reactionCount count = byEmoji.get(emoji);
                            if (count == null) {
                                count = new TLRPC.TL_reactionCount();
                                count.reaction = reactionFromStored(emoji);
                                if (count.reaction == null) continue;
                                byEmoji.put(emoji, count);
                                res.results.add(count);
                            }
                            count.count++;
                            if (me != null && me.equals(row.optString("user_id"))) {
                                count.chosen = true;
                            }
                        }
                        callback.onReactions(res);
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onReactions(new TLRPC.TL_messageReactions());
                    }
                });
    }

    private static void deleteMessages(ArrayList<Integer> ids, RequestDelegate cb) {
        ArrayList<String> uuids = new ArrayList<>();
        if (ids != null) {
            for (Integer id : ids) {
                String uuid = id == null ? null : uuidForInt(id);
                if (uuid != null) uuids.add(uuid);
            }
        }
        TLRPC.TL_messages_affectedMessages res =
                new TLRPC.TL_messages_affectedMessages();
        if (uuids.isEmpty()) { ok(cb, res); return; }
        StringBuilder in = new StringBuilder("id=in.(");
        for (int i = 0; i < uuids.size(); i++) {
            if (i > 0) in.append(",");
            in.append(uuids.get(i));
        }
        in.append(")");
        try {
            client().update("messages", in.toString(),
                    new JSONObject().put("deleted_at", Instant.now().toString()),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        res.pts_count = rows.length();
                        ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        err(cb, 403, "MESSAGE_DELETE_FORBIDDEN");
                    }
                });
        } catch (Exception e) { err(cb, 500, "FLASH_ERROR"); }
    }

    /** Attach aggregated reactions to history messages (original bubbles). */
    static void attachReactions(String chatUuid,
                                        TLRPC.messages_Messages res,
                                        Runnable done) {
        client().select("message_reactions",
                "chat_id=eq." + chatUuid + "&select=message_id,emoji,user_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        Map<Integer, TLRPC.TL_messageReactions> byMessage =
                                new HashMap<>();
                        String me = client().getUserId();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            int msgId = intId(row.optString("message_id"));
                            String cleaned = cleanText(row.optString("emoji", null));
                            if (cleaned == null) continue;
                            String emoji = storedReactionKey(cleaned);
                            if (emoji.isEmpty()) continue;
                            TLRPC.TL_messageReactions reactions = byMessage.get(msgId);
                            if (reactions == null) {
                                reactions = new TLRPC.TL_messageReactions();
                                byMessage.put(msgId, reactions);
                            }
                            TLRPC.TL_reactionCount found = null;
                            for (TLRPC.ReactionCount rc : reactions.results) {
                                if (rc instanceof TLRPC.TL_reactionCount
                                        && emoji.equals(storedKeyOf(
                                                rc.reaction))) {
                                    found = (TLRPC.TL_reactionCount) rc;
                                    break;
                                }
                            }
                            if (found == null) {
                                found = new TLRPC.TL_reactionCount();
                                found.reaction = reactionFromStored(emoji);
                                if (found.reaction == null) continue;
                                reactions.results.add(found);
                            }
                            found.count++;
                            if (me != null && me.equals(row.optString("user_id"))) {
                                found.chosen = true;
                                found.flags |= 1; // chosen_order present
                            }
                        }
                        for (TLRPC.Message message : res.messages) {
                            TLRPC.TL_messageReactions reactions =
                                    byMessage.get(message.id);
                            if (reactions != null) {
                                        message.reactions = reactions;
                                        message.flags |= 1 << 20;
                                    }
                        }
                        done.run();
                    }
                    @Override public void onError(int code, String msg) {
                        done.run();
                    }
                });
    }

    // ---------- shared helpers for FlashStories / FlashExtra ----------

    static void loadVisiblePhones(ArrayList<String> ids, Runnable done) {
        if (ids == null || ids.isEmpty()) { done.run(); return; }
        try {
            JSONArray array = new JSONArray();
            for (String id : ids) array.put(id);
            client().rpc("get_visible_phones",
                    new JSONObject().put("p_users", array),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            // Server is authoritative: a number whose
                            // privacy was tightened must disappear from
                            // this session too, not linger in cache.
                            java.util.Set<String> visible = new HashSet<>();
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row != null) {
                                    visible.add(row.optString("user_id"));
                                    phoneByUser.put(row.optString("user_id"),
                                            row.optString("phone", ""));
                                }
                            }
                            for (String id : ids) {
                                if (!visible.contains(id)
                                        && !id.equals(client().getUserId())) {
                                    phoneByUser.remove(id);
                                }
                            }
                            done.run();
                        }
                        @Override public void onError(int code, String msg) { done.run(); }
                    });
        } catch (Exception e) {
            done.run();
        }
    }

    interface ChatsCallback { void onChats(ArrayList<TLRPC.Chat> chats); }

    private static void ensureChats(ArrayList<TLRPC.Chat> result,
                                    ArrayList<String> ids) {
        if (ids == null) return;
        for (String id : ids) {
            if (id == null || id.isEmpty() || "null".equals(id)) continue;
            long longId = longId(id);
            boolean present = false;
            for (TLRPC.Chat chat : result) {
                if (chat != null && chat.id == longId) {
                    present = true;
                    break;
                }
            }
            if (!present) {
                TLRPC.TL_chat chat = new TLRPC.TL_chat();
                chat.id = longId;
                chat.access_hash = longId;
                chat.title = "";
                chat.photo = new TLRPC.TL_chatPhotoEmpty();
                chat.admin_rights = adminRights(false);
                chat.banned_rights = bannedRights(false);
                chat.default_banned_rights = bannedRights(false);
                chat.flags |= 1 << 14;
                chat.flags |= 1 << 18;
                result.add(chat);
            }
        }
    }

    static void loadChats(ArrayList<String> ids, ChatsCallback callback) {
        ArrayList<TLRPC.Chat> result = new ArrayList<>();
        if (ids == null || ids.isEmpty()) { callback.onChats(result); return; }
        client().select("chats",
                "id=in.(" + String.join(",", ids) + ")&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject chat = rows.optJSONObject(i);
                            if (chat != null) result.add(toChat(chat, 0));
                        }
                        ensureChats(result, ids);
                        callback.onChats(result);
                    }
                    @Override public void onError(int code, String msg) {
                        ensureChats(result, ids);
                        callback.onChats(result);
                    }
                });
    }

    interface PeerIdsCallback {
        void onPeer(String authorId, String chatId, TLRPC.Peer peer);
    }

    static void peerIds(TLRPC.InputPeer input, PeerIdsCallback callback) {
        String me = client().getUserId();
        if (input instanceof TLRPC.TL_inputPeerSelf
                || (input != null && input.user_id != 0 && me != null
                        && me.equals(uuidForLong(input.user_id)))) {
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = longId(me);
            callback.onPeer(me, null, peer);
        } else if (input != null && input.user_id != 0) {
            // Covers TL_inputPeerUser and TL_inputPeerUserFromMessage.
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = input.user_id;
            callback.onPeer(uuidForLong(input.user_id), null, peer);
        } else if (input != null && input.chat_id != 0) {
            TLRPC.TL_peerChat peer = new TLRPC.TL_peerChat();
            peer.chat_id = input.chat_id;
            callback.onPeer(null, uuidForLong(input.chat_id), peer);
        } else if (input != null && input.channel_id != 0) {
            // Covers TL_inputPeerChannel and
            // TL_inputPeerChannelFromMessage.
            TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
            peer.channel_id = input.channel_id;
            callback.onPeer(null, uuidForLong(input.channel_id), peer);
        } else {
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = longId(me);
            callback.onPeer(me, null, peer);
        }
    }

    interface StringCallback { void onString(String value); }

    static void resolvePeerAvatar(TLRPC.InputPeer input, StringCallback callback) {
        peerIds(input, (authorId, chatId, peer) -> {
            if (chatId != null) {
                client().select("chats", "id=eq." + chatId + "&select=avatar_url",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject row = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                callback.onString(row == null ? null
                                        : FlashFiles.avatarPath(
                                                row.optString("avatar_url", null)));
                            }
                            @Override public void onError(int code, String msg) {
                                callback.onString(null);
                            }
                        });
            } else if (authorId != null) {
                client().select("profiles", "id=eq." + authorId + "&select=avatar_url",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject row = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                callback.onString(row == null ? null
                                        : FlashFiles.avatarPath(
                                                row.optString("avatar_url", null)));
                            }
                            @Override public void onError(int code, String msg) {
                                callback.onString(null);
                            }
                        });
            } else {
                callback.onString(null);
            }
        });
    }

    interface MediaCallback { void onMedia(JSONObject media, String kind); }

    static void uploadInputMedia(TLRPC.InputMedia input, String bucket, String prefix,
                                 MediaCallback callback) {
        if (input == null) { callback.onMedia(null, "text"); return; }
        if (input instanceof TLRPC.TL_inputMediaPoll) {
            TLRPC.TL_inputMediaPoll pollInput = (TLRPC.TL_inputMediaPoll) input;
            try {
                JSONObject media = new JSONObject().put("kind", "poll");
                if (pollInput.poll != null) {
                    media.put("question", pollInput.poll.question == null ? ""
                            : pollInput.poll.question.text);
                    JSONArray options = new JSONArray();
                    for (TLRPC.PollAnswer answer : pollInput.poll.answers) {
                        options.put(answer.text == null ? "" : answer.text.text);
                    }
                    media.put("options", options)
                         .put("is_anonymous", !pollInput.poll.public_voters)
                         .put("allows_multiple", pollInput.poll.multiple_choice)
                         .put("is_quiz", pollInput.poll.quiz);
                    if (pollInput.correct_answers != null
                            && !pollInput.correct_answers.isEmpty()) {
                        media.put("correct_option",
                                pollInput.correct_answers.get(0));
                    }
                    if (pollInput.solution != null
                            && !pollInput.solution.isEmpty()) {
                        media.put("explanation", pollInput.solution);
                    }
                    if (pollInput.poll.close_period > 0) {
                        media.put("close_period", pollInput.poll.close_period);
                    }
                    if (pollInput.poll.close_date > 0) {
                        media.put("close_date", pollInput.poll.close_date);
                    }
                }
                callback.onMedia(media, "poll");
            } catch (Exception e) {
                callback.onMedia(null, "poll");
            }
            return;
        }
        if (input instanceof TLRPC.TL_inputMediaGeoLive
                || input instanceof TLRPC.TL_inputMediaVenue) {
            try {
                JSONObject media = new JSONObject().put("kind", "location");
                if (input.geo_point != null) {
                    media.put("lat", input.geo_point.lat)
                         .put("long", input.geo_point._long);
                }
                media.put("title", input.title == null ? "" : input.title)
                     .put("address", input.address == null ? "" : input.address);
                callback.onMedia(media, "location");
            } catch (Exception e) {
                callback.onMedia(null, "location");
            }
            return;
        }
        if (input instanceof TLRPC.TL_inputMediaContact) {
            try {
                JSONObject media = new JSONObject()
                        .put("kind", "contact")
                        .put("phone_number", input.phone_number == null ? "" : input.phone_number)
                        .put("first_name", input.first_name == null ? "" : input.first_name)
                        .put("last_name", input.last_name == null ? "" : input.last_name)
                        .put("vcard", input.vcard == null ? "" : input.vcard);
                callback.onMedia(media, "contact");
            } catch (Exception e) {
                callback.onMedia(null, "contact");
            }
            return;
        }
        TLRPC.InputFile file = input.file;
        if (file == null) {
            // Already-uploaded photo/document reference: keep its file_reference.
            byte[] reference = null;
            String kind = "file";
            long documentId = 0;
            if (input instanceof TLRPC.TL_inputMediaPhoto
                    && ((TLRPC.TL_inputMediaPhoto) input).id != null) {
                reference = ((TLRPC.TL_inputMediaPhoto) input).id.file_reference;
                kind = "photo";
            } else if (input instanceof TLRPC.TL_inputMediaDocument
                    && ((TLRPC.TL_inputMediaDocument) input).id != null) {
                reference = ((TLRPC.TL_inputMediaDocument) input).id.file_reference;
                documentId = ((TLRPC.TL_inputMediaDocument) input).id.id;
            } else if (input instanceof TLRPC.TL_inputMediaDocumentExternal) {
                // GIF search results arrive as external documents; the
                // old code fell through to assemble(null) -> MEDIA_INVALID
                // ("An error occurred.") for every searched GIF.
                String url = ((TLRPC.TL_inputMediaDocumentExternal) input).url;
                if (url == null || url.isEmpty()) {
                    callback.onMedia(null, "gif");
                    return;
                }
                try {
                    JSONObject media = FlashFiles.mediaJson("external", url,
                            "image/gif", 0, 0, 0, 0, "", "gif");
                    media.put("external_url", url);
                    callback.onMedia(media, "gif");
                } catch (Exception e) {
                    callback.onMedia(null, "gif");
                }
                return;
            }
            String[] ref = FlashFiles.parseReference(reference);
            // Sticker / custom-emoji documents are pack items: resolve by
            // document id so kind+emoji survive (the reference alone was
            // mapped to kind "file", so a heart sticker was stored and
            // previewed as a generic document; and a reference stripped
            // by the local DB round-trip failed the whole send).
            String itemUuid = documentId != 0 ? uuidForLong(documentId) : null;
            if (itemUuid != null) {
                client().select("sticker_items",
                        "id=eq." + itemUuid + "&select=*",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject item = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                if (item == null
                                        || item.optString("path", "").isEmpty()) {
                                    referenceFallback(ref, kind, callback);
                                    return;
                                }
                                boolean custom = item.optBoolean(
                                        "is_custom_emoji", false);
                                String itemKind = custom
                                        ? "custom_emoji" : "sticker";
                                JSONObject media = FlashFiles.mediaJson(
                                        item.optString("bucket", "media"),
                                        item.optString("path"),
                                        item.optString("mime_type",
                                                "application/x-tgsticker"),
                                        item.optInt("width", 512),
                                        item.optInt("height", 512), 0,
                                        item.optLong("size_bytes", 0), "",
                                        itemKind);
                                try {
                                    media.put("emoji",
                                            item.optString("emoji", ""));
                                } catch (Exception ignored) {}
                                callback.onMedia(media, itemKind);
                            }
                            @Override public void onError(int code, String msg) {
                                referenceFallback(ref, kind, callback);
                            }
                        });
                return;
            }
            referenceFallback(ref, kind, callback);
            return;
        }
        byte[] bytes = FlashFiles.assemble(file);
        if (bytes == null) { callback.onMedia(null, "file"); return; }
        String mime = FlashFiles.mime(file.name, input.mime_type);
        String kind = kindFor(input, mime);
        int width = 0, height = 0;
        long durationMs = 0;
        if (input.attributes != null) {
            for (TLRPC.DocumentAttribute attribute : input.attributes) {
                if (attribute.w > 0) width = attribute.w;
                if (attribute.h > 0) height = attribute.h;
                if (attribute.duration > 0) {
                    durationMs = (long) (attribute.duration * 1000);
                }
                if (attribute instanceof TLRPC.TL_documentAttributeSticker) {
                    kind = "sticker";
                }
                if (attribute instanceof TLRPC.TL_documentAttributeCustomEmoji) {
                    kind = "custom_emoji";
                }
                if (attribute.voice) kind = "voice";
                if (attribute.round_message) kind = "video_note";
            }
        }
        final int finalWidth = width;
        final int finalHeight = height;
        final long finalDuration = durationMs;
        final String finalKind = kind;
        String path = FlashFiles.newPath(prefix, file.name, mime);
        FlashFiles.upload(bucket, path, bytes, mime, () -> {
            FlashFiles.forget(file);
            JSONObject media = FlashFiles.mediaJson(bucket, path, mime,
                    finalWidth, finalHeight, finalDuration, bytes.length,
                    file.name, finalKind);
            callback.onMedia(media, finalKind);
        }, () -> callback.onMedia(null, finalKind));
    }

    private static void referenceFallback(String[] ref, String kind,
                                          MediaCallback callback) {
        if (ref == null) { callback.onMedia(null, kind); return; }
        String resolved = kind;
        String mime = ref[2] == null ? "" : ref[2];
        if ("file".equals(kind)) {
            // Kind from the stored mime: GIFs/stickers sent by reference
            // (saved GIFs, recent stickers) keep their original type in
            // the cell and in the dialog preview instead of "file".
            if (mime.startsWith("image/gif")) resolved = "gif";
            else if (mime.contains("tgsticker")) resolved = "sticker";
            else if (mime.startsWith("video/")) resolved = "video";
            else if (mime.startsWith("audio/")) resolved = "audio";
            else if (mime.startsWith("image/")) resolved = "photo";
        }
        JSONObject media = FlashFiles.mediaJson(ref[0], ref[1], ref[2],
                parseInt(ref[4]), parseInt(ref[5]), parseLong(ref[6]),
                parseLong(ref[3]), ref[7], resolved);
        callback.onMedia(media, resolved);
    }

    private static int parseInt(String value) {
        try { return Integer.parseInt(value); } catch (Exception e) { return 0; }
    }

    private static long parseLong(String value) {
        try { return Long.parseLong(value); } catch (Exception e) { return 0; }
    }

    private static String kindFor(TLRPC.InputMedia input, String mime) {
        if (input instanceof TLRPC.TL_inputMediaUploadedPhoto
                || input instanceof TLRPC.TL_inputMediaPhoto) return "photo";
        if (mime == null) return "file";
        if (mime.startsWith("image/gif")) return "gif";
        if (mime.startsWith("image/")) return "photo";
        if (mime.startsWith("video/")) return "video";
        if (mime.startsWith("audio/")) return "audio";
        return "file";
    }

    static void sendMessageFull(TLRPC.InputPeer input, String text,
                                TLRPC.InputReplyTo replyTo,
                                ArrayList<TLRPC.MessageEntity> entities,
                                boolean silent, int scheduleDate,
                                RequestDelegate cb) {
        sendMessageFull(input, text, replyTo, entities, silent,
                scheduleDate, 0, 0, cb);
    }

    static void sendMessageFull(TLRPC.InputPeer input, String text,
                                TLRPC.InputReplyTo replyTo,
                                ArrayList<TLRPC.MessageEntity> entities,
                                boolean silent, int scheduleDate,
                                long randomId, long effect,
                                RequestDelegate cb) {
        resolveChat(input, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                sendToChat(chatUuid, peer, text, "text", new JSONObject(),
                        replyTo, entities, silent, scheduleDate, null,
                        randomId, effect, cb);
            }
            @Override public void onError() { err(cb, 400, "PEER_ID_INVALID"); }
        });
    }

    static void sendToChat(String chatUuid, TLRPC.Peer peer, String text, String kind,
                           JSONObject media, TLRPC.InputReplyTo replyTo,
                           ArrayList<TLRPC.MessageEntity> entities, boolean silent,
                           int scheduleDate, String groupedId, RequestDelegate cb) {
        sendToChat(chatUuid, peer, text, kind, media, replyTo, entities,
                silent, scheduleDate, groupedId, 0, 0, cb);
    }

    static void sendToChat(String chatUuid, TLRPC.Peer peer, String text, String kind,
                           JSONObject media, TLRPC.InputReplyTo replyTo,
                           ArrayList<TLRPC.MessageEntity> entities, boolean silent,
                           int scheduleDate, String groupedId, long randomId,
                           long effect, RequestDelegate cb) {
        try {
            JSONObject mediaJson = media == null ? new JSONObject() : media;
            if (effect != 0) {
                // Message effect (original sendMessage/sendMedia field)
                // was dropped, so the effect never reached other accounts.
                mediaJson = new JSONObject(mediaJson.toString());
                mediaJson.put("effect", effect);
            }
            final JSONObject sentMedia = mediaJson;
            JSONObject args = new JSONObject()
                    .put("p_chat", chatUuid)
                    .put("p_text", text == null ? "" : text)
                    .put("p_kind", kind)
                    .put("p_media", sentMedia)
                    // Idempotency: the original random_id is stable across
                    // retries of the same pending message, and the server
                    // dedups on (chat, sender, client_msg_id). A fresh
                    // UUID per attempt turned every retry into a duplicate
                    // row (and a second dialog preview).
                    .put("p_client_msg_id", randomId != 0
                            ? "r" + randomId
                            : UUID.randomUUID().toString())
                    .put("p_silent", silent);
            if (groupedId != null) args.put("p_grouped_id", groupedId);
            if (replyTo != null) {
                if (replyTo instanceof TLRPC.TL_inputReplyToStory
                        || replyTo.story_id != 0) {
                    String storyId = uuidForInt(replyTo.story_id);
                    if (storyId != null) args.put("p_reply_to_story", storyId);
                } else if (replyTo.reply_to_msg_id != 0) {
                    String replyId = uuidForInt(replyTo.reply_to_msg_id);
                    if (replyId != null) args.put("p_reply_to", replyId);
                }
                if (replyTo.top_msg_id != 0) {
                    String threadId = uuidForInt(replyTo.top_msg_id);
                    if (threadId != null) args.put("p_thread_root", threadId);
                }
            }
            client().rpc("send_message", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject msg = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (msg == null) {
                                err(cb, 500, "FLASH_ERROR");
                                return;
                            }
                            // BotFather replies are inserted by the
                            // server trigger on messages (v42); the old
                            // client-side botfather_handle RPC after send
                            // was the no-reply root cause and is gone.
                            // Entities/poll row are attached after insert.
                            // Killed-app push for other members (server derives
                            // title/body; silent/scheduled messages skip push).
                            if (!silent && scheduleDate == 0) {
                                try { FlashPush.requestMessagePush(msg.optString("id")); }
                                catch (Exception ignored) {}
                            }
                            seenMessageIds.add(msg.optString("id"));
                            attachEntitiesAndPoll(msg, entities, kind, sentMedia, () ->
                                    ensureMembers(chatUuid, () -> {
                                TLRPC.TL_updates updates = new TLRPC.TL_updates();
                                TLRPC.Message message = toMessage(msg, peer);
                                // Original send response maps the pending
                                // local message via updateMessageID
                                // (random_id -> server id). Without it
                                // SendMessagesHelper could not match the
                                // pending sticker/emoji/media bubble: it
                                // stayed in sending state / errored while
                                // the row was already stored server-side.
                                if (randomId != 0) {
                                    TL_update.TL_updateMessageID idUpdate =
                                            new TL_update.TL_updateMessageID();
                                    idUpdate.id = message.id;
                                    idUpdate.random_id = randomId;
                                    updates.updates.add(idUpdate);
                                }
                                if (peer instanceof TLRPC.TL_peerChannel) {
                                    TL_update.TL_updateNewChannelMessage update =
                                            new TL_update.TL_updateNewChannelMessage();
                                    update.message = message;
                                    update.pts = message.id;
                                    update.pts_count = 1;
                                    updates.updates.add(update);
                                } else {
                                    TL_update.TL_updateNewMessage update =
                                            new TL_update.TL_updateNewMessage();
                                    update.message = message;
                                    update.pts = message.id;
                                    update.pts_count = 1;
                                    updates.updates.add(update);
                                }
                                updates.date = message.date;
                                if (selfProfile != null) {
                                    updates.users.add(toUser(selfProfile, true));
                                }
                                // First message to a contact/bot/group/
                                // channel: the response must carry the
                                // peer object itself or the original
                                // send path creates a dialog whose user/
                                // chat it has never seen.
                                if (peer instanceof TLRPC.TL_peerUser) {
                                    String peerUuid = uuidForLong(peer.user_id);
                                    ArrayList<String> ids = new ArrayList<>();
                                    if (peerUuid != null) ids.add(peerUuid);
                                    loadProfiles(ids, users -> {
                                        for (TLRPC.User user : users) {
                                            boolean present = false;
                                            for (TLRPC.User existing
                                                    : updates.users) {
                                                if (existing.id == user.id) {
                                                    present = true;
                                                    break;
                                                }
                                            }
                                            if (!present) updates.users.add(user);
                                        }
                                        ok(cb, updates);
                                    });
                                } else {
                                    ArrayList<String> ids = new ArrayList<>();
                                    ids.add(chatUuid);
                                    loadChats(ids, chats -> {
                                        updates.chats.addAll(chats);
                                        ok(cb, updates);
                                    });
                                }
                                    }));
                        }
                        @Override public void onError(int code, String msg) {
                            err(cb, 403, "CHAT_WRITE_FORBIDDEN");
                        }
                    });
        } catch (Exception e) {
            err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void attachEntitiesAndPoll(JSONObject msg,
                                              ArrayList<TLRPC.MessageEntity> entities,
                                              String kind, JSONObject media,
                                              Runnable done) {
        String messageId = msg.optString("id");
        Runnable pollStep = () -> {
            if (!"poll".equals(kind) || media == null) { done.run(); return; }
            try {
                JSONObject row = new JSONObject()
                        .put("message_id", messageId)
                        .put("chat_id", msg.optString("chat_id"))
                        .put("question", media.optString("question", ""))
                        .put("options", media.optJSONArray("options") == null
                                ? new JSONArray() : media.optJSONArray("options"))
                        .put("is_anonymous", media.optBoolean("is_anonymous", true))
                        .put("allows_multiple", media.optBoolean("allows_multiple", false))
                        .put("is_quiz", media.optBoolean("is_quiz", false));
                if (media.has("correct_option")) {
                    row.put("correct_option", media.optInt("correct_option"));
                }
                if (!media.optString("explanation", "").isEmpty()) {
                    row.put("explanation", media.optString("explanation"));
                }
                long closesAt = media.optLong("close_date", 0);
                if (closesAt <= 0 && media.optInt("close_period", 0) > 0) {
                    closesAt = System.currentTimeMillis() / 1000
                            + media.optInt("close_period");
                }
                if (closesAt > 0) {
                    row.put("closes_at",
                            Instant.ofEpochSecond(closesAt).toString());
                }
                client().insert("polls", row,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject poll = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                if (poll != null) {
                                    try {
                                        JSONObject updatedMedia = FlashSupabaseClient.stripNulls(new JSONObject(
                                                media.toString()));
                                        updatedMedia.put("poll_id", poll.optString("id"));
                                        client().update("messages", "id=eq." + messageId,
                                                new JSONObject().put("media", updatedMedia),
                                                new FlashSupabaseClient.Callback<JSONArray>() {
                                                    @Override public void onSuccess(JSONArray r) { done.run(); }
                                                    @Override public void onError(int c, String m) { done.run(); }
                                                });
                                        return;
                                    } catch (Exception ignored) {}
                                }
                                done.run();
                            }
                            @Override public void onError(int code, String m) { done.run(); }
                        });
            } catch (Exception e) {
                done.run();
            }
        };
        if (entities == null || entities.isEmpty()) {
            pollStep.run();
            return;
        }
        try {
            client().update("messages", "id=eq." + messageId,
                    new JSONObject().put("entities", entitiesJson(entities)),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) { pollStep.run(); }
                        @Override public void onError(int code, String msg) { pollStep.run(); }
                    });
        } catch (Exception e) {
            pollStep.run();
        }
    }


    static void attachPolls(ArrayList<JSONObject> rows,
                            TLRPC.messages_Messages res,
                            TLRPC.Peer peer, Runnable done) {
        ArrayList<String> messageIds = new ArrayList<>();
        Map<Integer, JSONObject> byIntId = new HashMap<>();
        for (JSONObject row : rows) {
            if (row != null && "poll".equals(row.optString("kind"))) {
                messageIds.add(row.optString("id"));
                byIntId.put(messageIdOf(row), row);
            }
        }
        if (messageIds.isEmpty()) { done.run(); return; }
        client().select("polls",
                "message_id=in.(" + String.join(",", messageIds) + ")&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray polls) {
                        ArrayList<String> pollIds = new ArrayList<>();
                        Map<String, JSONObject> pollByMessage = new HashMap<>();
                        for (int i = 0; i < polls.length(); i++) {
                            JSONObject poll = polls.optJSONObject(i);
                            if (poll != null) {
                                pollIds.add(poll.optString("id"));
                                pollByMessage.put(poll.optString("message_id"), poll);
                            }
                        }
                        if (pollIds.isEmpty()) { done.run(); return; }
                        client().select("poll_votes",
                                "poll_id=in.(" + String.join(",", pollIds) + ")&select=*",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray votes) {
                                        applyPollVotes(res, byIntId, pollByMessage, votes);
                                        done.run();
                                    }
                                    @Override public void onError(int code, String msg) {
                                        done.run();
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) { done.run(); }
                });
    }

    private static void applyPollVotes(TLRPC.messages_Messages res,
                                       Map<Integer, JSONObject> byIntId,
                                       Map<String, JSONObject> pollByMessage,
                                       JSONArray votes) {
        String me = client().getUserId();
        for (TLRPC.Message message : res.messages) {
            JSONObject row = byIntId.get(message.id);
            if (row == null) continue;
            JSONObject poll = pollByMessage.get(row.optString("id"));
            if (poll == null) continue;
            try {
                JSONObject media = row.optJSONObject("media");
                if (media == null) media = new JSONObject();
                media.put("poll_id", poll.optString("id"))
                     .put("question", poll.optString("question", ""))
                     .put("options", poll.optJSONArray("options") == null
                             ? new JSONArray() : poll.optJSONArray("options"))
                     .put("is_anonymous", poll.optBoolean("is_anonymous", true))
                     .put("allows_multiple", poll.optBoolean("allows_multiple", false))
                     .put("is_quiz", poll.optBoolean("is_quiz", false))
                     .put("is_closed", poll.optBoolean("is_closed", false));
                if (!poll.isNull("correct_option")) {
                    media.put("correct_option", poll.optInt("correct_option", -1));
                }
                media.put("explanation", poll.optString("explanation", ""));
                JSONArray counts = new JSONArray();
                JSONArray chosen = new JSONArray();
                int optionCount = media.optJSONArray("options") == null
                        ? 0 : media.optJSONArray("options").length();
                int[] countArray = new int[Math.max(1, optionCount)];
                for (int i = 0; i < votes.length(); i++) {
                    JSONObject vote = votes.optJSONObject(i);
                    if (vote == null || !poll.optString("id")
                            .equals(vote.optString("poll_id"))) continue;
                    int option = vote.optInt("option_index", -1);
                    if (option >= 0 && option < countArray.length) countArray[option]++;
                    if (me != null && me.equals(vote.optString("user_id"))) {
                        chosen.put(option);
                    }
                }
                for (int count : countArray) counts.put(count);
                media.put("votes", counts).put("chosen", chosen);
                message.media = pollMedia(row, media);
            } catch (Exception ignored) {}
        }
    }


    private static String pollingSessionId = "";

    /** While the original Enter code screen is showing, poll our server;
     *  when @FlashMessengerVerifyBot verification lands, fill the code into
     *  that same original screen (didReceiveSmsCode is its own auto-fill
     *  path) so it completes sign-in by itself. No invented screen. */
    private static void pollBotVerification(String sessionId, String code, int attempt) {
        if (attempt == 0) {
            if (sessionId.equals(pollingSessionId)) return;
            pollingSessionId = sessionId;
        }
        if (!sessionId.equals(pollingSessionId) || attempt > 150) return;
        try {
            client().rpcAnon("check_phone_verification",
                    new JSONObject().put("p_session", sessionId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject r = rows.length() > 0 ? rows.optJSONObject(0) : null;
                            String status = r == null ? "" : r.optString("status", "");
                            if ("verified".equals(status)) {
                                pollingSessionId = "";
                                FlashGuard.ui("bot-code-notification", () ->
                                        NotificationCenter.getGlobalInstance()
                                                .postNotificationName(
                                                        NotificationCenter.didReceiveSmsCode,
                                                        code));
                            } else if ("pending".equals(status)) {
                                FlashGuard.delayed("poll-bot", 2000,
                                        () -> pollBotVerification(
                                                sessionId, code, attempt + 1));
                            } else {
                                pollingSessionId = "";
                            }
                        }
                        @Override public void onError(int code2, String msg) {
                            FlashGuard.delayed("poll-bot-error", 3000,
                                    () -> pollBotVerification(
                                            sessionId, code, attempt + 1));
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}
