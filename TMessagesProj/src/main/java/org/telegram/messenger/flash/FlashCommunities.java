package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_communities;
import org.telegram.tgnet.tl.TL_update;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Communities behind the ORIGINAL screens only (CommunityCreateActivity,
 * CommunityEditActivity, CommunitySheet, CommunityPendingRequestsActivity,
 * ChatEdit/Profile/Dialogs community rows). No new UI.
 *
 * Root gap fixed here: upstream ships the whole Communities UI and
 * TL_communities, but no TL_communities_* request was handled, so every
 * entry point failed closed (FLASH_ERROR) and linked_community_id /
 * collapsed_in_dialogs / linked_peers were never populated.
 *
 * Server model (migration v45): a community is a chats row of type
 * 'community' (owner/admins/members in chat_members), linked peers /
 * requests / bans / per-user collapsed state in community_* tables,
 * writes through SECURITY DEFINER RPCs that enforce peer ownership,
 * manage_linked_peers, only-admins approval, limits and bans.
 */
final class FlashCommunities {

    private FlashCommunities() {}

    // Per account slot: community/link visibility is viewer-scoped.
    @SuppressWarnings("unchecked")
    private static final Set<String>[] communityIds = new Set[4];
    @SuppressWarnings("unchecked")
    private static final Map<String, String>[] linkedByPeer = new Map[4];
    static {
        for (int i = 0; i < 4; i++) {
            communityIds[i] = ConcurrentHashMap.newKeySet();
            linkedByPeer[i] = new ConcurrentHashMap<>();
        }
    }

    static void clearAccount(int account) {
        int slot = FlashSupabaseClient.clampAccount(account);
        communityIds[slot].clear();
        linkedByPeer[slot].clear();
        lastRefreshAt[slot] = 0;
        refreshing[slot] = false;
    }
    private static final long[] lastRefreshAt = new long[4];
    private static final boolean[] refreshing = new boolean[4];

    static boolean isCommunityId(String chatUuid) {
        return chatUuid != null && communityIds[FlashBridge.currentAccount()].contains(chatUuid);
    }

    /** Called from FlashBridge.toChat/toUser/botUser for every row seen. */
    static void noteRow(JSONObject row) {
        if (row == null) return;
        String id = FlashBridge.cleanText(row.optString("id", null));
        if (id == null) return;
        if ("community".equals(row.optString("type", ""))) {
            communityIds[FlashBridge.currentAccount()].add(id);
        }
        String linked = FlashBridge.cleanText(
                row.optString("_linked_community_id", null));
        if (linked != null) {
            linkedByPeer[FlashBridge.currentAccount()].put(id, linked);
            communityIds[FlashBridge.currentAccount()].add(linked);
        }
    }

    static long linkedCommunityLong(JSONObject row) {
        if (row == null) return 0;
        String linked = FlashBridge.cleanText(
                row.optString("_linked_community_id", null));
        if (linked == null) {
            String id = FlashBridge.cleanText(row.optString("id", null));
            linked = id == null ? null : linkedByPeer[FlashBridge.currentAccount()].get(id);
        }
        return linked == null ? 0 : FlashBridge.longId(linked);
    }

    // ---------- dispatch ----------

