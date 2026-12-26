package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.tgnet.tl.TL_stats;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Original-screen handlers for chats/groups/channels/contacts/search/media/
 * stickers/emoji. No new UI.
 */
final class FlashChats {

    private FlashChats() {}

    static boolean handle(int account, TLObject request, RequestDelegate cb) {
        if (request instanceof TLRPC.TL_messages_getFullChat) {
            long chatId = ((TLRPC.TL_messages_getFullChat) request).chat_id;
            getFullChat(FlashBridge.uuidForLong(chatId), false, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_getFullChannel) {
            TLRPC.InputChannel channel =
                    ((TLRPC.TL_channels_getFullChannel) request).channel;
            getFullChat(channel == null ? null
                    : FlashBridge.uuidForLong(channel.channel_id), true, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_getParticipants) {
            TLRPC.TL_channels_getParticipants req =
                    (TLRPC.TL_channels_getParticipants) request;
            getParticipants(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id),
                    req.filter, req.offset, req.limit, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_getParticipant) {
            TLRPC.TL_channels_getParticipant req =
                    (TLRPC.TL_channels_getParticipant) request;
            getParticipant(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id),
                    req.participant, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_editChatParticipantRank) {
            TLRPC.TL_messages_editChatParticipantRank req =
                    (TLRPC.TL_messages_editChatParticipantRank) request;
            editParticipantRank(req.peer, req.participant, req.rank, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getCommonChats) {
            commonChats(((TLRPC.TL_messages_getCommonChats) request).user_id, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_joinChannel) {
            TLRPC.TL_channels_joinChannel req =
                    (TLRPC.TL_channels_joinChannel) request;
            // for_news: "Add to News" joins straight into News without
            // a Chats dialog (original channel membership flow).
            joinChannel(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id),
                    req.for_news, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_leaveChannel) {
            TLRPC.InputChannel channel =
                    ((TLRPC.TL_channels_leaveChannel) request).channel;
            leaveChat(channel == null ? null
                    : FlashBridge.uuidForLong(channel.channel_id), cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_addChatUser) {
            TLRPC.TL_messages_addChatUser req = (TLRPC.TL_messages_addChatUser) request;
            addMember(FlashBridge.uuidForLong(req.chat_id), req.user_id, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_inviteToChannel) {
            TLRPC.TL_channels_inviteToChannel req =
                    (TLRPC.TL_channels_inviteToChannel) request;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            if (req.users == null || req.users.isEmpty()) {
                TLRPC.TL_messages_invitedUsers res =
                        new TLRPC.TL_messages_invitedUsers();
                res.updates = new TLRPC.TL_updates();
                FlashBridge.ok(cb, res);
                return true;
            }
            final int[] remaining = {req.users.size()};
            for (TLRPC.InputUser user : req.users) {
                addMemberRow(chatId, user, cb, () -> {
                    if (--remaining[0] == 0) {
                        TLRPC.TL_messages_invitedUsers res =
                                new TLRPC.TL_messages_invitedUsers();
                        res.updates = new TLRPC.TL_updates();
                        FlashBridge.ok(cb, res);
                        FlashBridge.loadDialogs(null);
                    }
                });
            }
            return true;
        }
        if (request instanceof TLRPC.TL_messages_deleteChatUser) {
            TLRPC.TL_messages_deleteChatUser req =
                    (TLRPC.TL_messages_deleteChatUser) request;
            removeMember(FlashBridge.uuidForLong(req.chat_id), req.user_id, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_editAdmin) {
            TLRPC.TL_channels_editAdmin req = (TLRPC.TL_channels_editAdmin) request;
            editAdmin(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id),
                    req.user_id, req.admin_rights, req.rank, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_editBanned) {
            TLRPC.TL_channels_editBanned req = (TLRPC.TL_channels_editBanned) request;
            editBanned(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id),
                    req.participant, req.banned_rights, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_editChatTitle) {
            TLRPC.TL_messages_editChatTitle req =
                    (TLRPC.TL_messages_editChatTitle) request;
            editChat(FlashBridge.uuidForLong(req.chat_id),
                    patch("title", req.title), cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_editTitle) {
            TLRPC.TL_channels_editTitle req = (TLRPC.TL_channels_editTitle) request;
            editChat(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id),
                    patch("title", req.title), cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_editChatAbout) {
            TLRPC.TL_messages_editChatAbout req =
                    (TLRPC.TL_messages_editChatAbout) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    editChat(chatId, patch("description", req.about), cb, true));
            return true;
        }
        if (request instanceof TLRPC.TL_channels_editPhoto) {
            TLRPC.TL_channels_editPhoto req = (TLRPC.TL_channels_editPhoto) request;
            editChatPhoto(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id), req.photo, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_editChatPhoto) {
            TLRPC.TL_messages_editChatPhoto req =
                    (TLRPC.TL_messages_editChatPhoto) request;
            editChatPhoto(FlashBridge.uuidForLong(req.chat_id), req.photo, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_checkUsername) {
            TLRPC.TL_channels_checkUsername req =
                    (TLRPC.TL_channels_checkUsername) request;
            FlashExtraCheckUsername(req.username, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_updateUsername) {
            TLRPC.TL_channels_updateUsername req =
                    (TLRPC.TL_channels_updateUsername) request;
            String name = req.username == null ? ""
                    : req.username.trim().toLowerCase();
            try {
                JSONObject patch = new JSONObject().put("username",
                        name.isEmpty() ? JSONObject.NULL : name);
                editChat(req.channel == null ? null
                        : FlashBridge.uuidForLong(req.channel.channel_id),
                        patch, cb, true);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLRPC.TL_channels_toggleSlowMode) {
            TLRPC.TL_channels_toggleSlowMode req =
                    (TLRPC.TL_channels_toggleSlowMode) request;
            try {
                editChat(req.channel == null ? null
                        : FlashBridge.uuidForLong(req.channel.channel_id),
                        new JSONObject().put("slow_mode_seconds", req.seconds),
                        cb, false);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLRPC.TL_channels_toggleJoinToSend) {
            TLRPC.TL_channels_toggleJoinToSend req =
                    (TLRPC.TL_channels_toggleJoinToSend) request;
            try {
                editChat(req.channel == null ? null
                        : FlashBridge.uuidForLong(req.channel.channel_id),
                        new JSONObject().put("join_to_send", req.enabled), cb, false);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLRPC.TL_channels_toggleJoinRequest) {
            TLRPC.TL_channels_toggleJoinRequest req =
                    (TLRPC.TL_channels_toggleJoinRequest) request;
            try {
                editChat(req.channel == null ? null
                        : FlashBridge.uuidForLong(req.channel.channel_id),
                        new JSONObject().put("join_request", req.enabled), cb, false);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLRPC.TL_messages_editChatDefaultBannedRights) {
            TLRPC.TL_messages_editChatDefaultBannedRights req =
                    (TLRPC.TL_messages_editChatDefaultBannedRights) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    editChat(chatId, patchJson("permissions",
                            FlashBridge.jsonFromBannedRights(req.banned_rights)),
                            cb, false));
            return true;
        }
        if (request instanceof TLRPC.TL_channels_toggleSignatures) {
            TLRPC.TL_channels_toggleSignatures req =
                    (TLRPC.TL_channels_toggleSignatures) request;
            try {
                editChat(req.channel == null ? null
                        : FlashBridge.uuidForLong(req.channel.channel_id),
                        new JSONObject().put("signatures",
                                req.signatures_enabled)
                                .put("signature_profiles",
                                        req.profiles_enabled),
                        cb, false);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLRPC.TL_channels_togglePreHistoryHidden) {
            TLRPC.TL_channels_togglePreHistoryHidden req =
                    (TLRPC.TL_channels_togglePreHistoryHidden) request;
            try {
                editChat(req.channel == null ? null
                        : FlashBridge.uuidForLong(req.channel.channel_id),
                        new JSONObject().put("history_hidden", req.enabled),
                        cb, false);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLRPC.TL_channels_setDiscussionGroup) {
            TLRPC.TL_channels_setDiscussionGroup req =
                    (TLRPC.TL_channels_setDiscussionGroup) request;
            String broadcastId = req.broadcast == null ? null
                    : FlashBridge.uuidForLong(req.broadcast.channel_id);
            String groupId = req.group == null ? null
                    : FlashBridge.uuidForLong(req.group.channel_id);
            try {
                JSONObject patch = new JSONObject().put(
                        "linked_discussion_chat_id",
                        groupId == null ? JSONObject.NULL : groupId);
                editChat(broadcastId, patch, cb, true);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLRPC.TL_channels_setStickers) {
            TLRPC.TL_channels_setStickers req =
                    (TLRPC.TL_channels_setStickers) request;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            stickerSetUuid(req.stickerset, packId -> {
                try {
                    JSONObject permissions = new JSONObject();
                    if (packId != null) permissions.put("sticker_pack_id", packId);
                    editChat(chatId, patchJson("permissions", permissions),
                            cb, true);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_toggleNoForwards) {
            // Disable Sharing (v55). Root cause of the broken sheet:
            // the old handler called editChat(chatId) for every peer,
            // but peerIds returns chatId=null for a user peer, so the
            // DM toggle always died with CHAT_ID_INVALID and no state
            // ever existed for UserFull/FLAG_SECURE/copy/forward/save.
            // Now one server RPC owns DM (Premium gate, SharingOffer
            // request/accept, my/peer attribution) and group/channel
            // (change_info admin right), returns the original service
            // message so MessagesController status + processUpdates
            // UserFull flipping work exactly as upstream.
            TLRPC.TL_messages_toggleNoForwards req =
                    (TLRPC.TL_messages_toggleNoForwards) request;
            FlashBridge.resolveChat(req.peer, new FlashBridge.ChatResolver() {
                @Override public void onChat(String chatId,
                                             TLRPC.Peer peer) {
                    try {
                        JSONObject args = new JSONObject()
                                .put("p_chat", chatId)
                                .put("p_enabled", req.enabled);
                        String requestMsg = req.request_msg_id != 0
                                ? FlashBridge.uuidForInt(req.request_msg_id)
                                : null;
                        args.put("p_request_msg", requestMsg == null
                                ? JSONObject.NULL : requestMsg);
                        FlashBridge.client().rpc("flash_toggle_noforwards",
                                args,
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    JSONObject result = rows.length() > 0
                                            ? rows.optJSONObject(0) : null;
                                    if (result == null && rows.length() > 0) {
                                        try {
                                            result = new JSONObject(
                                                    rows.optString(0));
                                        } catch (Exception ignored) {}
                                    }
                                    if (result == null) {
                                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                                        return;
                                    }
                                    JSONObject chat = result.optJSONObject("chat");
                                    JSONObject msg = result.optJSONObject("message");
                                    FlashBridge.noteNoForwards(chat);
                                    TLRPC.TL_updates res =
                                            new TLRPC.TL_updates();
                                    if (chat != null) {
                                        res.chats.add(FlashBridge.toChat(chat, 0));
                                    }
                                    Runnable finish = () -> {
                                        FlashBridge.ok(cb, res);
                                        FlashBridge.loadDialogs(null);
                                    };
                                    if (msg == null) {
                                        // Group/channel toggle or a
                                        // rejected offer: no service
                                        // line in the original.
                                        finish.run();
                                        return;
                                    }
                                    FlashBridge.registerMessageRow(msg);
                                    TLRPC.Message message =
                                            FlashBridge.toMessage(msg, peer);
                                    res.date = message.date;
                                    String type = FlashBridge.chatTypeOf(chatId);
                                    if ("channel".equals(type)) {
                                        TL_update.TL_updateNewChannelMessage update =
                                                new TL_update.TL_updateNewChannelMessage();
                                        update.message = message;
                                        update.pts = message.id;
                                        update.pts_count = 1;
                                        res.updates.add(update);
                                    } else {
                                        TL_update.TL_updateNewMessage update =
                                                new TL_update.TL_updateNewMessage();
                                        update.message = message;
                                        update.pts = message.id;
                                        update.pts_count = 1;
                                        res.updates.add(update);
                                    }
                                    // Sender identity for the service
                                    // line / offer tile name.
                                    ArrayList<String> ids = new ArrayList<>();
                                    String sender = FlashBridge.cleanText(
                                            msg.optString("sender_id", null));
                                    if (sender != null) ids.add(sender);
                                    if (peer instanceof TLRPC.TL_peerUser) {
                                        String peerUuid = FlashBridge
                                                .uuidForLong(peer.user_id);
                                        if (peerUuid != null
                                                && !ids.contains(peerUuid)) {
                                            ids.add(peerUuid);
                                        }
                                    }
                                    if (ids.isEmpty()) {
                                        finish.run();
                                    } else {
                                        FlashBridge.loadProfiles(ids, users -> {
                                            res.users.addAll(users);
                                            finish.run();
                                        });
                                    }
                                }
                                @Override public void onError(int code, String msg) {
                                    settingsError(cb, code, msg);
                                }
                            });
                    } catch (Exception e) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                }
                @Override public void onError() {
                    FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_channels_toggleForum) {
            TLRPC.TL_channels_toggleForum req =
                    (TLRPC.TL_channels_toggleForum) request;
            String forumChatId = channelId(req.channel);
            try {
                // Type is chat-wide (server creates General on enable);
                // tabs/sidebar are MY view choice (v45), not everyone's.
                editChat(forumChatId, new JSONObject()
                        .put("type", req.enabled ? "forum" : "megagroup"),
                        (response, error) -> {
                            if (error != null) {
                                FlashBridge.err(cb, error.code, error.text);
                                return;
                            }
                            forumView(forumChatId, null, req.tabs,
                                    req.sidebar, cb);
                        }, false);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLRPC.TL_channels_toggleViewForumAsMessages) {
            TLRPC.TL_channels_toggleViewForumAsMessages req =
                    (TLRPC.TL_channels_toggleViewForumAsMessages) request;
            // Per-account in the original; storing it on chats changed
            // every member's view when one member toggled it.
            forumView(channelId(req.channel_id), req.enabled, null, null, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_toggleParticipantsHidden) {
            TLRPC.TL_channels_toggleParticipantsHidden req =
                    (TLRPC.TL_channels_toggleParticipantsHidden) request;
            try {
                editChat(channelId(req.channel), new JSONObject()
                        .put("participants_hidden", req.enabled), cb, false);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLRPC.TL_channels_toggleAntiSpam) {
            TLRPC.TL_channels_toggleAntiSpam req =
                    (TLRPC.TL_channels_toggleAntiSpam) request;
            try {
                editChat(channelId(req.channel), new JSONObject()
                        .put("antispam", req.enabled), cb, false);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLRPC.TL_channels_toggleAutotranslation) {
            TLRPC.TL_channels_toggleAutotranslation req =
                    (TLRPC.TL_channels_toggleAutotranslation) request;
            try {
                editChat(channelId(req.channel), new JSONObject()
                        .put("translations_disabled", !req.enabled), cb, false);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLRPC.TL_channels_editLocation) {
            TLRPC.TL_channels_editLocation req =
                    (TLRPC.TL_channels_editLocation) request;
            try {
                JSONObject location = null;
                if (req.geo_point instanceof TLRPC.TL_inputGeoPoint) {
                    TLRPC.TL_inputGeoPoint point =
                            (TLRPC.TL_inputGeoPoint) req.geo_point;
                    location = new JSONObject().put("lat", point.lat)
                            .put("long", point._long)
                            .put("address", req.address == null ? "" : req.address);
                }
                editChat(channelId(req.channel), new JSONObject().put("location",
                        location == null ? JSONObject.NULL : location), cb, true);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLRPC.TL_channels_setBoostsToUnblockRestrictions) {
            TLRPC.TL_channels_setBoostsToUnblockRestrictions req =
                    (TLRPC.TL_channels_setBoostsToUnblockRestrictions) request;
            try {
                editChat(channelId(req.channel), new JSONObject()
                        .put("boosts_unrestrict", req.boosts), cb, false);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLRPC.TL_channels_convertToGigagroup) {
            TLRPC.TL_channels_convertToGigagroup req =
                    (TLRPC.TL_channels_convertToGigagroup) request;
            try {
                editChat(channelId(req.channel), new JSONObject()
                        .put("permissions", new JSONObject()
                                .put("gigagroup", true)), cb, false);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLRPC.TL_channels_setEmojiStickers) {
            TLRPC.TL_channels_setEmojiStickers req =
                    (TLRPC.TL_channels_setEmojiStickers) request;
            String chatId = channelId(req.channel);
            stickerSetUuid(req.stickerset, packId -> {
                try {
                    JSONObject permissions = new JSONObject();
                    permissions.put("emoji_pack_id",
                            packId == null ? JSONObject.NULL : packId);
                    editChat(chatId, patchJson("permissions", permissions),
                            cb, true);
                } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_editChatAdmin) {
            TLRPC.TL_messages_editChatAdmin req =
                    (TLRPC.TL_messages_editChatAdmin) request;
            editAdmin(FlashBridge.uuidForLong(req.chat_id), req.user_id,
                    req.is_admin ? FlashBridge.adminRights(true)
                            : FlashBridge.adminRights(false), null, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_editChatParticipantRank) {
            TLRPC.TL_messages_editChatParticipantRank req =
                    (TLRPC.TL_messages_editChatParticipantRank) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    FlashBridge.peerIds(req.participant,
                            (targetId, targetChat, targetPeer) ->
                                    memberSettings(chatId, targetId, null, null,
                                            null, req.rank, cb)));
            return true;
        }
        if (request instanceof TLRPC.TL_channels_editCreator) {
            TLRPC.TL_channels_editCreator req =
                    (TLRPC.TL_channels_editCreator) request;
            transferOwnership(channelId(req.channel), req.user_id, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_toggleUsername) {
            TLRPC.TL_channels_toggleUsername req =
                    (TLRPC.TL_channels_toggleUsername) request;
            try {
                editChat(channelId(req.channel), new JSONObject().put("username",
                        req.active ? req.username : JSONObject.NULL), cb, false);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLRPC.TL_channels_deactivateAllUsernames) {
            TLRPC.TL_channels_deactivateAllUsernames req =
                    (TLRPC.TL_channels_deactivateAllUsernames) request;
            try {
                editChat(channelId(req.channel), new JSONObject()
                        .put("username", JSONObject.NULL), cb, false);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLRPC.TL_channels_reorderUsernames) {
            // One username per chat on our server: the order is that
            // username; answer with the real chat, never a bare success.
            TLRPC.TL_channels_reorderUsernames req =
                    (TLRPC.TL_channels_reorderUsernames) request;
            chatUpdates(channelId(req.channel), cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_getGroupsForDiscussion) {
            groupsForDiscussion(cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_getAdminedPublicChannels) {
            TLRPC.TL_channels_getAdminedPublicChannels req =
                    (TLRPC.TL_channels_getAdminedPublicChannels) request;
            adminedPublicChannels(req.for_community_peer, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_getChannels) {
            ArrayList<String> ids = new ArrayList<>();
            for (TLRPC.InputChannel channel
                    : ((TLRPC.TL_channels_getChannels) request).id) {
                String id = channelId(channel);
                if (id != null) ids.add(id);
            }
            FlashBridge.loadChats(ids, chats -> {
                TLRPC.TL_messages_chats res = new TLRPC.TL_messages_chats();
                res.chats.addAll(chats);
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getExportedChatInvites) {
            TLRPC.TL_messages_getExportedChatInvites req =
                    (TLRPC.TL_messages_getExportedChatInvites) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    exportedInvites(chatId, req.revoked, cb));
            return true;
        }
        if (request instanceof TLRPC.TL_messages_editExportedChatInvite) {
            TLRPC.TL_messages_editExportedChatInvite req =
                    (TLRPC.TL_messages_editExportedChatInvite) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    editInvite(chatId, req, cb));
            return true;
        }
        if (request instanceof TLRPC.TL_messages_deleteExportedChatInvite) {
            TLRPC.TL_messages_deleteExportedChatInvite req =
                    (TLRPC.TL_messages_deleteExportedChatInvite) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    deleteInvite(chatId, req.link, cb));
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getChatInviteImporters) {
            TLRPC.TL_messages_getChatInviteImporters req =
                    (TLRPC.TL_messages_getChatInviteImporters) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    inviteImporters(chatId, req.requested, cb));
            return true;
        }
        if (request instanceof TLRPC.TL_messages_hideChatJoinRequest) {
            TLRPC.TL_messages_hideChatJoinRequest req =
                    (TLRPC.TL_messages_hideChatJoinRequest) request;
            String userId = req.user_id instanceof TLRPC.TL_inputUserSelf
                    ? FlashBridge.client().getUserId()
                    : FlashBridge.uuidForLong(req.user_id.user_id);
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    decideJoinRequest(chatId, userId, req.approved, cb));
            return true;
        }
        if (request instanceof TLRPC.TL_messages_hideAllChatJoinRequests) {
            TLRPC.TL_messages_hideAllChatJoinRequests req =
                    (TLRPC.TL_messages_hideAllChatJoinRequests) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    decideJoinRequest(chatId, null, req.approved, cb));
            return true;
        }
        if (request instanceof org.telegram.tgnet.tl.TL_forum
                .TL_messages_getForumTopics) {
            org.telegram.tgnet.tl.TL_forum.TL_messages_getForumTopics req =
                    (org.telegram.tgnet.tl.TL_forum
                            .TL_messages_getForumTopics) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    forumTopics(chatId, null, req.q, cb));
            return true;
        }
        if (request instanceof org.telegram.tgnet.tl.TL_forum
                .TL_messages_getForumTopicsByID) {
            org.telegram.tgnet.tl.TL_forum.TL_messages_getForumTopicsByID req =
                    (org.telegram.tgnet.tl.TL_forum
                            .TL_messages_getForumTopicsByID) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    forumTopics(chatId, req.topics, null, cb));
            return true;
        }
        if (request instanceof org.telegram.tgnet.tl.TL_forum
                .TL_messages_createForumTopic) {
            org.telegram.tgnet.tl.TL_forum.TL_messages_createForumTopic req =
                    (org.telegram.tgnet.tl.TL_forum
                            .TL_messages_createForumTopic) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    upsertTopic(chatId, null, req.title,
                            (req.flags & 1) != 0 ? req.icon_color : null,
                            (req.flags & 8) != 0
                                    ? String.valueOf(req.icon_emoji_id) : null,
                            null, null, null, cb));
            return true;
        }
        if (request instanceof org.telegram.tgnet.tl.TL_forum
                .TL_messages_editForumTopic) {
            org.telegram.tgnet.tl.TL_forum.TL_messages_editForumTopic req =
                    (org.telegram.tgnet.tl.TL_forum
                            .TL_messages_editForumTopic) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    topicUuid(chatId, req.topic_id, topicId ->
                            upsertTopic(chatId, topicId, req.title, null,
                                    (req.flags & 2) != 0
                                            ? String.valueOf(req.icon_emoji_id)
                                            : null,
                                    (req.flags & 4) != 0 ? req.closed : null,
                                    (req.flags & 8) != 0 ? req.hidden : null,
                                    null, cb)));
            return true;
        }
        if (request instanceof org.telegram.tgnet.tl.TL_forum
                .TL_messages_updatePinnedForumTopic) {
            org.telegram.tgnet.tl.TL_forum
                    .TL_messages_updatePinnedForumTopic req =
                    (org.telegram.tgnet.tl.TL_forum
                            .TL_messages_updatePinnedForumTopic) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    topicUuid(chatId, req.topic_id, topicId ->
                            upsertTopic(chatId, topicId, null, null, null,
                                    null, null, req.pinned, cb)));
            return true;
        }
        if (request instanceof org.telegram.tgnet.tl.TL_forum
                .TL_messages_reorderPinnedForumTopics) {
            org.telegram.tgnet.tl.TL_forum
                    .TL_messages_reorderPinnedForumTopics req =
                    (org.telegram.tgnet.tl.TL_forum
                            .TL_messages_reorderPinnedForumTopics) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    reorderTopics(chatId, req.order, cb));
            return true;
        }
        if (request instanceof org.telegram.tgnet.tl.TL_forum
                .TL_messages_deleteTopicHistory) {
            org.telegram.tgnet.tl.TL_forum.TL_messages_deleteTopicHistory req =
                    (org.telegram.tgnet.tl.TL_forum
                            .TL_messages_deleteTopicHistory) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    deleteTopicHistory(chatId, req.top_msg_id, cb));
            return true;
        }
        if (request instanceof TLRPC.TL_messages_deleteHistory) {
            TLRPC.TL_messages_deleteHistory req =
                    (TLRPC.TL_messages_deleteHistory) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    deleteHistory(chatId, req.revoke, cb));
            return true;
        }
        if (request instanceof TLRPC.TL_channels_deleteHistory) {
            TLRPC.TL_channels_deleteHistory req =
                    (TLRPC.TL_channels_deleteHistory) request;
            deleteHistory(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id),
                    req.for_everyone, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_deleteChannel) {
            TLRPC.TL_channels_deleteChannel req =
                    (TLRPC.TL_channels_deleteChannel) request;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            if (chatId == null) {
                FlashBridge.err(cb, 400, "CHANNEL_INVALID");
                return true;
            }
            FlashBridge.client().delete("chats", "id=eq." + chatId,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLRPC.TL_updates());
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
                        }
                    });
            return true;
        }
        if (request instanceof TLRPC.TL_channels_getParticipant) {
            TLRPC.TL_channels_getParticipant req =
                    (TLRPC.TL_channels_getParticipant) request;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            FlashBridge.peerIds(req.participant, (authorId, c, peer) ->
                    getParticipant(chatId, authorId, cb));
            return true;
        }
        if (request instanceof TLRPC
                .TL_messages_deleteRevokedExportedChatInvites) {
            TLRPC.TL_messages_deleteRevokedExportedChatInvites req =
                    (TLRPC.TL_messages_deleteRevokedExportedChatInvites)
                            request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) -> {
                String admin = req.admin_id instanceof TLRPC.TL_inputUser
                        ? FlashBridge.uuidForLong(
                                ((TLRPC.TL_inputUser) req.admin_id).user_id)
                        : null;
                try {
                    JSONObject body = new JSONObject().put("p_chat", chatId);
                    body.put("p_admin", admin == null
                            ? JSONObject.NULL : admin);
                    FlashBridge.client().rpc(
                            "flash_invites_delete_revoked", body,
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray r) {
                                    FlashBridge.ok(cb,
                                            new TLRPC.TL_boolTrue());
                                }
                                @Override public void onError(int c, String m) {
                                    settingsError(cb, m);
                                }
                            });
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_exportChatInvite) {
            TLRPC.TL_messages_exportChatInvite req =
                    (TLRPC.TL_messages_exportChatInvite) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    exportInvite(chatId, req, cb));
            return true;
        }
        if (request instanceof TLRPC.TL_messages_importChatInvite) {
            importInvite(((TLRPC.TL_messages_importChatInvite) request).hash, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_checkChatInvite) {
            checkInvite(((TLRPC.TL_messages_checkChatInvite) request).hash, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_toggleDialogPin) {
            TLRPC.TL_messages_toggleDialogPin req =
                    (TLRPC.TL_messages_toggleDialogPin) request;
            toggleDialogPin(req.peer, req.pinned, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_markDialogUnread) {
            TLRPC.TL_messages_markDialogUnread req =
                    (TLRPC.TL_messages_markDialogUnread) request;
            markDialogUnread(req.peer, req.unread, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getDialogUnreadMarks) {
            org.telegram.tgnet.Vector<TLRPC.DialogPeer> empty =
                    new org.telegram.tgnet.Vector<>(TLRPC.DialogPeer::TLdeserialize);
            FlashBridge.ok(cb, empty);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getDialogFilters) {
            getDialogFilters(cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_updateDialogFilter) {
            updateDialogFilter((TLRPC.TL_messages_updateDialogFilter) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_updateDialogFiltersOrder) {
            updateDialogFiltersOrder(
                    (TLRPC.TL_messages_updateDialogFiltersOrder) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getSuggestedDialogFilters) {
            // No suggested folders on our server: truthful empty
            // vector in the original shape (was silent 406, which
            // left the original create-folder screen loading).
            org.telegram.tgnet.Vector<TLRPC.TL_dialogFilterSuggested> empty =
                    new org.telegram.tgnet.Vector<>(
                            TLRPC.TL_dialogFilterSuggested::TLdeserialize);
            FlashBridge.ok(cb, empty);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_toggleDialogFilterTags) {
            boolean enabled = ((TLRPC.TL_messages_toggleDialogFilterTags)
                    request).enabled;
            FlashExtra.getSettings("settings", settings -> {
                try { settings.put("folder_tags", enabled); }
                catch (Exception ignored) {}
                FlashExtra.saveSettings("settings", settings, () -> {
                    FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                    FlashBridge.pushDialogFiltersUpdate();
                }, cb);
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getPinnedDialogs) {
            FlashBridge.loadDialogs((response, error) -> {
                FlashBridge.ok(cb, peerDialogsFrom(response, null, true));
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_reorderPinnedDialogs) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_saveDraft) {
            TLRPC.TL_messages_saveDraft req = (TLRPC.TL_messages_saveDraft) request;
            // Rich draft: req.message is "" and the body is
            // rich_message; saving "" cleared the server draft.
            // Flat text syncs (local draft keeps the rich body).
            String draftText = req.rich_message != null
                    ? FlashBridge.richFlatText(req.rich_message)
                    : req.message;
            saveDraft(req.peer, draftText, req.reply_to, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getAllDrafts) {
            FlashBridge.ok(cb, new TLRPC.TL_updates());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_forwardMessages) {
            forwardMessages((TLRPC.TL_messages_forwardMessages) request, cb);
            return true;
        }
        if (FlashBusiness.handleQuickReplySend(request, cb)) {
            return true;
        }
        if (request instanceof TLRPC.TL_messages_sendMedia) {
            TLRPC.TL_messages_sendMedia req = (TLRPC.TL_messages_sendMedia) request;
            sendMedia(req.peer, req.media, req.message, req.reply_to, req.entities,
                    req.silent, req.schedule_date, null, req.random_id,
                    req.effect, req.invert_media, req.flashBeforeAfterPath, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
            TLRPC.TL_messages_sendMultiMedia req =
                    (TLRPC.TL_messages_sendMultiMedia) request;
            // grouped_id must be numeric: toMessage parses it as the TL
            // long; a UUID string ungrouped the album everywhere else.
            String grouped = String.valueOf(
                    UUID.randomUUID().getMostSignificantBits()
                            & Long.MAX_VALUE);
            if (req.multi_media == null || req.multi_media.isEmpty()) {
                FlashBridge.err(cb, 400, "MEDIA_EMPTY");
                return true;
            }
            final int[] remaining = {req.multi_media.size()};
            final TLRPC.TL_error[] firstError = {null};
            // Aggregate every item's updates: returning only the last
            // left the other album bubbles pending forever (no
            // updateMessageID mapping for their random_ids).
            final TLRPC.TL_updates combined = new TLRPC.TL_updates();
            for (TLRPC.TL_inputSingleMedia single : req.multi_media) {
                sendMedia(req.peer, single.media, single.message, req.reply_to,
                        single.entities, req.silent, req.schedule_date, grouped,
                        single.random_id, req.effect, req.invert_media, null,
                        (response, error) -> {
                            if (error != null && firstError[0] == null) {
                                // A failed album item must surface as
                                // send error, not a fake combined success
                                // that clears every pending bubble.
                                firstError[0] = error;
                            }
                            if (response instanceof TLRPC.TL_updates) {
                                TLRPC.TL_updates part =
                                        (TLRPC.TL_updates) response;
                                synchronized (combined) {
                                    combined.updates.addAll(part.updates);
                                    combined.users.addAll(part.users);
                                    combined.chats.addAll(part.chats);
                                    combined.date = Math.max(combined.date,
                                            part.date);
                                }
                            }
                            if (--remaining[0] == 0) {
                                // Any failed item fails the album send:
                                // ok() without its updateMessageID left
                                // that bubble pending forever. Retry is
                                // safe: per-item random_id dedups rows.
                                if (firstError[0] != null) {
                                    FlashBridge.err(cb,
                                            firstError[0].code,
                                            firstError[0].text);
                                } else {
                                    FlashBridge.ok(cb, combined);
                                }
                            }
                        });
            }
            return true;
        }
        if (request instanceof TLRPC.TL_messages_uploadMedia) {
            TLRPC.TL_messages_uploadMedia req = (TLRPC.TL_messages_uploadMedia) request;
            // Storage RLS: media/<chat_id>/<uid>/<file>. The old prefix
            // was just <uid>, so every uploadMedia (sticker maker,
            // rich media, pre-upload) was denied like chat media.
            FlashBridge.resolveChat(req.peer, new FlashBridge.ChatResolver() {
                @Override public void onChat(String chatId, TLRPC.Peer peerTl) {
                    FlashBridge.uploadInputMedia(req.media, "media",
                            chatId + "/" + FlashBridge.client().getUserId(),
                            (media, kind) -> {
                                TLRPC.MessageMedia result = media == null
                                        ? null
                                        : FlashBridge.uploadedMedia(media, kind);
                                if (result == null) {
                                    FlashBridge.err(cb, 400, "MEDIA_INVALID");
                                } else {
                                    FlashBridge.ok(cb, result);
                                }
                            });
                }
                @Override public void onError() {
                    FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_search) {
            TLRPC.TL_messages_search req = (TLRPC.TL_messages_search) request;
            // Original paging (MediaDataController.loadMedia):
            // limit is positive; newer media = offset_id=min_id
            // with add_offset=-count, older = offset_id=max_id.
            // The old handler invented a signed-limit direction and
            // ignored add_offset/max_id/min_id/saved_reaction, so
            // PhotoViewer could not flip in channels/chats and a
            // Saved Messages tag with count 1 searched empty.
            ArrayList<String> savedReactions = new ArrayList<>();
            if (req.saved_reaction != null) {
                for (TLRPC.Reaction reaction : req.saved_reaction) {
                    String key = FlashBridge.storedKeyOf(reaction);
                    if (key != null && !key.isEmpty()) {
                        savedReactions.add(key);
                    }
                }
            }
            searchMessages(req.peer, req.q, Math.abs(req.limit),
                    req.top_msg_id, req.filter, req.offset_id,
                    req.add_offset, req.max_id, req.min_id,
                    savedReactions, req.from_id, req.min_date,
                    req.max_date, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_searchGlobal) {
            TLRPC.TL_messages_searchGlobal req =
                    (TLRPC.TL_messages_searchGlobal) request;
            searchMessages(null, req.q, Math.abs(req.limit), 0,
                    req.filter, req.offset_id, 0, 0, 0,
                    new ArrayList<>(), null, req.min_date,
                    req.max_date, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getMessages) {
            TLRPC.TL_messages_getMessages req = (TLRPC.TL_messages_getMessages) request;
            getMessages(req.id, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_getMessages) {
            TLRPC.TL_channels_getMessages req = (TLRPC.TL_channels_getMessages) request;
            getMessages(req.id, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getReplies) {
            TLRPC.TL_messages_getReplies req =
                    (TLRPC.TL_messages_getReplies) request;
            getReplies(req, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_contacts_getContacts) {
            getContacts(cb);
            return true;
        }
        if (request instanceof TLRPC.TL_getSavedMusic) {
            // Was unhandled -> FLASH_UNSUPPORTED: the Music tab's
            // profile section and profile music never loaded.
            getSavedMusic((TLRPC.TL_getSavedMusic) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_account_saveMusic) {
            saveMusic((TLRPC.TL_account_saveMusic) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_contacts_addContact) {
            TLRPC.TL_contacts_addContact req = (TLRPC.TL_contacts_addContact) request;
            addContact(req.id, req.first_name, req.last_name, req.phone,
                    req.add_phone_privacy_exception, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_contacts_deleteContacts) {
            TLRPC.TL_contacts_deleteContacts req =
                    (TLRPC.TL_contacts_deleteContacts) request;
            deleteContacts(req.id, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_contacts_block) {
            TLRPC.TL_contacts_block req = (TLRPC.TL_contacts_block) request;
            setBlock(req.id, true, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_contacts_unblock) {
            TLRPC.TL_contacts_unblock req = (TLRPC.TL_contacts_unblock) request;
            setBlock(req.id, false, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_contacts_getBlocked) {
            getBlocked(cb);
            return true;
        }
        if (request instanceof TLRPC.TL_contacts_getStatuses) {
            contactStatuses(cb);
            return true;
        }
        if (request instanceof TLRPC.TL_contacts_importContacts) {
            TLRPC.TL_contacts_importContacts req =
                    (TLRPC.TL_contacts_importContacts) request;
            importContacts(req.contacts, cb);
            return true;
        }
        if (request instanceof TL_stars.updatePaidMessagesPrice) {
            // Channel Direct Messages save (PostSuggestionsEditActivity).
            // Was unhandled -> FLASH_UNSUPPORTED -> generic
            // "An error occurred." banner over a correct-looking screen,
            // and nothing persisted.
            TL_stars.updatePaidMessagesPrice req =
                    (TL_stars.updatePaidMessagesPrice) request;
            setDirectMessages(channelId(req.channel),
                    req.suggestions_allowed,
                    req.send_paid_messages_stars, cb);
            return true;
        }
        if (request instanceof TL_stats.TL_getBroadcastStats
                || request instanceof TL_stats.TL_getMegagroupStats) {
            boolean broadcast = request
                    instanceof TL_stats.TL_getBroadcastStats;
            TLRPC.InputChannel channel = broadcast
                    ? ((TL_stats.TL_getBroadcastStats) request).channel
                    : ((TL_stats.TL_getMegagroupStats) request).channel;
            chatStats(channelId(channel), broadcast, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_getChannelRecommendations) {
            TLRPC.TL_channels_getChannelRecommendations req =
                    (TLRPC.TL_channels_getChannelRecommendations) request;
            channelRecommendations(req.channel == null ? null
                    : channelId(req.channel), cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getRecentReactions) {
            TLRPC.TL_messages_reactions res = new TLRPC.TL_messages_reactions();
            res.hash = 1;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_setDefaultReaction) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getAllStickers
                || request instanceof TLRPC.TL_messages_getEmojiStickers) {
            allStickers(request instanceof TLRPC.TL_messages_getEmojiStickers, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getStickerSet) {
            TLRPC.TL_messages_getStickerSet req =
                    (TLRPC.TL_messages_getStickerSet) request;
            getStickerSet(req.stickerset, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_installStickerSet) {
            TLRPC.TL_messages_installStickerSet req =
                    (TLRPC.TL_messages_installStickerSet) request;
            installStickerSet(req.stickerset, true, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_uninstallStickerSet) {
            TLRPC.TL_messages_uninstallStickerSet req =
                    (TLRPC.TL_messages_uninstallStickerSet) request;
            installStickerSet(req.stickerset, false, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getFeaturedStickers
                || request instanceof TLRPC.TL_messages_getFeaturedEmojiStickers) {
            TLRPC.TL_messages_featuredStickers res =
                    new TLRPC.TL_messages_featuredStickers();
            res.hash = 1;
            res.count = 0;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getRecentStickers) {
            TLRPC.TL_messages_recentStickers res =
                    new TLRPC.TL_messages_recentStickers();
            res.hash = 1;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getFavedStickers) {
            TLRPC.TL_messages_favedStickers res =
                    new TLRPC.TL_messages_favedStickers();
            res.hash = 1;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getArchivedStickers) {
            TLRPC.TL_messages_archivedStickers res =
                    new TLRPC.TL_messages_archivedStickers();
            res.count = 0;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_searchStickers) {
            TLRPC.TL_messages_foundStickerSets res =
                    new TLRPC.TL_messages_foundStickerSets();
            res.hash = 1;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_stickers_createStickerSet) {
            createStickerSet((TLRPC.TL_stickers_createStickerSet) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_stickers_addStickerToSet) {
            TLRPC.TL_stickers_addStickerToSet req =
                    (TLRPC.TL_stickers_addStickerToSet) request;
            stickerSetUuid(req.stickerset, packId -> {
                if (packId == null) {
                    FlashBridge.err(cb, 400, "STICKERSET_INVALID");
                    return;
                }
                insertStickerItem(packId, req.sticker, false, 999,
                        () -> getStickerSet(req.stickerset, cb));
            });
            return true;
        }
        if (request instanceof TLRPC.TL_stickers_removeStickerFromSet) {
            TLRPC.TL_stickers_removeStickerFromSet req =
                    (TLRPC.TL_stickers_removeStickerFromSet) request;
            deleteStickerItem(req.sticker, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_stickers_changeStickerPosition) {
            TLRPC.TL_stickers_changeStickerPosition req =
                    (TLRPC.TL_stickers_changeStickerPosition) request;
            moveStickerItem(req.sticker, req.position, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_stickers_setStickerSetThumb) {
            TLRPC.TL_stickers_setStickerSetThumb req =
                    (TLRPC.TL_stickers_setStickerSetThumb) request;
            stickerSetUuid(req.stickerset, packId -> {
                if (packId == null) {
                    FlashBridge.err(cb, 400, "STICKERSET_INVALID");
                    return;
                }
                String[] ref = req.thumb == null ? null
                        : FlashFiles.parseReference(req.thumb.file_reference);
                try {
                    JSONObject patch = new JSONObject().put("cover_url",
                            ref == null ? JSONObject.NULL : ref[1]);
                    FlashBridge.client().update("sticker_packs",
                            "id=eq." + packId, patch,
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    invalidateStickerCache();
                                    getStickerSet(req.stickerset, cb);
                                }
                                @Override public void onError(int c, String m) {
                                    FlashBridge.err(cb, 403, "STICKERSET_INVALID");
                                }
                            });
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_stickers_deleteStickerSet) {
            TLRPC.TL_stickers_deleteStickerSet req =
                    (TLRPC.TL_stickers_deleteStickerSet) request;
            stickerSetUuid(req.stickerset, packId -> {
                if (packId == null) {
                    FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                    return;
                }
                FlashBridge.client().delete("sticker_packs",
                        "id=eq." + packId,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                invalidateStickerCache();
                                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            }
                            @Override public void onError(int c, String m) {
                                FlashBridge.err(cb, 403, "STICKERSET_INVALID");
                            }
                        });
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getCustomEmojiDocuments) {
            TLRPC.TL_messages_getCustomEmojiDocuments req =
                    (TLRPC.TL_messages_getCustomEmojiDocuments) request;
            customEmojiDocuments(req.document_id, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getEmojiKeywords
                || request instanceof TLRPC.TL_messages_getEmojiKeywordsDifference) {
            // Empty keywords (lang_code="") made emoji search blank
            // everywhere and poisoned the keyword cache version.
            String lang = request
                    instanceof TLRPC.TL_messages_getEmojiKeywords
                    ? ((TLRPC.TL_messages_getEmojiKeywords) request).lang_code
                    : ((TLRPC.TL_messages_getEmojiKeywordsDifference)
                            request).lang_code;
            FlashBridge.ok(cb, emojiKeywords(lang));
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getEmojiGroups
                || request instanceof TLRPC.TL_messages_getEmojiStatusGroups
                || request instanceof TLRPC.TL_messages_getEmojiProfilePhotoGroups) {
            // Categories are local (EmojiData.dataColored) in this
            // client; answer a stable non-empty hash so the picker
            // does not treat groups as permanently loading/empty.
            TLRPC.TL_messages_emojiGroups res = new TLRPC.TL_messages_emojiGroups();
            res.hash = 47;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof org.telegram.tgnet.tl.TL_account.getDefaultEmojiStatuses
                || request instanceof org.telegram.tgnet.tl.TL_account.getDefaultProfilePhotoEmojis
                || request instanceof org.telegram.tgnet.tl.TL_account.getDefaultGroupPhotoEmojis) {
            // Standard set as default statuses/profile/group emoji:
            // empty list left those original pickers with only Flash
            // custom packs (or blank).
            org.telegram.tgnet.tl.TL_account.TL_emojiStatuses statuses =
                    new org.telegram.tgnet.tl.TL_account.TL_emojiStatuses();
            statuses.hash = 47;
            String[] standard = standardReactions();
            for (int i = 0; i < standard.length; i++) {
                TLRPC.TL_emojiStatus status = new TLRPC.TL_emojiStatus();
                status.document_id = 0x464C0000L + i + 1;
                statuses.statuses.add(status);
            }
            FlashBridge.ok(cb, statuses);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getDefaultHistoryTTL) {
            // Auto-Delete default (Privacy & Security original
            // screen): was a stub that always answered Off, so the
            // chosen period vanished on reopen and no new chat ever
            // inherited it. The server stores one default per
            // account and applies it to every new chat the user
            // starts; admin config can disable the feature, which
            // reads back as Off here.
            FlashBridge.client().rpc("flash_get_default_ttl",
                    new JSONObject(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject result = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            TLRPC.TL_defaultHistoryTTL res =
                                    new TLRPC.TL_defaultHistoryTTL();
                            res.period = result == null ? 0
                                    : Math.max(0,
                                            result.optInt("period", 0));
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int c, String m) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_setDefaultHistoryTTL) {
            TLRPC.TL_messages_setDefaultHistoryTTL req =
                    (TLRPC.TL_messages_setDefaultHistoryTTL) request;
            try {
                FlashBridge.client().rpc("flash_set_default_ttl",
                        new JSONObject().put("p_period",
                                Math.max(0, req.period)),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.ok(cb,
                                        new TLRPC.TL_boolTrue());
                            }
                            @Override public void onError(int c, String m) {
                                String msg = m == null ? "" : m;
                                if (msg.contains("AUTO_DELETE_DISABLED")) {
                                    FlashBridge.err(cb, 403,
                                            "AUTO_DELETE_DISABLED");
                                } else if (msg.contains(
                                        "AUTO_DELETE_PERIOD")) {
                                    FlashBridge.err(cb, 400,
                                            "AUTO_DELETE_PERIOD_NOT_ALLOWED");
                                } else {
                                    FlashBridge.err(cb, 500,
                                            "FLASH_ERROR");
                                }
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getAvailableEffects) {
            // No effect catalog on our server yet: answer the original
            // empty shape (effects button stays hidden) instead of
            // FLASH_ERROR, which surfaced as "An error occurred." when
            // the emoji/effects panel opened in a group/channel.
            TLRPC.TL_messages_availableEffects res =
                    new TLRPC.TL_messages_availableEffects();
            res.hash = 1;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getMessagesViews) {
            TLRPC.TL_messages_getMessagesViews req =
                    (TLRPC.TL_messages_getMessagesViews) request;
            messagesViews(req.id, req.increment, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_readHistory) {
            TLRPC.TL_channels_readHistory req =
                    (TLRPC.TL_channels_readHistory) request;
            // Channel read receipts use channels.readHistory, not
            // messages.readHistory: unhandled, opening a channel left
            // its unread badge stale and errored in the background.
            TLRPC.TL_inputPeerChannel peer = new TLRPC.TL_inputPeerChannel();
            peer.channel_id = req.channel == null ? 0
                    : req.channel.channel_id;
            peer.access_hash = peer.channel_id;
            FlashBridge.readHistory(peer, req.max_id,
                    (response, error) -> FlashBridge.ok(cb,
                            new TLRPC.TL_boolTrue()));
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getDiscussionMessage) {
            TLRPC.TL_messages_getDiscussionMessage req =
                    (TLRPC.TL_messages_getDiscussionMessage) request;
            discussionMessage(req.peer, req.msg_id, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getPeerDialogs) {
            TLRPC.TL_messages_getPeerDialogs req =
                    (TLRPC.TL_messages_getPeerDialogs) request;
            FlashBridge.loadDialogs((response, error) -> {
                FlashBridge.ok(cb, peerDialogsFrom(response, req.peers, false));
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getPeerSettings) {
            peerSettings(((TLRPC.TL_messages_getPeerSettings) request).peer, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_readDiscussion) {
            TLRPC.TL_messages_readDiscussion req =
                    (TLRPC.TL_messages_readDiscussion) request;
            readDiscussion(req.peer, req.msg_id, req.read_max_id, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_readMentions) {
            TLRPC.TL_messages_readMentions req =
                    (TLRPC.TL_messages_readMentions) request;
            topicClear(req.peer, req.top_msg_id, "mentions", cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_readReactions) {
            TLRPC.TL_messages_readReactions req =
                    (TLRPC.TL_messages_readReactions) request;
            topicClear(req.peer, req.top_msg_id, "reactions", cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_readPollVotes) {
            TLRPC.TL_messages_readPollVotes req =
                    (TLRPC.TL_messages_readPollVotes) request;
            topicClear(req.peer, req.top_msg_id, "poll_votes", cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getUnreadMentions) {
            TLRPC.TL_messages_getUnreadMentions req =
                    (TLRPC.TL_messages_getUnreadMentions) request;
            topicUnread(req.peer, req.top_msg_id, "mentions", req.limit, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getUnreadReactions) {
            TLRPC.TL_messages_getUnreadReactions req =
                    (TLRPC.TL_messages_getUnreadReactions) request;
            topicUnread(req.peer, req.top_msg_id, "reactions", req.limit, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getUnreadPollVotes) {
            TLRPC.TL_messages_getUnreadPollVotes req =
                    (TLRPC.TL_messages_getUnreadPollVotes) request;
            topicUnread(req.peer, req.top_msg_id, "poll_votes", req.limit, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getScheduledHistory
                || request instanceof TLRPC.TL_messages_getScheduledMessages) {
            FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getSavedHistory) {
            TLRPC.TL_messages_getSavedHistory req =
                    (TLRPC.TL_messages_getSavedHistory) request;
            String me = FlashBridge.client().getUserId();
            boolean selfPeer = req.peer instanceof TLRPC.TL_inputPeerSelf
                    || (req.peer != null && req.peer.user_id != 0 && me != null
                            && me.equals(FlashBridge.uuidForLong(req.peer.user_id)));
            if (selfPeer) {
                // Saved Messages itself: the one-member self chat history.
                FlashBridge.loadHistory(req.peer,
                        req.limit <= 0 ? 50 : req.limit, req.offset_id, cb);
            } else {
                // Per-peer saved sub-dialogs need a saved_peer_id column
                // the schema does not have yet; answer empty instead of
                // leaking that peer's direct-chat history into Saved.
                FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
            }
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getSavedDialogs
                || request instanceof TLRPC.TL_messages_getPinnedSavedDialogs) {
            savedDialogs(cb);
            return true;
        }
        return false;
    }

    private static JSONObject patchJson(String key, JSONObject value) {
        try {
            return new JSONObject().put(key, value == null ? new JSONObject() : value);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static JSONObject patch(String key, String value) {
        try {
            return new JSONObject().put(key, value == null ? "" : value);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static void FlashExtraCheckUsername(String username, RequestDelegate cb) {
        String name = username == null ? "" : username.trim().toLowerCase();
        if (!name.matches("[a-z][a-z0-9_]{4,31}")) {
            FlashBridge.err(cb, 400, "USERNAME_INVALID");
            return;
        }
        FlashBridge.client().select("chats",
                "username=eq." + FlashExtra.encode(name) + "&select=id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        if (rows.length() > 0) {
                            FlashBridge.err(cb, 400, "USERNAME_OCCUPIED");
                        } else {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    // ---------- full chat / participants ----------

    private static void getFullChat(String chatId, boolean channel,
                                    RequestDelegate cb) {
        // Background enrichment on chat/channel open: the screen already
        // renders from cache, so a mapping/server miss here must never
        // banner over visible messages (2026-12-21 Flash Team channel).
        // Silent 406 keeps the cached full chat; text stays for logs.
        if (chatId == null) {
            FlashBridge.errSilent(cb, "CHAT_ID_INVALID");
            return;
        }
        // Authoritative identity row (type/title/photo/count/role)
        // so a poisoned cached TL_chat cannot force a basic-group
        // full/profile/edit for a channel/megagroup/community.
        ArrayList<String> identityIds = new ArrayList<>();
        identityIds.add(chatId);
        FlashBridge.loadChatsIdentity(identityIds, identityChats -> {
            if (!identityChats.isEmpty()) {
                // Correct the cached Chat (type/title/photo/count)
                // before the full arrives: profile/edit re-render
                // from cache instantly, full enriches after.
                TLRPC.TL_updates updates = new TLRPC.TL_updates();
                updates.chats.addAll(identityChats);
                FlashBridge.pushUpdates(updates);
            }
            getFullChatRow(chatId, channel, cb);
        });
    }

    private static void getFullChatRow(String chatId, boolean channel,
            RequestDelegate cb) {
        FlashBridge.client().select("chats", "id=eq." + chatId + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        if (chat == null) {
                            FlashBridge.errSilent(cb, "CHAT_ID_INVALID");
                            FlashBridge.healChatIdentity(chatId);
                            return;
                        }
                        if ("community".equals(chat.optString("type", ""))) {
                            // TL_communityFull + linked_peers, never a
                            // channel full with an empty sheet.
                            FlashCommunities.fullChat(chatId, cb);
                            return;
                        }
                        FlashBridge.client().select("chat_members",
                                "chat_id=eq." + chatId + "&select=*",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray members) {
                                        buildFullChat(chat, members, channel, cb);
                                    }
                                    @Override public void onError(int code, String msg) {
                                        // Unknown members != 0 members:
                                        // buildFullChat preserves the
                                        // cached count/participants.
                                        try {
                                            chat.put("_members_unknown",
                                                    true);
                                        } catch (Exception ignored) {}
                                        buildFullChat(chat, new JSONArray(), channel, cb);
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.errSilent(cb, "FLASH_ERROR");
                    }
                });
    }

    private static void buildFullChat(JSONObject chat, JSONArray members,
                                      boolean channel, RequestDelegate cb) {
        ArrayList<String> memberIds = new ArrayList<>();
        int admins = 0;
        String chatUuid = FlashBridge.cleanText(chat.optString("id", null));
        FlashBridge.registerMembers(chatUuid, members);
        String me = FlashBridge.client().getUserId();
        for (int i = 0; i < members.length(); i++) {
            JSONObject member = members.optJSONObject(i);
            if (member == null) continue;
            String memberId = FlashBridge.cleanText(
                    member.optString("user_id", null));
            if (memberId != null) memberIds.add(memberId);
            String role = member.optString("role", "member");
            if ("owner".equals(role) || "admin".equals(role)) admins++;
            if (memberId != null && memberId.equals(me)) {
                try {
                    chat.put("_my_role", role);
                    JSONObject rights = member.optJSONObject("admin_rights");
                    chat.put("_my_anonymous", rights != null
                            && rights.optBoolean("anonymous", false));
                } catch (Exception ignored) {}
            }
        }
        final int adminCount = admins;
        FlashBridge.loadProfiles(memberIds, users -> {
            TLRPC.TL_messages_chatFull res = new TLRPC.TL_messages_chatFull();
            // Server type wins over the request shape: a poisoned
            // cached TL_chat made ProfileActivity ask for a basic
            // full for a channel (members/Add Member/Group name).
            String serverType = chat.optString("type", "");
            boolean channelFull = "channel".equals(serverType)
                    || "megagroup".equals(serverType)
                    || "forum".equals(serverType)
                    || "monoforum".equals(serverType)
                    || (serverType.isEmpty() && channel);
            final boolean channelShape = channelFull;
            TLRPC.ChatFull full = channelShape
                    ? new TLRPC.TL_channelFull() : new TLRPC.TL_chatFull();
            full.id = FlashBridge.longId(chat.optString("id"));
            String about = FlashBridge.cleanText(
                    chat.optString("about", null));
            full.about = about == null ? "" : about;
            // Real count: server _participants_count when present,
            // else the member rows; a failed member read preserves
            // the cached count instead of emitting 0.
            int serverCount = chat.optInt("_participants_count", 0);
            full.participants_count = Math.max(members.length(),
                    serverCount);
            if (full.participants_count == 0
                    || chat.optBoolean("_members_unknown", false)) {
                TLRPC.Chat cachedChat =
                        FlashBridge.cachedChat(full.id);
                if (cachedChat != null
                        && cachedChat.participants_count
                                > full.participants_count) {
                    full.participants_count =
                            cachedChat.participants_count;
                }
                if (full.participants_count == 0) {
                    FlashBridge.healChatIdentity(chatUuid);
                }
            }
            full.admins_count = adminCount;
            // Viewer rights drive the original edit screens: offering a
            // setting the server refuses (or hiding one it allows) is
            // what made settings look broken.
            JSONObject viewer = null;
            for (int i = 0; i < members.length(); i++) {
                JSONObject member = members.optJSONObject(i);
                if (member != null && me != null
                        && me.equals(member.optString("user_id"))) {
                    viewer = member;
                }
            }
            String viewerRole = viewer == null ? ""
                    : viewer.optString("role", "");
            boolean isOwner = "owner".equals(viewerRole) || (me != null
                    && me.equals(chat.optString("owner_id", "")));
            JSONObject viewerRights = viewer == null ? null
                    : viewer.optJSONObject("admin_rights");
            boolean changeInfo = isOwner || ("admin".equals(viewerRole)
                    && (viewerRights == null || viewerRights.length() == 0
                        || viewerRights.optBoolean("change_info", false)));
            try {
                chat.put("_role", viewerRole);
                if (viewerRights != null) {
                    chat.put("_admin_rights", viewerRights);
                }
                if (viewer != null
                        && viewer.optJSONObject("banned_rights") != null) {
                    chat.put("_banned_rights",
                            viewer.optJSONObject("banned_rights"));
                }
            } catch (Exception ignored) {}
            full.can_view_participants =
                    !chat.optBoolean("participants_hidden", false)
                            || changeInfo;
            full.can_set_username = isOwner;
            full.can_set_stickers = changeInfo;
            // Location row only for a group that actually has a
            // location (original location groups); changeInfo alone
            // made every ordinary megagroup show Location /
            // "Unknown address" in Edit.
            full.can_set_location = changeInfo
                    && chat.optJSONObject("location") != null;
            full.can_delete_channel = isOwner;
            full.hidden_prehistory =
                    chat.optBoolean("history_hidden", false);
            full.antispam = chat.optBoolean("antispam", false);
            full.participants_hidden =
                    chat.optBoolean("participants_hidden", false);
            full.translations_disabled =
                    chat.optBoolean("translations_disabled", false);
            // Per-account view (v45 chat_members), legacy chat column
            // only as fallback for pre-v45 rows.
            full.view_forum_as_messages = viewer != null
                    && viewer.has("view_forum_as_messages")
                    ? viewer.optBoolean("view_forum_as_messages", false)
                    : chat.optBoolean("view_forum_as_messages", false);
            try {
                if (viewer != null && viewer.has("forum_tabs")) {
                    chat.put("_my_forum_tabs",
                            viewer.optBoolean("forum_tabs", false));
                    chat.put("_my_forum_sidebar",
                            viewer.optBoolean("forum_sidebar", false));
                }
            } catch (Exception ignored) {}
            full.boosts_unrestrict = chat.optInt("boosts_unrestrict", 0);
            full.reactions_limit = chat.optInt("reactions_limit", 0);
            full.paid_reactions_available =
                    chat.optBoolean("paid_reactions_enabled", false);
            String linked = chat.optString("linked_discussion_chat_id", "");
            if (linked != null && !linked.isEmpty()
                    && !"null".equals(linked)) {
                full.linked_chat_id = FlashBridge.longId(linked);
            }
            JSONObject location = chat.optJSONObject("location");
            if (location != null) {
                TLRPC.TL_channelLocation channelLocation =
                        new TLRPC.TL_channelLocation();
                TLRPC.TL_geoPoint point = new TLRPC.TL_geoPoint();
                point.lat = location.optDouble("lat", 0);
                point._long = location.optDouble("long", 0);
                point.access_hash = full.id;
                channelLocation.geo_point = point;
                channelLocation.address = location.optString("address", "");
                full.location = channelLocation;
            }
            JSONObject avail = chat.optJSONObject("available_reactions");
            if (avail != null) {
                String mode = avail.optString("mode", "all");
                if ("none".equals(mode)) {
                    full.available_reactions =
                            new TLRPC.TL_chatReactionsNone();
                } else if ("some".equals(mode)) {
                    TLRPC.TL_chatReactionsSome some =
                            new TLRPC.TL_chatReactionsSome();
                    JSONArray list = avail.optJSONArray("reactions");
                    if (list != null) {
                        for (int i = 0; i < list.length(); i++) {
                            String value = list.optString(i, "");
                            if (value.startsWith("custom:")) {
                                TLRPC.TL_reactionCustomEmoji custom =
                                        new TLRPC.TL_reactionCustomEmoji();
                                try {
                                    custom.document_id = Long.parseLong(
                                            value.substring(7));
                                } catch (Exception ignored) {}
                                some.reactions.add(custom);
                            } else if (!value.isEmpty()) {
                                TLRPC.TL_reactionEmoji emoji =
                                        new TLRPC.TL_reactionEmoji();
                                emoji.emoticon = value;
                                some.reactions.add(emoji);
                            }
                        }
                    }
                    full.available_reactions = some;
                } else {
                    TLRPC.TL_chatReactionsAll all =
                            new TLRPC.TL_chatReactionsAll();
                    all.allow_custom = avail.optBoolean("allow_custom", true);
                    full.available_reactions = all;
                }
            }
            String inviteToken = chat.optString("invite_link_token", "");
            if (inviteToken != null && !inviteToken.isEmpty()
                    && !"null".equals(inviteToken)) {
                TLRPC.TL_chatInviteExported invite =
                        new TLRPC.TL_chatInviteExported();
                invite.link = FlashBridge.profileLinkBase() + "+" + inviteToken;
                invite.admin_id = FlashBridge.longId(
                        chat.optString("owner_id", ""));
                invite.permanent = true;
                invite.date = (int) FlashBridge.epochSeconds(
                        chat.optString("created_at", null));
                full.exported_invite = invite;
            }
            if (chat.optBoolean("is_official", false)) {
                // Original profile banner row (info section shadow
                // text): icon + representative description. Channel/
                // megagroup serialize it (flags2.17); basic TL_chatFull
                // has no such wire field upstream, so there it only
                // shows from the in-memory object.
                String noun = "channel".equals(chat.optString("type"))
                        ? "channel" : "group";
                full.bot_verification =
                        FlashBridge.officialVerification(noun);
                if (channelShape) full.flags2 |= 1 << 17;
            }
            full.can_view_participants = true;
            // Channel/group gift profile + transfer target: without
            // this the original sheet says the channel does not
            // support gifts (v40 owner_chat_id gifts).
            full.stargifts_available = true;
            full.can_set_username = true;
            full.can_delete_channel = true;
            full.notify_settings = new TLRPC.TL_peerNotifySettings();
            if (viewer != null && viewer.optBoolean("is_muted", false)) {
                full.notify_settings.mute_until = Integer.MAX_VALUE;
                full.notify_settings.flags |= 1 << 2;
            }
            full.ttl_period = chat.optInt("ttl_period", 0);
            full.slowmode_seconds = chat.optInt("slow_mode_seconds",
                    chat.optInt("slowmode_seconds", 0));
            if (full.about.isEmpty()) {
                // Server column is description; about is only a fallback.
                String description = FlashBridge.cleanText(
                        chat.optString("description", null));
                full.about = description == null ? "" : description;
            }
            if (full.about.isEmpty() && !chat.has("description")) {
                try {
                    TLRPC.ChatFull cachedFull =
                            org.telegram.messenger.MessagesController
                                    .getInstance(FlashBridge.currentAccount())
                                    .getChatFull(full.id);
                    if (cachedFull != null && cachedFull.about != null) {
                        full.about = cachedFull.about;
                    }
                } catch (Exception ignored) {}
            }
            full.about = FlashBridge.scamAbout(
                    chat.optBoolean("is_scam", false),
                    chat.optBoolean("is_fake", false), full.about);
            String avatar = FlashBridge.cleanText(
                    chat.optString("avatar_url", null));
            if (avatar != null) {
                full.chat_photo = FlashFiles.photo(FlashFiles.mediaJson(
                        "avatars", FlashFiles.avatarPath(avatar), "image/jpeg",
                        640, 640, 0, 0, "avatar.jpg", "photo"));
            }
            if (channelShape) {
                // TL_channelFull: chat_photo and notify_settings serialize
                // UNCONDITIONALLY - a null chat_photo (no avatar, the
                // common case) NPE'd in MessagesStorage.updateChatInfo
                // when entering a channel/megagroup. Never leave it null.
                if (full.chat_photo == null) {
                    full.chat_photo = new TLRPC.TL_photoEmpty();
                }
                full.flags |= 1;          // participants_count
                full.flags |= 1 << 1;     // admins_count
                // Linked discussion group: never set, so the original
                // channel screen had no comments/discussion entry and
                // post replies counters had nowhere to land.
                linked = chat.optString(
                        "linked_discussion_chat_id", "");
                if (linked != null && !linked.isEmpty()
                        && !"null".equals(linked)) {
                    full.linked_chat_id = FlashBridge.longId(linked);
                    full.flags |= 1 << 14;
                }
                if (full.slowmode_seconds > 0) full.flags |= 1 << 17;
                if (full.ttl_period > 0) full.flags |= 1 << 24;
                if (full.exported_invite != null) full.flags |= 1 << 23;
                if (full.linked_chat_id != 0) full.flags |= 1 << 14;
                if (full.location != null) full.flags |= 1 << 15;
                if (full.available_reactions != null) full.flags |= 1 << 30;
                if (full.reactions_limit > 0) full.flags2 |= 1 << 13;
                if (full.boosts_unrestrict > 0) full.flags2 |= 1 << 9;
                // can_view_participants (flag 3) / can_set_username
                // (flag 6) are booleans set from fields in serialize.
            } else {
                // TL_chatFull flag map differs: 2=chat_photo, 3=bot_info,
                // 14=ttl_period. The old shared bits (3/4) meant bot_info
                // and an unused bit here, and ttl was lost.
                if (full.chat_photo != null) full.flags |= 1 << 2;
                if (full.ttl_period > 0) full.flags |= 1 << 14;
            }
            TLRPC.TL_chatParticipants participants = new TLRPC.TL_chatParticipants();
            participants.chat_id = full.id;
            participants.version = 1;
            for (JSONObject member : sortedMembers(members)) {
                String role = member.optString("role", "member");
                long userId = FlashBridge.longId(
                        member.optString("user_id"));
                // Exact custom label or null: never the literal "null"
                // chip, never an empty chip. Original screens render
                // Owner/Admin defaults for creator/admin with no custom
                // label and no chip for ordinary members.
                String rank = FlashBridge.labelOf(member);
                TLRPC.ChatParticipant participant;
                if ("owner".equals(role)) {
                    TLRPC.TL_chatParticipantCreator creator =
                            new TLRPC.TL_chatParticipantCreator();
                    creator.user_id = userId;
                    creator.rank = rank;
                    participant = creator;
                } else if ("admin".equals(role)) {
                    TLRPC.TL_chatParticipantAdmin admin =
                            new TLRPC.TL_chatParticipantAdmin();
                    admin.user_id = userId;
                    admin.inviter_id = userId;
                    admin.date = (int) FlashBridge.epochSeconds(
                            member.optString("joined_at", null));
                    admin.rank = rank;
                    participant = admin;
                } else {
                    TLRPC.TL_chatParticipant normal =
                            new TLRPC.TL_chatParticipant();
                    normal.user_id = userId;
                    normal.inviter_id = userId;
                    normal.date = (int) FlashBridge.epochSeconds(
                            member.optString("joined_at", null));
                    normal.rank = rank;
                    participant = normal;
                }
                participants.participants.add(participant);
            }
            // TL_channelFull has no participants field on the wire,
            // but the in-memory object feeds ProfileActivity members
            // rows / Members tab immediately (cached-first, no empty
            // tab strip oval while getParticipants is in flight).
            // A failed member read preserves cached participants.
            if (participants.participants.isEmpty()
                    && chat.optBoolean("_members_unknown", false)) {
                try {
                    TLRPC.ChatFull cachedFull =
                            org.telegram.messenger.MessagesController
                                    .getInstance(FlashBridge.currentAccount())
                                    .getChatFull(full.id);
                    if (cachedFull != null
                            && cachedFull.participants
                                    instanceof TLRPC.TL_chatParticipants) {
                        participants = (TLRPC.TL_chatParticipants)
                                cachedFull.participants;
                    }
                } catch (Exception ignored) {}
            }
            full.participants = participants;
            applyAvailableReactions(full, chat, channelShape);
            // Stored chat theme / wallpaper (v28 chats columns) so the
            // original chat screen reopens with the applied theme.
            FlashThemes.applyStoredChatTheme(full, chat, channelShape);
            // The viewer's personal theme/background (member choice, or
            // admin choice before v38) wins over the shared row: without
            // this, reopening the chat overwrote the applied theme with
            // the empty shared value and it "did not apply".
            String peerKey = (channelShape ? "channel_" : "chat_") + full.id;
            FlashThemes.applyStoredPersonalTheme(full, peerKey, channelShape, () -> {
            // QR decoration theme from the chats row (v33 share_theme);
            // async only when it is a gift theme to rebuild.
            FlashThemes.applyStoredChatShareTheme(full, chat, () -> {
                loadFullExtras(full, chat, channelShape, () -> {
                    // Real read markers on the full chat: the original
                    // controller advances ticks from
                    // full_chat.read_outbox_max_id on entry; leaving it
                    // 0 (or a faked value) made group/channel ticks lie.
                    FlashBridge.loadReadMarkers(chatUuid,
                            (inboxMax, outboxMax, selfChat) -> {
                                full.read_inbox_max_id = inboxMax;
                                full.read_outbox_max_id = outboxMax;
                                Integer pinnedMsg = FlashBridge
                                        .pinnedMsgByChat[FlashBridge.currentAccount()].get(chatUuid);
                                if (pinnedMsg != null) {
                                    full.pinned_msg_id = pinnedMsg;
                                }
                                // Boost state (v64): boosts_applied
                                // drives the original profile Boost
                                // row/level; never set before, so a
                                // boosted channel looked unboosted.
                                try {
                                    FlashBridge.client().rpc(
                                            "flash_boost_status",
                                            new JSONObject().put(
                                                    "p_chat", chatUuid),
                                            new FlashSupabaseClient
                                                    .Callback<JSONArray>() {
                                                @Override public void
                                                        onSuccess(
                                                        JSONArray rows) {
                                                    JSONObject row =
                                                            rows.length() > 0
                                                            ? rows.optJSONObject(0)
                                                            : null;
                                                    if (row != null) {
                                                        full.boosts_applied =
                                                                row.optInt(
                                                                "boosts", 0);
                                                        if (full.boosts_applied > 0
                                                                && channelShape) {
                                                            full.flags2 |= 1 << 8; // boosts_applied
                                                        }
                                                    }
                                                    finish();
                                                }
                                                @Override public void
                                                        onError(int c,
                                                                String m) {
                                                    finish();
                                                }
                                                private void finish() {
                                                    res.full_chat = full;
                                                    res.chats.add(
                                                            FlashBridge.toChat(
                                                            chat,
                                                            members.length()));
                                                    res.users.addAll(users);
                                                    FlashBridge.ok(cb, res);
                                                }
                                            });
                                } catch (Exception e) {
                                    res.full_chat = full;
                                    res.chats.add(FlashBridge.toChat(chat,
                                            members.length()));
                                    res.users.addAll(users);
                                    FlashBridge.ok(cb, res);
                                }
                            });
                });
            });
            });
        });
    }

    // Allowed reactions on full chat (original picker filtering +
    // ChatReactionsEdit). Was never set: group/channel pickers saw
    // available_reactions=null and showed nothing, and restrictions
    // could not be respected. Source: chats.available_reactions
    // jsonb (v38) when present, else reactions_enabled bool
    // (default enabled = all, the original default).
    static void applyAvailableReactions(TLRPC.ChatFull full,
                                                JSONObject chat,
                                                boolean channel) {
        String mode = "all";
        JSONArray reactions = null;
        // ROOT CAUSE (blank/wrong Reactions screen): limit + paid live
        // in chats.reactions_limit / paid_reactions_enabled columns
        // (what setChatAvailableReactions writes), but this read them
        // from available_reactions json keys "limit"/"paid" that no
        // writer ever set, so every reopen reset slider to default
        // and paid toggle to off.
        int limit = Math.max(0, Math.min(11,
                chat.optInt("reactions_limit", 0)));
        boolean paid = chat.optBoolean("paid_reactions_enabled", false);
        JSONObject stored = chat.optJSONObject("available_reactions");
        if (stored != null) {
            mode = stored.optString("mode", "all");
            reactions = stored.optJSONArray("reactions");
            if (limit == 0) limit = stored.optInt("limit", 0);
            if (!paid) paid = stored.optBoolean("paid", false);
        } else if (chat.has("reactions_enabled")
                && !chat.optBoolean("reactions_enabled", true)) {
            mode = "none";
        }
        if ("none".equals(mode)) {
            full.available_reactions = new TLRPC.TL_chatReactionsNone();
        } else if ("some".equals(mode) && reactions != null) {
            TLRPC.TL_chatReactionsSome some =
                    new TLRPC.TL_chatReactionsSome();
            for (int i = 0; i < reactions.length(); i++) {
                String value = reactions.optString(i, "");
                if (value.isEmpty()) continue;
                if (value.startsWith("custom:")) {
                    try {
                        TLRPC.TL_reactionCustomEmoji custom =
                                new TLRPC.TL_reactionCustomEmoji();
                        custom.document_id =
                                Long.parseLong(value.substring(7));
                        some.reactions.add(custom);
                    } catch (Exception ignored) {}
                } else {
                    TLRPC.TL_reactionEmoji emoji =
                            new TLRPC.TL_reactionEmoji();
                    emoji.emoticon =
                            FlashThemes.normalizeReaction(value);
                    some.reactions.add(emoji);
                }
            }
            full.available_reactions = some.reactions.isEmpty()
                    ? new TLRPC.TL_chatReactionsNone() : some;
        } else {
            full.available_reactions = new TLRPC.TL_chatReactionsAll();
            ((TLRPC.TL_chatReactionsAll) full.available_reactions)
                    .allow_custom = stored == null
                            || stored.optBoolean("allow_custom", true);
        }
        // Paid reactions row in the original channel screen is gated
        // on paid_media_allowed; never setting it hid Enable Paid
        // Reactions entirely (reference shows it). Our server charges
        // Stars for paid reactions (v47), so channels allow it.
        full.paid_media_allowed = channel;
        if (channel) {
            full.flags |= 1 << 30; // available_reactions
            if (limit > 0) {
                full.reactions_limit = limit;
                full.flags2 |= 1 << 13;
            }
            full.paid_reactions_available = paid;
        } else {
            full.flags |= 1 << 18; // available_reactions
            if (limit > 0) {
                full.reactions_limit = limit;
                full.flags |= 1 << 20;
            }
        }
    }

    // Pending join requests + group sticker/emoji packs for ChatFull.
    private static void loadFullExtras(TLRPC.ChatFull full, JSONObject chat,
                                       boolean channel, Runnable done) {
        String chatId = chat.optString("id");
        FlashBridge.client().select("chat_join_requests",
                "chat_id=eq." + chatId + "&status=eq.pending"
                        + "&select=user_id&order=created_at.desc&limit=5",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        if (channel && rows.length() > 0) {
                            full.requests_pending = rows.length();
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row != null) {
                                    full.recent_requesters.add(FlashBridge
                                            .longId(row.optString("user_id")));
                                }
                            }
                            full.flags |= 1 << 28;
                        }
                        loadFullPacks(full, chat, channel, done);
                    }
                    @Override public void onError(int code, String msg) {
                        loadFullPacks(full, chat, channel, done);
                    }
                });
    }

    private static void loadFullPacks(TLRPC.ChatFull full, JSONObject chat,
                                      boolean channel, Runnable done) {
        JSONObject permissions = chat.optJSONObject("permissions");
        String stickerPack = permissions == null ? ""
                : permissions.optString("sticker_pack_id", "");
        String emojiPack = permissions == null ? ""
                : permissions.optString("emoji_pack_id", "");
        ArrayList<String> ids = new ArrayList<>();
        if (!stickerPack.isEmpty() && !"null".equals(stickerPack)) {
            ids.add(stickerPack);
        }
        if (!emojiPack.isEmpty() && !"null".equals(emojiPack)
                && !ids.contains(emojiPack)) {
            ids.add(emojiPack);
        }
        if (ids.isEmpty() || !channel) { done.run(); return; }
        FlashBridge.client().select("sticker_packs",
                "id=in.(" + String.join(",", ids) + ")&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            if (row.optString("id").equals(stickerPack)) {
                                full.stickerset = toStickerSet(row);
                                full.flags |= 1 << 8;
                            }
                            if (row.optString("id").equals(emojiPack)) {
                                full.emojiset = toStickerSet(row);
                                full.flags2 |= 1 << 10;
                            }
                        }
                        done.run();
                    }
                    @Override public void onError(int code, String msg) {
                        done.run();
                    }
                });
    }

    // ChannelParticipant subclasses serialize peer.user_id and original
    // member-list code dereferences participant.peer - setting only
    // user_id left peer null and crashed entering channel/megagroup
    // member surfaces. Always populate both.
    private static TLRPC.TL_peerUser peerUser(long userId) {
        TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
        peer.user_id = userId;
        return peer;
    }

    /** Owner first, then admins, then members by join order. */
    private static ArrayList<JSONObject> sortedMembers(JSONArray members) {
        ArrayList<JSONObject> list = new ArrayList<>();
        if (members != null) {
            for (int i = 0; i < members.length(); i++) {
                JSONObject member = members.optJSONObject(i);
                if (member != null
                        && FlashBridge.cleanText(
                                member.optString("user_id", null)) != null) {
                    list.add(member);
                }
            }
        }
        list.sort((a, b) -> {
            int rankA = roleOrder(a.optString("role", "member"));
            int rankB = roleOrder(b.optString("role", "member"));
            if (rankA != rankB) return Integer.compare(rankA, rankB);
            return a.optString("joined_at", "")
                    .compareTo(b.optString("joined_at", ""));
        });
        return list;
    }

    private static int roleOrder(String role) {
        if ("owner".equals(role)) return 0;
        if ("admin".equals(role)) return 1;
        if ("banned".equals(role)) return 3;
        return 2;
    }

    private static TLRPC.TL_chatAdminRights adminRightsOf(JSONObject member,
                                                          boolean creator) {
        JSONObject json = member == null ? null
                : member.optJSONObject("admin_rights");
        boolean any = false;
        if (json != null) {
            java.util.Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                if (json.optBoolean(keys.next(), false)) { any = true; break; }
            }
        }
        TLRPC.TL_chatAdminRights rights =
                FlashBridge.adminRights(creator || !any);
        if (json != null && any && !creator) {
            rights.change_info = json.optBoolean("change_info", false);
            rights.post_messages = json.optBoolean("post_messages", false);
            rights.edit_messages = json.optBoolean("edit_messages", false);
            rights.delete_messages = json.optBoolean("delete_messages", false);
            rights.ban_users = json.optBoolean("ban_users", false);
            rights.invite_users = json.optBoolean("invite_users", false);
            rights.pin_messages = json.optBoolean("pin_messages", false);
            rights.add_admins = json.optBoolean("add_admins", false);
            rights.manage_call = json.optBoolean("manage_call", false);
            rights.other = json.optBoolean("other", false);
            rights.manage_topics = json.optBoolean("manage_topics", false);
            rights.post_stories = json.optBoolean("post_stories", false);
            rights.edit_stories = json.optBoolean("edit_stories", false);
            rights.delete_stories = json.optBoolean("delete_stories", false);
        }
        rights.anonymous = json != null
                && json.optBoolean("anonymous", false);
        return rights;
    }

    private static TLRPC.ChannelParticipant channelParticipantOf(
            JSONObject member) {
        String role = member.optString("role", "member");
        long userId = FlashBridge.longId(member.optString("user_id"));
        String rank = FlashBridge.labelOf(member);
        int date = (int) FlashBridge.epochSeconds(
                member.optString("joined_at", null));
        if ("owner".equals(role)) {
            TLRPC.TL_channelParticipantCreator creator =
                    new TLRPC.TL_channelParticipantCreator();
            creator.user_id = userId;
            creator.peer = peerUser(userId);
            creator.admin_rights = adminRightsOf(member, true);
            creator.rank = rank;
            if (rank != null) creator.flags |= 1; // rank FLAG_0
            return creator;
        }
        if ("admin".equals(role)) {
            TLRPC.TL_channelParticipantAdmin admin =
                    new TLRPC.TL_channelParticipantAdmin();
            admin.user_id = userId;
            admin.peer = peerUser(userId);
            admin.promoted_by = userId;
            admin.date = date;
            admin.admin_rights = adminRightsOf(member, false);
            admin.rank = rank;
            if (rank != null) admin.flags |= 1 << 2; // rank FLAG_2
            return admin;
        }
        if ("banned".equals(role) || hasExceptionOrRestriction(member)) {
            TLRPC.TL_channelParticipantBanned banned =
                    new TLRPC.TL_channelParticipantBanned();
            banned.peer = peerUser(userId);
            banned.kicked_by = userId;
            banned.date = date;
            banned.banned_rights = FlashBridge.bannedRightsFromJson(
                    member.optJSONObject("banned_rights"));
            if ("banned".equals(role)) {
                banned.banned_rights.view_messages = true;
            }
            banned.rank = rank;
            return banned;
        }
        TLRPC.TL_channelParticipant normal =
                new TLRPC.TL_channelParticipant();
        normal.user_id = userId;
        normal.peer = peerUser(userId);
        normal.date = date;
        normal.rank = rank;
        return normal;
    }

    private static void getParticipants(String chatId,
                                        TLRPC.ChannelParticipantsFilter filter,
                                        int offset, int limit,
                                        RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        FlashBridge.client().select("chats",
                "id=eq." + chatId + "&select=participants_hidden,owner_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray chatRows) {
                        JSONObject chatRow = chatRows.length() > 0
                                ? chatRows.optJSONObject(0) : null;
                        boolean hidden = chatRow != null && chatRow
                                .optBoolean("participants_hidden", false);
                        String ownerId = chatRow == null ? ""
                                : chatRow.optString("owner_id", "");
        FlashBridge.client().select("chat_members",
                "chat_id=eq." + chatId + "&select=*&order=joined_at.asc",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray allMembers) {
                        // participants_hidden: ordinary members see only
                        // owner/admins and themselves (original behavior).
                        String me = FlashBridge.client().getUserId();
                        boolean viewerAdmin = me != null
                                && me.equals(ownerId);
                        for (int i = 0; i < allMembers.length(); i++) {
                            JSONObject m = allMembers.optJSONObject(i);
                            if (m != null && me != null && me.equals(
                                    m.optString("user_id"))
                                    && ("owner".equals(m.optString("role"))
                                    || "admin".equals(
                                            m.optString("role")))) {
                                viewerAdmin = true;
                            }
                        }
                        JSONArray members = allMembers;
                        if (hidden && !viewerAdmin) {
                            members = new JSONArray();
                            for (int i = 0; i < allMembers.length(); i++) {
                                JSONObject m = allMembers.optJSONObject(i);
                                if (m == null) continue;
                                String role = m.optString("role");
                                if ("owner".equals(role)
                                        || "admin".equals(role)
                                        || (me != null && me.equals(
                                                m.optString("user_id")))) {
                                    members.put(m);
                                }
                            }
                        }
                        FlashBridge.registerMembers(chatId, members);
                        ArrayList<JSONObject> all = sortedMembers(members);
                        ArrayList<String> ids = new ArrayList<>();
                        for (JSONObject member : all) {
                            ids.add(member.optString("user_id"));
                        }
                        FlashBridge.loadProfiles(ids, users -> {
                            // Honor the original filter: the admins
                            // loader (sender rank lookup) and the
                            // banned/admin/member lists must not all
                            // receive every member.
                            ArrayList<JSONObject> filtered =
                                    filterMembers(all, filter, users);
                            TLRPC.TL_channels_channelParticipants res =
                                    new TLRPC.TL_channels_channelParticipants();
                            res.count = filtered.size();
                            int from = Math.max(0, offset);
                            int to = limit > 0
                                    ? Math.min(filtered.size(), from + limit)
                                    : filtered.size();
                            Set<Long> included = new HashSet<>();
                            for (int i = from; i < to; i++) {
                                TLRPC.ChannelParticipant participant =
                                        channelParticipantOf(filtered.get(i));
                                res.participants.add(participant);
                                included.add(FlashBridge.longId(
                                        filtered.get(i)
                                                .optString("user_id")));
                            }
                            for (TLRPC.User user : users) {
                                if (included.contains(user.id)) {
                                    res.users.add(user);
                                }
                            }
                            FlashBridge.ok(cb, res);
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void getParticipant(String chatId, String userId,
                                       RequestDelegate cb) {
        if (chatId == null || userId == null) {
            FlashBridge.err(cb, 400, "USER_NOT_PARTICIPANT");
            return;
        }
        FlashBridge.client().select("chat_members",
                "chat_id=eq." + chatId + "&user_id=eq." + userId
                        + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject member = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (member == null) {
                            FlashBridge.err(cb, 400, "USER_NOT_PARTICIPANT");
                            return;
                        }
                        ArrayList<String> ids = new ArrayList<>();
                        ids.add(userId);
                        FlashBridge.loadProfiles(ids, users -> {
                            TLRPC.TL_channels_channelParticipant res =
                                    new TLRPC.TL_channels_channelParticipant();
                            res.participant = participantOf(member);
                            res.users.addAll(users);
                            FlashBridge.ok(cb, res);
                        });
                    }
                    @Override public void onError(int c, String m) {
                        // Background participant probe: never banner.
                        FlashBridge.errSilent(cb, "FLASH_ERROR");
                    }
                });
    }

    private static TLRPC.ChannelParticipant participantOf(JSONObject member) {
        String role = member.optString("role", "member");
        long uid = FlashBridge.longId(member.optString("user_id"));
        int date = (int) FlashBridge.epochSeconds(
                member.optString("joined_at", null));
        if ("owner".equals(role)) {
            TLRPC.TL_channelParticipantCreator creator =
                    new TLRPC.TL_channelParticipantCreator();
            creator.user_id = uid;
            creator.peer = peerUser(uid);
            creator.admin_rights = FlashBridge.adminRights(true);
            creator.rank = FlashBridge.labelOf(member);
            if (creator.rank != null) creator.flags |= 1;
            return creator;
        }
        if ("admin".equals(role)) {
            TLRPC.TL_channelParticipantAdmin admin =
                    new TLRPC.TL_channelParticipantAdmin();
            admin.user_id = uid;
            admin.peer = peerUser(uid);
            admin.promoted_by = uid;
            admin.date = date;
            admin.admin_rights = FlashBridge.adminRightsFromJson(
                    member.optJSONObject("admin_rights"));
            admin.rank = FlashBridge.labelOf(member);
            if (admin.rank != null) admin.flags |= 1 << 2;
            return admin;
        }
        if ("banned".equals(role) || hasExceptionOrRestriction(member)) {
            TLRPC.TL_channelParticipantBanned banned =
                    new TLRPC.TL_channelParticipantBanned();
            banned.peer = peerUser(uid);
            banned.kicked_by = uid;
            banned.date = date;
            banned.banned_rights = FlashBridge.bannedRightsFromJson(
                    member.optJSONObject("banned_rights"));
            if ("banned".equals(role)) {
                banned.banned_rights.view_messages = true;
            }
            return banned;
        }
        TLRPC.TL_channelParticipant normal =
                new TLRPC.TL_channelParticipant();
        normal.user_id = uid;
        normal.peer = peerUser(uid);
        normal.date = date;
        return normal;
    }

    private static ArrayList<JSONObject> filterMembers(
            ArrayList<JSONObject> all,
            TLRPC.ChannelParticipantsFilter filter,
            ArrayList<TLRPC.User> users) {
        ArrayList<JSONObject> result = new ArrayList<>();
        String query = null;
        if (filter instanceof TLRPC.TL_channelParticipantsSearch) {
            query = FlashBridge.cleanText(
                    ((TLRPC.TL_channelParticipantsSearch) filter).q);
            if (query != null) query = query.toLowerCase();
        }
        java.util.Map<Long, TLRPC.User> byId = new java.util.HashMap<>();
        for (TLRPC.User user : users) byId.put(user.id, user);
        for (JSONObject member : all) {
            String role = member.optString("role", "member");
            boolean admin = "owner".equals(role) || "admin".equals(role);
            boolean banned = "banned".equals(role);
            TLRPC.User user = byId.get(FlashBridge.longId(
                    member.optString("user_id")));
            boolean keep;
            if (filter instanceof TLRPC.TL_channelParticipantsAdmins) {
                keep = admin;
            } else if (filter instanceof TLRPC.TL_channelParticipantsKicked) {
                keep = banned;
            } else if (filter instanceof TLRPC.TL_channelParticipantsBanned) {
                keep = !admin && (banned
                        || hasExceptionOrRestriction(member));
            } else if (filter instanceof TLRPC.TL_channelParticipantsBots) {
                keep = user != null && user.bot;
            } else if (query != null) {
                String name = user == null ? ""
                        : ((user.first_name == null ? "" : user.first_name)
                                + " " + (user.last_name == null ? ""
                                        : user.last_name)
                                + " " + (user.username == null ? ""
                                        : user.username)).toLowerCase();
                keep = !banned && name.contains(query);
            } else {
                // Recent/Contacts/Mentions: ordinary member list,
                // banned users belong to the banned list only.
                keep = !banned;
            }
            if (keep) result.add(member);
        }
        return result;
    }

    private static void getParticipant(String chatId,
                                       TLRPC.InputPeer participant,
                                       RequestDelegate cb) {
        FlashBridge.peerIds(participant, (authorId, peerChatId, peer) -> {
            if (chatId == null || authorId == null) {
                FlashBridge.err(cb, 400, "USER_NOT_PARTICIPANT");
                return;
            }
            FlashBridge.client().select("chat_members",
                    "chat_id=eq." + chatId + "&user_id=eq." + authorId
                            + "&select=*",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject member = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (member == null) {
                                FlashBridge.err(cb, 400,
                                        "USER_NOT_PARTICIPANT");
                                return;
                            }
                            FlashBridge.registerMember(chatId, member);
                            ArrayList<String> ids = new ArrayList<>();
                            ids.add(authorId);
                            ArrayList<String> chatIds = new ArrayList<>();
                            chatIds.add(chatId);
                            FlashBridge.loadProfiles(ids, users -> {
                                FlashBridge.loadChats(chatIds, chats -> {
                                    TLRPC.TL_channels_channelParticipant res =
                                            new TLRPC.TL_channels_channelParticipant();
                                    res.participant =
                                            channelParticipantOf(member);
                                    res.users.addAll(users);
                                    res.chats.addAll(chats);
                                    FlashBridge.ok(cb, res);
                                });
                            });
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.errSilent(cb, "FLASH_ERROR");
                        }
                    });
        });
    }

    /**
     * Original member-tag edit (TagEditCell): writes the exact custom
     * label, empty removes it (stored null, never ""/"null"), and
     * answers the original rank update so every open surface refreshes.
     */
    private static void editParticipantRank(TLRPC.InputPeer peer,
                                            TLRPC.InputPeer participant,
                                            String rank,
                                            RequestDelegate cb) {
        FlashBridge.peerIds(peer, (peerAuthor, chatId, peerObj) ->
                FlashBridge.peerIds(participant,
                        (authorId, peerChatId, participantObj) -> {
            if (chatId == null || authorId == null) {
                FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                return;
            }
            String clean = FlashBridge.cleanText(rank);
            try {
                JSONObject patch = new JSONObject().put("custom_title",
                        clean == null ? JSONObject.NULL : clean);
                FlashBridge.client().update("chat_members",
                        "chat_id=eq." + chatId + "&user_id=eq." + authorId,
                        patch,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                if (rows.length() == 0) {
                                    FlashBridge.err(cb, 403,
                                            "CHAT_ADMIN_REQUIRED");
                                    return;
                                }
                                FlashBridge.registerMember(chatId,
                                        rows.optJSONObject(0));
                                TLRPC.TL_updates res =
                                        new TLRPC.TL_updates();
                                org.telegram.tgnet.tl.TL_update
                                        .TL_updateChatParticipantRank update =
                                        new org.telegram.tgnet.tl.TL_update
                                                .TL_updateChatParticipantRank();
                                update.chat_id = FlashBridge.longId(chatId);
                                update.user_id =
                                        FlashBridge.longId(authorId);
                                update.rank = clean;
                                update.version = 1;
                                res.updates.add(update);
                                FlashBridge.ok(cb, res);
                            }
                            @Override public void onError(int code,
                                                          String msg) {
                                FlashBridge.err(cb, 403,
                                        "CHAT_ADMIN_REQUIRED");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        }));
    }

    // ---------- membership ----------

    private static void joinChannel(String chatId, RequestDelegate cb) {
        joinChannel(chatId, false, cb);
    }

    private static void joinChannel(String chatId, boolean forNews,
                                    RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        String me = FlashBridge.client().getUserId();
        FlashBridge.client().select("chats", "id=eq." + chatId + "&select=type,is_public,join_request",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (chat == null) {
                            FlashBridge.err(cb, 403, "CHANNEL_PRIVATE");
                            return;
                        }
                        if ("community".equals(chat.optString("type", ""))
                                || !chat.optBoolean("is_public", false)) {
                            // Invite-only: a community (and any private
                            // chat) is joined through a linked peer /
                            // invite, never by self-joining from the
                            // sheet. RLS already blocks the insert; this
                            // keeps the original error surface honest.
                            // Already-members never reach here (upstream
                            // shows Open, not Join).
                            FlashBridge.client().select("chat_members",
                                    "chat_id=eq." + chatId + "&user_id=eq."
                                            + me + "&select=role",
                                    new FlashSupabaseClient
                                            .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray mine) {
                                            if (mine.length() > 0
                                                    && !"banned".equals(mine
                                                            .optJSONObject(0)
                                                            .optString(
                                                                    "role"))) {
                                                FlashBridge.loadChats(
                                                        single(chatId),
                                                        chats -> {
                                                    TLRPC.TL_updates res =
                                                            new TLRPC
                                                                    .TL_updates();
                                                    res.chats.addAll(chats);
                                                    FlashBridge.ok(cb, res);
                                                });
                                            } else {
                                                FlashBridge.err(cb, 403,
                                                        "CHANNEL_PRIVATE");
                                            }
                                        }
                                        @Override public void onError(
                                                int code, String msg) {
                                            FlashBridge.err(cb, 403,
                                                    "CHANNEL_PRIVATE");
                                        }
                                    });
                            return;
                        }
                        if (chat.optBoolean("join_request", false)) {
                            try {
                                FlashBridge.client().rpc(
                                        "flash_join_request_create",
                                        new JSONObject().put("p_chat", chatId),
                                        new FlashSupabaseClient
                                                .Callback<JSONArray>() {
                                            @Override public void onSuccess(
                                                    JSONArray r) {
                                                FlashBridge.loadChats(
                                                        single(chatId), chats -> {
                                                    TLRPC.TL_updates res =
                                                            new TLRPC.TL_updates();
                                                    for (TLRPC.Chat c : chats) {
                                                        c.left = true;
                                                        c.join_request = true;
                                                    }
                                                    res.chats.addAll(chats);
                                                    FlashBridge.ok(cb, res);
                                                });
                                            }
                                            @Override public void onError(
                                                    int code, String msg) {
                                                settingsError(cb, code, msg);
                                            }
                                        });
                            } catch (Exception e) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                            return;
                        }
                        String role = chat != null
                                && "channel".equals(chat.optString("type"))
                                ? "subscriber" : "member";
                        insertMemberRow(chatId, me, role, () -> {
                            Runnable finish = () ->
                                    FlashBridge.loadChats(single(chatId),
                                            chats -> {
                                                TLRPC.TL_updates res =
                                                        new TLRPC.TL_updates();
                                                for (TLRPC.Chat joined
                                                        : chats) {
                                                    joined.in_news = forNews;
                                                    joined.left = false;
                                                }
                                                res.chats.addAll(chats);
                                                FlashBridge.ok(cb, res);
                                                FlashBridge.loadDialogs(null);
                                            });
                            if (!forNews) {
                                finish.run();
                                return;
                            }
                            try {
                                JSONObject args = new JSONObject()
                                        .put("p_chat", chatId)
                                        .put("p_in_news", true)
                                        .put("p_leave", false);
                                FlashBridge.client().rpc("set_channel_news",
                                        args,
                                        new FlashSupabaseClient
                                                .Callback<JSONArray>() {
                                            @Override public void onSuccess(
                                                    JSONArray rows) {
                                                finish.run();
                                            }
                                            @Override public void onError(
                                                    int code, String msg) {
                                                FlashBridge.err(cb, 500,
                                                        "FLASH_ERROR");
                                            }
                                        });
                            } catch (Exception e) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 403, "CHANNEL_PRIVATE");
                    }
                });
    }

    private static ArrayList<String> single(String value) {
        ArrayList<String> list = new ArrayList<>();
        list.add(value);
        return list;
    }

    private static void leaveChat(String chatId, RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        FlashBridge.client().delete("chat_members",
                "chat_id=eq." + chatId + "&user_id=eq."
                        + FlashBridge.client().getUserId(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        FlashBridge.ok(cb, new TLRPC.TL_updates());
                        FlashBridge.loadDialogs(null);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void addMember(String chatId, TLRPC.InputUser user,
                                  RequestDelegate cb) {
        addMemberRow(chatId, user, cb, () -> {
            TLRPC.TL_messages_invitedUsers res = new TLRPC.TL_messages_invitedUsers();
            res.updates = new TLRPC.TL_updates();
            FlashBridge.ok(cb, res);
            FlashBridge.loadDialogs(null);
        });
    }

    private static void addMemberRow(String chatId, TLRPC.InputUser user,
                                     RequestDelegate cb, Runnable done) {
        String userId = user instanceof TLRPC.TL_inputUserSelf
                ? FlashBridge.client().getUserId()
                : FlashBridge.uuidForLong(user.user_id);
        if (chatId == null || userId == null) { done.run(); return; }
        // Insert, never upsert: upserting an existing member rewrote their
        // role to "member", silently demoting the owner/admin who was
        // re-added. Role follows chat type (channel = subscriber).
        FlashBridge.client().select("chats", "id=eq." + chatId + "&select=type,is_public,join_request",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (chat == null) {
                            FlashBridge.err(cb, 403, "CHANNEL_PRIVATE");
                            return;
                        }
                        if (chat.optBoolean("join_request", false)) {
                            try {
                                FlashBridge.client().rpc(
                                        "flash_join_request_create",
                                        new JSONObject().put("p_chat", chatId),
                                        new FlashSupabaseClient
                                                .Callback<JSONArray>() {
                                            @Override public void onSuccess(
                                                    JSONArray r) {
                                                FlashBridge.loadChats(
                                                        single(chatId), chats -> {
                                                    TLRPC.TL_updates res =
                                                            new TLRPC.TL_updates();
                                                    for (TLRPC.Chat c : chats) {
                                                        c.left = true;
                                                        c.join_request = true;
                                                    }
                                                    res.chats.addAll(chats);
                                                    FlashBridge.ok(cb, res);
                                                });
                                            }
                                            @Override public void onError(
                                                    int code, String msg) {
                                                settingsError(cb, code, msg);
                                            }
                                        });
                            } catch (Exception e) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                            return;
                        }
                        String role = chat != null
                                && "channel".equals(chat.optString("type"))
                                ? "subscriber" : "member";
                        insertMemberRow(chatId, userId, role, done);
                    }
                    @Override public void onError(int code, String msg) {
                        insertMemberRow(chatId, userId, "member", done);
                    }
                });
    }

    private static void insertMemberRow(String chatId, String userId,
                                        String role, Runnable done) {
        try {
            JSONObject row = new JSONObject()
                    .put("chat_id", chatId)
                    .put("user_id", userId)
                    .put("role", role);
            FlashBridge.client().insert("chat_members", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) { done.run(); }
                        // Already a member: keep the existing role.
                        @Override public void onError(int code, String msg) { done.run(); }
                    });
        } catch (Exception e) {
            done.run();
        }
    }

    private static void removeMember(String chatId, TLRPC.InputUser user,
                                     RequestDelegate cb) {
        String userId = user instanceof TLRPC.TL_inputUserSelf
                ? FlashBridge.client().getUserId()
                : FlashBridge.uuidForLong(user.user_id);
        if (chatId == null || userId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        memberRole(chatId, userId, role -> {
            if ("owner".equals(role)
                    && !userId.equals(FlashBridge.client().getUserId())) {
                FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
                return;
            }
            FlashBridge.client().delete("chat_members",
                    "chat_id=eq." + chatId + "&user_id=eq." + userId,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLRPC.TL_updates());
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
                        }
                    });
        });
    }


    private static String channelId(TLRPC.InputChannel channel) {
        return channel == null ? null
                : FlashBridge.uuidForLong(channel.channel_id);
    }

    // Server exceptions carry the original TL error text; surface it
    // instead of a generic code the original screen cannot explain.
    private static void settingsError(RequestDelegate cb, String msg) {
        settingsError(cb, 500, msg);
    }

    private static void settingsError(RequestDelegate cb, int code, String msg) {
        String m = msg == null ? "" : msg;
        String[] known = {"CHAT_ADMIN_REQUIRED", "USERNAME_OCCUPIED",
                "USERNAME_INVALID", "CHAT_ID_INVALID", "USER_NOT_PARTICIPANT",
                "INVITE_HASH_INVALID", "INVITE_HASH_EXPIRED",
                "USER_BANNED_IN_CHANNEL", "LINK_NOT_MODIFIED",
                "CHANNEL_INVALID", "TOPIC_DELETED",
                "CHANNEL_ALREADY_LINKED", "CHANNELS_TOO_MUCH",
                "CHANNEL_PRIVATE", "PEER_ID_INVALID",
                "CHAT_FORWARDS_RESTRICTED", "PREMIUM_ACCOUNT_REQUIRED",
                "MSG_ID_INVALID", "PERM_EXCEPTIONS_DISABLED",
                "USER_ADMIN_INVALID", "UNTIL_DATE_INVALID"};
        for (String text : known) {
            if (m.contains(text)) {
                FlashBridge.err(cb, 403, text);
                return;
            }
        }
        FlashBridge.err(cb, code == 401 ? 401 : 403, "CHAT_ADMIN_REQUIRED");
    }

    private static void memberSettings(String chatId, String userId,
                                       String role, JSONObject adminRights,
                                       JSONObject bannedRights, String rank,
                                       RequestDelegate cb) {
        if (chatId == null || userId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId)
                    .put("p_user", userId);
            if (role != null) args.put("p_role", role);
            if (adminRights != null) args.put("p_admin_rights", adminRights);
            if (bannedRights != null) args.put("p_banned_rights", bannedRights);
            if (rank != null) args.put("p_rank", rank);
            FlashBridge.client().rpc("flash_member_settings", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            chatUpdates(chatId, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void chatUpdates(String chatId, RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        ArrayList<String> ids = new ArrayList<>();
        ids.add(chatId);
        FlashBridge.loadChats(ids, chats -> {
            TLRPC.TL_updates res = new TLRPC.TL_updates();
            res.chats.addAll(chats);
            FlashBridge.ok(cb, res);
            FlashBridge.loadDialogs(null);
        });
    }

    private static void transferOwnership(String chatId,
                                          TLRPC.InputUser user,
                                          RequestDelegate cb) {
        String userId = user instanceof TLRPC.TL_inputUserSelf
                ? FlashBridge.client().getUserId()
                : FlashBridge.uuidForLong(user.user_id);
        if (chatId == null || userId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        try {
            FlashBridge.client().rpc("flash_transfer_ownership",
                    new JSONObject().put("p_chat", chatId)
                            .put("p_user", userId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            chatUpdates(chatId, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void editAdmin(String chatId, TLRPC.InputUser user,
                                  TLRPC.TL_chatAdminRights rights, String rank,
                                  RequestDelegate cb) {
        String userId = user instanceof TLRPC.TL_inputUserSelf
                ? FlashBridge.client().getUserId()
                : FlashBridge.uuidForLong(user.user_id);
        boolean promote = rights != null && (rights.change_info
                || rights.post_messages || rights.edit_messages
                || rights.delete_messages || rights.ban_users
                || rights.invite_users || rights.pin_messages
                || rights.add_admins || rights.manage_call || rights.other
                || rights.manage_topics || rights.post_stories
                || rights.edit_stories || rights.delete_stories);
        // Role follows the chat type on demotion (channel subscriber).
        FlashBridge.client().select("chats", "id=eq." + chatId + "&select=type",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        String role = promote ? "admin"
                                : chat != null && "channel".equals(
                                        chat.optString("type"))
                                        ? "subscriber" : "member";
                        memberSettings(chatId, userId, role,
                                adminRightsJson(rights), null, rank, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        memberSettings(chatId, userId,
                                promote ? "admin" : "member",
                                adminRightsJson(rights), null, rank, cb);
                    }
                });
    }

    private interface RoleCallback { void onRole(String role); }

    private static void memberRole(String chatId, String userId,
                                   RoleCallback callback) {
        if (chatId == null || userId == null) {
            callback.onRole(null);
            return;
        }
        FlashBridge.client().select("chat_members",
                "chat_id=eq." + chatId + "&user_id=eq." + userId + "&select=role",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        callback.onRole(row == null ? null
                                : row.optString("role", null));
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onRole(null);
                    }
                });
    }

    private static JSONObject adminRightsJson(TLRPC.TL_chatAdminRights rights) {
        JSONObject json = new JSONObject();
        if (rights == null) return json;
        try {
            json.put("change_info", rights.change_info)
                .put("post_messages", rights.post_messages)
                .put("edit_messages", rights.edit_messages)
                .put("delete_messages", rights.delete_messages)
                .put("ban_users", rights.ban_users)
                .put("invite_users", rights.invite_users)
                .put("pin_messages", rights.pin_messages)
                .put("add_admins", rights.add_admins)
                .put("anonymous", rights.anonymous)
                .put("manage_call", rights.manage_call)
                .put("other", rights.other)
                .put("manage_topics", rights.manage_topics)
                .put("post_stories", rights.post_stories)
                .put("edit_stories", rights.edit_stories)
                .put("delete_stories", rights.delete_stories)
                .put("manage_direct_messages", rights.manage_direct_messages)
                .put("manage_linked_peers", rights.manage_linked_peers);
        } catch (Exception ignored) {}
        return json;
    }

    private static void editBanned(String chatId, TLRPC.InputPeer participant,
                                   TLRPC.TL_chatBannedRights rights,
                                   RequestDelegate cb) {
        // Original per-member rights screen = permission exception:
        // expand or narrow one member without admin, optional expiry
        // (until_date). Block (view_messages) stays the legacy ban;
        // until_date == -1 is the original "delete from list" action
        // (ChatUsersActivity.deletePeer) = revoke the exception.
        FlashBridge.peerIds(participant, (authorId, peerChatId, peer) -> {
            if (chatId == null || authorId == null) {
                FlashBridge.err(cb, 400, "USER_ID_INVALID");
                return;
            }
            if (rights != null && rights.until_date == -1) {
                permExceptionRpc("flash_perm_exception_revoke", chatId,
                        authorId, null, 0, cb);
                return;
            }
            if (rights != null && rights.view_messages) {
                memberSettings(chatId, authorId, null, null,
                        FlashBridge.jsonFromBannedRights(rights), null, cb);
                return;
            }
            permExceptionRpc("flash_perm_exception_set", chatId, authorId,
                    FlashBridge.jsonFromBannedRights(rights),
                    rights == null ? 0 : rights.until_date, cb);
        });
    }

    private static void permExceptionRpc(String fn, String chatId,
                                         String userId, JSONObject rights,
                                         int untilDate, RequestDelegate cb) {
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId)
                    .put("p_user", userId);
            if (rights != null) {
                args.put("p_rights", rights);
                if (untilDate > 0) {
                    java.text.SimpleDateFormat fmt =
                            new java.text.SimpleDateFormat(
                                    "yyyy-MM-dd'T'HH:mm:ss'Z'",
                                    java.util.Locale.US);
                    fmt.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
                    args.put("p_until", fmt.format(
                            new java.util.Date(untilDate * 1000L)));
                }
            }
            FlashBridge.client().rpc(fn, args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            chatUpdates(chatId, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    /** Member carries an active exception or a legacy restriction. */
    private static boolean hasExceptionOrRestriction(JSONObject member) {
        JSONObject banned = member.optJSONObject("banned_rights");
        if (banned == null) return false;
        if (FlashBridge.exceptionActive(banned)) return true;
        if (banned.optBoolean("_exception", false)) {
            banned = banned.optJSONObject("_prev");
            if (banned == null) return false;
        }
        java.util.Iterator<String> keys = banned.keys();
        while (keys.hasNext()) {
            if (banned.optBoolean(keys.next(), false)) return true;
        }
        return false;
    }

    private static void editChat(String chatId, JSONObject patch, RequestDelegate cb) {
        editChat(chatId, patch, cb, false);
    }

    private static void editChat(String chatId, JSONObject patch, RequestDelegate cb,
                                 boolean boolResult) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        // Save from a poisoned/blank edit screen must never persist a
        // blank overwrite (server v58 guard is the second line).
        // Description/avatar/username blank stays an explicit clear
        // from the original edit screen; title can never be blank.
        if (patch != null && patch.has("title")) {
            String title = FlashBridge.cleanText(
                    patch.optString("title", null));
            if (title == null) {
                FlashBridge.err(cb, 400, "CHAT_TITLE_INVALID");
                FlashBridge.healChatIdentity(chatId);
                return;
            }
        }
        // One guarded server write (v38 flash_chat_settings): rights are
        // checked per field and a refusal is a real TL error. The old
        // direct update matched zero rows for every non-owner admin and
        // PostgREST still answered success, so settings reverted.
        try {
            FlashBridge.client().rpc("flash_chat_settings",
                    new JSONObject().put("p_chat", chatId)
                            .put("p_patch", patch),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject chat = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (chat == null) {
                                FlashBridge.err(cb, 403,
                                        "CHAT_ADMIN_REQUIRED");
                                return;
                            }
                            if (boolResult) {
                                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            } else {
                                TLRPC.TL_updates res = new TLRPC.TL_updates();
                                res.chats.add(FlashBridge.toChat(chat, 0));
                                FlashBridge.ok(cb, res);
                            }
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void editChatPhoto(String chatId, TLRPC.InputChatPhoto photo,
                                      RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "PHOTO_INVALID");
            return;
        }
        if (photo instanceof TLRPC.TL_inputChatPhotoEmpty) {
            // Delete photo from the original edit screen.
            setChatPhoto(chatId, null, null, cb);
            return;
        }
        if (photo instanceof TLRPC.TL_inputChatPhoto
                && ((TLRPC.TL_inputChatPhoto) photo).id != null) {
            String[] ref = FlashFiles.parseReference(
                    ((TLRPC.TL_inputChatPhoto) photo).id.file_reference);
            if (ref != null && "avatars".equals(ref[0])) {
                // Reuse an earlier chat photo from the original picker.
                setChatPhoto(chatId, ref[1], null, cb);
                return;
            }
        }
        TLRPC.InputFile photoFile = photo instanceof TLRPC.TL_inputChatUploadedPhoto
                ? ((TLRPC.TL_inputChatUploadedPhoto) photo).file : null;
        if (photoFile == null) {
            // Video/emoji-markup-only avatars have no still image to
            // store in avatar_url yet; say so instead of faking success.
            FlashBridge.err(cb, 400, "PHOTO_INVALID");
            return;
        }
        byte[] bytes = FlashFiles.assemble(photoFile);
        if (bytes == null || bytes.length == 0) {
            FlashBridge.err(cb, 400, "PHOTO_INVALID");
            return;
        }
        String me = FlashBridge.client().getUserId();
        if (me == null) {
            FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
            return;
        }
        String mime = FlashFiles.mime(photoFile.name, null);
        if (!mime.startsWith("image/")) mime = "image/jpeg";
        // ROOT CAUSE of "group/channel photo never sets": the avatars
        // bucket write policy requires the first folder to be the
        // uploader's own uid (avatars_write_own), but chat photos were
        // uploaded under "<chatId>/..." so Storage denied every upload
        // (creation and edit alike) while user photos under "<uid>/..."
        // worked. Keep the chat id as the second folder for ownership
        // checks in set_chat_photo (v38) and cleanup.
        String path = FlashFiles.newPath(me + "/chat-" + chatId,
                photoFile.name, mime);
        FlashFiles.upload("avatars", path, bytes, mime, () -> {
            FlashFiles.forget(photoFile);
            setChatPhoto(chatId, path, path, cb);
        }, () -> FlashBridge.err(cb, 500, "FLASH_ERROR"));
    }

    /**
     * Persist avatar_url (null = remove). Preferred path is the v38
     * set_chat_photo RPC, which lets the chat owner and admins with
     * change_info edit the photo and validates the storage path. Until
     * v38 is applied the RPC is missing, so fall back to the direct
     * chats update (chat owner / platform admin under current RLS).
     * A denied write is reported as CHAT_ADMIN_REQUIRED and the just
     * uploaded file is removed again; the previous own-folder file is
     * deleted after a successful replace/remove.
     */
    private static void setChatPhoto(String chatId, String newPath,
                                     String uploadedPath, RequestDelegate cb) {
        FlashBridge.client().select("chats",
                "id=eq." + chatId + "&select=avatar_url",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        String old = row == null ? null
                                : FlashFiles.avatarPath(
                                        row.optString("avatar_url", null));
                        setChatPhotoRpc(chatId, newPath, uploadedPath, old, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        setChatPhotoRpc(chatId, newPath, uploadedPath, null, cb);
                    }
                });
    }

    private static void setChatPhotoRpc(String chatId, String newPath,
                                        String uploadedPath, String oldPath,
                                        RequestDelegate cb) {
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId)
                    .put("p_avatar_url", newPath == null
                            ? JSONObject.NULL : newPath);
            FlashBridge.client().rpc("set_chat_photo", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            if (rows.length() > 0) {
                                chatPhotoDone(rows.optJSONObject(0),
                                        newPath, oldPath, cb);
                            } else {
                                setChatPhotoDirect(chatId, newPath,
                                        uploadedPath, oldPath, cb);
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            // RPC missing (pre-v38) or permission denied:
                            // the direct update decides under current RLS.
                            setChatPhotoDirect(chatId, newPath,
                                    uploadedPath, oldPath, cb);
                        }
                    });
        } catch (Exception e) {
            setChatPhotoDirect(chatId, newPath, uploadedPath, oldPath, cb);
        }
    }

    private static void setChatPhotoDirect(String chatId, String newPath,
                                           String uploadedPath,
                                           String oldPath,
                                           RequestDelegate cb) {
        try {
            JSONObject patch = new JSONObject().put("avatar_url",
                    newPath == null ? JSONObject.NULL : newPath);
            FlashBridge.client().update("chats", "id=eq." + chatId, patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            if (rows.length() == 0) {
                                // RLS denial (non-admin): honest error,
                                // and do not leave the upload behind.
                                if (uploadedPath != null) {
                                    FlashFiles.delete("avatars",
                                            uploadedPath);
                                }
                                FlashBridge.err(cb, 403,
                                        "CHAT_ADMIN_REQUIRED");
                                return;
                            }
                            chatPhotoDone(rows.optJSONObject(0),
                                    newPath, oldPath, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            if (uploadedPath != null) {
                                FlashFiles.delete("avatars", uploadedPath);
                            }
                            FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void chatPhotoDone(JSONObject chat, String newPath,
                                      String oldPath, RequestDelegate cb) {
        TLRPC.TL_updates res = new TLRPC.TL_updates();
        if (chat != null) res.chats.add(FlashBridge.toChat(chat, 0));
        FlashBridge.ok(cb, res);
        FlashBridge.loadDialogs(null);
        String me = FlashBridge.client().getUserId();
        if (oldPath != null && !oldPath.equals(newPath) && me != null
                && oldPath.startsWith(me + "/")) {
            FlashFiles.delete("avatars", oldPath);
        }
    }

    private static void deleteHistory(String chatId, boolean revoke,
                                      RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        // Original semantics (v50 flash_delete_history): revoke in a
        // direct chat deletes for both, group/channel revoke needs
        // admin, otherwise delete-for-me tombstones. The old code
        // hard-DELETEd every message row for everyone regardless of
        // the flag (and usually failed RLS, resurrecting history).
        try {
            FlashBridge.client().rpc("flash_delete_history",
                    new JSONObject().put("p_chat", chatId)
                            .put("p_revoke", revoke),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLRPC.TL_messages_affectedHistory res =
                                new TLRPC.TL_messages_affectedHistory();
                        res.pts = 1;
                        res.pts_count = rows.length() > 0
                                ? rows.optInt(0, 0) : 0;
                        res.offset = 0;
                        FlashBridge.ok(cb, res);
                        FlashBridge.loadDialogs(null);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
                    }
                });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    // ---------- invite links / join requests / topics / discussion ----------

    private static TLRPC.TL_chatInviteExported inviteExported(JSONObject row) {
        TLRPC.TL_chatInviteExported res = new TLRPC.TL_chatInviteExported();
        res.link = FlashBridge.profileLinkBase() + "+"
                + row.optString("token", "");
        res.admin_id = FlashBridge.longId(row.optString("created_by", ""));
        res.date = (int) FlashBridge.epochSeconds(row.optString("created_at", null));
        res.revoked = row.optBoolean("revoked", false);
        res.permanent = row.optBoolean("is_primary", false);
        res.request_needed = row.optBoolean("request_needed", false);
        String expire = row.optString("expire_at", "");
        if (expire != null && !expire.isEmpty() && !"null".equals(expire)) {
            res.expire_date = (int) FlashBridge.epochSeconds(expire);
            res.flags |= 1 << 1;
        }
        res.usage_limit = row.optInt("usage_limit", 0);
        if (res.usage_limit > 0) res.flags |= 1 << 2;
        res.usage = row.optInt("used_count", 0);
        if (res.usage > 0) res.flags |= 1 << 3;
        res.title = row.optString("title", "");
        if (res.title != null && !res.title.isEmpty()) res.flags |= 1 << 8;
        return res;
    }

    private static String inviteToken(String link) {
        if (link == null) return "";
        int plus = link.lastIndexOf('+');
        return plus >= 0 ? link.substring(plus + 1) : link;
    }

    private static void exportInvite(String chatId,
                                     TLRPC.TL_messages_exportChatInvite req,
                                     RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        boolean primary = req == null || (req.expire_date == 0 && req.usage_limit == 0
                && !req.request_needed
                && (req.title == null || req.title.isEmpty()));
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId)
                    .put("p_primary", primary)
                    .put("p_title", req == null || req.title == null
                            ? "" : req.title)
                    .put("p_usage_limit", req == null ? 0 : req.usage_limit)
                    .put("p_request_needed", req != null && req.request_needed);
            if (req != null && req.expire_date > 0) {
                args.put("p_expire_at", java.time.Instant.ofEpochSecond(
                        req.expire_date).toString());
            }
            FlashBridge.client().rpc("flash_invite_create", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (row == null) {
                                FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
                            } else {
                                FlashBridge.ok(cb, inviteExported(row));
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void exportedInvites(String chatId, boolean revoked,
                                        RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        FlashBridge.client().select("chat_invites",
                "chat_id=eq." + chatId + "&revoked=eq." + revoked
                        + "&select=*&order=created_at.desc",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLRPC.TL_messages_exportedChatInvites res =
                                new TLRPC.TL_messages_exportedChatInvites();
                        ArrayList<String> adminIds = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            res.invites.add(inviteExported(row));
                            String admin = row.optString("created_by", "");
                            if (!admin.isEmpty() && !adminIds.contains(admin)) {
                                adminIds.add(admin);
                            }
                        }
                        res.count = res.invites.size();
                        FlashBridge.loadProfiles(adminIds, users -> {
                            res.users.addAll(users);
                            FlashBridge.ok(cb, res);
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        settingsError(cb, code, msg);
                    }
                });
    }

    private static void editInvite(String chatId,
                                   TLRPC.TL_messages_editExportedChatInvite req,
                                   RequestDelegate cb) {
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId)
                    .put("p_token", inviteToken(req.link));
            if ((req.flags & 16) != 0) args.put("p_title", req.title);
            if ((req.flags & 1) != 0) {
                args.put("p_expire_at", req.expire_date > 0
                        ? java.time.Instant.ofEpochSecond(req.expire_date)
                                .toString()
                        : "1970-01-01T00:00:00Z");
            }
            if ((req.flags & 2) != 0) args.put("p_usage_limit", req.usage_limit);
            if ((req.flags & 8) != 0) {
                args.put("p_request_needed", req.request_needed);
            }
            if (req.revoked) args.put("p_revoked", true);
            FlashBridge.client().rpc("flash_invite_edit", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (row == null) {
                                FlashBridge.err(cb, 400, "INVITE_HASH_INVALID");
                            } else {
                                FlashBridge.ok(cb, inviteExported(row));
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void deleteInvite(String chatId, String link,
                                     RequestDelegate cb) {
        try {
            FlashBridge.client().rpc("flash_invite_edit",
                    new JSONObject().put("p_chat", chatId)
                            .put("p_token", inviteToken(link))
                            .put("p_revoked", true),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void inviteImporters(String chatId, boolean requested,
                                        RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        String query = requested
                ? "chat_id=eq." + chatId + "&status=eq.pending&select=*"
                        + "&order=created_at.desc"
                : "chat_id=eq." + chatId + "&select=*&order=joined_at.desc";
        String table = requested ? "chat_join_requests" : "chat_members";
        FlashBridge.client().select(table, query,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLRPC.TL_messages_chatInviteImporters res =
                                new TLRPC.TL_messages_chatInviteImporters();
                        ArrayList<String> ids = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            TLRPC.TL_chatInviteImporter importer =
                                    new TLRPC.TL_chatInviteImporter();
                            importer.user_id = FlashBridge.longId(
                                    row.optString("user_id", ""));
                            importer.date = (int) FlashBridge.epochSeconds(
                                    row.optString(requested ? "created_at"
                                            : "joined_at", null));
                            importer.requested = requested;
                            res.importers.add(importer);
                            ids.add(row.optString("user_id", ""));
                        }
                        res.count = res.importers.size();
                        FlashBridge.loadProfiles(ids, users -> {
                            res.users.addAll(users);
                            FlashBridge.ok(cb, res);
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        settingsError(cb, code, msg);
                    }
                });
    }

    private static void decideJoinRequest(String chatId, String userId,
                                          boolean approved,
                                          RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId)
                    .put("p_approved", approved);
            if (userId != null) args.put("p_user", userId);
            FlashBridge.client().rpc("flash_join_request_decide", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            chatUpdates(chatId, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void importInvite(String hash, RequestDelegate cb) {
        String token = inviteToken(hash == null ? "" : hash);
        try {
            FlashBridge.client().rpc("flash_invite_join",
                    new JSONObject().put("p_token", token),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            String chatId = row == null ? null
                                    : row.optString("chat_id", null);
                            String status = row == null ? ""
                                    : row.optString("status", "");
                            if (chatId == null || chatId.isEmpty()) {
                                FlashBridge.err(cb, 400, "INVITE_HASH_INVALID");
                                return;
                            }
                            if ("requested".equals(status)) {
                                // Original join-request state: a pending
                                // request, not a joined dialog.
                                TLRPC.TL_updates res = new TLRPC.TL_updates();
                                ArrayList<String> ids = new ArrayList<>();
                                ids.add(chatId);
                                FlashBridge.loadChats(ids, chats -> {
                                    for (TLRPC.Chat chat : chats) {
                                        chat.left = true;
                                        chat.join_request = true;
                                    }
                                    res.chats.addAll(chats);
                                    FlashBridge.ok(cb, res);
                                });
                                return;
                            }
                            chatUpdates(chatId, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void checkInvite(String hash, RequestDelegate cb) {
        String token = inviteToken(hash == null ? "" : hash);
        try {
            FlashBridge.client().rpc("flash_invite_preview",
                    new JSONObject().put("p_token", token),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject chat = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (chat == null) {
                                FlashBridge.err(cb, 400, "INVITE_HASH_INVALID");
                                return;
                            }
                            TLRPC.TL_chatInvite res = new TLRPC.TL_chatInvite();
                            res.title = chat.optString("title", "");
                            String about = chat.optString("description", "");
                            res.scam = chat.optBoolean("is_scam", false);
                            res.fake = chat.optBoolean("is_fake", false);
                            res.about = FlashBridge.scamAbout(res.scam,
                                    res.fake,
                                    about == null || "null".equals(about)
                                            ? "" : about);
                            String type = chat.optString("type", "group");
                            res.channel = !"group".equals(type)
                                    && !"direct".equals(type);
                            res.broadcast = "channel".equals(type);
                            res.megagroup = "megagroup".equals(type)
                                    || "forum".equals(type);
                            res.request_needed =
                                    chat.optBoolean("join_request", false);
                            TLRPC.TL_photo photo = FlashFiles.avatarPhoto(
                                    chat.optString("avatar_url", null));
                            res.photo = photo != null ? photo
                                    : new TLRPC.TL_photoEmpty();
                            res.participants_count =
                                    chat.optInt("participants_count", 0);
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void groupsForDiscussion(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashBridge.client().select("chat_members",
                "user_id=eq." + me + "&role=in.(owner,admin)&select=chat_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ArrayList<String> ids = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row != null) ids.add(row.optString("chat_id"));
                        }
                        if (ids.isEmpty()) {
                            FlashBridge.ok(cb, new TLRPC.TL_messages_chats());
                            return;
                        }
                        FlashBridge.client().select("chats",
                                "id=in.(" + String.join(",", ids) + ")"
                                        + "&type=in.(megagroup,forum,group)"
                                        + "&select=*",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray chats) {
                                        TLRPC.TL_messages_chats res =
                                                new TLRPC.TL_messages_chats();
                                        for (int i = 0; i < chats.length(); i++) {
                                            JSONObject chat = chats.optJSONObject(i);
                                            if (chat != null) {
                                                res.chats.add(FlashBridge
                                                        .toChat(chat, 0));
                                            }
                                        }
                                        FlashBridge.ok(cb, res);
                                    }
                                    @Override public void onError(int c, String m) {
                                        FlashBridge.ok(cb,
                                                new TLRPC.TL_messages_chats());
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TLRPC.TL_messages_chats());
                    }
                });
    }

    private static void adminedPublicChannels(boolean forCommunityPeer,
                                              RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (forCommunityPeer) {
            // Original Add-chat-to-community list: chats I CREATED,
            // private groups included (basic groups convert on link).
            // The public-only query hid every private group/channel.
            try {
                FlashBridge.client().rpc("community_admined_chats",
                        new JSONObject(),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                TLRPC.TL_messages_chats res =
                                        new TLRPC.TL_messages_chats();
                                for (int i = 0; i < rows.length(); i++) {
                                    JSONObject chat =
                                            rows.optJSONObject(i);
                                    if (chat != null) {
                                        res.chats.add(FlashBridge.toChat(
                                                chat, chat.optInt(
                                                        "_participants_count",
                                                        0)));
                                    }
                                }
                                FlashBridge.ok(cb, res);
                            }
                            @Override public void onError(int code,
                                                          String msg) {
                                FlashCommunities.error(cb, code, msg);
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return;
        }
        FlashBridge.client().select("chats",
                "owner_id=eq." + me + "&is_public=eq.true"
                        + "&type=in.(channel,megagroup,forum)&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLRPC.TL_messages_chats res =
                                new TLRPC.TL_messages_chats();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject chat = rows.optJSONObject(i);
                            if (chat != null) {
                                res.chats.add(FlashBridge.toChat(chat, 0));
                            }
                        }
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TLRPC.TL_messages_chats());
                    }
                });
    }

    private interface TopicIdCallback { void onTopic(String topicId); }

    /** Per-account forum view (v45): view-as-messages / tabs / sidebar. */
    private static void forumView(String chatId, Boolean viewAsMessages,
                                  Boolean tabs, Boolean sidebar,
                                  RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId);
            args.put("p_view_as_messages", viewAsMessages == null
                    ? JSONObject.NULL : viewAsMessages);
            args.put("p_tabs", tabs == null ? JSONObject.NULL : tabs);
            args.put("p_sidebar", sidebar == null ? JSONObject.NULL : sidebar);
            FlashBridge.client().rpc("flash_forum_view", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            chatUpdates(chatId, cb);
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void reorderTopics(String chatId,
                                      ArrayList<Integer> order,
                                      RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        // TL topic ids are root seqs (1 = General); resolve to rows.
        FlashBridge.client().select("forum_topics",
                "chat_id=eq." + chatId + "&select=id,root_seq,is_general",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        java.util.Map<Integer, String> bySeq =
                                new java.util.HashMap<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            int seq = row.optBoolean("is_general", false) ? 1
                                    : (int) row.optLong("root_seq", 0);
                            if (seq != 0) {
                                bySeq.put(seq, row.optString("id", null));
                            }
                        }
                        JSONArray ids = new JSONArray();
                        if (order != null) {
                            for (Integer id : order) {
                                String uuid = id == null ? null : bySeq.get(id);
                                if (uuid != null) ids.put(uuid);
                            }
                        }
                        try {
                            FlashBridge.client().rpc("flash_topic_reorder",
                                    new JSONObject().put("p_chat", chatId)
                                            .put("p_topics", ids),
                                    new FlashSupabaseClient
                                            .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray r) {
                                            FlashBridge.ok(cb,
                                                    new TLRPC.TL_updates());
                                        }
                                        @Override public void onError(
                                                int c, String m) {
                                            settingsError(cb, m);
                                        }
                                    });
                        } catch (Exception e) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    }
                    @Override public void onError(int c, String m) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void topicUuid(String chatId, int topicId,
                                  TopicIdCallback callback) {
        // TL topic id = root service seq (1 = General), never the
        // forum_topics uuid hash the old build used.
        String filter = topicId == 1
                ? "chat_id=eq." + chatId + "&is_general=eq.true&select=id"
                : "chat_id=eq." + chatId + "&root_seq=eq." + topicId
                        + "&select=id";
        FlashBridge.client().select("forum_topics", filter,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        callback.onTopic(row == null ? null
                                : row.optString("id", null));
                    }
                    @Override public void onError(int c, String m) {
                        callback.onTopic(null);
                    }
                });
    }

    private static TLRPC.TL_peerNotifySettings topicNotify(JSONObject json) {
        TLRPC.TL_peerNotifySettings settings =
                new TLRPC.TL_peerNotifySettings();
        if (json == null) return settings;
        if (json.has("show_previews")) {
            settings.show_previews = json.optBoolean("show_previews", true);
            settings.flags |= 1;
        }
        if (json.has("silent")) {
            settings.silent = json.optBoolean("silent", false);
            settings.flags |= 1 << 1;
        }
        if (json.has("mute_until")) {
            settings.mute_until = json.optInt("mute_until", 0);
            settings.flags |= 1 << 2;
        }
        return settings;
    }

    private static TLRPC.TL_forumTopic forumTopic(String chatId, JSONObject row) {
        TLRPC.TL_forumTopic topic = new TLRPC.TL_forumTopic();
        boolean general = row.optBoolean("is_general", false);
        long rootSeq = row.optLong("root_seq", 0);
        topic.id = general ? 1
                : rootSeq > 0 && rootSeq <= Integer.MAX_VALUE
                        ? (int) rootSeq
                        : FlashBridge.intId(row.optString("id", ""));
        topic.date = (int) FlashBridge.epochSeconds(
                row.optString("created_at", null));
        String title = FlashBridge.cleanText(row.optString("title", null));
        topic.title = title == null ? "" : title;
        topic.icon_color = row.optInt("icon_color", 0);
        String emoji = FlashBridge.cleanText(
                row.optString("icon_emoji_id", null));
        if (emoji != null) {
            try {
                topic.icon_emoji_id = Long.parseLong(emoji);
                topic.flags |= 1;
            } catch (Exception ignored) {}
        }
        topic.closed = row.optBoolean("closed", false);
        topic.hidden = row.optBoolean("hidden", false);
        topic.pinned = row.optBoolean("pinned", false);
        topic.pinnedOrder = row.optInt("pinned_order", 0);
        topic.my = FlashBridge.client().getUserId() != null
                && FlashBridge.client().getUserId()
                        .equals(row.optString("created_by", ""));
        // Real counters/top from flash_forum_topics (v45); the old
        // shape pinned top_message to the topic id and zeroed every
        // badge, so previews and unread never moved.
        long topSeq = row.optLong("top_seq", 0);
        topic.top_message = topSeq > 0 && topSeq <= Integer.MAX_VALUE
                ? (int) topSeq : topic.id;
        topic.unread_count = row.optInt("unread_count", 0);
        topic.unread_mentions_count =
                row.optInt("unread_mentions_count", 0);
        topic.unread_reactions_count =
                row.optInt("unread_reactions_count", 0);
        topic.unread_poll_votes_count =
                row.optInt("unread_poll_votes_count", 0);
        topic.read_inbox_max_id = (int) Math.min(Integer.MAX_VALUE,
                row.optLong("read_inbox_max_id", 0));
        topic.read_outbox_max_id = (int) Math.min(Integer.MAX_VALUE,
                row.optLong("read_outbox_max_id", 0));
        topic.totalMessagesCount = row.optInt("total_count", 0);
        String rootId = FlashBridge.cleanText(
                row.optString("root_message_id", null));
        if (rootId != null && rootSeq > 0
                && rootSeq <= Integer.MAX_VALUE) {
            FlashBridge.registerTopicRoot(rootId, (int) rootSeq);
        }
        // peer/from_id/notify_settings serialize unconditionally.
        TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
        peer.channel_id = FlashBridge.longId(chatId);
        topic.peer = peer;
        TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
        from.user_id = FlashBridge.longId(row.optString("created_by", ""));
        topic.from_id = from;
        topic.notify_settings = topicNotify(row.optJSONObject("notify_settings"));
        String draft = FlashBridge.cleanText(row.optString("draft_text", null));
        if (draft != null && !draft.isEmpty()) {
            TLRPC.TL_draftMessage draftMessage = new TLRPC.TL_draftMessage();
            draftMessage.message = draft;
            draftMessage.date = (int) (System.currentTimeMillis() / 1000);
            long draftReply = row.optLong("draft_reply_to_seq", 0);
            if (draftReply > 0 && draftReply <= Integer.MAX_VALUE) {
                TLRPC.TL_inputReplyToMessage replyTo =
                        new TLRPC.TL_inputReplyToMessage();
                replyTo.reply_to_msg_id = (int) draftReply;
                if (topic.id != 1 && draftReply != topic.id) {
                    replyTo.top_msg_id = topic.id;
                    replyTo.flags |= 1;
                }
                draftMessage.reply_to = replyTo;
                draftMessage.flags |= 1 << 4;
            }
            topic.draft = draftMessage;
        }
        return topic;
    }

    private static void forumTopics(String chatId, ArrayList<Integer> only,
                                    String query, RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        try {
            FlashBridge.client().rpc("flash_forum_topics",
                    new JSONObject().put("p_chat", chatId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            buildForumTopics(chatId, rows, only, query, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            // Pre-v45 server: plain topic rows, no
                            // counters, rather than an error banner.
                            FlashBridge.client().select("forum_topics",
                                    "chat_id=eq." + chatId + "&select=*"
                                            + "&order=pinned.desc,"
                                            + "pinned_order.asc,created_at.asc",
                                    new FlashSupabaseClient
                                            .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray rows) {
                                            buildForumTopics(chatId, rows,
                                                    only, query, cb);
                                        }
                                        @Override public void onError(
                                                int c, String m) {
                                            settingsError(cb, c, m);
                                        }
                                    });
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void buildForumTopics(String chatId, JSONArray rows,
                                         ArrayList<Integer> only,
                                         String query, RequestDelegate cb) {
        JSONArray list = rows;
        if (rows != null && rows.length() == 1
                && rows.opt(0) instanceof JSONArray) {
            list = rows.optJSONArray(0);
        }
        TLRPC.TL_messages_forumTopics res =
                new TLRPC.TL_messages_forumTopics();
        Set<String> senderIds = new HashSet<>();
        ArrayList<JSONObject> topRows = new ArrayList<>();
        if (list != null) {
            for (int i = 0; i < list.length(); i++) {
                JSONObject row = list.optJSONObject(i);
                if (row == null) continue;
                TLRPC.TL_forumTopic topic = forumTopic(chatId, row);
                if (only != null && !only.isEmpty()
                        && !only.contains(topic.id)) continue;
                if (query != null && !query.isEmpty()
                        && !topic.title.toLowerCase()
                                .contains(query.toLowerCase())) {
                    continue;
                }
                res.topics.add(topic);
                JSONObject top = row.optJSONObject("top_message");
                if (top != null) {
                    topRows.add(top);
                    String sender = FlashBridge.cleanText(
                            top.optString("sender_id", null));
                    if (sender != null) senderIds.add(sender);
                }
                String creator = FlashBridge.cleanText(
                        row.optString("created_by", null));
                if (creator != null) senderIds.add(creator);
            }
        }
        res.count = res.topics.size();
        TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
        peer.channel_id = FlashBridge.longId(chatId);
        for (JSONObject top : topRows) {
            res.messages.add(FlashBridge.toMessage(top, peer));
        }
        ArrayList<String> ids = new ArrayList<>();
        ids.add(chatId);
        FlashBridge.loadChats(ids, chats -> {
            res.chats.addAll(chats);
            FlashBridge.loadProfiles(new ArrayList<>(senderIds), users -> {
                res.users.addAll(users);
                FlashBridge.ok(cb, res);
            });
        });
    }

    private static void upsertTopic(String chatId, String topicId, String title,
                                    Integer iconColor, String iconEmojiId,
                                    Boolean closed, Boolean hidden,
                                    Boolean pinned, RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        if (topicId == null && (closed != null || hidden != null
                || pinned != null)) {
            // Edit/pin of a topic this device cannot resolve: never
            // silently create a new topic instead.
            FlashBridge.err(cb, 400, "TOPIC_DELETED");
            return;
        }
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId);
            if (topicId != null) args.put("p_topic", topicId);
            if (title != null) args.put("p_title", title);
            if (iconColor != null) args.put("p_icon_color", iconColor);
            if (iconEmojiId != null) args.put("p_icon_emoji_id", iconEmojiId);
            if (closed != null) args.put("p_closed", closed);
            if (hidden != null) args.put("p_hidden", hidden);
            if (pinned != null) args.put("p_pinned", pinned);
            FlashBridge.client().rpc("flash_topic_upsert", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (row != null) {
                                String rootId = FlashBridge.cleanText(
                                        row.optString("root_message_id", null));
                                long rootSeq = row.optLong("root_seq", 0);
                                if (rootId != null && rootSeq > 0
                                        && rootSeq <= Integer.MAX_VALUE) {
                                    FlashBridge.registerTopicRoot(rootId,
                                            (int) rootSeq);
                                }
                            }
                            topicUpdates(chatId, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    /** Updates answer for topic create/edit/pin: chat + topic reload. */
    private static void topicUpdates(String chatId, RequestDelegate cb) {
        ArrayList<String> ids = new ArrayList<>();
        ids.add(chatId);
        FlashBridge.loadChats(ids, chats -> {
            TLRPC.TL_updates res = new TLRPC.TL_updates();
            res.chats.addAll(chats);
            org.telegram.tgnet.tl.TL_update.TL_updatePinnedForumTopics update =
                    new org.telegram.tgnet.tl.TL_update
                            .TL_updatePinnedForumTopics();
            TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
            peer.channel_id = FlashBridge.longId(chatId);
            update.peer = peer;
            res.updates.add(update);
            res.date = (int) (System.currentTimeMillis() / 1000);
            FlashBridge.ok(cb, res);
            FlashBridge.loadDialogs(null);
        });
    }

    private static void deleteTopicHistory(String chatId, int topMsgId,
                                           RequestDelegate cb) {
        if (chatId == null || topMsgId == 0) {
            FlashBridge.err(cb, 400, "TOPIC_DELETED");
            return;
        }
        try {
            FlashBridge.client().rpc("flash_topic_delete_history",
                    new JSONObject().put("p_chat", chatId)
                            .put("p_topic_seq", topMsgId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            TLRPC.TL_messages_affectedHistory res =
                                    new TLRPC.TL_messages_affectedHistory();
                            res.pts = 1;
                            res.pts_count = rows.length() > 0
                                    ? rows.optInt(0, 0) : 0;
                            FlashBridge.ok(cb, res);
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    /** Thread/topic read marker (original readDiscussion). */
    private static void readDiscussion(TLRPC.InputPeer peer, int msgId,
                                       int readMaxId, RequestDelegate cb) {
        FlashBridge.peerIds(peer, (authorId, chatId, peerTl) -> {
            if (chatId == null) {
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                return;
            }
            try {
                FlashBridge.client().rpc("flash_topic_read",
                        new JSONObject().put("p_chat", chatId)
                                .put("p_topic_seq", msgId)
                                .put("p_max_seq", readMaxId),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            }
                            @Override public void onError(int code, String msg) {
                                // Discussion (non-topic) threads and
                                // pre-v45 servers: fall back to the
                                // global marker for that message.
                                String uuid = FlashBridge.uuidForInt(readMaxId);
                                if (uuid != null) {
                                    FlashBridge.markReadMessage(chatId, uuid);
                                }
                                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            }
                        });
            } catch (Exception e) {
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            }
        });
    }

    private static void topicClear(TLRPC.InputPeer peer, int topMsgId,
                                   String kind, RequestDelegate cb) {
        FlashBridge.peerIds(peer, (authorId, chatId, peerTl) -> {
            if (chatId == null) {
                FlashBridge.ok(cb,
                        new TLRPC.TL_messages_affectedHistory());
                return;
            }
            try {
                JSONObject args = new JSONObject().put("p_chat", chatId)
                        .put("p_kind", kind);
                args.put("p_topic_seq", topMsgId == 0
                        ? JSONObject.NULL : topMsgId);
                FlashBridge.client().rpc("flash_topic_clear", args,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.ok(cb,
                                        new TLRPC.TL_messages_affectedHistory());
                                FlashBridge.loadDialogs(null);
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.ok(cb,
                                        new TLRPC.TL_messages_affectedHistory());
                            }
                        });
            } catch (Exception e) {
                FlashBridge.ok(cb, new TLRPC.TL_messages_affectedHistory());
            }
        });
    }

    private static void topicUnread(TLRPC.InputPeer peer, int topMsgId,
                                    String kind, int limit,
                                    RequestDelegate cb) {
        FlashBridge.peerIds(peer, (authorId, chatId, peerTl) -> {
            if (chatId == null) {
                FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
                return;
            }
            try {
                JSONObject args = new JSONObject().put("p_chat", chatId)
                        .put("p_kind", kind)
                        .put("p_limit", limit <= 0 ? 50 : limit);
                args.put("p_topic_seq", topMsgId == 0
                        ? JSONObject.NULL : topMsgId);
                FlashBridge.client().rpc("flash_topic_unread", args,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONArray list = rows;
                                if (rows.length() == 1
                                        && rows.opt(0) instanceof JSONArray) {
                                    list = rows.optJSONArray(0);
                                }
                                buildMessagesResult(list, cb);
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.ok(cb,
                                        new TLRPC.TL_messages_messages());
                            }
                        });
            } catch (Exception e) {
                FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
            }
        });
    }

    // ---------- dialogs ----------

    private static void toggleDialogPin(TLRPC.InputDialogPeer peer, boolean pinned,
                                        RequestDelegate cb) {
        TLRPC.InputPeer input = peer instanceof TLRPC.TL_inputDialogPeer
                ? ((TLRPC.TL_inputDialogPeer) peer).peer : null;
        FlashBridge.peerIds(input, (authorId, chatId, peerTl) -> {
            String targetChat = chatId;
            if (targetChat == null && authorId != null) {
                FlashBridge.resolveChat(input, new FlashBridge.ChatResolver() {
                    @Override public void onChat(String resolved, TLRPC.Peer p) {
                        updateMemberFlag(resolved, "is_pinned", pinned, cb);
                    }
                    @Override public void onError() {
                        FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                    }
                });
                return;
            }
            updateMemberFlag(targetChat, "is_pinned", pinned, cb);
        });
    }

    private static void markDialogUnread(TLRPC.InputDialogPeer peer, boolean unread,
                                         RequestDelegate cb) {
        TLRPC.InputPeer input = peer instanceof TLRPC.TL_inputDialogPeer
                ? ((TLRPC.TL_inputDialogPeer) peer).peer : null;
        FlashBridge.peerIds(input, (authorId, chatId, peerTl) ->
                updateMemberFlag(chatId, "is_unread_marked", unread, cb));
    }

    private static void updateMemberFlag(String chatId, String column, boolean value,
                                         RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            return;
        }
        try {
            JSONObject patch = new JSONObject().put(column, value);
            FlashBridge.client().update("chat_members",
                    "chat_id=eq." + chatId + "&user_id=eq."
                            + FlashBridge.client().getUserId(), patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    // Chat folders: server columns are owner_id/title/emoji/
    // include_peers/exclude_peers/flags (+ pinned_peers/position/
    // color/title_entities/client_id). The old handler wrote
    // user_id/emoticon/rules, so every insert failed and folders
    // vanished; it also never deleted and never saved peers.
    private static JSONArray peersJson(
            java.util.List<TLRPC.InputPeer> peers) {
        JSONArray out = new JSONArray();
        if (peers == null) return out;
        String me = FlashBridge.client().getUserId();
        for (TLRPC.InputPeer peer : peers) {
            if (peer == null) continue;
            try {
                if (peer instanceof TLRPC.TL_inputPeerSelf) {
                    out.put(new JSONObject().put("kind", "self")
                            .put("id", me));
                } else if (peer.channel_id != 0) {
                    String uuid = FlashBridge.uuidForLong(peer.channel_id);
                    if (uuid != null) out.put(new JSONObject()
                            .put("kind", "channel").put("id", uuid));
                } else if (peer.chat_id != 0) {
                    String uuid = FlashBridge.uuidForLong(peer.chat_id);
                    if (uuid != null) out.put(new JSONObject()
                            .put("kind", "chat").put("id", uuid));
                } else if (peer.user_id != 0) {
                    String uuid = FlashBridge.uuidForLong(peer.user_id);
                    if (uuid != null) out.put(new JSONObject()
                            .put("kind", "user").put("id", uuid));
                }
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static void peersFromJson(JSONArray array,
            java.util.List<TLRPC.InputPeer> out) {
        if (array == null) return;
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) continue;
            String kind = item.optString("kind", "");
            String uuid = FlashBridge.cleanText(
                    item.optString("id", null));
            if ("self".equals(kind)) {
                out.add(new TLRPC.TL_inputPeerSelf());
            } else if (uuid == null) {
                continue;
            } else if ("channel".equals(kind)) {
                TLRPC.TL_inputPeerChannel peer =
                        new TLRPC.TL_inputPeerChannel();
                peer.channel_id = FlashBridge.longId(uuid);
                peer.access_hash = peer.channel_id;
                out.add(peer);
            } else if ("chat".equals(kind)) {
                TLRPC.TL_inputPeerChat peer = new TLRPC.TL_inputPeerChat();
                peer.chat_id = FlashBridge.longId(uuid);
                out.add(peer);
            } else {
                TLRPC.TL_inputPeerUser peer = new TLRPC.TL_inputPeerUser();
                peer.user_id = FlashBridge.longId(uuid);
                peer.access_hash = peer.user_id;
                out.add(peer);
            }
        }
    }

    private static void getDialogFilters(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashExtra.getSettings("settings", settings -> {
            final boolean tagsEnabled =
                    settings.optBoolean("folder_tags", false);
            FlashBridge.client().select("chat_folders",
                    "owner_id=eq." + me + "&select=*"
                            + "&order=position.asc,created_at.asc",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    TLRPC.TL_messages_dialogFilters res =
                            new TLRPC.TL_messages_dialogFilters();
                    res.tags_enabled = tagsEnabled;
                    // ROOT FIX (2026-12-25 "ليه مش ظاهر الفولدرات
                    // فوق"): the original server always returns the
                    // default All-chats filter (id 0) first. Without
                    // it checkLoadedRemoteFilters DELETED the local
                    // default, leaving exactly one filter, and the
                    // original chat list hides the folder tabs when
                    // only one filter exists -- the created folder
                    // was saved on the server but never showed.
                    res.filters.add(new TLRPC.TL_dialogFilterDefault());
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row == null) continue;
                        TLRPC.TL_dialogFilter filter =
                                new TLRPC.TL_dialogFilter();
                        int clientId = row.optInt("client_id", 0);
                        filter.id = clientId != 0 ? clientId
                                : FlashBridge.intId(row.optString("id"));
                        if (filter.title == null) {
                            filter.title = new TLRPC.TL_textWithEntities();
                        }
                        String title = row.optString("title", "");
                        filter.title.text = title == null
                                || "null".equals(title) ? "" : title;
                        JSONArray entities =
                                row.optJSONArray("title_entities");
                        if (entities != null) {
                            for (int j = 0; j < entities.length(); j++) {
                                JSONObject entity =
                                        entities.optJSONObject(j);
                                if (entity == null) continue;
                                TLRPC.MessageEntity parsed =
                                        FlashBridge.parseEntity(entity);
                                if (parsed != null) {
                                    filter.title.entities.add(parsed);
                                }
                            }
                        }
                        String emoticon = row.optString("emoji", "");
                        filter.emoticon = emoticon == null
                                || "null".equals(emoticon) ? "" : emoticon;
                        if (!filter.emoticon.isEmpty()) {
                            filter.flags |= 1 << 25;
                        }
                        if (!row.isNull("color")) {
                            filter.color = row.optInt("color", 0);
                            filter.flags |= 1 << 27;
                        }
                        JSONObject flags = row.optJSONObject("flags");
                        if (flags != null) {
                            filter.contacts =
                                    flags.optBoolean("contacts", false);
                            filter.non_contacts =
                                    flags.optBoolean("non_contacts", false);
                            filter.groups =
                                    flags.optBoolean("groups", false);
                            filter.broadcasts =
                                    flags.optBoolean("broadcasts", false);
                            filter.bots = flags.optBoolean("bots", false);
                            filter.exclude_muted =
                                    flags.optBoolean("exclude_muted", false);
                            filter.exclude_read =
                                    flags.optBoolean("exclude_read", false);
                            filter.exclude_archived = flags.optBoolean(
                                    "exclude_archived", false);
                            filter.title_noanimate = flags.optBoolean(
                                    "title_noanimate", false);
                        }
                        peersFromJson(row.optJSONArray("pinned_peers"),
                                filter.pinned_peers);
                        peersFromJson(row.optJSONArray("include_peers"),
                                filter.include_peers);
                        peersFromJson(row.optJSONArray("exclude_peers"),
                                filter.exclude_peers);
                        res.filters.add(filter);
                    }
                    FlashBridge.ok(cb, res);
                }
                @Override public void onError(int code, String msg) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
        });
    }

    /** Persist folder tab order (position per client_id; id 0 is the
     *  default All-chats tab and has no server row). Was unhandled:
     *  reordering tabs silently reverted on reopen. */
    private static void updateDialogFiltersOrder(
            TLRPC.TL_messages_updateDialogFiltersOrder req,
            RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null) {
            FlashBridge.err(cb, 401, "AUTH_REQUIRED");
            return;
        }
        FlashBridge.client().select("chat_folders",
                "owner_id=eq." + me + "&select=id,client_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray rows) {
                java.util.Map<Integer, String> byClientId =
                        new java.util.HashMap<>();
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null) continue;
                    int clientId = row.optInt("client_id", 0);
                    int id = clientId != 0 ? clientId
                            : FlashBridge.intId(row.optString("id"));
                    byClientId.put(id, row.optString("id"));
                }
                java.util.concurrent.atomic.AtomicInteger pending =
                        new java.util.concurrent.atomic.AtomicInteger(0);
                Runnable done = () -> {
                    if (pending.decrementAndGet() <= 0) {
                        FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        FlashBridge.pushDialogFiltersUpdate();
                    }
                };
                int position = 0;
                for (Integer filterId : req.order) {
                    if (filterId == null || filterId == 0) continue;
                    String rowId = byClientId.get(filterId);
                    if (rowId == null) continue;
                    pending.incrementAndGet();
                    try {
                        FlashBridge.client().update("chat_folders",
                                "id=eq." + rowId + "&owner_id=eq." + me,
                                new JSONObject().put("position", position),
                                new FlashSupabaseClient
                                        .Callback<JSONArray>() {
                                    @Override public void onSuccess(
                                            JSONArray r) { done.run(); }
                                    @Override public void onError(
                                            int c, String m) { done.run(); }
                                });
                    } catch (Exception e) {
                        done.run();
                    }
                    position++;
                }
                if (pending.get() == 0) {
                    FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                }
            }
            @Override public void onError(int c, String m) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static void updateDialogFilter(
            TLRPC.TL_messages_updateDialogFilter req,
            RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null) {
            FlashBridge.err(cb, 401, "AUTH_REQUIRED");
            return;
        }
        // Delete: filter == null with the folder id.
        if (req.filter == null) {
            FlashBridge.client().select("chat_folders",
                    "owner_id=eq." + me + "&select=id,client_id",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    String target = null;
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row == null) continue;
                        int clientId = row.optInt("client_id", 0);
                        int id = clientId != 0 ? clientId
                                : FlashBridge.intId(row.optString("id"));
                        if (id == req.id) {
                            target = row.optString("id");
                            break;
                        }
                    }
                    if (target == null) {
                        FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        return;
                    }
                    FlashBridge.client().delete("chat_folders",
                            "id=eq." + target + "&owner_id=eq." + me,
                            new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray r) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            FlashBridge.pushDialogFiltersUpdate();
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int c, String m) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
                }
                @Override public void onError(int c, String m) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return;
        }
        try {
            TLRPC.TL_dialogFilter f = req.filter;
            JSONObject flags = new JSONObject()
                    .put("contacts", f.contacts)
                    .put("non_contacts", f.non_contacts)
                    .put("groups", f.groups)
                    .put("broadcasts", f.broadcasts)
                    .put("bots", f.bots)
                    .put("exclude_muted", f.exclude_muted)
                    .put("exclude_read", f.exclude_read)
                    .put("exclude_archived", f.exclude_archived)
                    .put("title_noanimate", f.title_noanimate);
            int clientId = req.id != 0 ? req.id : f.id;
            JSONObject row = new JSONObject()
                    .put("owner_id", me)
                    .put("title", f.title == null || f.title.text == null
                            ? "" : f.title.text)
                    .put("emoji", f.emoticon == null ? "" : f.emoticon)
                    .put("flags", flags)
                    .put("include_peers", peersJson(f.include_peers))
                    .put("exclude_peers", peersJson(f.exclude_peers))
                    .put("pinned_peers", peersJson(f.pinned_peers))
                    .put("title_entities", f.title == null
                            ? new JSONArray()
                            : FlashBridge.entitiesJson(f.title.entities));
            if (clientId != 0) row.put("client_id", clientId);
            if ((f.flags & (1 << 27)) != 0) row.put("color", f.color);
            // Update the existing row when the id is known, else
            // insert a new folder at the end.
            FlashBridge.client().select("chat_folders",
                    "owner_id=eq." + me + "&select=id,client_id,position"
                            + "&order=position.desc&limit=50",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    String target = null;
                    int maxPosition = -1;
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject existing = rows.optJSONObject(i);
                        if (existing == null) continue;
                        maxPosition = Math.max(maxPosition,
                                existing.optInt("position", 0));
                        int existingClient =
                                existing.optInt("client_id", 0);
                        int existingId = existingClient != 0
                                ? existingClient : FlashBridge.intId(
                                        existing.optString("id"));
                        if (clientId != 0 && existingId == clientId) {
                            target = existing.optString("id");
                        }
                    }
                    FlashSupabaseClient.Callback<JSONArray> done =
                            new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray r) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            FlashBridge.pushDialogFiltersUpdate();
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int c, String m) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    };
                    try {
                        if (target != null) {
                            FlashBridge.client().update("chat_folders",
                                    "id=eq." + target
                                            + "&owner_id=eq." + me,
                                    row, done);
                        } else {
                            if (clientId == 0) {
                                // Stable nonzero id so the folder the
                                // user just created keeps its identity
                                // on reload/reorder (hash-of-uuid
                                // changed it under the open screen).
                                int generated = (int) (System
                                        .currentTimeMillis() & 0x3fffffff);
                                if (generated == 0) generated = 1;
                                try { row.put("client_id", generated); }
                                catch (Exception ignored) {}
                            }
                            row.put("position", maxPosition + 1);
                            FlashBridge.client().insert("chat_folders",
                                    row, done);
                        }
                    } catch (Exception e) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                }
                @Override public void onError(int c, String m) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void saveDraft(TLRPC.InputPeer peer, String message,
                                  TLRPC.InputReplyTo replyTo,
                                  RequestDelegate cb) {
        // peerIds gives chatId=null for user peers, so private/Saved drafts
        // were silently dropped. Resolve (creating the direct chat if this
        // is the first interaction) and store on my member row; the server
        // dialog list surfaces a direct chat with a draft even before the
        // first message (v29).
        FlashBridge.resolveChat(peer, new FlashBridge.ChatResolver() {
            @Override public void onChat(String chatId, TLRPC.Peer peerTl) {
                // Topic draft (v45): precise per-topic row so a draft
                // in topic A does not surface in topic B / General.
                if ("forum".equals(FlashBridge.chatTypeOf(chatId))) {
                    int hint = 0;
                    Integer replySeq = null;
                    if (replyTo != null && replyTo.top_msg_id != 0) {
                        hint = replyTo.top_msg_id;
                        replySeq = replyTo.reply_to_msg_id;
                    } else if (replyTo != null) {
                        hint = replyTo.reply_to_msg_id;
                    }
                    try {
                        JSONObject args = new JSONObject()
                                .put("p_chat", chatId)
                                .put("p_text", message == null ? "" : message);
                        args.put("p_topic_seq", hint == 0
                                ? JSONObject.NULL : hint);
                        args.put("p_reply_to_seq", replySeq == null
                                ? JSONObject.NULL : replySeq);
                        FlashBridge.client().rpc("flash_topic_draft", args,
                                new FlashSupabaseClient
                                        .Callback<JSONArray>() {
                                    @Override public void onSuccess(
                                            JSONArray rows) {}
                                    @Override public void onError(
                                            int code, String msg) {}
                                });
                    } catch (Exception ignored) {}
                }
                try {
                    JSONObject patch = new JSONObject()
                            .put("draft_text", message == null ? "" : message);
                    FlashBridge.client().update("chat_members",
                            "chat_id=eq." + chatId + "&user_id=eq."
                                    + FlashBridge.client().getUserId(), patch,
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                                }
                                @Override public void onError(int code, String msg) {
                                    FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                                }
                            });
                } catch (Exception e) {
                    FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                }
            }
            @Override public void onError() {
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            }
        });
    }

    // ---------- messages ----------

    private static void forwardMessages(TLRPC.TL_messages_forwardMessages req,
                                        RequestDelegate cb) {
        if (req.id == null || req.id.isEmpty()) {
            FlashBridge.ok(cb, new TLRPC.TL_updates());
            return;
        }
        ArrayList<String> ids = new ArrayList<>();
        for (Integer id : req.id) {
            String uuid = FlashBridge.uuidForInt(id);
            if (uuid != null) ids.add(uuid);
        }
        if (ids.isEmpty()) {
            FlashBridge.err(cb, 400, "MSG_ID_INVALID");
            return;
        }
        FlashBridge.client().select("messages",
                "id=in.(" + String.join(",", ids) + ")&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        FlashBridge.resolveChat(req.to_peer,
                                new FlashBridge.ChatResolver() {
                                    @Override public void onChat(String chatId,
                                                                 TLRPC.Peer peer) {
                                        if (rows.length() == 0) {
                                            FlashBridge.ok(cb,
                                                    new TLRPC.TL_updates());
                                            return;
                                        }
                                        // Disable Sharing (v55): never
                                        // start a forward out of a
                                        // restricted chat, including
                                        // drop_author (forward without
                                        // author) which strips the
                                        // forward marker. The server
                                        // trigger is the backstop; this
                                        // keeps the original error and
                                        // sends nothing at all instead
                                        // of a partial album.
                                        java.util.Set<String> sourceChats =
                                                new java.util.HashSet<>();
                                        for (int i = 0; i < rows.length(); i++) {
                                            JSONObject row = rows.optJSONObject(i);
                                            String src = row == null ? null
                                                    : FlashBridge.cleanText(
                                                            row.optString("chat_id", null));
                                            if (src != null && !src.equals(chatId)) {
                                                sourceChats.add(src);
                                            }
                                        }
                                        for (String src : sourceChats) {
                                            if (FlashBridge.isNoForwardsChat(src)) {
                                                FlashBridge.err(cb, 403,
                                                        "CHAT_FORWARDS_RESTRICTED");
                                                return;
                                            }
                                        }
                                        if (!sourceChats.isEmpty()) {
                                            // Cache may be cold (search /
                                            // shared media entry): verify
                                            // against the server rows
                                            // before sending anything.
                                            FlashBridge.client().select("chats",
                                                    "id=in.(" + String.join(",", sourceChats)
                                                            + ")&select=id,noforwards",
                                                new FlashSupabaseClient.Callback<JSONArray>() {
                                                    @Override public void onSuccess(JSONArray chats) {
                                                        for (int i = 0; i < chats.length(); i++) {
                                                            JSONObject row = chats.optJSONObject(i);
                                                            FlashBridge.noteNoForwards(row);
                                                            if (row != null && row.optBoolean("noforwards", false)) {
                                                                FlashBridge.err(cb, 403,
                                                                        "CHAT_FORWARDS_RESTRICTED");
                                                                return;
                                                            }
                                                        }
                                                        forwardRows(req, rows, ids, chatId, peer, cb);
                                                    }
                                                    @Override public void onError(int code, String msg) {
                                                        // Server trigger still
                                                        // enforces; do not block
                                                        // a legitimate forward
                                                        // on a read failure.
                                                        forwardRows(req, rows, ids, chatId, peer, cb);
                                                    }
                                                });
                                            return;
                                        }
                                        forwardRows(req, rows, ids, chatId, peer, cb);
                                    }
                                    @Override public void onError() {
                                        FlashBridge.err(cb, 400,
                                                "PEER_ID_INVALID");
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    /** Forward body split out for the Disable Sharing pre-check above;
     *  behaviour is the previous inline loop unchanged. */
    private static void forwardRows(TLRPC.TL_messages_forwardMessages req,
                                    JSONArray rows, ArrayList<String> ids,
                                    String chatId, TLRPC.Peer peer,
                                    RequestDelegate cb) {
                                        {
                                        // Preserve album grouping when
                                        // forwarding several grouped items.
                                        java.util.Map<String, String> groupedMap =
                                                new java.util.HashMap<>();
                                        final int[] remaining = {rows.length()};
                                        final TLRPC.TL_updates combined =
                                                new TLRPC.TL_updates();
                                        final TLRPC.TL_error[] firstError =
                                                {null};
                                        for (int i = 0; i < rows.length(); i++) {
                                            JSONObject original =
                                                    rows.optJSONObject(i);
                                            long forwardRandomId = 0;
                                            if (original != null
                                                    && req.random_id != null) {
                                                int idx = ids.indexOf(
                                                        original.optString("id"));
                                                if (idx >= 0
                                                        && idx < req.random_id.size()
                                                        && req.random_id.get(idx)
                                                                != null) {
                                                    forwardRandomId =
                                                            req.random_id.get(idx);
                                                }
                                            }
                                            final long randomId =
                                                    forwardRandomId;
                                            if (original == null) {
                                                if (--remaining[0] == 0) {
                                                    FlashBridge.ok(cb, combined);
                                                }
                                                continue;
                                            }
                                            JSONObject media;
                                            try {
                                                JSONObject source =
                                                        original.optJSONObject(
                                                                "media");
                                                media = source == null
                                                        ? new JSONObject()
                                                        : new JSONObject(
                                                                source.toString());
                                            } catch (Exception e) {
                                                media = new JSONObject();
                                            }
                                            String kind = media.optString(
                                                    "kind",
                                                    original.optString(
                                                            "kind", "text"));
                                            // A forwarded poll/checklist is
                                            // a fresh copy: no votes, no
                                            // completions, no poll row id.
                                            media.remove("poll_id");
                                            media.remove("votes");
                                            media.remove("chosen");
                                            media.remove("completions");
                                            media.remove("quote");
                                            if (!req.drop_author) {
                                                try {
                                                    JSONObject forward =
                                                            new JSONObject();
                                                    String sender =
                                                            FlashBridge.cleanText(
                                                                    original.optString(
                                                                            "sender_id",
                                                                            null));
                                                    String fromChat =
                                                            original.optString(
                                                                    "chat_id",
                                                                    "");
                                                    String fromType =
                                                            FlashBridge.chatTypeOf(
                                                                    fromChat);
                                                    if ("channel".equals(fromType)
                                                            || "megagroup".equals(
                                                                    fromType)
                                                            || "forum".equals(
                                                                    fromType)) {
                                                        forward.put("from_chat",
                                                                fromChat)
                                                                .put("from_chat_type",
                                                                        fromType)
                                                                .put("channel_post",
                                                                        (int) original.optLong(
                                                                                "seq",
                                                                                0));
                                                    } else if (sender != null) {
                                                        forward.put("from_user",
                                                                sender);
                                                    }
                                                    forward.put("date",
                                                            (int) FlashBridge.epochSeconds(
                                                                    original.optString(
                                                                            "created_at",
                                                                            null)))
                                                            .put("from_message",
                                                                    original.optString(
                                                                            "id", ""))
                                                            .put("saved_from_chat",
                                                                    fromChat)
                                                            .put("saved_from_chat_type",
                                                                    fromType == null
                                                                            ? "group"
                                                                            : fromType)
                                                            .put("saved_from_msg_id",
                                                                    (int) original.optLong(
                                                                            "seq",
                                                                            0));
                                                    media.put("forward", forward);
                                                } catch (Exception ignored) {}
                                            } else {
                                                media.remove("forward");
                                            }
                                            String grouped = null;
                                            String sourceGrouped =
                                                    original.optString(
                                                            "grouped_id", "");
                                            if (sourceGrouped != null
                                                    && !sourceGrouped.isEmpty()
                                                    && !"null".equals(
                                                            sourceGrouped)
                                                    && rows.length() > 1) {
                                                grouped = groupedMap.get(
                                                        sourceGrouped);
                                                if (grouped == null) {
                                                    grouped = String.valueOf(
                                                            Math.abs(new java.util.Random()
                                                                    .nextLong()));
                                                    groupedMap.put(
                                                            sourceGrouped,
                                                            grouped);
                                                }
                                            }
                                            ArrayList<TLRPC.MessageEntity> entities =
                                                    null;
                                            JSONArray storedEntities =
                                                    original.optJSONArray(
                                                            "entities");
                                            if (storedEntities != null
                                                    && !req.drop_media_captions) {
                                                entities = new ArrayList<>();
                                                for (int j = 0;
                                                     j < storedEntities.length();
                                                     j++) {
                                                    TLRPC.MessageEntity parsed =
                                                            FlashBridge.parseEntity(
                                                                    storedEntities.optJSONObject(j));
                                                    if (parsed != null) {
                                                        entities.add(parsed);
                                                    }
                                                }
                                            }
                                            String caption =
                                                    req.drop_media_captions
                                                            && !"text".equals(kind)
                                                            ? ""
                                                            : original.optString(
                                                                    "text", "");
                                            TLRPC.InputReplyTo forwardReply =
                                                    req.reply_to;
                                            if (forwardReply == null
                                                    && req.top_msg_id != 0) {
                                                // Forward into a topic:
                                                // top_msg_id is the topic
                                                // root seq (v45).
                                                TLRPC.TL_inputReplyToMessage
                                                        topicReply =
                                                        new TLRPC
                                                                .TL_inputReplyToMessage();
                                                topicReply.reply_to_msg_id =
                                                        req.top_msg_id;
                                                topicReply.top_msg_id =
                                                        req.top_msg_id;
                                                topicReply.flags |= 1;
                                                forwardReply = topicReply;
                                            }
                                            FlashBridge.sendToChat(chatId, peer,
                                                    caption, kind, media,
                                                    forwardReply, entities,
                                                    req.silent,
                                                    req.schedule_date, grouped,
                                                    randomId, req.effect,
                                                    (response, error) -> {
                                                        if (error != null
                                                                && firstError[0]
                                                                        == null) {
                                                            firstError[0] = error;
                                                        }
                                                        if (response instanceof
                                                                TLRPC.TL_updates) {
                                                            TLRPC.TL_updates part =
                                                                    (TLRPC.TL_updates)
                                                                            response;
                                                            synchronized (combined) {
                                                                combined.updates
                                                                        .addAll(part.updates);
                                                                combined.users
                                                                        .addAll(part.users);
                                                                combined.chats
                                                                        .addAll(part.chats);
                                                                combined.date =
                                                                        Math.max(
                                                                                combined.date,
                                                                                part.date);
                                                            }
                                                        }
                                                        if (--remaining[0] == 0) {
                                                            if (firstError[0]
                                                                    != null
                                                                    && combined
                                                                            .updates
                                                                            .isEmpty()) {
                                                                FlashBridge.err(
                                                                        cb,
                                                                        firstError[0].code,
                                                                        firstError[0].text);
                                                            } else {
                                                                FlashBridge.ok(cb,
                                                                        combined);
                                                            }
                                                        }
                                                    });
                                        }
                                        }
    }

    private static void sendMedia(TLRPC.InputPeer peer, TLRPC.InputMedia media,
                                  String caption, TLRPC.InputReplyTo replyTo,
                                  ArrayList<TLRPC.MessageEntity> entities,
                                  boolean silent, int scheduleDate, String grouped,
                                  long randomId, long effect,
                                  boolean invertMedia,
                                  String beforeAfterPath,
                                  RequestDelegate cb) {
        FlashBridge.resolveChat(peer, new FlashBridge.ChatResolver() {
            @Override public void onChat(String chatId, TLRPC.Peer peerTl) {
                // Storage RLS media_member_write requires
                // media/<chat_id>/<uid>/<file>; uploading to
                // media/<chat_id>/<file> was denied for EVERY
                // photo/video/file/voice (Saved Messages included):
                // red exclamation, nothing stored, media bucket empty.
                FlashBridge.uploadInputMedia(media, "media",
                        chatId + "/" + FlashBridge.client().getUserId(),
                        (mediaJson, kind) -> {
                            if (mediaJson == null) {
                                FlashBridge.err(cb, 400, "MEDIA_INVALID");
                                return;
                            }
                            if (invertMedia) {
                                try {
                                    mediaJson.put("invert_media", true);
                                } catch (Exception ignored) {}
                            }
                            if (beforeAfterPath != null
                                    && !beforeAfterPath.isEmpty()) {
                                // Before/After: upload the after photo,
                                // then ONE send with media.after_photo.
                                FlashBridge.uploadBeforeAfterAfter(
                                        beforeAfterPath, chatId, after -> {
                                    if (after == null) {
                                        FlashBridge.err(cb, 400,
                                                "MEDIA_INVALID");
                                        return;
                                    }
                                    try {
                                        mediaJson.put("after_photo", after);
                                        mediaJson.put("before_after", true);
                                    } catch (Exception ignored) {}
                                    FlashBridge.sendToChat(chatId, peerTl,
                                            caption, kind, mediaJson, replyTo,
                                            entities, silent, scheduleDate,
                                            null, randomId, effect, cb);
                                });
                                return;
                            }
                            FlashBridge.sendToChat(chatId, peerTl, caption, kind,
                                    mediaJson, replyTo, entities, silent,
                                    scheduleDate, grouped, randomId, effect,
                                    cb);
                        });
            }
            @Override public void onError() {
                FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            }
            @Override public void onError(int code, String msg) {
                FlashBridge.errResolve(cb, code, msg);
            }
        });
    }

    private static String searchKindFilter(TLRPC.MessagesFilter filter) {
        if (filter == null
                || filter instanceof TLRPC.TL_inputMessagesFilterEmpty) {
            return "";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterPhotos
                || filter instanceof TLRPC.TL_inputMessagesFilterChatPhotos) {
            return "&kind=eq.photo"
                    + "&media->>kind=not.in.(sticker,custom_emoji,gif)";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterVideo) {
            return "&kind=eq.video";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterPhotoVideo) {
            return "&kind=in.(photo,video)";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterPhotoVideoDocuments) {
            return "&kind=in.(photo,video,file)";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterDocument) {
            // Files tab: documents only, never stickers/GIFs that
            // were mistyped as file/photo/video.
            return "&kind=eq.file"
                    + "&media->>kind=not.in.(sticker,custom_emoji,gif)";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterGif) {
            // GIF tab/search: canonical kind, media kind, or gif
            // mime (heals rows stored as file/video/photo).
            return "&or=(kind.eq.gif,media->>kind.eq.gif,"
                    + "media->>mime.eq.image/gif)";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterVoice
                || filter instanceof TLRPC.TL_inputMessagesFilterRoundVoice) {
            return "&kind=in.(voice,video_note)";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterRoundVideo) {
            return "&kind=eq.video_note";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterMusic) {
            // Songs stored as generic files (kind=file, audio mime)
            // belong in the Music tab and the player playlist too;
            // voice notes (kind=voice, audio mime) never do.
            return "&or=(kind.eq.audio,media->>kind.eq.audio,"
                    + "and(kind.eq.file,media->>mime.like.audio*))";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterGeo) {
            return "&kind=eq.location";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterContacts) {
            return "&kind=eq.contact";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterPoll) {
            return "&kind=eq.poll";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterUrl) {
            return "&text=ilike.*http*";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterPhoneCalls) {
            return "&kind=eq.call";
        }
        // Pinned is handled by searchPinnedMessages before this point.
        // Any other unhandled filter must match NOTHING: returning ""
        // here is what made the pinned bar/list contain every message
        // in the chat (the original loadPinnedMessages searches with
        // TL_inputMessagesFilterPinned and an empty query).
        return "&kind=eq.__flash_no_match__";
    }

    private static void searchMessages(TLRPC.InputPeer peer, String query,
                                       int limit, int topMsgId,
                                       TLRPC.MessagesFilter filter,
                                       int offsetId, int addOffset,
                                       int maxId, int minId,
                                       ArrayList<String> savedReactions,
                                       TLRPC.InputPeer fromId,
                                       int minDate, int maxDate,
                                       RequestDelegate cb) {
        String q = query == null ? "" : query.trim();
        boolean filtered = filter != null
                && !(filter instanceof TLRPC.TL_inputMessagesFilterEmpty);
        boolean tagged = savedReactions != null
                && !savedReactions.isEmpty();
        if (q.isEmpty() && !filtered && topMsgId == 0 && !tagged) {
            FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
            return;
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterMyMentions
                && peer != null) {
            topicUnread(peer, topMsgId, "mentions", limit, cb);
            return;
        }
        if (peer != null && (peer.user_id != 0 || peer.chat_id != 0
                || peer.channel_id != 0)) {
            // In-chat search must stay in that chat; the old code
            // searched every chat and leaked other chats' results.
            // top_msg_id scopes it to one topic (shared media / search
            // inside a topic); ignoring it leaked other topics.
            FlashBridge.resolveChat(peer, new FlashBridge.ChatResolver() {
                @Override public void onChat(String chatId,
                                             TLRPC.Peer peerTl) {
                    searchMessagesIn(chatId, q, limit, topMsgId, filter,
                            offsetId, addOffset, maxId, minId,
                            savedReactions, fromId, minDate, maxDate, cb);
                }
                @Override public void onError() {
                    FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
                }
            });
            return;
        }
        searchMessagesIn(null, q, limit, 0, filter, offsetId,
                addOffset, maxId, minId, savedReactions, fromId,
                minDate, maxDate, cb);
    }

    /**
     * Original pinned bar/list (MediaDataController.loadPinnedMessages:
     * messages.search with TL_inputMessagesFilterPinned, offset_id =
     * oldest pinned seq already loaded). Only rows in pinned_messages
     * for this chat, newest first, with the real total count so the
     * original storage replaces the poisoned all-messages pinned cache
     * on the first load (maxId=0 deletes chat_pinned_v2 first).
     */
    private static void searchPinnedMessages(String chatId, int limit,
                                             int offsetId,
                                             RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
            return;
        }
        int pageLimit = limit > 0 ? Math.min(limit, 100) : 40;
        FlashBridge.client().select("pinned_messages",
                "chat_id=eq." + chatId
                        + "&select=message_id,pinned_at"
                        + "&order=pinned_at.desc",
                new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray pins) {
                ArrayList<String> ids = new ArrayList<>();
                for (int i = 0; i < pins.length(); i++) {
                    JSONObject pin = pins.optJSONObject(i);
                    String id = pin == null ? null : FlashBridge.cleanText(
                            pin.optString("message_id", null));
                    if (id != null && !ids.contains(id)) ids.add(id);
                }
                int total = ids.size();
                if (ids.isEmpty()) {
                    TLRPC.TL_messages_messages empty =
                            new TLRPC.TL_messages_messages();
                    empty.count = 0;
                    FlashBridge.ok(cb, empty);
                    return;
                }
                String query = "id=in.(" + String.join(",", ids) + ")"
                        + "&chat_id=eq." + chatId
                        + "&deleted_at=is.null"
                        + (offsetId > 0 ? "&seq=lt." + offsetId : "")
                        + "&select=*&order=seq.desc&limit=" + pageLimit;
                FlashBridge.client().select("messages", query,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row != null) {
                                try { row.put("_pinned", true); }
                                catch (Exception ignored) {}
                            }
                        }
                        buildMessagesResult(rows, cb, false, total);
                    }
                    @Override public void onError(int code, String msg) {
                        TLRPC.TL_messages_messages empty =
                                new TLRPC.TL_messages_messages();
                        empty.count = 0;
                        FlashBridge.ok(cb, empty);
                    }
                });
            }
            @Override public void onError(int code, String msg) {
                TLRPC.TL_messages_messages empty =
                        new TLRPC.TL_messages_messages();
                empty.count = 0;
                FlashBridge.ok(cb, empty);
            }
        });
    }

    private static String mediaCountKey(TLRPC.MessagesFilter filter) {
        if (filter instanceof TLRPC.TL_inputMessagesFilterPhotoVideo
                || filter instanceof TLRPC.TL_inputMessagesFilterPhotos
                || filter instanceof TLRPC.TL_inputMessagesFilterVideo
                || filter instanceof TLRPC.TL_inputMessagesFilterChatPhotos) {
            return "photo_video";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterDocument) {
            return "files";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterVoice
                || filter instanceof TLRPC.TL_inputMessagesFilterRoundVoice
                || filter instanceof TLRPC.TL_inputMessagesFilterRoundVideo) {
            return "voice";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterUrl) {
            return "links";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterMusic) {
            return "audio";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterGif) {
            return "gif";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterPoll) {
            return "poll";
        }
        return null;
    }

    private interface TotalCallback { void onTotal(int total); }

    private static void mediaTotal(String chatId, String key,
            TotalCallback callback) {
        try {
            FlashBridge.client().rpc("flash_chat_media_counts",
                    new JSONObject().put("p_chat", chatId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            JSONObject counts = row == null ? null
                                    : row.optJSONObject(
                                            "flash_chat_media_counts");
                            if (counts == null) counts = row;
                            callback.onTotal(counts == null ? 0
                                    : counts.optInt(key, 0));
                        }
                        @Override public void onError(int code, String msg) {
                            callback.onTotal(0);
                        }
                    });
        } catch (Exception e) {
            callback.onTotal(0);
        }
    }

    private static void searchMessagesIn(String chatId, String q, int limit,
                                         int topMsgId,
                                         TLRPC.MessagesFilter filter,
                                         int offsetId, int addOffset,
                                         int maxId, int minId,
                                         ArrayList<String> savedReactions,
                                         TLRPC.InputPeer fromId,
                                         int minDate, int maxDate,
                                         RequestDelegate cb) {
        if (filter instanceof TLRPC.TL_inputMessagesFilterPinned) {
            searchPinnedMessages(chatId, limit, offsetId, cb);
            return;
        }
        // Saved Messages tag filter: the tag IS my reaction on the
        // message. Resolve the tagged message ids first (emoji
        // variants with/without variation selector both match the
        // count), then search only those messages.
        if (savedReactions != null && !savedReactions.isEmpty()) {
            String me = FlashBridge.client().getUserId();
            ArrayList<String> variants = new ArrayList<>();
            for (String key : savedReactions) {
                if (!variants.contains(key)) variants.add(key);
                String withVs = key + "\uFE0F";
                if (!key.startsWith("custom:")
                        && !variants.contains(withVs)) {
                    variants.add(withVs);
                }
                String noVs = key.replace("\uFE0F", "");
                if (!variants.contains(noVs)) variants.add(noVs);
            }
            StringBuilder in = new StringBuilder();
            for (String variant : variants) {
                if (in.length() > 0) in.append(",");
                in.append(FlashExtra.encode(variant));
            }
            FlashBridge.client().select("message_reactions",
                    "user_id=eq." + me + "&emoji=in.(" + in + ")"
                            + (chatId == null ? ""
                                    : "&chat_id=eq." + chatId)
                            + "&select=message_id",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    ArrayList<String> ids = new ArrayList<>();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        String id = row == null ? null
                                : FlashBridge.cleanText(
                                        row.optString("message_id", null));
                        if (id != null && !ids.contains(id)) ids.add(id);
                    }
                    if (ids.isEmpty()) {
                        TLRPC.TL_messages_messages empty =
                                new TLRPC.TL_messages_messages();
                        empty.count = 0;
                        FlashBridge.ok(cb, empty);
                        return;
                    }
                    searchMessagesInTagged(chatId, q, limit, topMsgId,
                            filter, offsetId, addOffset, maxId, minId,
                            ids, fromId, minDate, maxDate, cb);
                }
                @Override public void onError(int code, String msg) {
                    TLRPC.TL_messages_messages empty =
                            new TLRPC.TL_messages_messages();
                    empty.count = 0;
                    FlashBridge.ok(cb, empty);
                }
            });
            return;
        }
        searchMessagesInTagged(chatId, q, limit, topMsgId, filter,
                offsetId, addOffset, maxId, minId, null, fromId,
                minDate, maxDate, cb);
    }

    private static void searchMessagesInTagged(String chatId, String q,
                                         int limit, int topMsgId,
                                         TLRPC.MessagesFilter filter,
                                         int offsetId, int addOffset,
                                         int maxId, int minId,
                                         ArrayList<String> taggedIds,
                                         TLRPC.InputPeer fromId,
                                         int minDate, int maxDate,
                                         RequestDelegate cb) {
        // Escape LIKE wildcards in the user query itself, or a search
        // for "100%" / "a_b" matched unrelated messages.
        String like = q.replace("\\", "\\\\")
                .replace("%", "\\%").replace("_", "\\_");
        // Music/File tabs search by track/file name: those live in
        // the media snapshot (title/performer/file_name), while the
        // message text is usually empty -- text-only matching made
        // every Music search return nothing.
        boolean mediaNameSearch = !q.isEmpty()
                && (filter instanceof TLRPC.TL_inputMessagesFilterMusic
                || filter instanceof TLRPC.TL_inputMessagesFilterDocument);
        String textFilter;
        if (q.isEmpty()) {
            textFilter = "";
        } else if (mediaNameSearch) {
            String pattern = "*" + FlashExtra.encode(like) + "*";
            textFilter = "or=(text.ilike." + pattern
                    + ",media->>title.ilike." + pattern
                    + ",media->>performer.ilike." + pattern
                    + ",media->>file_name.ilike." + pattern
                    + ",media->>name.ilike." + pattern + ")&";
        } else {
            textFilter = "text=ilike.*" + FlashExtra.encode(like) + "*&";
        }
        boolean newerSide = offsetId > 0 && addOffset < 0;
        String fromUuid = fromId != null && fromId.user_id != 0
                ? FlashBridge.uuidForLong(fromId.user_id) : null;
        String base = textFilter
                + (chatId == null ? "" : "chat_id=eq." + chatId + "&")
                + (taggedIds == null ? ""
                        : "id=in.(" + String.join(",", taggedIds) + ")&")
                + (fromUuid == null ? "" : "sender_id=eq." + fromUuid + "&")
                + (minDate > 0 ? "created_at=gte."
                        + java.time.Instant.ofEpochSecond(minDate) + "&" : "")
                + (maxDate > 0 ? "created_at=lte."
                        + java.time.Instant.ofEpochSecond(maxDate) + "&" : "")
                + (topMsgId == 0 ? "" : "topic_seq=eq." + topMsgId + "&")
                + (offsetId > 0
                        ? (newerSide ? "seq=gte." : "seq=lt.")
                                + offsetId + "&" : "")
                + (maxId > 0 ? "seq=lte." + maxId + "&" : "")
                + (minId > 0 ? "seq=gte." + minId + "&" : "")
                + "deleted_at=is.null"
                + searchKindFilter(filter)
                + "&select=*&limit="
                + (limit > 0 ? Math.min(limit, 100) : 50)
                + (!newerSide && addOffset > 0
                        ? "&offset=" + addOffset : "");
        // Media total in parallel with the page (was chained).
        String countKey = mediaCountKey(filter);
        final boolean wantTotal = chatId != null && q.isEmpty()
                && countKey != null;
        final int[] totalHolder = new int[]{-1};
        final JSONArray[] rowsHolder = new JSONArray[1];
        java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger(
                        wantTotal ? 2 : 1);
        Runnable join = () -> {
            if (pending.decrementAndGet() > 0) return;
            if (wantTotal) {
                buildMessagesResult(rowsHolder[0], cb, false,
                        totalHolder[0]);
            } else {
                buildMessagesResult(rowsHolder[0], cb);
            }
        };
        if (wantTotal) {
            // Shared-media tabs key off the TOTAL count, not this
            // page: page-size counts poisoned hasMedia and left a
            // zero-tab strip over the empty media page.
            mediaTotal(chatId, countKey, total -> {
                totalHolder[0] = total;
                join.run();
            });
        }
        FlashBridge.client().select("messages",
                base + (newerSide ? "&order=seq.asc" : "&order=seq.desc"),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        rowsHolder[0] = rows;
                        join.run();
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.client().select("messages",
                                base + "&order=created_at.desc",
                                new FlashSupabaseClient
                                        .Callback<JSONArray>() {
                                    @Override public void onSuccess(
                                            JSONArray rows) {
                                        buildMessagesResult(rows, cb);
                                    }
                                    @Override public void onError(
                                            int c, String m) {
                                        FlashBridge.ok(cb,
                                                new TLRPC.TL_messages_messages());
                                    }
                                });
                    }
                });
    }

    /**
     * Topic history / channel comments / thread replies. Original
     * paging is a window around offset_id shifted by add_offset; the
     * old handler ignored negative add_offset (returned the oldest
     * page) and General (msg_id 1) resolved to nothing.
     */
    private static void getReplies(TLRPC.TL_messages_getReplies req,
                                   RequestDelegate cb) {
        int limit = req.limit > 0 ? Math.min(req.limit, 100) : 50;
        FlashBridge.peerIds(req.peer, (authorId, chatId, peerTl) -> {
            if (chatId == null || req.msg_id == 0) {
                FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
                return;
            }
            try {
                FlashBridge.client().rpc("flash_replies",
                        new JSONObject().put("p_chat", chatId)
                                .put("p_root_seq", req.msg_id)
                                .put("p_offset_id", req.offset_id)
                                .put("p_add_offset", req.add_offset)
                                .put("p_limit", limit),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject result = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                if (result == null
                                        && rows.length() > 0
                                        && rows.opt(0) instanceof String) {
                                    try {
                                        result = new JSONObject(
                                                rows.optString(0));
                                    } catch (Exception ignored) {}
                                }
                                JSONArray messages = result == null ? null
                                        : result.optJSONArray("messages");
                                int total = result == null ? 0
                                        : result.optInt("count", 0);
                                buildMessagesResult(
                                        messages == null
                                                ? new JSONArray() : messages,
                                        cb, true, total);
                            }
                            @Override public void onError(int code, String msg) {
                                getRepliesLegacy(req, limit, cb);
                            }
                        });
            } catch (Exception e) {
                getRepliesLegacy(req, limit, cb);
            }
        });
    }

    private static void getRepliesLegacy(TLRPC.TL_messages_getReplies req,
                                         int limit, RequestDelegate cb) {
        String rootUuid = req.msg_id == 0 ? null
                : FlashBridge.uuidForInt(req.msg_id);
        if (rootUuid == null) {
            FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
            return;
        }
        FlashBridge.client().select("messages",
                "thread_root_id=eq." + rootUuid
                        + "&deleted_at=is.null&select=*&limit=" + limit
                        + "&order=seq.desc",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        buildMessagesResult(rows, cb, true);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
                    }
                });
    }

    private static void getMessages(ArrayList<Integer> input,
                                    RequestDelegate cb) {
        ArrayList<String> ids = new ArrayList<>();
        if (input != null) {
            for (Integer messageId : input) {
                String uuid = FlashBridge.uuidForInt(messageId);
                if (uuid != null) ids.add(uuid);
            }
        }
        if (ids.isEmpty()) {
            FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
            return;
        }
        FlashBridge.client().select("messages",
                "id=in.(" + String.join(",", ids) + ")&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        buildMessagesResult(rows, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
                    }
                });
    }

    private static void buildMessagesResult(JSONArray rows, RequestDelegate cb) {
        buildMessagesResult(rows, cb, false);
    }

    /**
     * Shared search/getMessages/comments result: deduped, chronological
     * by server seq (comments ascending, search newest first), sender
     * identity/label from member rows, direct peers resolved to the
     * other user instead of a fake basic-group peer.
     */
    private static void buildMessagesResult(JSONArray rows, RequestDelegate cb,
                                            boolean ascending) {
        buildMessagesResult(rows, cb, ascending, 0);
    }

    private static void buildMessagesResult(JSONArray rows, RequestDelegate cb,
                                            boolean ascending, int total) {
        ArrayList<JSONObject> sorted = FlashBridge.sortMessageRows(rows);
        if (ascending) java.util.Collections.reverse(sorted);
        Set<String> chatIds = new HashSet<>();
        Set<String> userIds = new HashSet<>();
        for (JSONObject row : sorted) {
            String chatId = FlashBridge.cleanText(
                    row.optString("chat_id", null));
            if (chatId != null) chatIds.add(chatId);
            String sender = FlashBridge.cleanText(
                    row.optString("sender_id", null));
            if (sender == null) {
                sender = FlashBridge.cleanText(
                        row.optString("sender_bot_id", null));
            }
            if (sender != null) userIds.add(sender);
        }
        // Parallel wave (speed round 2): chats, member rows and
        // sender profiles are independent; they used to chain
        // loadChats -> chat_members -> loadProfiles (itself 3 RTTs)
        // -> reactions -> polls on every search/media/comments
        // open. One wave + parallel reactions/polls now.
        java.util.Map<String, String> otherByChat =
                new java.util.concurrent.ConcurrentHashMap<>();
        final ArrayList<TLRPC.Chat>[] chatsHolder = new ArrayList[1];
        final ArrayList<TLRPC.User>[] usersHolder = new ArrayList[1];
        java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger(3);
        Runnable build = () -> {
            if (pending.decrementAndGet() > 0) return;
            TLRPC.TL_messages_messages res =
                    new TLRPC.TL_messages_messages();
            if (chatsHolder[0] != null) res.chats.addAll(chatsHolder[0]);
            if (usersHolder[0] != null) res.users.addAll(usersHolder[0]);
            String me = FlashBridge.client().getUserId();
            for (JSONObject row : sorted) {
                String chatId = FlashBridge.cleanText(
                        row.optString("chat_id", null));
                String type = FlashBridge.chatTypeOf(chatId);
                TLRPC.Peer peer;
                if ("direct".equals(type)) {
                    String other = otherByChat.get(chatId);
                    if (other == null) {
                        String sender = FlashBridge.cleanText(
                                row.optString("sender_id", null));
                        other = sender != null && !sender.equals(me)
                                ? sender : me;
                    }
                    peer = FlashBridge.peerFor("direct", chatId, other);
                } else {
                    peer = FlashBridge.peerFor(
                            type == null ? "group" : type, chatId, null);
                }
                res.messages.add(FlashBridge.toMessage(row, peer));
            }
            res.count = total > 0 ? total : res.messages.size();
            // Reactions + poll votes/chosen in topic history,
            // search, getMessages and channel comments too, not
            // only in main chat history (topic bubbles lost their
            // reaction chips on every re-entry). Parallel attach.
            java.util.concurrent.atomic.AtomicInteger attachPending =
                    new java.util.concurrent.atomic.AtomicInteger(2);
            Runnable finish = () -> {
                if (attachPending.decrementAndGet() <= 0) {
                    FlashBridge.ok(cb, res);
                }
            };
            FlashBridge.attachPolls(sorted, res, null, finish);
            if (chatIds.size() == 1) {
                FlashBridge.attachReactions(
                        chatIds.iterator().next(), res, finish);
            } else {
                finish.run();
            }
        };
        FlashBridge.loadChats(new ArrayList<>(chatIds), chats -> {
            chatsHolder[0] = chats;
            build.run();
        });
        FlashBridge.loadProfiles(new ArrayList<>(userIds), users -> {
            usersHolder[0] = users;
            build.run();
        });
        if (chatIds.isEmpty()) {
            build.run();
        } else {
            FlashBridge.client().select("chat_members",
                    "chat_id=in.(" + String.join(",", chatIds) + ")"
                            + "&select=chat_id,user_id,role,custom_title,"
                            + "admin_rights",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray members) {
                            String me = FlashBridge.client().getUserId();
                            Set<String> loaded = new HashSet<>();
                            for (int i = 0; i < members.length(); i++) {
                                JSONObject member = members.optJSONObject(i);
                                if (member == null) continue;
                                String chatId = FlashBridge.cleanText(
                                        member.optString("chat_id", null));
                                String userId = FlashBridge.cleanText(
                                        member.optString("user_id", null));
                                if (chatId == null || userId == null) continue;
                                FlashBridge.registerMember(chatId, member);
                                loaded.add(chatId);
                                if (!userId.equals(me)) {
                                    otherByChat.put(chatId, userId);
                                }
                            }
                            for (String chatId : loaded) {
                                FlashBridge.markMembersLoaded(chatId);
                            }
                            build.run();
                        }
                        @Override public void onError(int code, String msg) {
                            build.run();
                        }
                    });
        }
    }

    // ---------- contacts / block ----------

    static void getContacts(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashBridge.client().select("contacts",
                "owner_id=eq." + me + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ArrayList<String> ids = new ArrayList<>();
                        java.util.Map<String, String> nicknames =
                                new java.util.HashMap<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            String contactId = row.optString("contact_id");
                            if (contactId == null || contactId.isEmpty()
                                    || contactId.equals(me)
                                    || ids.contains(contactId)) continue;
                            ids.add(contactId);
                            String nickname = row.optString("nickname", "");
                            if (nickname != null && !nickname.isEmpty()
                                    && !"null".equals(nickname)) {
                                nicknames.put(contactId, nickname);
                            }
                        }
                        // Existing profiles only: a placeholder row here is
                        // a blank tappable contact. And mark contact=true:
                        // loadProfiles does not know these are contacts, so
                        // the original profile/chat screens treated every
                        // contact as a stranger (Add-contact bar, no
                        // contact status) on entry.
                        FlashBridge.loadProfilesExisting(ids, users -> {
                            TLRPC.TL_contacts_contacts res =
                                    new TLRPC.TL_contacts_contacts();
                            for (TLRPC.User user : users) {
                                user.contact = true;
                                String nickname = nicknames.get(
                                        FlashBridge.uuidForLong(user.id));
                                if (nickname != null) {
                                    // Saved contact name wins, as in the
                                    // original contacts list.
                                    user.first_name = nickname;
                                    user.last_name = "";
                                }
                                TLRPC.TL_contact contact = new TLRPC.TL_contact();
                                contact.user_id = user.id;
                                contact.mutual = user.mutual_contact;
                                res.contacts.add(contact);
                                res.users.add(user);
                            }
                            res.saved_count = res.contacts.size();
                            FlashBridge.ok(cb, res);
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TLRPC.TL_contacts_contacts());
                    }
                });
    }

    private static void addContact(TLRPC.InputUser user, String first, String last,
                                   String phone, boolean shareMyPhone,
                                   RequestDelegate cb) {
        String userId = user instanceof TLRPC.TL_inputUserSelf
                ? FlashBridge.client().getUserId()
                : FlashBridge.uuidForLong(user.user_id);
        if (userId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        try {
            // Server RPC, not a direct upsert: it verifies the supplied
            // number really belongs to this account before marking
            // saved_by_phone (the original saved-my-number visibility
            // path), and shareMyPhone is the original
            // add_phone_privacy_exception ("share my phone number"),
            // stored as a phone allow-exception for this contact.
            String nickname = ((first == null ? "" : first) + " "
                    + (last == null ? "" : last)).trim();
            JSONObject args = new JSONObject()
                    .put("p_contact", userId)
                    .put("p_nickname", nickname)
                    .put("p_phone", phone == null ? JSONObject.NULL
                            : phone.replaceAll("[^0-9+]", ""))
                    .put("p_add_phone_privacy_exception", shareMyPhone);
            FlashBridge.client().rpc("flash_add_contact", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.loadProfiles(single(userId), users -> {
                                try {
                                    for (TLRPC.User user : users) {
                                        user.contact = true;
                                    }
                                    TLRPC.TL_updates res =
                                            new TLRPC.TL_updates();
                                    res.users.addAll(users);
                                    FlashBridge.ok(cb, res);
                                } catch (Throwable e) {
                                    if (e instanceof VirtualMachineError) {
                                        throw (VirtualMachineError) e;
                                    }
                                    FileLog.e("addContact answer", e);
                                    // Row already saved server-side;
                                    // still answer so the original
                                    // screen stops loading.
                                    FlashBridge.ok(cb,
                                            new TLRPC.TL_updates());
                                }
                            });
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void deleteContacts(ArrayList<TLRPC.InputUser> users,
                                       RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (users == null || users.isEmpty()) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return;
        }
        final int[] remaining = {users.size()};
        for (TLRPC.InputUser user : users) {
            String userId = FlashBridge.uuidForLong(user.user_id);
            FlashBridge.client().delete("contacts",
                    "owner_id=eq." + me + "&contact_id=eq." + userId,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            if (--remaining[0] == 0) {
                                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            if (--remaining[0] == 0) {
                                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            }
                        }
                    });
        }
    }

    /**
     * Delete-and-Block / Stop / Restart for bots: blocks.blocked_id is
     * an FK to profiles, so blocking BotFather always failed. Bots use
     * bot_blocks (migration v41); botfather_handle checks it, so a
     * stopped bot stays silent until Restart unblocks + /start.
     */
    private static void setBlock(TLRPC.InputPeer peer, boolean block,
                                 RequestDelegate cb) {
        FlashBridge.peerIds(peer, (authorId, chatId, peerTl) -> {
            if (authorId == null) {
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                return;
            }
            if (FlashBridge.botUsernameForLong(
                    FlashBridge.longId(authorId)) != null) {
                setBotBlock(authorId, block, cb);
                return;
            }
            FlashBridge.client().select("bots",
                    "id=eq." + authorId + "&select=id,username",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject bot = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (bot != null) {
                                FlashBridge.rememberBot(authorId,
                                        bot.optString("username", "bot"));
                                setBotBlock(authorId, block, cb);
                            } else {
                                setUserBlock(authorId, block, cb);
                            }
                        }
                        @Override public void onError(int c, String m) {
                            setUserBlock(authorId, block, cb);
                        }
                    });
        });
    }

    private static void setBotBlock(String botId, boolean block,
                                    RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashSupabaseClient.Callback<JSONArray> done =
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                    }
                    @Override public void onError(int code, String msg) {
                        // Duplicate block row = already stopped.
                        if (block && (code == 409
                                || (msg != null && msg.contains("duplicate")))) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        } else {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    }
                };
        try {
            if (block) {
                FlashBridge.client().insert("bot_blocks",
                        new JSONObject().put("user_id", me)
                                .put("bot_id", botId), done);
            } else {
                FlashBridge.client().delete("bot_blocks",
                        "user_id=eq." + me + "&bot_id=eq." + botId, done);
            }
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void setUserBlock(String authorId, boolean block,
                                     RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (block) {
            try {
                JSONObject row = new JSONObject()
                        .put("blocker_id", me)
                        .put("blocked_id", authorId);
                FlashBridge.client().upsert("blocks", "blocker_id,blocked_id", row,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        } else {
            FlashBridge.client().delete("blocks",
                    "blocker_id=eq." + me + "&blocked_id=eq." + authorId,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        }
    }

    private static void getBlocked(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashBridge.client().select("blocks", "blocker_id=eq." + me + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ArrayList<String> ids = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row != null) ids.add(row.optString("blocked_id"));
                        }
                        // Stopped bots merge into the same original
                        // blocked list (profile menu then shows Restart).
                        FlashBridge.client().select("bot_blocks",
                                "user_id=eq." + me + "&select=bot_id",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray bots) {
                                        for (int i = 0; i < bots.length(); i++) {
                                            JSONObject row = bots.optJSONObject(i);
                                            if (row != null) {
                                                ids.add(row.optString("bot_id"));
                                            }
                                        }
                                        sendBlocked(ids, cb);
                                    }
                                    @Override public void onError(int c, String m) {
                                        sendBlocked(ids, cb);
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TLRPC.TL_contacts_blocked());
                    }
                });
    }

    private static void sendBlocked(ArrayList<String> ids,
                                    RequestDelegate cb) {
        FlashBridge.loadProfilesExisting(ids, users -> {
            TLRPC.TL_contacts_blocked res =
                    new TLRPC.TL_contacts_blocked();
            for (TLRPC.User user : users) {
                TLRPC.TL_peerBlocked blocked =
                        new TLRPC.TL_peerBlocked();
                TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
                peer.user_id = user.id;
                blocked.peer_id = peer;
                blocked.date = (int) (System.currentTimeMillis() / 1000);
                res.blocked.add(blocked);
                res.users.add(user);
            }
            FlashBridge.ok(cb, res);
        });
    }

    private static void importContacts(ArrayList<TLRPC.TL_inputPhoneContact> contacts,
                                       RequestDelegate cb) {
        // Device-contact sync against our own server: resolve_phone is
        // privacy-gated server-side (everyone / contacts / self), matched
        // people become real contacts rows, and the original screen gets
        // the imported list it expects. Sequential on purpose: a phone
        // book is not a reason to fire hundreds of parallel RPCs.
        TLRPC.TL_contacts_importedContacts res =
                new TLRPC.TL_contacts_importedContacts();
        if (contacts == null || contacts.isEmpty()) {
            FlashBridge.ok(cb, res);
            return;
        }
        importContactAt(contacts, 0, res, cb);
    }

    private static void importContactAt(
            ArrayList<TLRPC.TL_inputPhoneContact> contacts, int index,
            TLRPC.TL_contacts_importedContacts res, RequestDelegate cb) {
        if (index >= contacts.size()) {
            FlashBridge.ok(cb, res);
            return;
        }
        TLRPC.TL_inputPhoneContact contact = contacts.get(index);
        java.util.concurrent.atomic.AtomicBoolean advanced =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        Runnable next = () -> {
            if (advanced.compareAndSet(false, true)) {
                importContactAt(contacts, index + 1, res, cb);
            }
        };
        if (contact == null || contact.phone == null
                || contact.phone.trim().isEmpty()) {
            next.run();
            return;
        }
        try {
            JSONObject args = new JSONObject().put("p_phone",
                    contact.phone.replaceAll("[^0-9+]", ""));
            FlashBridge.client().rpc("resolve_phone", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                          try {
                            JSONObject profile = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            String userId = profile == null ? null
                                    : profile.optString("id", null);
                            if (userId == null || userId.isEmpty()
                                    || userId.equals(
                                            FlashBridge.client().getUserId())) {
                                next.run();
                                return;
                            }
                            TLRPC.TL_user user =
                                    FlashBridge.toUser(profile, false);
                            user.contact = true;
                            boolean present = false;
                            for (TLRPC.User existing : res.users) {
                                if (existing.id == user.id) present = true;
                            }
                            if (!present) {
                                res.users.add(user);
                                TLRPC.TL_importedContact imported =
                                        new TLRPC.TL_importedContact();
                                imported.user_id = user.id;
                                imported.client_id = contact.client_id;
                                res.imported.add(imported);
                            }
                            try {
                                String nickname = ((contact.first_name == null
                                        ? "" : contact.first_name) + " "
                                        + (contact.last_name == null
                                                ? "" : contact.last_name)).trim();
                                // Same verified RPC as addContact:
                                // device-book sync is exactly the
                                // saved-by-phone path, so the server
                                // checks the number before flagging.
                                JSONObject args = new JSONObject()
                                        .put("p_contact", userId)
                                        .put("p_nickname", nickname)
                                        .put("p_phone", contact.phone
                                                .replaceAll("[^0-9+]", ""))
                                        .put("p_add_phone_privacy_exception",
                                                false);
                                FlashBridge.client().rpc("flash_add_contact",
                                        args,
                                        new FlashSupabaseClient.Callback<JSONArray>() {
                                            @Override public void onSuccess(JSONArray r) {
                                                next.run();
                                            }
                                            @Override public void onError(int c, String m) {
                                                next.run();
                                            }
                                        });
                            } catch (Exception e) {
                                next.run();
                            }
                          } catch (Throwable e) {
                            // Mapping throw (e.g. toUser on a partial
                            // profile row): the chain MUST still
                            // advance or the original New Contact
                            // sheet spins forever with no answer.
                            // FlashSupabaseClient.safeSuccess would
                            // otherwise swallow this silently.
                            if (e instanceof VirtualMachineError) {
                                throw (VirtualMachineError) e;
                            }
                            FileLog.e("importContacts mapping", e);
                            next.run();
                          }
                        }
                        @Override public void onError(int code, String msg) {
                            next.run();
                        }
                    });
        } catch (Exception e) {
            next.run();
        }
    }

    private static void contactStatuses(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashBridge.client().select("contacts",
                "owner_id=eq." + me + "&select=contact_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ArrayList<String> ids = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row != null) ids.add(row.optString("contact_id"));
                        }
                        FlashBridge.loadProfilesExisting(ids, users -> {
                            org.telegram.tgnet.Vector<TLRPC.TL_contactStatus> res =
                                    new org.telegram.tgnet.Vector<>(
                                            TLRPC.TL_contactStatus::TLdeserialize);
                            for (TLRPC.User user : users) {
                                TLRPC.TL_contactStatus status =
                                        new TLRPC.TL_contactStatus();
                                status.user_id = user.id;
                                status.status = user.status == null
                                        ? new TLRPC.TL_userStatusOffline()
                                        : user.status;
                                res.objects.add(status);
                            }
                            FlashBridge.ok(cb, res);
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new org.telegram.tgnet.Vector<>(
                                TLRPC.TL_contactStatus::TLdeserialize));
                    }
                });
    }

    // ---------- entry-path helpers ----------

    /** Original channel post counters (eye views / share forwards /
     *  comment replies), in request order. Views increment through the
     *  v38 RPC when present; before it, counts still render from the
     *  stored rows instead of erroring the whole channel screen. */
    private static void messagesViews(ArrayList<Integer> input,
                                      boolean increment,
                                      RequestDelegate cb) {
        ArrayList<String> ids = new ArrayList<>();
        if (input != null) {
            for (Integer id : input) {
                String uuid = id == null ? null
                        : FlashBridge.uuidForInt(id);
                ids.add(uuid);
            }
        }
        ArrayList<String> present = new ArrayList<>();
        for (String id : ids) if (id != null) present.add(id);
        if (present.isEmpty()) {
            TLRPC.TL_messages_messageViews empty =
                    new TLRPC.TL_messages_messageViews();
            for (int i = 0; i < ids.size(); i++) {
                empty.views.add(new TLRPC.TL_messageViews());
            }
            FlashBridge.ok(cb, empty);
            return;
        }
        Runnable load = () -> FlashBridge.client().select("messages",
                "id=in.(" + String.join(",", present)
                        + ")&select=id,views_count,chat_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        java.util.Map<String, JSONObject> byId =
                                new java.util.HashMap<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row != null) {
                                byId.put(row.optString("id"), row);
                            }
                        }
                        countRelated(present, "forward_from_message_id",
                                forwards -> countRelated(present,
                                        "thread_root_id", replies -> {
                                    TLRPC.TL_messages_messageViews res =
                                            new TLRPC.TL_messages_messageViews();
                                    for (String id : ids) {
                                        TLRPC.TL_messageViews view =
                                                new TLRPC.TL_messageViews();
                                        JSONObject row = id == null ? null
                                                : byId.get(id);
                                        view.views = row == null ? 0
                                                : (int) row.optLong(
                                                        "views_count", 0);
                                        view.forwards = id == null ? 0
                                                : forwards.getOrDefault(id, 0);
                                        view.flags |= 1;      // views
                                        view.flags |= 1 << 1; // forwards
                                        TLRPC.TL_messageReplies reply =
                                                new TLRPC.TL_messageReplies();
                                        reply.comments = true;
                                        reply.replies = id == null ? 0
                                                : replies.getOrDefault(id, 0);
                                        String chatUuid = row == null ? null
                                                : row.optString("chat_id", null);
                                        if (chatUuid != null) {
                                            reply.channel_id =
                                                    FlashBridge.longId(chatUuid);
                                        }
                                        view.replies = reply;
                                        view.flags |= 1 << 2; // replies
                                        res.views.add(view);
                                    }
                                    FlashBridge.ok(cb, res);
                                }));
                    }
                    @Override public void onError(int code, String msg) {
                        TLRPC.TL_messages_messageViews res =
                                new TLRPC.TL_messages_messageViews();
                        for (int i = 0; i < ids.size(); i++) {
                            res.views.add(new TLRPC.TL_messageViews());
                        }
                        FlashBridge.ok(cb, res);
                    }
                });
        if (!increment) {
            load.run();
            return;
        }
        try {
            JSONArray array = new JSONArray();
            for (String id : present) array.put(id);
            FlashBridge.client().rpc("increment_message_views",
                    new JSONObject().put("p_ids", array),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            load.run();
                        }
                        @Override public void onError(int code, String msg) {
                            // Pre-v38 server: render stored counts.
                            load.run();
                        }
                    });
        } catch (Exception e) {
            load.run();
        }
    }

    private interface CountCallback {
        void onCounts(java.util.Map<String, Integer> counts);
    }

    private static void countRelated(ArrayList<String> ids, String column,
                                     CountCallback callback) {
        FlashBridge.client().select("messages",
                column + "=in.(" + String.join(",", ids)
                        + ")&deleted_at=is.null&select=" + column,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        java.util.Map<String, Integer> counts =
                                new java.util.HashMap<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            String key = row.optString(column, "");
                            counts.put(key, counts.getOrDefault(key, 0) + 1);
                        }
                        callback.onCounts(counts);
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onCounts(new java.util.HashMap<>());
                    }
                });
    }

    /** Discussion entry for a channel post: the post itself plus the
     *  linked discussion chat, in the original discussionMessage shape. */
    private static void discussionMessage(TLRPC.InputPeer peer, int msgId,
                                          RequestDelegate cb) {
        String messageUuid = FlashBridge.uuidForInt(msgId);
        if (messageUuid == null) {
            FlashBridge.ok(cb, new TLRPC.TL_messages_discussionMessage());
            return;
        }
        FlashBridge.client().select("messages",
                "id=eq." + messageUuid + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject post = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        TLRPC.TL_messages_discussionMessage res =
                                new TLRPC.TL_messages_discussionMessage();
                        if (post == null) {
                            FlashBridge.ok(cb, res);
                            return;
                        }
                        String chatUuid = post.optString("chat_id");
                        TLRPC.Peer postPeer = FlashBridge.peerFor("channel",
                                chatUuid, null);
                        res.messages.add(FlashBridge.toMessage(post, postPeer));
                        res.max_id = msgId;
                        res.flags |= 1;
                        ArrayList<String> chatIds = new ArrayList<>();
                        chatIds.add(chatUuid);
                        FlashBridge.loadChats(chatIds, chats -> {
                            res.chats.addAll(chats);
                            // Linked discussion chat object too, so the
                            // original thread screen can open it.
                            FlashBridge.client().select("chats",
                                    "id=eq." + chatUuid
                                            + "&select=linked_discussion_chat_id",
                                    new FlashSupabaseClient.Callback<JSONArray>() {
                                        @Override public void onSuccess(JSONArray linked) {
                                            JSONObject row = linked.length() > 0
                                                    ? linked.optJSONObject(0) : null;
                                            String discussion = row == null ? ""
                                                    : row.optString("linked_discussion_chat_id", "");
                                            if (discussion == null
                                                    || discussion.isEmpty()
                                                    || "null".equals(discussion)) {
                                                FlashBridge.ok(cb, res);
                                                return;
                                            }
                                            ArrayList<String> ids = new ArrayList<>();
                                            ids.add(discussion);
                                            FlashBridge.loadChats(ids, more -> {
                                                res.chats.addAll(more);
                                                FlashBridge.ok(cb, res);
                                            });
                                        }
                                        @Override public void onError(int c, String m) {
                                            FlashBridge.ok(cb, res);
                                        }
                                    });
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb,
                                new TLRPC.TL_messages_discussionMessage());
                    }
                });
    }

    /** TL_messages_peerDialogs for exactly the requested peers (or pinned
     *  only). The old code returned every dialog for every request and a
     *  null state: loadMessages took dialogs.get(0) as the opened chat's
     *  dialog (wrong top_message/unread), an account with no dialogs yet
     *  never proceeded to load history at all, and state.serialize was an
     *  NPE waiting for the first caller that stored the response. */
    private static TLRPC.TL_messages_peerDialogs peerDialogsFrom(
            Object response,
            ArrayList<TLRPC.InputDialogPeer> requested,
            boolean pinnedOnly) {
        TLRPC.TL_messages_peerDialogs result =
                new TLRPC.TL_messages_peerDialogs();
        result.state = new TLRPC.TL_updates_state();
        // pts 0 sends the original controller back into loadCurrentState;
        // our sync state is pts=2 after the first full reset (see
        // FlashBridge getState/getDifference).
        result.state.pts = 2;
        result.state.date = (int) (System.currentTimeMillis() / 1000);
        if (!(response instanceof TLRPC.TL_messages_dialogs)) return result;
        TLRPC.TL_messages_dialogs res = (TLRPC.TL_messages_dialogs) response;
        java.util.Set<Long> wanted = null;
        if (requested != null) {
            wanted = new HashSet<>();
            for (TLRPC.InputDialogPeer dialogPeer : requested) {
                TLRPC.InputPeer input = inputPeerOf(dialogPeer);
                if (input == null) continue;
                wanted.add(dialogIdOf(input));
            }
        }
        java.util.Set<Long> found = new HashSet<>();
        for (TLRPC.Dialog dialog : res.dialogs) {
            long dialogId = dialog.id != 0 ? dialog.id : peerDialogId(dialog.peer);
            if (pinnedOnly && !dialog.pinned) continue;
            if (wanted != null && !wanted.contains(dialogId)) continue;
            result.dialogs.add(dialog);
            found.add(dialogId);
        }
        if (wanted != null) {
            // A peer with no dialog yet (first entry from Contacts/search)
            // still gets an empty dialog so the original loader proceeds
            // to getHistory instead of hanging on a loading screen.
            for (TLRPC.InputDialogPeer dialogPeer : requested) {
                TLRPC.InputPeer input = inputPeerOf(dialogPeer);
                if (input == null) continue;
                long dialogId = dialogIdOf(input);
                if (dialogId == 0 || found.contains(dialogId)) continue;
                TLRPC.TL_dialog dialog = new TLRPC.TL_dialog();
                dialog.peer = peerOf(input);
                dialog.id = dialogId;
                dialog.notify_settings = new TLRPC.TL_peerNotifySettings();
                result.dialogs.add(dialog);
                found.add(dialogId);
            }
        }
        result.messages.addAll(res.messages);
        result.chats.addAll(res.chats);
        result.users.addAll(res.users);
        return result;
    }

    private static TLRPC.InputPeer inputPeerOf(TLRPC.InputDialogPeer dialogPeer) {
        // peer lives on TL_inputDialogPeer only; the folder variant has
        // folder_id instead and is not a single-dialog request.
        return dialogPeer instanceof TLRPC.TL_inputDialogPeer
                ? ((TLRPC.TL_inputDialogPeer) dialogPeer).peer : null;
    }

    private static long dialogIdOf(TLRPC.InputPeer input) {
        if (input instanceof TLRPC.TL_inputPeerSelf) {
            return FlashBridge.longId(FlashBridge.client().getUserId());
        }
        if (input.user_id != 0) return input.user_id;
        if (input.chat_id != 0) return -input.chat_id;
        if (input.channel_id != 0) return -input.channel_id;
        return 0;
    }

    private static long peerDialogId(TLRPC.Peer peer) {
        if (peer == null) return 0;
        if (peer.user_id != 0) return peer.user_id;
        if (peer.chat_id != 0) return -peer.chat_id;
        if (peer.channel_id != 0) return -peer.channel_id;
        return 0;
    }

    private static TLRPC.Peer peerOf(TLRPC.InputPeer input) {
        if (input instanceof TLRPC.TL_inputPeerSelf) {
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = FlashBridge.longId(
                    FlashBridge.client().getUserId());
            return peer;
        }
        if (input.user_id != 0) {
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = input.user_id;
            return peer;
        }
        if (input.channel_id != 0) {
            TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
            peer.channel_id = input.channel_id;
            return peer;
        }
        TLRPC.TL_peerChat peer = new TLRPC.TL_peerChat();
        peer.chat_id = input.chat_id;
        return peer;
    }

    /** messages.getPeerSettings answers TL_messages_peerSettings
     *  (settings + chats + users). Returning the bare TL_peerSettings made
     *  MessagesController.loadPeerSettings throw ClassCastException on the
     *  UI thread on entry to private/group/channel/bot chats: the crash
     *  opening someone's chat from Contacts. */
    private static void peerSettings(TLRPC.InputPeer input, RequestDelegate cb) {
        FlashBridge.peerIds(input, (authorId, chatId, peer) -> {
            TLRPC.TL_messages_peerSettings res =
                    new TLRPC.TL_messages_peerSettings();
            TLRPC.TL_peerSettings settings = new TLRPC.TL_peerSettings();
            res.settings = settings;
            String me = FlashBridge.client().getUserId();
            if (authorId == null || authorId.equals(me)) {
                if (chatId != null) {
                    FlashBridge.loadChats(single(chatId), chats -> {
                        res.chats.addAll(chats);
                        FlashBridge.ok(cb, res);
                    });
                } else {
                    FlashBridge.loadProfiles(single(me), users -> {
                        res.users.addAll(users);
                        FlashBridge.ok(cb, res);
                    });
                }
                return;
            }
            // Server phone flags (flash_peer_phone_settings):
            // add_contact / share_contact / need_contacts_exception
            // exactly as the original peerSettings. The old
            // share_contact = !isContact could never show the
            // original "Share my phone number" bar (it renders
            // only for a saved contact), and the missing
            // need_contacts_exception hid the original "Share My
            // Phone Number" checkbox in ContactAddActivity.
            FlashBridge.applyPeerPhoneSettings(settings, authorId,
                    row -> {
                        boolean isContact = row != null
                                && row.optBoolean("is_contact", false);
                        boolean mutual = row != null
                                && row.optBoolean("mutual_contact",
                                        false);
                        FlashBridge.loadProfiles(single(authorId),
                                users -> {
                                    for (TLRPC.User user : users) {
                                        if (isContact) {
                                            user.contact = true;
                                            user.mutual_contact = mutual;
                                        }
                                    }
                                    res.users.addAll(users);
                                    FlashBridge.ok(cb, res);
                                });
                    });
        });
    }

    private static void savedDialogs(RequestDelegate cb) {
        FlashBridge.loadDialogs((response, error) -> {
            TLRPC.TL_messages_savedDialogs res =
                    new TLRPC.TL_messages_savedDialogs();
            if (response instanceof TLRPC.TL_messages_dialogs) {
                TLRPC.TL_messages_dialogs dialogs =
                        (TLRPC.TL_messages_dialogs) response;
                long selfId = FlashBridge.longId(
                        FlashBridge.client().getUserId());
                for (TLRPC.Dialog dialog : dialogs.dialogs) {
                    if (dialog.peer instanceof TLRPC.TL_peerUser
                            && dialog.peer.user_id == selfId) {
                        TLRPC.TL_savedDialog saved =
                                new TLRPC.TL_savedDialog();
                        saved.peer = dialog.peer;
                        saved.top_message = dialog.top_message;
                        saved.pinned = dialog.pinned;
                        res.dialogs.add(saved);
                    }
                }
                res.messages.addAll(dialogs.messages);
                res.chats.addAll(dialogs.chats);
                res.users.addAll(dialogs.users);
            }
            FlashBridge.ok(cb, res);
        });
    }

    private static void commonChats(TLRPC.InputUser input, RequestDelegate cb) {
        String otherId = input instanceof TLRPC.TL_inputUserSelf
                ? FlashBridge.client().getUserId()
                : input == null ? null : FlashBridge.uuidForLong(input.user_id);
        String me = FlashBridge.client().getUserId();
        if (otherId == null || me == null || otherId.equals(me)) {
            FlashBridge.ok(cb, new TLRPC.TL_messages_chats());
            return;
        }
        FlashBridge.client().select("chat_members",
                "user_id=eq." + otherId + "&select=chat_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray theirs) {
                        java.util.Set<String> theirChats = new HashSet<>();
                        for (int i = 0; i < theirs.length(); i++) {
                            JSONObject row = theirs.optJSONObject(i);
                            if (row != null) {
                                theirChats.add(row.optString("chat_id"));
                            }
                        }
                        FlashBridge.client().select("chat_members",
                                "user_id=eq." + me + "&select=chat_id",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray mine) {
                                        ArrayList<String> common =
                                                new ArrayList<>();
                                        for (int i = 0; i < mine.length(); i++) {
                                            JSONObject row = mine.optJSONObject(i);
                                            if (row == null) continue;
                                            String chatId =
                                                    row.optString("chat_id");
                                            if (theirChats.contains(chatId)
                                                    && !common.contains(chatId)) {
                                                common.add(chatId);
                                            }
                                        }
                                        FlashBridge.loadChats(common, chats -> {
                                            TLRPC.TL_messages_chats res =
                                                    new TLRPC.TL_messages_chats();
                                            for (TLRPC.Chat chat : chats) {
                                                // Direct chats are not
                                                // "common chats" in the
                                                // original profile section;
                                                // loadChats placeholders are
                                                // basic chats with no title.
                                                if (chat.title != null
                                                        && !chat.title.isEmpty()) {
                                                    res.chats.add(chat);
                                                }
                                            }
                                            res.count = res.chats.size();
                                            FlashBridge.ok(cb, res);
                                        });
                                    }
                                    @Override public void onError(int c, String m) {
                                        FlashBridge.ok(cb,
                                                new TLRPC.TL_messages_chats());
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TLRPC.TL_messages_chats());
                    }
                });
    }

    // ---------- stickers / emoji ----------

    static String[] standardReactions() {
        return new String[]{"❤", "👍", "👎", "🔥", "🥰", "👏", "😁", "🤔", "🤯",
                "😱", "🤬", "😢", "🎉", "🤩", "🤮", "💩", "🙏", "👌", "🕊", "🤡",
                "🥱", "🥴", "😍", "🐳", "❤‍🔥", "🌚", "🌭", "💯", "🤣", "⚡",
                "🍌", "🏆", "💔", "🤨", "😐", "🍓", "🍾", "💋", "🖕", "😈",
                "😴", "😭", "🤓", "👻", "👨‍💻", "👀", "🎃", "🙈", "😇", "😨",
                "🤝", "✍", "🤗", "🫡", "🎅", "🎄", "☃", "💅", "🤪", "🗿",
                "🆒", "💘", "🙉", "🦄", "😘", "💊", "🙊", "😎", "👾", "🤷‍♂",
                "🤷", "🤷‍♀", "😡"};
    }

    private static TLRPC.TL_emojiKeywordsDifference emojiKeywords(
            String lang) {
        TLRPC.TL_emojiKeywordsDifference res =
                new TLRPC.TL_emojiKeywordsDifference();
        res.lang_code = lang == null || lang.isEmpty() ? "en" : lang;
        res.from_version = 0;
        res.version = 47;
        String[][] pairs = {
            {"heart love", "❤"}, {"like thumbs up", "👍"},
            {"dislike thumbs down", "👎"}, {"fire hot", "🔥"},
            {"love smile", "🥰"}, {"clap applause", "👏"},
            {"smile grin", "😁"}, {"think hmm", "🤔"},
            {"mind blown wow", "🤯"}, {"scream scared", "😱"},
            {"angry swear", "🤬"}, {"cry sad tear", "😢"},
            {"party celebrate", "🎉"}, {"star eyes wow", "🤩"},
            {"sick vomit", "🤮"}, {"poop", "💩"},
            {"pray please thanks", "🙏"}, {"ok perfect", "👌"},
            {"dove peace", "🕊"}, {"clown", "🤡"},
            {"yawn tired", "🥱"}, {"woozy drunk", "🥴"},
            {"heart eyes love", "😍"}, {"whale", "🐳"},
            {"heart fire passion", "❤‍🔥"}, {"moon", "🌚"},
            {"hotdog", "🌭"}, {"hundred perfect", "💯"},
            {"laugh lol", "🤣"}, {"lightning flash", "⚡"},
            {"banana", "🍌"}, {"trophy win", "🏆"},
            {"broken heart", "💔"}, {"suspicious", "🤨"},
            {"neutral", "😐"}, {"strawberry", "🍓"},
            {"champagne party", "🍾"}, {"kiss lips", "💋"},
            {"middle finger", "🖕"}, {"devil evil", "😈"},
            {"sleep", "😴"}, {"cry sob", "😭"},
            {"nerd glasses", "🤓"}, {"ghost", "👻"},
            {"computer work", "👨‍💻"}, {"eyes look", "👀"},
            {"pumpkin halloween", "🎃"}, {"see no evil monkey", "🙈"},
            {"angel innocent", "😇"}, {"fear scared", "😨"},
            {"handshake deal", "🤝"}, {"write hand", "✍"},
            {"hug", "🤗"}, {"salute respect", "🫡"},
            {"santa christmas", "🎅"}, {"christmas tree", "🎄"},
            {"snowman winter", "☃"}, {"nails polish", "💅"},
            {"crazy zany", "🤪"}, {"moai stone", "🗿"},
            {"cool", "🆒"}, {"heart arrow cupid", "💘"},
            {"hear no evil monkey", "🙉"}, {"unicorn", "🦄"},
            {"kiss", "😘"}, {"pill medicine", "💊"},
            {"speak no evil monkey", "🙊"}, {"cool sunglasses", "😎"},
            {"alien monster game", "👾"}, {"shrug man", "🤷‍♂"},
            {"shrug", "🤷"}, {"shrug woman", "🤷‍♀"},
            {"angry mad", "😡"},
            {"flag egypt", "🇪🇬"}, {"flag saudi", "🇸🇦"},
            {"flag palestine", "🇵🇸"}, {"flag usa america", "🇺🇸"},
            {"flag uk britain", "🇬🇧"}, {"flag france", "🇫🇷"},
            {"flag germany", "🇩🇪"}, {"flag italy", "🇮🇹"},
            {"flag spain", "🇪🇸"}, {"flag russia", "🇷🇺"},
            {"flag ukraine", "🇺🇦"}, {"flag turkey", "🇹🇷"},
            {"flag india", "🇮🇳"}, {"flag japan", "🇯🇵"},
            {"flag china", "🇨🇳"}, {"flag korea", "🇰🇷"},
            {"flag brazil", "🇧🇷"}, {"flag canada", "🇨🇦"},
            {"flag australia", "🇦🇺"}, {"flag uae emirates", "🇦🇪"},
            {"flag kuwait", "🇰🇼"}, {"flag qatar", "🇶🇦"},
            {"flag morocco", "🇲🇦"}, {"flag algeria", "🇩🇿"},
            {"flag tunisia", "🇹🇳"}, {"flag iraq", "🇮🇶"},
            {"flag syria", "🇸🇾"}, {"flag lebanon", "🇱🇧"},
            {"flag jordan", "🇯🇴"}, {"flag yemen", "🇾🇪"},
            {"flag sudan", "🇸🇩"}, {"flag libya", "🇱🇾"},
        };
        for (String[] pair : pairs) {
            for (String word : pair[0].split(" ")) {
                TLRPC.TL_emojiKeyword keyword =
                        new TLRPC.TL_emojiKeyword();
                keyword.keyword = word;
                keyword.emoticons.add(pair[1]);
                res.keywords.add(keyword);
            }
        }
        return res;
    }

    private static void setDirectMessages(String chatId, boolean enabled,
                                          long stars,
                                          RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        try {
            FlashBridge.client().rpc("flash_set_direct_messages",
                    new JSONObject().put("p_chat", chatId)
                            .put("p_enabled", enabled)
                            .put("p_stars", enabled ? stars : 0),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            JSONObject result = row == null ? null
                                    : row.optJSONObject(
                                            "flash_set_direct_messages");
                            if (result == null && row != null
                                    && row.has("channel")) {
                                result = row;
                            }
                            TLRPC.TL_updates res = new TLRPC.TL_updates();
                            if (result != null) {
                                JSONObject channel = result
                                        .optJSONObject("channel");
                                JSONObject mono = result
                                        .optJSONObject("monoforum");
                                if (channel != null) {
                                    res.chats.add(FlashBridge
                                            .toChat(channel, 0));
                                }
                                if (mono != null) {
                                    res.chats.add(FlashBridge
                                            .toChat(mono, 0));
                                }
                            }
                            FlashBridge.ok(cb, res);
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static TL_stats.TL_statsAbsValueAndPrev absValue(double v) {
        TL_stats.TL_statsAbsValueAndPrev value =
                new TL_stats.TL_statsAbsValueAndPrev();
        value.current = v;
        value.previous = v;
        return value;
    }

    private static TL_stats.StatsGraph emptyGraph() {
        TL_stats.TL_statsGraph graph = new TL_stats.TL_statsGraph();
        graph.json = new TLRPC.TL_dataJSON();
        graph.json.data = "{\"columns\":[[\"x\"]],\"types\":{\"x\":\"x\"},"
                + "\"names\":{},\"colors\":{}}";
        return graph;
    }

    private static void chatStats(String chatId, boolean broadcast,
                                  RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        FlashBridge.client().select("chat_members",
                "chat_id=eq." + chatId + "&select=user_id,is_muted",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray members) {
                        FlashBridge.client().select("messages",
                                "chat_id=eq." + chatId
                                        + "&select=id,views_count,"
                                        + "forwards_count,sender_id"
                                        + "&order=created_at.desc&limit=50",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(
                                            JSONArray messages) {
                                        buildStats(chatId, broadcast,
                                                members, messages, cb);
                                    }
                                    @Override public void onError(
                                            int c, String m) {
                                        buildStats(chatId, broadcast,
                                                members, new JSONArray(),
                                                cb);
                                    }
                                });
                    }
                    @Override public void onError(int c, String m) {
                        FlashBridge.errSilent(cb, "FLASH_ERROR");
                    }
                });
    }

    private static void buildStats(String chatId, boolean broadcast,
                                   JSONArray members, JSONArray messages,
                                   RequestDelegate cb) {
        int now = (int) (System.currentTimeMillis() / 1000);
        TL_stats.TL_statsDateRangeDays period =
                new TL_stats.TL_statsDateRangeDays();
        period.min_date = now - 7 * 86400;
        period.max_date = now;
        long views = 0, forwards = 0;
        HashSet<String> posters = new HashSet<>();
        for (int i = 0; i < messages.length(); i++) {
            JSONObject msg = messages.optJSONObject(i);
            if (msg == null) continue;
            views += msg.optLong("views_count", 0);
            forwards += msg.optLong("forwards_count", 0);
            String sender = msg.optString("sender_id", "");
            if (!sender.isEmpty()) posters.add(sender);
        }
        int posts = Math.max(1, messages.length());
        if (broadcast) {
            TL_stats.TL_broadcastStats stats =
                    new TL_stats.TL_broadcastStats();
            stats.period = period;
            stats.followers = absValue(members.length());
            stats.views_per_post = absValue((double) views / posts);
            stats.shares_per_post = absValue((double) forwards / posts);
            stats.reactions_per_post = absValue(0);
            stats.views_per_story = absValue(0);
            stats.shares_per_story = absValue(0);
            stats.reactions_per_story = absValue(0);
            TL_stats.TL_statsPercentValue notifications =
                    new TL_stats.TL_statsPercentValue();
            int muted = 0;
            for (int i = 0; i < members.length(); i++) {
                JSONObject member = members.optJSONObject(i);
                if (member != null
                        && member.optBoolean("is_muted", false)) muted++;
            }
            notifications.part = members.length() - muted;
            notifications.total = members.length();
            stats.enabled_notifications = notifications;
            stats.growth_graph = emptyGraph();
            stats.followers_graph = emptyGraph();
            stats.mute_graph = emptyGraph();
            stats.top_hours_graph = emptyGraph();
            stats.interactions_graph = emptyGraph();
            stats.iv_interactions_graph = emptyGraph();
            stats.views_by_source_graph = emptyGraph();
            stats.new_followers_by_source_graph = emptyGraph();
            stats.languages_graph = emptyGraph();
            stats.reactions_by_emotion_graph = emptyGraph();
            stats.story_interactions_graph = emptyGraph();
            stats.story_reactions_by_emotion_graph = emptyGraph();
            for (int i = 0; i < messages.length(); i++) {
                JSONObject msg = messages.optJSONObject(i);
                if (msg == null) continue;
                TL_stats.TL_postInteractionCountersMessage counter =
                        new TL_stats.TL_postInteractionCountersMessage();
                counter.msg_id = FlashBridge.intId(
                        msg.optString("id", ""));
                counter.views = (int) msg.optLong("views_count", 0);
                counter.forwards =
                        (int) msg.optLong("forwards_count", 0);
                stats.recent_posts_interactions.add(counter);
            }
            FlashBridge.ok(cb, stats);
        } else {
            TL_stats.TL_megagroupStats stats =
                    new TL_stats.TL_megagroupStats();
            stats.period = period;
            stats.members = absValue(members.length());
            stats.messages = absValue(messages.length());
            stats.viewers = absValue(members.length());
            stats.posters = absValue(posters.size());
            stats.growth_graph = emptyGraph();
            stats.members_graph = emptyGraph();
            stats.new_members_by_source_graph = emptyGraph();
            stats.languages_graph = emptyGraph();
            stats.messages_graph = emptyGraph();
            stats.actions_graph = emptyGraph();
            stats.top_hours_graph = emptyGraph();
            stats.weekdays_graph = emptyGraph();
            FlashBridge.ok(cb, stats);
        }
    }

    private static void channelRecommendations(String chatId,
                                               RequestDelegate cb) {
        // Similar channels: other public channels on our server.
        FlashBridge.client().select("chats",
                "type=eq.channel&is_public=eq.true&select=*&limit=20",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLRPC.TL_messages_chats res =
                                new TLRPC.TL_messages_chats();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null || (chatId != null
                                    && chatId.equals(
                                            row.optString("id")))) {
                                continue;
                            }
                            res.chats.add(FlashBridge.toChat(row, 0));
                        }
                        res.count = res.chats.size();
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int c, String m) {
                        FlashBridge.ok(cb, new TLRPC.TL_messages_chats());
                    }
                });
    }

    // ---- sticker session cache (kills the polling storm) ----
    private static final long STICKER_CACHE_TTL_MS = 3_600_000L;
    // Per account slot: installed/visible packs are viewer-scoped, so
    // account B must never be served account A's cached pack list
    // after a switch (multi-account isolation).
    private static final JSONArray[] stickerPacksCache = new JSONArray[4];
    private static final long[] stickerPacksCacheAt = new long[4];
    private static final boolean[] stickerPacksInFlight = new boolean[4];
    @SuppressWarnings("unchecked")
    private static final java.util.List<RequestDelegate>[] stickerWaiters =
            new java.util.List[4];
    @SuppressWarnings("unchecked")
    private static final java.util.concurrent.ConcurrentHashMap<String, JSONArray>[]
            stickerItemsCache = new java.util.concurrent.ConcurrentHashMap[4];
    private static final long[] stickerItemsCacheAt = new long[4];
    static {
        for (int i = 0; i < 4; i++) {
            stickerWaiters[i] = new java.util.ArrayList<>();
            stickerItemsCache[i] =
                    new java.util.concurrent.ConcurrentHashMap<>();
        }
    }

    static void invalidateStickerCache() {
        stickerPacksCache[FlashBridge.currentAccount()] = null;
        stickerPacksCacheAt[FlashBridge.currentAccount()] = 0;
        stickerItemsCache[FlashBridge.currentAccount()].clear();
        stickerItemsCacheAt[FlashBridge.currentAccount()] = 0;
    }

    private static String stickerPacksHash(JSONArray rows) {
        long hash = rows == null ? 0 : rows.length();
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row != null) {
                    hash = hash * 31 + row.optInt("hash", 1);
                    hash = hash * 31 + row.optInt("count", 0);
                }
            }
        }
        return String.valueOf(hash);
    }

    private static void answerAllStickers(JSONArray rows, boolean emojiOnly,
            RequestDelegate cb) {
        TLRPC.TL_messages_allStickers res =
                new TLRPC.TL_messages_allStickers();
        res.hash = stickerPacksHash(rows);
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                String kind = row.optString("kind", "");
                boolean emoji = "emoji".equals(kind)
                        || "custom_emoji".equals(kind);
                if (emojiOnly == emoji || !emojiOnly) {
                    res.sets.add(toStickerSet(row));
                }
            }
        }
        FlashBridge.ok(cb, res);
    }

    private static void allStickers(boolean emojiOnly, RequestDelegate cb) {
        JSONArray cached = stickerPacksCache[FlashBridge.currentAccount()];
        if (cached != null
                && System.currentTimeMillis() - stickerPacksCacheAt[FlashBridge.currentAccount()]
                        < STICKER_CACHE_TTL_MS) {
            answerAllStickers(cached, emojiOnly, cb);
            return;
        }
        synchronized (FlashChats.class) {
            if (stickerPacksInFlight[FlashBridge.currentAccount()]) {
                // Coalesce: the original loader fires this from
                // several surfaces at once; one fetch answers all,
                // each waiter delivered as its own account.
                final int waiterAccount = FlashBridge.currentAccount();
                stickerWaiters[FlashBridge.currentAccount()].add((res, err) ->
                        FlashSupabaseClient.withAccount(waiterAccount,
                                () -> allStickers(emojiOnly, cb)));
                return;
            }
            stickerPacksInFlight[FlashBridge.currentAccount()] = true;
        }
        fetchAllStickers(emojiOnly, cb);
    }

    private static void fetchAllStickers(boolean emojiOnly, RequestDelegate cb) {
        // Flash packs store kind=custom_emoji; filtering kind=emoji
        // returned zero rows, so custom sets never joined the picker
        // alongside the standard set.
        // One unfiltered fetch serves sticker + emoji kinds from
        // cache; empty result is cached too (never retry-looped).
        FlashBridge.client().select("sticker_packs", "select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        stickerPacksCache[FlashBridge.currentAccount()] = rows == null
                                ? new JSONArray() : rows;
                        stickerPacksCacheAt[FlashBridge.currentAccount()] = System.currentTimeMillis();
                        finishStickerFetch();
                        answerAllStickers(stickerPacksCache[FlashBridge.currentAccount()], emojiOnly, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        // Cache the empty answer briefly so a failing
                        // endpoint is not polled by the original
                        // loader; next panel open after TTL retries.
                        stickerPacksCache[FlashBridge.currentAccount()] = new JSONArray();
                        stickerPacksCacheAt[FlashBridge.currentAccount()] = System.currentTimeMillis()
                                - STICKER_CACHE_TTL_MS + 60_000L;
                        finishStickerFetch();
                        answerAllStickers(stickerPacksCache[FlashBridge.currentAccount()], emojiOnly, cb);
                    }
                });
    }

    private static void finishStickerFetch() {
        java.util.List<RequestDelegate> waiters;
        synchronized (FlashChats.class) {
            stickerPacksInFlight[FlashBridge.currentAccount()] = false;
            waiters = new java.util.ArrayList<>(stickerWaiters[FlashBridge.currentAccount()]);
            stickerWaiters[FlashBridge.currentAccount()].clear();
        }
        for (RequestDelegate waiter : waiters) {
            try { waiter.run(null, null); } catch (Throwable ignored) {}
        }
    }

    private static JSONObject cachedStickerPack(
            TLRPC.InputStickerSet input) {
        JSONArray rows = stickerPacksCache[FlashBridge.currentAccount()];
        if (rows == null
                || System.currentTimeMillis() - stickerPacksCacheAt[FlashBridge.currentAccount()]
                        >= STICKER_CACHE_TTL_MS) {
            return null;
        }
        String wantId = null;
        String wantName = null;
        if (input instanceof TLRPC.TL_inputStickerSetID) {
            wantId = FlashBridge.uuidForLong(
                    ((TLRPC.TL_inputStickerSetID) input).id);
        } else if (input instanceof TLRPC.TL_inputStickerSetShortName) {
            wantName = ((TLRPC.TL_inputStickerSetShortName) input).short_name;
        } else {
            return null;
        }
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            if (wantId != null && wantId.equals(row.optString("id"))) {
                return row;
            }
            if (wantName != null
                    && wantName.equals(row.optString("short_name"))) {
                return row;
            }
        }
        return null;
    }

    private static void answerStickerSet(JSONObject pack, JSONArray items,
            RequestDelegate cb) {
        TLRPC.TL_messages_stickerSet res =
                new TLRPC.TL_messages_stickerSet();
        res.set = toStickerSet(pack);
        res.set.count = items == null ? 0 : items.length();
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                TLRPC.TL_document doc = FlashFiles.document(
                        stickerItemMedia(item));
                if (doc != null) {
                    doc.id = FlashBridge.longId(item.optString("id"));
                    doc.access_hash = doc.id;
                    res.documents.add(doc);
                }
                TLRPC.TL_stickerPack stickerPack =
                        new TLRPC.TL_stickerPack();
                stickerPack.emoticon = item.optString("emoji", "");
                stickerPack.documents.add(
                        FlashBridge.longId(item.optString("id")));
                res.packs.add(stickerPack);
            }
        }
        FlashBridge.ok(cb, res);
    }

    private static TLRPC.TL_stickerSet toStickerSet(JSONObject row) {
        TLRPC.TL_stickerSet set = new TLRPC.TL_stickerSet();
        set.id = FlashBridge.longId(row.optString("id"));
        set.access_hash = set.id;
        set.title = row.optString("title", "");
        set.short_name = row.optString("short_name", "");
        set.count = row.optInt("count", 0);
        set.hash = row.optInt("hash", 1);
        set.official = row.optBoolean("is_official", false);
        String kind = row.optString("kind", "");
        set.emojis = "emoji".equals(kind) || "custom_emoji".equals(kind);
        set.installed = true;
        return set;
    }

    private static void getStickerSet(TLRPC.InputStickerSet input,
                                      RequestDelegate cb) {
        // Cached pack (by id or short_name) + cached items: opening
        // the sticker panel / a pack link must not re-query both
        // tables every time (25.5k sticker_items calls measured).
        JSONObject cachedPack = cachedStickerPack(input);
        if (cachedPack != null) {
            JSONArray items = stickerItemsCache[FlashBridge.currentAccount()].get(
                    cachedPack.optString("id"));
            if (items != null
                    && System.currentTimeMillis() - stickerItemsCacheAt[FlashBridge.currentAccount()]
                            < STICKER_CACHE_TTL_MS) {
                answerStickerSet(cachedPack, items, cb);
                return;
            }
        }
        String filter;
        if (input instanceof TLRPC.TL_inputStickerSetShortName) {
            filter = "short_name=eq." + FlashExtra.encode(
                    ((TLRPC.TL_inputStickerSetShortName) input).short_name)
                    + "&select=*";
        } else if (input instanceof TLRPC.TL_inputStickerSetID) {
            String id = FlashBridge.uuidForLong(
                    ((TLRPC.TL_inputStickerSetID) input).id);
            filter = "id=eq." + id + "&select=*";
        } else {
            TLRPC.TL_messages_stickerSet empty = new TLRPC.TL_messages_stickerSet();
            empty.set = new TLRPC.TL_stickerSet();
            empty.set.title = "";
            empty.set.short_name = "";
            FlashBridge.ok(cb, empty);
            return;
        }
        FlashBridge.client().select("sticker_packs", filter,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject pack = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        if (pack == null) {
                            FlashBridge.err(cb, 400, "STICKERSET_INVALID");
                            return;
                        }
                        JSONArray cachedItems = stickerItemsCache[FlashBridge.currentAccount()].get(
                                pack.optString("id"));
                        if (cachedItems != null
                                && System.currentTimeMillis()
                                        - stickerItemsCacheAt[FlashBridge.currentAccount()]
                                        < STICKER_CACHE_TTL_MS) {
                            answerStickerSet(pack, cachedItems, cb);
                            return;
                        }
                        FlashBridge.client().select("sticker_items",
                                "pack_id=eq." + pack.optString("id")
                                        + "&select=*&order=sort_order.asc",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray items) {
                                        stickerItemsCache[FlashBridge.currentAccount()].put(
                                                pack.optString("id"),
                                                items == null
                                                        ? new JSONArray()
                                                        : items);
                                        stickerItemsCacheAt[FlashBridge.currentAccount()] =
                                                System.currentTimeMillis();
                                        TLRPC.TL_messages_stickerSet res =
                                                new TLRPC.TL_messages_stickerSet();
                                        res.set = toStickerSet(pack);
                                        res.set.count = items.length();
                                        for (int i = 0; i < items.length(); i++) {
                                            JSONObject item = items.optJSONObject(i);
                                            if (item == null) continue;
                                            TLRPC.TL_document doc =
                                                    FlashFiles.document(
                                                            stickerItemMedia(item));
                                            if (doc != null) {
                                                // Merge: same document id
                                                // everywhere as FlashThemes
                                                // (item row id), so packs
                                                // below reference documents
                                                // actually in this response
                                                // after create/add/thumb.
                                                doc.id = FlashBridge.longId(
                                                        item.optString("id"));
                                                doc.access_hash = doc.id;
                                                res.documents.add(doc);
                                            }
                                            TLRPC.TL_stickerPack stickerPack =
                                                    new TLRPC.TL_stickerPack();
                                            stickerPack.emoticon =
                                                    item.optString("emoji", "");
                                            stickerPack.documents.add(
                                                    FlashBridge.longId(
                                                            item.optString("id")));
                                            res.packs.add(stickerPack);
                                        }
                                        FlashBridge.ok(cb, res);
                                    }
                                    @Override public void onError(int code, String msg) {
                                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void installStickerSet(TLRPC.InputStickerSet input, boolean install,
                                          RequestDelegate cb) {
        stickerSetUuid(input, packId -> {
        if (packId == null) {
            FlashBridge.ok(cb, new TLRPC.TL_messages_stickerSetInstallResultSuccess());
            return;
        }
        String me = FlashBridge.client().getUserId();
        if (install) {
            try {
                JSONObject row = new JSONObject()
                        .put("user_id", me).put("pack_id", packId);
                FlashBridge.client().upsert("installed_sticker_packs",
                        "user_id,pack_id", row,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                invalidateStickerCache();
                                FlashBridge.ok(cb,
                                        new TLRPC.TL_messages_stickerSetInstallResultSuccess());
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        } else {
            FlashBridge.client().delete("installed_sticker_packs",
                    "user_id=eq." + me + "&pack_id=eq." + packId,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            invalidateStickerCache();
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        }
        });
    }

    private static JSONObject stickerItemMedia(JSONObject item) {
        if (item == null) return null;
        JSONObject media = item.optJSONObject("media");
        if (media != null && !media.optString("path", "").isEmpty()) return media;
        String path = item.optString("path", "");
        if (path.isEmpty()) return null;
        boolean customEmoji = item.optBoolean("is_custom_emoji", false);
        media = FlashFiles.mediaJson(
                item.optString("bucket", "media"), path,
                item.optString("mime_type", "application/x-tgsticker"),
                item.optInt("width", 512), item.optInt("height", 512), 0,
                item.optLong("size_bytes", 0), "",
                customEmoji ? "custom_emoji" : "sticker");
        try {
            media.put("emoji", item.optString("emoji", ""));
            media.put("stickerset_id", FlashBridge.longId(
                    item.optString("pack_id", "")));
            media.put("free", item.optBoolean("is_free", true));
            media.put("text_color",
                    item.optBoolean("text_color", false));
        } catch (Exception ignored) {}
        return media;
    }

    private interface PackCallback { void onPack(String packId); }

    private static void stickerSetUuid(TLRPC.InputStickerSet input,
                                       PackCallback callback) {
        if (input instanceof TLRPC.TL_inputStickerSetID) {
            callback.onPack(FlashBridge.uuidForLong(
                    ((TLRPC.TL_inputStickerSetID) input).id));
            return;
        }
        if (input instanceof TLRPC.TL_inputStickerSetShortName) {
            String name = ((TLRPC.TL_inputStickerSetShortName) input).short_name;
            FlashBridge.client().select("sticker_packs",
                    "short_name=eq." + FlashExtra.encode(name == null ? "" : name)
                            + "&select=id",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            callback.onPack(row == null ? null
                                    : row.optString("id", null));
                        }
                        @Override public void onError(int code, String msg) {
                            callback.onPack(null);
                        }
                    });
            return;
        }
        callback.onPack(null);
    }

    private static void createStickerSet(
            TLRPC.TL_stickers_createStickerSet req, RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        String shortName = req.short_name == null ? ""
                : req.short_name.trim().toLowerCase();
        if (me == null || shortName.isEmpty()
                || req.stickers == null || req.stickers.isEmpty()) {
            FlashBridge.err(cb, 400, "STICKERSET_INVALID");
            return;
        }
        try {
            JSONObject pack = new JSONObject()
                    .put("slug", shortName)
                    .put("short_name", shortName)
                    .put("title", req.title == null ? "" : req.title)
                    .put("owner_id", me)
                    .put("kind", req.emojis ? "custom_emoji"
                            : req.masks ? "masks" : "stickers")
                    .put("is_active", true);
            FlashBridge.client().insert("sticker_packs", pack,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject created = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (created == null) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                                return;
                            }
                            String packId = created.optString("id");
                            insertStickerItems(packId, req.stickers, req.emojis,
                                    0, () -> {
                                        // Creator gets it installed, like
                                        // the original flow.
                                        try {
                                            JSONObject installed = new JSONObject()
                                                    .put("user_id", me)
                                                    .put("pack_id", packId);
                                            FlashBridge.client().upsert(
                                                    "installed_sticker_packs",
                                                    "user_id,pack_id", installed,
                                                    new FlashSupabaseClient.Callback<JSONArray>() {
                                                        @Override public void onSuccess(JSONArray r) {
                                                            invalidateStickerCache();
                                                            getStickerSetById(packId, cb);
                                                        }
                                                        @Override public void onError(int c, String m) {
                                                            invalidateStickerCache();
                                                            getStickerSetById(packId, cb);
                                                        }
                                                    });
                                        } catch (Exception e) {
                                            getStickerSetById(packId, cb);
                                        }
                                    });
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400, "STICKERSET_INVALID");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void getStickerSetById(String packId, RequestDelegate cb) {
        TLRPC.TL_inputStickerSetID input = new TLRPC.TL_inputStickerSetID();
        input.id = FlashBridge.longId(packId);
        input.access_hash = input.id;
        getStickerSet(input, cb);
    }

    private static void insertStickerItems(
            String packId, ArrayList<TLRPC.TL_inputStickerSetItem> items,
            boolean customEmoji, int index, Runnable done) {
        if (index >= items.size()) {
            done.run();
            return;
        }
        insertStickerItem(packId, items.get(index), customEmoji, index,
                () -> insertStickerItems(packId, items, customEmoji,
                        index + 1, done));
    }

    private static void insertStickerItem(String packId,
                                          TLRPC.TL_inputStickerSetItem item,
                                          boolean customEmoji, int sortOrder,
                                          Runnable done) {
        if (item == null || item.document == null) {
            done.run();
            return;
        }
        String[] ref = FlashFiles.parseReference(item.document.file_reference);
        if (ref == null) {
            done.run();
            return;
        }
        try {
            JSONObject row = new JSONObject()
                    .put("pack_id", packId)
                    .put("document_id", String.valueOf(item.document.id))
                    .put("emoji", item.emoji == null ? "" : item.emoji)
                    .put("bucket", ref[0])
                    .put("path", ref[1])
                    .put("mime_type", ref[2])
                    .put("size_bytes", parseLongSafe(ref[3]))
                    .put("width", parseIntSafe(ref[4], 512))
                    .put("height", parseIntSafe(ref[5], 512))
                    .put("is_custom_emoji", customEmoji)
                    .put("is_animated",
                            ref[2].contains("tgsticker"))
                    .put("is_video", ref[2].startsWith("video/"))
                    .put("sort_order", sortOrder);
            FlashBridge.client().upsert("sticker_items",
                    "pack_id,document_id", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            done.run();
                        }
                        @Override public void onError(int code, String msg) {
                            done.run();
                        }
                    });
        } catch (Exception e) {
            done.run();
        }
    }

    private static int parseIntSafe(String value, int fallback) {
        try { return Integer.parseInt(value); } catch (Exception e) {
            return fallback;
        }
    }

    private static long parseLongSafe(String value) {
        try { return Long.parseLong(value); } catch (Exception e) { return 0; }
    }

    private static void deleteStickerItem(TLRPC.InputDocument document,
                                          RequestDelegate cb) {
        if (document == null) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return;
        }
        String itemUuid = FlashBridge.uuidForLong(document.id);
        FlashBridge.client().delete("sticker_items",
                itemUuid != null ? "id=eq." + itemUuid
                        : "document_id=eq." + document.id,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        invalidateStickerCache();
                        FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 403, "STICKERSET_INVALID");
                    }
                });
    }

    private static void moveStickerItem(TLRPC.InputDocument document,
                                        int position, RequestDelegate cb) {
        if (document == null) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return;
        }
        try {
            JSONObject patch = new JSONObject().put("sort_order", position);
            String itemUuid = FlashBridge.uuidForLong(document.id);
            FlashBridge.client().update("sticker_items",
                    itemUuid != null ? "id=eq." + itemUuid
                            : "document_id=eq." + document.id, patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            invalidateStickerCache();
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403, "STICKERSET_INVALID");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void customEmojiDocuments(ArrayList<Long> documentIds,
                                             RequestDelegate cb) {
        org.telegram.tgnet.Vector<TLRPC.Document> result =
                new org.telegram.tgnet.Vector<>(TLRPC.Document::TLdeserialize);
        if (documentIds == null || documentIds.isEmpty()) {
            FlashBridge.ok(cb, result);
            return;
        }
        ArrayList<String> ids = new ArrayList<>();
        for (Long id : documentIds) {
            String uuid = FlashBridge.uuidForLong(id);
            if (uuid == null && id != null
                    && id == FlashBridge.officialIconId()) {
                uuid = FlashBridge.OFFICIAL_ICON_UUID;
            }
            if (uuid != null) ids.add(uuid);
        }
        if (ids.isEmpty()) {
            FlashBridge.ok(cb, result);
            return;
        }
        FlashBridge.client().select("sticker_items",
                "id=in.(" + String.join(",", ids) + ")&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            TLRPC.TL_document doc = FlashFiles.document(
                                    stickerItemMedia(row));
                            if (doc != null) {
                                doc.id = FlashBridge.longId(
                                        row.optString("id"));
                                doc.access_hash = doc.id;
                                result.objects.add(doc);
                            }
                        }
                        FlashBridge.ok(cb, result);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, result);
                    }
                });
    }


    // ---------- saved (profile) music ----------

    /** Original profile-music list (Music tab top section + profile).
     *  Backed by saved_music (v66); the RPC enforces the owner's
     *  saved_music privacy for other viewers. */
    private static void getSavedMusic(TLRPC.TL_getSavedMusic req,
                                      RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        String owner = req.id == null
                || req.id instanceof TLRPC.TL_inputUserSelf
                ? me : FlashBridge.uuidForLong(req.id.user_id);
        if (owner == null) {
            TLRPC.TL_savedMusic empty = new TLRPC.TL_savedMusic();
            FlashBridge.ok(cb, empty);
            return;
        }
        int limit = req.limit > 0 ? Math.min(req.limit, 100) : 30;
        int offset = Math.max(0, req.offset);
        try {
            JSONObject args = new JSONObject()
                    .put("p_owner", owner)
                    .put("p_offset", offset)
                    .put("p_limit", limit);
            FlashBridge.client().rpc("flash_saved_music", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            TLRPC.TL_savedMusic res =
                                    new TLRPC.TL_savedMusic();
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row == null) continue;
                                res.count = row.optInt("total", res.count);
                                JSONObject media =
                                        row.optJSONObject("media");
                                if (media == null) continue;
                                TLRPC.TL_document document =
                                        FlashFiles.document(media);
                                if (document != null) {
                                    res.documents.add(document);
                                }
                            }
                            if (res.count < res.documents.size()) {
                                res.count = res.documents.size();
                            }
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            // Pre-v66 server: empty list, never an
                            // error banner over the Music tab.
                            FlashBridge.ok(cb, new TLRPC.TL_savedMusic());
                        }
                    });
        } catch (Exception e) {
            FlashBridge.ok(cb, new TLRPC.TL_savedMusic());
        }
    }

    /** Save / unsave / reorder profile music (original long-press
     *  and drag actions). The media snapshot is resolved from the
     *  message that carries this file, so title/performer/cover
     *  survive on every account. */
    private static void notifyProfileMusic() {
        try {
            org.telegram.messenger.NotificationCenter.getInstance(
                    FlashBridge.currentAccount())
                    .postNotificationName(org.telegram.messenger
                            .NotificationCenter.profileMusicUpdated);
        } catch (Throwable ignored) {}
    }

    private static void saveMusic(TLRPC.TL_account_saveMusic req,
                                  RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        String[] ref = req.id == null ? null
                : FlashFiles.parseReference(req.id.file_reference);
        if (me == null || ref == null) {
            FlashBridge.err(cb, 400, "MEDIA_INVALID");
            return;
        }
        String bucket = ref[0];
        String path = ref[1];
        String key = bucket + "/" + path;
        if (req.unsave) {
            FlashBridge.client().delete("saved_music",
                    "owner_id=eq." + me + "&document_key=eq."
                            + FlashExtra.encode(key),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            notifyProfileMusic();
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
            return;
        }
        // Reorder: after_id set -> place right after that track.
        String[] afterRef = req.after_id == null ? null
                : FlashFiles.parseReference(req.after_id.file_reference);
        String afterKey = afterRef == null ? null
                : afterRef[0] + "/" + afterRef[1];
        FlashBridge.client().select("messages",
                "media->>path=eq." + FlashExtra.encode(path)
                        + "&select=media&limit=1",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject media = rows.length() > 0
                                && rows.optJSONObject(0) != null
                                ? rows.optJSONObject(0)
                                        .optJSONObject("media")
                                : null;
                        if (media == null) {
                            long size = 0;
                            long durationMs = 0;
                            try {
                                size = Long.parseLong(ref[3]);
                                durationMs = Long.parseLong(ref[6]);
                            } catch (Exception ignored) {}
                            media = FlashFiles.mediaJson(bucket, path,
                                    ref[2], 0, 0, durationMs, size,
                                    ref[7], "audio");
                        }
                        upsertSavedMusic(me, key, media, afterKey, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        JSONObject media = FlashFiles.mediaJson(bucket,
                                path, ref[2], 0, 0, 0, 0, ref[7],
                                "audio");
                        upsertSavedMusic(me, key, media, afterKey, cb);
                    }
                });
    }

    private static void upsertSavedMusic(String me, String key,
                                         JSONObject media, String afterKey,
                                         RequestDelegate cb) {
        Runnable write = () -> {
            try {
                JSONObject row = new JSONObject()
                        .put("owner_id", me)
                        .put("document_key", key)
                        .put("media", media)
                        .put("position", System.currentTimeMillis());
                FlashBridge.client().upsert("saved_music",
                        "owner_id,document_key", row,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray r) {
                                notifyProfileMusic();
                                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            }
                            @Override public void onError(int c, String m) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        };
        if (afterKey == null) {
            write.run();
            return;
        }
        // Position just below the after track (list is newest-first
        // by position desc; a fresh save lands on top).
        FlashBridge.client().select("saved_music",
                "owner_id=eq." + me + "&document_key=eq."
                        + FlashExtra.encode(afterKey)
                        + "&select=position&limit=1",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        double position = rows.length() > 0
                                && rows.optJSONObject(0) != null
                                ? rows.optJSONObject(0)
                                        .optDouble("position", 0) - 0.5
                                : System.currentTimeMillis();
                        try {
                            JSONObject row = new JSONObject()
                                    .put("owner_id", me)
                                    .put("document_key", key)
                                    .put("media", media)
                                    .put("position", position);
                            FlashBridge.client().upsert("saved_music",
                                    "owner_id,document_key", row,
                                    new FlashSupabaseClient
                                            .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray r) {
                                            notifyProfileMusic();
                                            FlashBridge.ok(cb,
                                                    new TLRPC.TL_boolTrue());
                                        }
                                        @Override public void onError(
                                                int c, String m) {
                                            FlashBridge.err(cb, 500,
                                                    "FLASH_ERROR");
                                        }
                                    });
                        } catch (Exception e) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        write.run();
                    }
                });
    }
}