    static boolean handle(TLObject request, RequestDelegate cb) {
        if (request instanceof TL_communities.TL_communities_create) {
            TL_communities.TL_communities_create req =
                    (TL_communities.TL_communities_create) request;
            create(req, cb);
            return true;
        }
        if (request instanceof TL_communities.TL_communities_togglePeerLink) {
            TL_communities.TL_communities_togglePeerLink req =
                    (TL_communities.TL_communities_togglePeerLink) request;
            togglePeerLink(req, cb);
            return true;
        }
        if (request instanceof TL_communities.TL_communities_getJoinedCommunities) {
            joined(cb);
            return true;
        }
        if (request instanceof TL_communities
                .TL_communities_toggleCommunityCollapsedInDialogs) {
            TL_communities.TL_communities_toggleCommunityCollapsedInDialogs req =
                    (TL_communities
                            .TL_communities_toggleCommunityCollapsedInDialogs)
                            request;
            toggleCollapsed(req, cb);
            return true;
        }
        if (request instanceof TL_communities.TL_communities_getPeerLinkRequests) {
            TL_communities.TL_communities_getPeerLinkRequests req =
                    (TL_communities.TL_communities_getPeerLinkRequests) request;
            peerRequests(req, cb);
            return true;
        }
        if (request instanceof TL_communities
                .TL_communities_togglePeerLinkRequestApproval) {
            TL_communities.TL_communities_togglePeerLinkRequestApproval req =
                    (TL_communities
                            .TL_communities_togglePeerLinkRequestApproval)
                            request;
            resolveRequest(req, cb);
            return true;
        }
        if (request instanceof TL_communities
                .TL_communities_toggleAllPeerLinkRequestApproval) {
            TL_communities.TL_communities_toggleAllPeerLinkRequestApproval req =
                    (TL_communities
                            .TL_communities_toggleAllPeerLinkRequestApproval)
                            request;
            resolveAll(req, cb);
            return true;
        }
        if (request instanceof TL_communities.TL_communities_toggleParticipantBanned) {
            TL_communities.TL_communities_toggleParticipantBanned req =
                    (TL_communities.TL_communities_toggleParticipantBanned)
                            request;
            toggleBan(req, cb);
            return true;
        }
        if (request instanceof TL_communities.TL_communities_getParticipantJoinedChats) {
            TL_communities.TL_communities_getParticipantJoinedChats req =
                    (TL_communities.TL_communities_getParticipantJoinedChats)
                            request;
            participantJoined(req, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_migrateChat) {
            migrateChat(((TLRPC.TL_messages_migrateChat) request).chat_id, cb);
            return true;
        }
        // Community full info must be TL_communityFull with linked_peers;
        // the generic channel full would leave the sheet empty. Cache is
        // populated from dialogs/state/search; a cold miss still lands in
        // FlashChats.getFullChat, which delegates back here by row type.
        if (request instanceof TLRPC.TL_channels_getFullChannel) {
            TLRPC.InputChannel channel =
                    ((TLRPC.TL_channels_getFullChannel) request).channel;
            String chatId = channel == null ? null
                    : FlashBridge.uuidForLong(channel.channel_id);
            if (isCommunityId(chatId)) {
                fullChat(chatId, cb);
                return true;
            }
        }
        if (request instanceof TLRPC.TL_channels_deleteChannel) {
            TLRPC.InputChannel channel =
                    ((TLRPC.TL_channels_deleteChannel) request).channel;
            String chatId = channel == null ? null
                    : FlashBridge.uuidForLong(channel.channel_id);
            if (isCommunityId(chatId)) {
                deleteCommunity(chatId, cb);
                return true;
            }
        }
        if (request instanceof TLRPC.TL_channels_leaveChannel) {
            TLRPC.InputChannel channel =
                    ((TLRPC.TL_channels_leaveChannel) request).channel;
            String chatId = channel == null ? null
                    : FlashBridge.uuidForLong(channel.channel_id);
            if (isCommunityId(chatId)) {
                leaveCommunity(chatId, cb);
                return true;
            }
        }
        return false;
    }

    // ---------- helpers ----------

    private interface JsonCallback { void onJson(JSONObject json); }

    private static void rpc(String fn, JSONObject args, RequestDelegate cb,
                            JsonCallback done) {
        try {
            FlashBridge.client().rpc(fn, args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject json = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            done.onJson(json == null
                                    ? new JSONObject() : json);
                        }
                        @Override public void onError(int code, String msg) {
                            error(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    /** Server exceptions carry the original TL error text. */
    static void error(RequestDelegate cb, int code, String msg) {
        String m = msg == null ? "" : msg;
        String[] known = {"CHANNEL_ALREADY_LINKED", "CHANNELS_TOO_MUCH",
                "COMMUNITY_REQUEST_CREATED", "CHAT_ADMIN_REQUIRED",
                "USER_BANNED_IN_CHANNEL", "CHANNEL_INVALID",
                "CHANNEL_PRIVATE", "PEER_ID_INVALID", "CHAT_ID_INVALID",
                "CHAT_TITLE_EMPTY", "FEATURE_DISABLED",
                "AUTH_KEY_UNREGISTERED", "USER_NOT_PARTICIPANT"};
        for (String text : known) {
            if (m.contains(text)) {
                FlashBridge.err(cb, "CHANNELS_TOO_MUCH".equals(text)
                        ? 400 : 403, text);
                return;
            }
        }
        // Pre-v45 server: the RPC does not exist yet. Honest error, the
        // original screen keeps its retry; never a fake success.
        FlashBridge.err(cb, code == 401 ? 401 : 500, "FLASH_ERROR");
    }

    private static String channelUuid(TLRPC.InputChannel channel) {
        return channel == null ? null
                : FlashBridge.uuidForLong(channel.channel_id);
    }

    /**
     * Resolve an InputPeer to (kind, uuid). A user peer is a bot when the
     * bots table has that id (original linked user peers are bots), else
     * a plain user peer. The server re-checks ownership either way.
     */
    private interface PeerCallback { void onPeer(String kind, String uuid); }

    private static void resolvePeer(TLRPC.InputPeer input,
                                    PeerCallback callback) {
        if (input == null) { callback.onPeer(null, null); return; }
        if (input.chat_id != 0) {
            callback.onPeer("chat", FlashBridge.uuidForLong(input.chat_id));
            return;
        }
        if (input.channel_id != 0) {
            callback.onPeer("chat",
                    FlashBridge.uuidForLong(input.channel_id));
            return;
        }
        if (input instanceof TLRPC.TL_inputPeerSelf) {
            callback.onPeer("user", FlashBridge.client().getUserId());
            return;
        }
        final String uuid = FlashBridge.uuidForLong(input.user_id);
        if (uuid == null) { callback.onPeer(null, null); return; }
        if (FlashBridge.botUsernameForLong(input.user_id) != null) {
            callback.onPeer("bot", uuid);
            return;
        }
        FlashBridge.client().select("bots",
                "id=eq." + uuid + "&select=id,username",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject bot = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (bot != null) {
                            FlashBridge.rememberBot(uuid,
                                    bot.optString("username", ""));
                            callback.onPeer("bot", uuid);
                        } else {
                            callback.onPeer("user", uuid);
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onPeer("user", uuid);
                    }
                });
    }

    private static TLRPC.Peer peerOf(String kind, String uuid) {
        if ("chat".equals(kind)) {
            // Linked chats are megagroups/channels/forums (basic groups
            // are converted first by the original flow): peerChannel.
            TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
            peer.channel_id = FlashBridge.longId(uuid);
            return peer;
        }
        TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
        peer.user_id = FlashBridge.longId(uuid);
        return peer;
    }

    private static void addChats(TLRPC.TL_updates res, JSONArray rows) {
        if (rows == null) return;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            int count = row.optInt("_participants_count", 0);
            res.chats.add(FlashBridge.toChat(row, count));
        }
    }

    private static void addBots(TLRPC.TL_updates res, JSONArray rows) {
        if (rows == null) return;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null) res.users.add(FlashBridge.botUser(row));
        }
    }

    private static void addUsers(TLRPC.TL_updates res, JSONArray rows) {
        if (rows == null) return;
        String me = FlashBridge.client().getUserId();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null) {
                res.users.add(FlashBridge.toUser(row,
                        me != null && me.equals(row.optString("id"))));
            }
        }
    }

    // ---------- create / link / unlink ----------

    private static void create(TL_communities.TL_communities_create req,
                               RequestDelegate cb) {
        resolvePeer(req.peer, (kind, uuid) -> {
            if (kind == null || uuid == null) {
                FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                return;
            }
            try {
                JSONObject args = new JSONObject()
                        .put("p_title", req.title == null ? "" : req.title)
                        .put("p_about", req.about == null ? "" : req.about)
                        .put("p_peer_kind", kind)
                        .put("p_peer", uuid)
                        .put("p_hidden", req.hidden);
                rpc("community_create", args, cb, json -> {
                    JSONObject community = json.optJSONObject("community");
                    TLRPC.TL_updates res = new TLRPC.TL_updates();
                    res.date = (int) (System.currentTimeMillis() / 1000);
                    if (community != null) {
                        communityIds[FlashBridge.currentAccount()].add(community.optString("id"));
                        linkedByPeer[FlashBridge.currentAccount()].put(uuid, community.optString("id"));
                        TLRPC.Chat chat = FlashBridge.toChat(community, 1);
                        res.chats.add(chat);
                        TL_update.TL_updateChannel update =
                                new TL_update.TL_updateChannel();
                        update.channel_id = chat.id;
                        res.updates.add(update);
                    }
                    FlashBridge.ok(cb, res);
                    refresh(true);
                    FlashBridge.loadDialogs(null);
                });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static void togglePeerLink(
            TL_communities.TL_communities_togglePeerLink req,
            RequestDelegate cb) {
        final String communityId = channelUuid(req.community);
        if (communityId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        resolvePeer(req.peer, (kind, uuid) -> {
            if (kind == null || uuid == null) {
                FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                return;
            }
            try {
                JSONObject args = new JSONObject()
                        .put("p_community", communityId)
                        .put("p_peer_kind", kind)
                        .put("p_peer", uuid)
                        .put("p_visible", req.visible)
                        .put("p_hidden", req.hidden)
                        .put("p_deleted", req.deleted);
                rpc("community_toggle_peer_link", args, cb, json -> {
                    String status = json.optString("status", "");
                    if ("pending".equals(status)) {
                        // Original protocol: a created request is this
                        // exact error; CommunityUtils turns it into the
                        // pending toast, not a failure banner.
                        FlashBridge.err(cb, 400, "COMMUNITY_REQUEST_CREATED");
                    } else {
                        if ("linked".equals(status)) {
                            linkedByPeer[FlashBridge.currentAccount()].put(uuid, communityId);
                        } else if ("unlinked".equals(status)) {
                            linkedByPeer[FlashBridge.currentAccount()].remove(uuid);
                        }
                        FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                    }
                    refresh(true);
                    FlashBridge.loadDialogs(null);
                });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static void joined(RequestDelegate cb) {
        try {
            FlashBridge.client().rpc("community_joined", new JSONObject(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            TLRPC.TL_messages_chats res =
                                    new TLRPC.TL_messages_chats();
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row == null) continue;
                                res.chats.add(FlashBridge.toChat(row,
                                        row.optInt("_participants_count", 0)));
                            }
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            error(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void toggleCollapsed(
            TL_communities.TL_communities_toggleCommunityCollapsedInDialogs req,
            RequestDelegate cb) {
        String communityId = channelUuid(req.community);
        if (communityId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_community", communityId)
                    .put("p_collapsed", req.collapsed);
            rpc("community_toggle_collapsed", args, cb, json -> {
                TLRPC.TL_updates res = new TLRPC.TL_updates();
                res.date = (int) (System.currentTimeMillis() / 1000);
                FlashBridge.ok(cb, res);
                FlashBridge.loadDialogs(null);
            });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    // ---------- pending requests ----------

    private static void peerRequests(
            TL_communities.TL_communities_getPeerLinkRequests req,
            RequestDelegate cb) {
        String communityId = channelUuid(req.community);
        if (communityId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_community", communityId)
                    .put("p_offset", req.offset == null ? "" : req.offset)
                    .put("p_limit", req.limit <= 0 ? 100 : req.limit);
            rpc("community_peer_requests", args, cb, json -> {
                TL_communities.PeerLinkRequests res =
                        new TL_communities.PeerLinkRequests();
                res.total_count = json.optInt("total_count", 0);
                String next = FlashBridge.cleanText(
                        json.optString("next_offset", null));
                res.next_offset = next;
                JSONArray rows = json.optJSONArray("requests");
                Set<Long> seenChats = new HashSet<>();
                Set<Long> seenUsers = new HashSet<>();
                if (rows != null) {
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row == null) continue;
                        String kind = row.has("peer_chat_id")
                                && !row.isNull("peer_chat_id") ? "chat"
                                : row.has("peer_bot_id")
                                && !row.isNull("peer_bot_id") ? "bot" : "user";
                        String peerUuid = row.optString(
                                "peer_" + kind + "_id", "");
                        TL_communities.CommunityPeerRequest request =
                                new TL_communities.CommunityPeerRequest();
                        request.visible = row.optBoolean("visible", true);
                        request.peer = peerOf(kind, peerUuid);
                        request.requested_by = FlashBridge.longId(
                                row.optString("requested_by", ""));
                        request.date = (int) FlashBridge.epochSeconds(
                                row.optString("created_at", null));
                        res.requests.add(request);
                        JSONObject peerChat = row.optJSONObject("peer_chat");
                        if (peerChat != null) {
                            TLRPC.Chat chat = FlashBridge.toChat(peerChat,
                                    peerChat.optInt(
                                            "_participants_count", 0));
                            if (seenChats.add(chat.id)) res.chats.add(chat);
                        }
                        JSONObject peerBot = row.optJSONObject("peer_bot");
                        if (peerBot != null) {
                            TLRPC.TL_user bot =
                                    FlashBridge.botUser(peerBot);
                            if (seenUsers.add(bot.id)) res.users.add(bot);
                        }
                        JSONObject requester = row.optJSONObject("requester");
                        if (requester != null) {
                            TLRPC.TL_user user =
                                    FlashBridge.toUser(requester, false);
                            if (seenUsers.add(user.id)) res.users.add(user);
                        }
                        JSONObject peerUser = row.optJSONObject("peer_user");
                        if (peerUser != null
                                && "user".equals(kind)) {
                            TLRPC.TL_user user =
                                    FlashBridge.toUser(peerUser, false);
                            if (seenUsers.add(user.id)) res.users.add(user);
                        }
                    }
                }
                FlashBridge.ok(cb, res);
            });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void resolveRequest(
            TL_communities.TL_communities_togglePeerLinkRequestApproval req,
            RequestDelegate cb) {
        final String communityId = channelUuid(req.community);
        if (communityId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        resolvePeer(req.peer, (kind, uuid) -> {
            if (kind == null || uuid == null) {
                FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                return;
            }
            try {
                JSONObject args = new JSONObject()
                        .put("p_community", communityId)
                        .put("p_peer_kind", kind)
                        .put("p_peer", uuid)
                        .put("p_reject", req.reject);
                rpc("community_resolve_request", args, cb, json -> {
                    FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                    refresh(true);
                    FlashBridge.loadDialogs(null);
                });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static void resolveAll(
            TL_communities.TL_communities_toggleAllPeerLinkRequestApproval req,
            RequestDelegate cb) {
        String communityId = channelUuid(req.community);
        if (communityId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_community", communityId)
                    .put("p_reject", req.reject);
            rpc("community_resolve_all_requests", args, cb, json -> {
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                refresh(true);
                FlashBridge.loadDialogs(null);
            });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    // ---------- ban / participant joined ----------

    private static void toggleBan(
            TL_communities.TL_communities_toggleParticipantBanned req,
            RequestDelegate cb) {
        final String communityId = channelUuid(req.community);
        if (communityId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        FlashBridge.peerIds(req.participant, (authorId, chatId, peer) -> {
            if (authorId == null) {
                FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                return;
            }
            try {
                JSONObject args = new JSONObject()
                        .put("p_community", communityId)
                        .put("p_user", authorId)
                        .put("p_unban", req.unban);
                rpc("community_toggle_ban", args, cb, json -> {
                    FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                    refresh(true);
                    FlashBridge.loadDialogs(null);
                });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static void participantJoined(
            TL_communities.TL_communities_getParticipantJoinedChats req,
            RequestDelegate cb) {
        final String communityId = channelUuid(req.community);
        if (communityId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        FlashBridge.peerIds(req.participant, (authorId, chatId, peer) -> {
            if (authorId == null) {
                FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                return;
            }
            try {
                JSONObject args = new JSONObject()
                        .put("p_community", communityId)
                        .put("p_user", authorId);
                rpc("community_participant_joined", args, cb, json -> {
                    TL_communities.ParticipantJoinedChats res =
                            new TL_communities.ParticipantJoinedChats();
                    JSONArray creator = json.optJSONArray("creator_chat_ids");
                    if (creator != null) {
                        for (int i = 0; i < creator.length(); i++) {
                            res.creator_chat_ids.add(FlashBridge.longId(
                                    creator.optString(i, "")));
                        }
                    }
                    JSONArray joinedIds = json.optJSONArray("joined_chat_ids");
                    if (joinedIds != null) {
                        for (int i = 0; i < joinedIds.length(); i++) {
                            res.joined_chat_ids.add(FlashBridge.longId(
                                    joinedIds.optString(i, "")));
                        }
                    }
                    JSONArray chats = json.optJSONArray("chats");
                    if (chats != null) {
                        for (int i = 0; i < chats.length(); i++) {
                            JSONObject row = chats.optJSONObject(i);
                            if (row != null) {
                                res.chats.add(FlashBridge.toChat(row,
                                        row.optInt(
                                                "_participants_count", 0)));
                            }
                        }
                    }
                    JSONArray users = json.optJSONArray("users");
                    String me = FlashBridge.client().getUserId();
                    if (users != null) {
                        for (int i = 0; i < users.length(); i++) {
                            JSONObject row = users.optJSONObject(i);
                            if (row != null) {
                                res.users.add(FlashBridge.toUser(row,
                                        me != null && me.equals(
                                                row.optString("id"))));
                            }
                        }
                    }
                    FlashBridge.ok(cb, res);
                });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    // ---------- full info ----------

    static void fullChat(String communityId, RequestDelegate cb) {
        if (communityId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_community", communityId);
            rpc("community_full", args, cb, json -> {
                JSONObject community = json.optJSONObject("community");
                if (community == null) {
                    FlashBridge.err(cb, 400, "CHANNEL_INVALID");
                    return;
                }
                TLRPC.TL_messages_chatFull res =
                        new TLRPC.TL_messages_chatFull();
                TLRPC.TL_communityFull full = new TLRPC.TL_communityFull();
                full.id = FlashBridge.longId(communityId);
                String about = FlashBridge.cleanText(
                        community.optString("description", null));
                full.about = FlashBridge.scamAbout(
                        community.optBoolean("is_scam", false),
                        community.optBoolean("is_fake", false),
                        about == null ? "" : about);
                String avatar = FlashBridge.cleanText(
                        community.optString("avatar_url", null));
                full.chat_photo = avatar == null
                        ? new TLRPC.TL_photoEmpty()
                        : FlashFiles.photo(FlashFiles.mediaJson("avatars",
                                FlashFiles.avatarPath(avatar), "image/jpeg",
                                640, 640, 0, 0, "avatar.jpg", "photo"));
                if (full.chat_photo == null) {
                    full.chat_photo = new TLRPC.TL_photoEmpty();
                }
                full.notify_settings = new TLRPC.TL_peerNotifySettings();
                full.participants_count =
                        community.optInt("_participants_count", 0);
                full.admins_count = community.optInt("_admins_count", 0);
                full.kicked_count = community.optInt("_kicked_count", 0);
                full.requests_pending =
                        community.optInt("_requests_pending", 0);
                // TL_communityFull wire flags: 0 requests_pending,
                // 1 admins_count, 2 kicked_count, 3 notify_settings.
                full.flags |= 1;
                full.flags |= 1 << 1;
                full.flags |= 1 << 2;
                JSONArray links = json.optJSONArray("links");
                if (links != null) {
                    for (int i = 0; i < links.length(); i++) {
                        JSONObject link = links.optJSONObject(i);
                        if (link == null) continue;
                        TL_communities.CommunityPeer peer =
                                new TL_communities.CommunityPeer();
                        peer.visible = link.optBoolean("visible", true);
                        peer.can_view_history =
                                link.optBoolean("can_view_history", false);
                        // CommunityPeer wire: FLAG_0 = visible present,
                        // FLAG_2 = can_view_history. Hidden is
                        // FLAG_0 set with visible=false (ChatObject
                        // .isCommunityPeerHidden).
                        peer.flags |= 1;
                        peer.peer = peerOf(link.optString("peer_kind", ""),
                                link.optString("peer_id", ""));
                        full.linked_peers.add(peer);
                    }
                }
                res.full_chat = full;
                if (json.optBoolean("forbidden", false)) {
                    TLRPC.TL_communityForbidden forbidden =
                            new TLRPC.TL_communityForbidden();
                    forbidden.id = full.id;
                    forbidden.title = community.optString("title", "");
                    forbidden.access_hash = full.id;
                    forbidden.flags |= 1 << 13;
                    res.chats.add(forbidden);
                } else {
                    res.chats.add(FlashBridge.toChat(community,
                            full.participants_count));
                }
                TLRPC.TL_updates holder = new TLRPC.TL_updates();
                addChats(holder, json.optJSONArray("peer_chats"));
                addBots(holder, json.optJSONArray("peer_bots"));
                addUsers(holder, json.optJSONArray("peer_users"));
                addUsers(holder, json.optJSONArray("member_users"));
                res.chats.addAll(holder.chats);
                Set<Long> seenUsers = new HashSet<>();
                for (TLRPC.User user : holder.users) {
                    if (seenUsers.add(user.id)) res.users.add(user);
                }
                FlashBridge.ok(cb, res);
            });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    // ---------- convert / leave / delete ----------

    private static void migrateChat(long chatLongId, RequestDelegate cb) {
        String chatId = FlashBridge.uuidForLong(chatLongId);
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId);
            rpc("community_convert_group", args, cb, json -> {
                JSONObject row = json.optJSONObject("chat");
                if (row == null) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                    return;
                }
                // Same uuid converts in place; upstream expects the old
                // basic chat (with migrated_to) plus the new megagroup.
                TLRPC.TL_updates res = new TLRPC.TL_updates();
                res.date = (int) (System.currentTimeMillis() / 1000);
                TLRPC.TL_chat old = new TLRPC.TL_chat();
                old.id = chatLongId;
                old.title = row.optString("title", "");
                old.photo = FlashFiles.chatPhoto(
                        row.optString("avatar_url", null), chatId);
                if (old.photo == null) {
                    old.photo = new TLRPC.TL_chatPhotoEmpty();
                }
                old.date = (int) FlashBridge.epochSeconds(
                        row.optString("created_at", null));
                TLRPC.TL_inputChannel migrated =
                        new TLRPC.TL_inputChannel();
                migrated.channel_id = chatLongId;
                migrated.access_hash = chatLongId;
                old.migrated_to = migrated;
                old.flags |= 1 << 6; // migrated_to present
                res.chats.add(old);
                res.chats.add(FlashBridge.toChat(row, 0));
                FlashBridge.ok(cb, res);
                FlashBridge.loadDialogs(null);
            });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void leaveCommunity(String communityId,
                                       RequestDelegate cb) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_community", communityId);
            rpc("community_leave", args, cb, json -> {
                FlashBridge.ok(cb, new TLRPC.TL_updates());
                refresh(true);
                FlashBridge.loadDialogs(null);
            });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void deleteCommunity(String communityId,
                                        RequestDelegate cb) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_community", communityId);
            rpc("community_delete", args, cb, json -> {
                communityIds[FlashBridge.currentAccount()].remove(communityId);
                FlashBridge.ok(cb, new TLRPC.TL_updates());
                refresh(true);
                FlashBridge.loadDialogs(null);
            });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    // ---------- state refresh (dialogs / profile / search / realtime) ----------

    /**
     * Pull community_state and push the community + linked peer objects
     * into the original controller, so linked_community_id, the sheet,
     * profile arrow and collapsed grouping are true for a second account
     * without opening anything first. Throttled; realtime forces it.
     */
    static void refresh(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastRefreshAt[FlashBridge.currentAccount()] < 15000) return;
        if (refreshing[FlashBridge.currentAccount()] || !FlashBridge.client().isLoggedIn()) return;
        refreshing[FlashBridge.currentAccount()] = true;
        lastRefreshAt[FlashBridge.currentAccount()] = now;
        try {
            FlashBridge.client().rpc("community_state", new JSONObject(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            refreshing[FlashBridge.currentAccount()] = false;
                            JSONObject json = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (json == null) return;
                            TLRPC.TL_updates res = new TLRPC.TL_updates();
                            res.date = (int) (System.currentTimeMillis()
                                    / 1000);
                            addChats(res, json.optJSONArray("communities"));
                            addChats(res, json.optJSONArray("peer_chats"));
                            addBots(res, json.optJSONArray("peer_bots"));
                            addUsers(res, json.optJSONArray("peer_users"));
                            JSONArray links = json.optJSONArray("links");
                            if (links != null) {
                                for (int i = 0; i < links.length(); i++) {
                                    JSONObject link =
                                            links.optJSONObject(i);
                                    if (link == null) continue;
                                    linkedByPeer[FlashBridge.currentAccount()].put(
                                            link.optString("peer_id", ""),
                                            link.optString(
                                                    "community_id", ""));
                                }
                            }
                            if (!res.chats.isEmpty()
                                    || !res.users.isEmpty()) {
                                FlashBridge.pushUpdates(res);
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            refreshing[FlashBridge.currentAccount()] = false;
                            // Pre-v45 server: communities simply do not
                            // exist yet; dialogs keep working.
                        }
                    });
        } catch (Exception e) {
            refreshing[FlashBridge.currentAccount()] = false;
        }
    }

    /**
     * Search: communities the caller can view (participant, or a visible
     * public linked peer for a second account) matched by title, in the
     * original contacts-found shape. Member communities already arrive
     * via searchMyChats and are de-duplicated by seenChatIds.
     */
    static void search(String q, Set<String> seenChatIds,
                       TLRPC.TL_contacts_found res, RequestDelegate cb) {
        try {
            FlashBridge.client().rpc("community_state", new JSONObject(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject json = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            JSONArray communities = json == null ? null
                                    : json.optJSONArray("communities");
                            String needle = q == null ? ""
                                    : q.toLowerCase();
                            if (communities != null) {
                                for (int i = 0; i < communities.length();
                                     i++) {
                                    JSONObject row =
                                            communities.optJSONObject(i);
                                    if (row == null) continue;
                                    String id = row.optString("id", "");
                                    if (id.isEmpty()
                                            || seenChatIds.contains(id)) {
                                        continue;
                                    }
                                    String title = row.optString(
                                            "title", "").toLowerCase();
                                    if (!title.contains(needle)) continue;
                                    seenChatIds.add(id);
                                    res.chats.add(FlashBridge.toChat(row,
                                            row.optInt(
                                                    "_participants_count",
                                                    0)));
                                    TLRPC.TL_peerChannel peer =
                                            new TLRPC.TL_peerChannel();
                                    peer.channel_id =
                                            FlashBridge.longId(id);
                                    res.results.add(peer);
                                }
                            }
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            // Pre-v45: search keeps working without
                            // communities.
                            FlashBridge.ok(cb, res);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.ok(cb, res);
        }
    }

    static void realtime(String table) {
        if (table != null && table.startsWith("community_")) {
            refresh(true);
            FlashBridge.loadDialogs(null);
        }
    }
}

