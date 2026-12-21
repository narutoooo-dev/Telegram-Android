package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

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
                    req.offset, req.limit, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getCommonChats) {
            FlashBridge.ok(cb, new TLRPC.TL_messages_chats());
            return true;
        }
        if (request instanceof TLRPC.TL_channels_joinChannel) {
            TLRPC.InputChannel channel =
                    ((TLRPC.TL_channels_joinChannel) request).channel;
            joinChannel(channel == null ? null
                    : FlashBridge.uuidForLong(channel.channel_id), cb);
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
                FlashBridge.ok(cb, new TLRPC.TL_messages_invitedUsers());
                return true;
            }
            final int[] remaining = {req.users.size()};
            for (TLRPC.InputUser user : req.users) {
                addMemberRow(chatId, user, () -> {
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
                    editChat(chatId, patch("about", req.about), cb, true));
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
                        new JSONObject().put("slowmode_seconds", req.seconds),
                        cb, true);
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
                        new JSONObject().put("join_to_send", req.enabled), cb, true);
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
                        new JSONObject().put("join_request", req.enabled), cb, true);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLRPC.TL_messages_toggleNoForwards) {
            TLRPC.TL_messages_toggleNoForwards req =
                    (TLRPC.TL_messages_toggleNoForwards) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) -> {
                try {
                    editChat(chatId,
                            new JSONObject().put("noforwards", req.enabled), cb, true);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_deleteHistory) {
            TLRPC.TL_messages_deleteHistory req =
                    (TLRPC.TL_messages_deleteHistory) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    deleteHistory(chatId, cb));
            return true;
        }
        if (request instanceof TLRPC.TL_channels_deleteHistory) {
            TLRPC.TL_channels_deleteHistory req =
                    (TLRPC.TL_channels_deleteHistory) request;
            deleteHistory(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id), cb);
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
        if (request instanceof TLRPC.TL_messages_exportChatInvite) {
            TLRPC.TL_messages_exportChatInvite req =
                    (TLRPC.TL_messages_exportChatInvite) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    exportInvite(chatId, cb));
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
        if (request instanceof TLRPC.TL_messages_getPinnedDialogs) {
            FlashBridge.loadDialogs((response, error) -> {
                TLRPC.TL_messages_peerDialogs peerDialogs =
                        new TLRPC.TL_messages_peerDialogs();
                if (response instanceof TLRPC.TL_messages_dialogs) {
                    TLRPC.TL_messages_dialogs res =
                            (TLRPC.TL_messages_dialogs) response;
                    peerDialogs.dialogs.addAll(res.dialogs);
                    peerDialogs.messages.addAll(res.messages);
                    peerDialogs.chats.addAll(res.chats);
                    peerDialogs.users.addAll(res.users);
                }
                FlashBridge.ok(cb, peerDialogs);
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_reorderPinnedDialogs) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_saveDraft) {
            TLRPC.TL_messages_saveDraft req = (TLRPC.TL_messages_saveDraft) request;
            saveDraft(req.peer, req.message, cb);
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
        if (request instanceof TLRPC.TL_messages_sendMedia) {
            TLRPC.TL_messages_sendMedia req = (TLRPC.TL_messages_sendMedia) request;
            sendMedia(req.peer, req.media, req.message, req.reply_to, req.entities,
                    req.silent, req.schedule_date, null, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
            TLRPC.TL_messages_sendMultiMedia req =
                    (TLRPC.TL_messages_sendMultiMedia) request;
            String grouped = UUID.randomUUID().toString();
            if (req.multi_media == null || req.multi_media.isEmpty()) {
                FlashBridge.err(cb, 400, "MEDIA_EMPTY");
                return true;
            }
            final int[] remaining = {req.multi_media.size()};
            final TLRPC.TL_updates[] last = {null};
            for (TLRPC.TL_inputSingleMedia single : req.multi_media) {
                sendMedia(req.peer, single.media, single.message, req.reply_to,
                        single.entities, req.silent, req.schedule_date, grouped,
                        (response, error) -> {
                            if (response instanceof TLRPC.TL_updates) {
                                last[0] = (TLRPC.TL_updates) response;
                            }
                            if (--remaining[0] == 0) {
                                FlashBridge.ok(cb, last[0] == null
                                        ? new TLRPC.TL_updates() : last[0]);
                            }
                        });
            }
            return true;
        }
        if (request instanceof TLRPC.TL_messages_uploadMedia) {
            TLRPC.TL_messages_uploadMedia req = (TLRPC.TL_messages_uploadMedia) request;
            FlashBridge.uploadInputMedia(req.media, "media",
                    FlashBridge.client().getUserId(), (media, kind) -> {
                        if (media == null) {
                            FlashBridge.err(cb, 400, "MEDIA_INVALID");
                        } else {
                            FlashBridge.ok(cb, FlashFiles.messageMedia(media, kind));
                        }
                    });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_search) {
            TLRPC.TL_messages_search req = (TLRPC.TL_messages_search) request;
            searchMessages(req.peer, req.q, req.limit, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_searchGlobal) {
            TLRPC.TL_messages_searchGlobal req =
                    (TLRPC.TL_messages_searchGlobal) request;
            searchMessages(null, req.q, req.limit, cb);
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
        if (request instanceof TLRPC.TL_contacts_getContacts) {
            getContacts(cb);
            return true;
        }
        if (request instanceof TLRPC.TL_contacts_addContact) {
            TLRPC.TL_contacts_addContact req = (TLRPC.TL_contacts_addContact) request;
            addContact(req.id, req.first_name, req.last_name, req.phone, cb);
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
        if (request instanceof TLRPC.TL_contacts_importContacts) {
            TLRPC.TL_contacts_importContacts req =
                    (TLRPC.TL_contacts_importContacts) request;
            importContacts(req.contacts, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getAvailableReactions) {
            availableReactions(cb);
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
        if (request instanceof TLRPC.TL_messages_getCustomEmojiDocuments) {
            TLRPC.TL_messages_getCustomEmojiDocuments req =
                    (TLRPC.TL_messages_getCustomEmojiDocuments) request;
            customEmojiDocuments(req.document_id, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getEmojiKeywords
                || request instanceof TLRPC.TL_messages_getEmojiKeywordsDifference) {
            TLRPC.TL_emojiKeywordsDifference res =
                    new TLRPC.TL_emojiKeywordsDifference();
            res.lang_code = "";
            res.from_version = 0;
            res.version = 0;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getEmojiGroups
                || request instanceof TLRPC.TL_messages_getEmojiStatusGroups
                || request instanceof TLRPC.TL_messages_getEmojiProfilePhotoGroups) {
            TLRPC.TL_messages_emojiGroups res = new TLRPC.TL_messages_emojiGroups();
            res.hash = 1;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof org.telegram.tgnet.tl.TL_account.getDefaultEmojiStatuses
                || request instanceof org.telegram.tgnet.tl.TL_account.getDefaultProfilePhotoEmojis
                || request instanceof org.telegram.tgnet.tl.TL_account.getDefaultGroupPhotoEmojis) {
            org.telegram.tgnet.tl.TL_account.TL_emojiStatuses statuses =
                    new org.telegram.tgnet.tl.TL_account.TL_emojiStatuses();
            statuses.hash = 1;
            FlashBridge.ok(cb, statuses);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getDefaultHistoryTTL) {
            TLRPC.TL_defaultHistoryTTL res = new TLRPC.TL_defaultHistoryTTL();
            res.period = 0;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_setDefaultHistoryTTL) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_report) {
            TLRPC.TL_messages_report req = (TLRPC.TL_messages_report) request;
            report(req.peer, req.id, "", req.message, cb);
            return true;
        }
        if (request instanceof org.telegram.tgnet.tl.TL_account.reportPeer) {
            org.telegram.tgnet.tl.TL_account.reportPeer req =
                    (org.telegram.tgnet.tl.TL_account.reportPeer) request;
            report(req.peer, null, String.valueOf(req.reason), req.message, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getPeerDialogs) {
            FlashBridge.loadDialogs((response, error) -> {
                TLRPC.TL_messages_peerDialogs peerDialogs =
                        new TLRPC.TL_messages_peerDialogs();
                if (response instanceof TLRPC.TL_messages_dialogs) {
                    TLRPC.TL_messages_dialogs res =
                            (TLRPC.TL_messages_dialogs) response;
                    peerDialogs.dialogs.addAll(res.dialogs);
                    peerDialogs.messages.addAll(res.messages);
                    peerDialogs.chats.addAll(res.chats);
                    peerDialogs.users.addAll(res.users);
                }
                FlashBridge.ok(cb, peerDialogs);
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getPeerSettings) {
            TLRPC.TL_peerSettings res = new TLRPC.TL_peerSettings();
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_readDiscussion
                || request instanceof TLRPC.TL_messages_readMentions
                || request instanceof TLRPC.TL_messages_readReactions) {
            FlashBridge.ok(cb, new TLRPC.TL_messages_affectedHistory());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getUnreadMentions
                || request instanceof TLRPC.TL_messages_getUnreadReactions) {
            FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getScheduledHistory
                || request instanceof TLRPC.TL_messages_getScheduledMessages) {
            FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getSavedHistory
                || request instanceof TLRPC.TL_messages_getSavedDialogs
                || request instanceof TLRPC.TL_messages_getPinnedSavedDialogs) {
            if (request instanceof TLRPC.TL_messages_getSavedHistory) {
                FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
            } else {
                FlashBridge.ok(cb, new TLRPC.TL_messages_savedDialogs());
            }
            return true;
        }
        return false;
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
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        FlashBridge.client().select("chats", "id=eq." + chatId + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        if (chat == null) {
                            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
                            return;
                        }
                        FlashBridge.client().select("chat_members",
                                "chat_id=eq." + chatId + "&select=*",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray members) {
                                        buildFullChat(chat, members, channel, cb);
                                    }
                                    @Override public void onError(int code, String msg) {
                                        buildFullChat(chat, new JSONArray(), channel, cb);
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void buildFullChat(JSONObject chat, JSONArray members,
                                      boolean channel, RequestDelegate cb) {
        ArrayList<String> memberIds = new ArrayList<>();
        int admins = 0;
        for (int i = 0; i < members.length(); i++) {
            JSONObject member = members.optJSONObject(i);
            if (member == null) continue;
            memberIds.add(member.optString("user_id"));
            String role = member.optString("role", "member");
            if ("owner".equals(role) || "admin".equals(role)) admins++;
        }
        final int adminCount = admins;
        FlashBridge.loadProfiles(memberIds, users -> {
            TLRPC.TL_messages_chatFull res = new TLRPC.TL_messages_chatFull();
            TLRPC.ChatFull full = channel
                    ? new TLRPC.TL_channelFull() : new TLRPC.TL_chatFull();
            full.id = FlashBridge.longId(chat.optString("id"));
            full.about = chat.optString("about", "");
            full.participants_count = members.length();
            full.admins_count = adminCount;
            full.can_view_participants = true;
            full.can_set_username = true;
            full.can_delete_channel = true;
            full.notify_settings = new TLRPC.TL_peerNotifySettings();
            full.ttl_period = chat.optInt("ttl_period", 0);
            full.slowmode_seconds = chat.optInt("slow_mode_seconds",
                    chat.optInt("slowmode_seconds", 0));
            if (full.about == null || "null".equals(full.about)) {
                // Server column is description; about is only a fallback.
                String description = chat.optString("description", "");
                full.about = description == null
                        || "null".equals(description) ? "" : description;
            }
            String avatar = chat.optString("avatar_url", null);
            if (avatar != null && !avatar.isEmpty() && !"null".equals(avatar)) {
                full.chat_photo = FlashFiles.photo(FlashFiles.mediaJson(
                        "avatars", FlashFiles.avatarPath(avatar), "image/jpeg",
                        640, 640, 0, 0, "avatar.jpg", "photo"));
            }
            if (channel) {
                // TL_channelFull: chat_photo and notify_settings serialize
                // UNCONDITIONALLY - a null chat_photo (no avatar, the
                // common case) NPE'd in MessagesStorage.updateChatInfo
                // when entering a channel/megagroup. Never leave it null.
                if (full.chat_photo == null) {
                    full.chat_photo = new TLRPC.TL_photoEmpty();
                }
                full.flags |= 1;          // participants_count
                full.flags |= 1 << 1;     // admins_count
                if (full.slowmode_seconds > 0) full.flags |= 1 << 17;
                if (full.ttl_period > 0) full.flags |= 1 << 24;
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
            for (int i = 0; i < members.length(); i++) {
                JSONObject member = members.optJSONObject(i);
                if (member == null) continue;
                String role = member.optString("role", "member");
                TLRPC.ChatParticipant participant;
                if ("owner".equals(role)) {
                    TLRPC.TL_chatParticipantCreator creator =
                            new TLRPC.TL_chatParticipantCreator();
                    creator.user_id = FlashBridge.longId(member.optString("user_id"));
                    creator.rank = member.optString("custom_title", "");
                    participant = creator;
                } else if ("admin".equals(role)) {
                    TLRPC.TL_chatParticipantAdmin admin =
                            new TLRPC.TL_chatParticipantAdmin();
                    admin.user_id = FlashBridge.longId(member.optString("user_id"));
                    admin.inviter_id = admin.user_id;
                    admin.date = (int) FlashBridge.epochSeconds(
                            member.optString("joined_at", null));
                    admin.rank = member.optString("custom_title", "");
                    participant = admin;
                } else {
                    TLRPC.TL_chatParticipant normal = new TLRPC.TL_chatParticipant();
                    normal.user_id = FlashBridge.longId(member.optString("user_id"));
                    normal.inviter_id = normal.user_id;
                    normal.date = (int) FlashBridge.epochSeconds(
                            member.optString("joined_at", null));
                    participant = normal;
                }
                participants.participants.add(participant);
            }
            // TL_channelFull has no participants field on the wire;
            // original channel code reads participants_count and loads
            // members via channels.getParticipants. Keep the basic-group
            // participant list only for TL_chatFull.
            if (!channel) {
                full.participants = participants;
            }
            res.full_chat = full;
            res.chats.add(FlashBridge.toChat(chat, members.length()));
            res.users.addAll(users);
            FlashBridge.ok(cb, res);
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

    private static void getParticipants(String chatId, int offset, int limit,
                                        RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        FlashBridge.client().select("chat_members",
                "chat_id=eq." + chatId + "&select=*&order=joined_at.asc",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray members) {
                        ArrayList<String> ids = new ArrayList<>();
                        for (int i = 0; i < members.length(); i++) {
                            JSONObject member = members.optJSONObject(i);
                            if (member != null) ids.add(member.optString("user_id"));
                        }
                        FlashBridge.loadProfiles(ids, users -> {
                            TLRPC.TL_channels_channelParticipants res =
                                    new TLRPC.TL_channels_channelParticipants();
                            res.count = members.length();
                            int from = Math.max(0, offset);
                            int to = limit > 0
                                    ? Math.min(members.length(), from + limit)
                                    : members.length();
                            for (int i = from; i < to; i++) {
                                JSONObject member = members.optJSONObject(i);
                                if (member == null) continue;
                                String role = member.optString("role", "member");
                                TLRPC.ChannelParticipant participant;
                                if ("owner".equals(role)) {
                                    TLRPC.TL_channelParticipantCreator creator =
                                            new TLRPC.TL_channelParticipantCreator();
                                    creator.user_id = FlashBridge.longId(
                                            member.optString("user_id"));
                                    creator.peer = peerUser(creator.user_id);
                                    creator.admin_rights =
                                            FlashBridge.adminRights(true);
                                    creator.rank = member.optString("custom_title", "");
                                    participant = creator;
                                } else if ("admin".equals(role)) {
                                    TLRPC.TL_channelParticipantAdmin admin =
                                            new TLRPC.TL_channelParticipantAdmin();
                                    admin.user_id = FlashBridge.longId(
                                            member.optString("user_id"));
                                    admin.peer = peerUser(admin.user_id);
                                    admin.promoted_by = admin.user_id;
                                    admin.date = (int) FlashBridge.epochSeconds(
                                            member.optString("joined_at", null));
                                    admin.admin_rights =
                                            FlashBridge.adminRights(false);
                                    admin.rank = member.optString("custom_title", "");
                                    participant = admin;
                                } else if ("banned".equals(role)) {
                                    TLRPC.TL_channelParticipantBanned banned =
                                            new TLRPC.TL_channelParticipantBanned();
                                    TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
                                    peer.user_id = FlashBridge.longId(
                                            member.optString("user_id"));
                                    banned.peer = peer;
                                    banned.kicked_by = peer.user_id;
                                    banned.date = (int) FlashBridge.epochSeconds(
                                            member.optString("joined_at", null));
                                    banned.banned_rights =
                                            FlashBridge.bannedRights(true);
                                    participant = banned;
                                } else {
                                    TLRPC.TL_channelParticipant normal =
                                            new TLRPC.TL_channelParticipant();
                                    normal.user_id = FlashBridge.longId(
                                            member.optString("user_id"));
                                    normal.peer = peerUser(normal.user_id);
                                    normal.date = (int) FlashBridge.epochSeconds(
                                            member.optString("joined_at", null));
                                    participant = normal;
                                }
                                res.participants.add(participant);
                            }
                            res.users.addAll(users);
                            FlashBridge.ok(cb, res);
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    // ---------- membership ----------

    private static void joinChannel(String chatId, RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        try {
            JSONObject row = new JSONObject()
                    .put("chat_id", chatId)
                    .put("user_id", FlashBridge.client().getUserId())
                    .put("role", "member");
            FlashBridge.client().upsert("chat_members", "chat_id,user_id", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.loadChats(single(chatId), chats -> {
                                TLRPC.TL_updates res = new TLRPC.TL_updates();
                                res.chats.addAll(chats);
                                FlashBridge.ok(cb, res);
                                FlashBridge.loadDialogs(null);
                            });
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403, "CHANNEL_PRIVATE");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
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
        addMemberRow(chatId, user, () -> {
            TLRPC.TL_messages_invitedUsers res = new TLRPC.TL_messages_invitedUsers();
            res.updates = new TLRPC.TL_updates();
            FlashBridge.ok(cb, res);
            FlashBridge.loadDialogs(null);
        });
    }

    private static void addMemberRow(String chatId, TLRPC.InputUser user, Runnable done) {
        String userId = user instanceof TLRPC.TL_inputUserSelf
                ? FlashBridge.client().getUserId()
                : FlashBridge.uuidForLong(user.user_id);
        if (chatId == null || userId == null) { done.run(); return; }
        try {
            JSONObject row = new JSONObject()
                    .put("chat_id", chatId)
                    .put("user_id", userId)
                    .put("role", "member");
            FlashBridge.client().upsert("chat_members", "chat_id,user_id", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) { done.run(); }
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
    }

    private static void editAdmin(String chatId, TLRPC.InputUser user,
                                  TLRPC.TL_chatAdminRights rights, String rank,
                                  RequestDelegate cb) {
        String userId = user instanceof TLRPC.TL_inputUserSelf
                ? FlashBridge.client().getUserId()
                : FlashBridge.uuidForLong(user.user_id);
        boolean promote = rights != null && (rights.change_info || rights.post_messages
                || rights.edit_messages || rights.delete_messages
                || rights.ban_users || rights.invite_users || rights.pin_messages
                || rights.add_admins || rights.manage_call || rights.other);
        try {
            JSONObject patch = new JSONObject()
                    .put("role", promote ? "admin" : "member")
                    .put("custom_title", rank == null ? "" : rank);
            FlashBridge.client().update("chat_members",
                    "chat_id=eq." + chatId + "&user_id=eq." + userId, patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLRPC.TL_updates());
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

    private static void editBanned(String chatId, TLRPC.InputPeer participant,
                                   TLRPC.TL_chatBannedRights rights,
                                   RequestDelegate cb) {
        FlashBridge.peerIds(participant, (authorId, peerChatId, peer) -> {
            boolean banned = rights != null && rights.view_messages;
            try {
                JSONObject patch = new JSONObject()
                        .put("role", banned ? "banned" : "member");
                FlashBridge.client().update("chat_members",
                        "chat_id=eq." + chatId + "&user_id=eq." + authorId, patch,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.ok(cb, new TLRPC.TL_updates());
                                FlashBridge.loadDialogs(null);
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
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
        FlashBridge.client().update("chats", "id=eq." + chatId, patch,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        if (boolResult) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        } else {
                            JSONObject chat = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            TLRPC.TL_updates res = new TLRPC.TL_updates();
                            if (chat != null) res.chats.add(FlashBridge.toChat(chat, 0));
                            FlashBridge.ok(cb, res);
                        }
                        FlashBridge.loadDialogs(null);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
                    }
                });
    }

    private static void editChatPhoto(String chatId, TLRPC.InputChatPhoto photo,
                                      RequestDelegate cb) {
        if (chatId == null || !(photo instanceof TLRPC.TL_inputChatUploadedPhoto)
                || ((TLRPC.TL_inputChatUploadedPhoto) photo).file == null) {
            FlashBridge.err(cb, 400, "PHOTO_INVALID");
            return;
        }
        TLRPC.InputFile photoFile = ((TLRPC.TL_inputChatUploadedPhoto) photo).file;
        byte[] bytes = FlashFiles.assemble(photoFile);
        if (bytes == null) {
            FlashBridge.err(cb, 400, "PHOTO_INVALID");
            return;
        }
        String mime = FlashFiles.mime(photoFile.name, "image/jpeg");
        String path = FlashFiles.newPath(chatId, photoFile.name, mime);
        FlashFiles.upload("avatars", path, bytes, mime, () -> {
            FlashFiles.forget(photoFile);
            editChat(chatId, patch("avatar_url", path), cb);
        }, () -> FlashBridge.err(cb, 500, "FLASH_ERROR"));
    }

    private static void deleteHistory(String chatId, RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        FlashBridge.client().delete("messages", "chat_id=eq." + chatId,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLRPC.TL_messages_affectedHistory res =
                                new TLRPC.TL_messages_affectedHistory();
                        res.pts = 1;
                        res.pts_count = 0;
                        res.offset = 0;
                        FlashBridge.ok(cb, res);
                        FlashBridge.loadDialogs(null);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
                    }
                });
    }

    private static void exportInvite(String chatId, RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        FlashBridge.client().select("chats",
                "id=eq." + chatId + "&select=invite_link_token,username",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        String token = chat == null ? null
                                : chat.optString("invite_link_token", null);
                        if (token == null || token.isEmpty() || "null".equals(token)) {
                            token = UUID.randomUUID().toString().replace("-", "");
                            final String newToken = token;
                            FlashBridge.client().update("chats", "id=eq." + chatId,
                                    patch("invite_link_token", newToken),
                                    new FlashSupabaseClient.Callback<JSONArray>() {
                                        @Override public void onSuccess(JSONArray r) {
                                            inviteResult(newToken, cb);
                                        }
                                        @Override public void onError(int c, String m) {
                                            inviteResult(newToken, cb);
                                        }
                                    });
                        } else {
                            inviteResult(token, cb);
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void inviteResult(String token, RequestDelegate cb) {
        TLRPC.TL_chatInviteExported res = new TLRPC.TL_chatInviteExported();
        res.link = FlashBridge.profileLinkBase() + "+" + token;
        res.admin_id = FlashBridge.longId(FlashBridge.client().getUserId());
        res.date = (int) (System.currentTimeMillis() / 1000);
        FlashBridge.ok(cb, res);
    }

    private static void importInvite(String hash, RequestDelegate cb) {
        String token = hash == null ? "" : hash.replace("+", "");
        FlashBridge.client().select("chats",
                "invite_link_token=eq." + FlashExtra.encode(token) + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        if (chat == null) {
                            FlashBridge.err(cb, 400, "INVITE_HASH_INVALID");
                            return;
                        }
                        joinChannel(chat.optString("id"), cb);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 400, "INVITE_HASH_INVALID");
                    }
                });
    }

    private static void checkInvite(String hash, RequestDelegate cb) {
        String token = hash == null ? "" : hash.replace("+", "");
        FlashBridge.client().select("chats",
                "invite_link_token=eq." + FlashExtra.encode(token) + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        if (chat == null) {
                            FlashBridge.err(cb, 400, "INVITE_HASH_INVALID");
                            return;
                        }
                        TLRPC.TL_chatInvite res = new TLRPC.TL_chatInvite();
                        res.title = chat.optString("title", "");
                        String about = chat.optString("description", "");
                        res.about = about == null || "null".equals(about)
                                ? "" : about;
                        String inviteType = chat.optString("type", "group");
                        res.channel = !"group".equals(inviteType)
                                && !"direct".equals(inviteType);
                        res.broadcast = "channel".equals(inviteType);
                        res.megagroup = "megagroup".equals(inviteType)
                                || "forum".equals(inviteType);
                        // photo serializes unconditionally: never null.
                        TLRPC.TL_photo invitePhoto = FlashFiles.avatarPhoto(
                                chat.optString("avatar_url", null));
                        res.photo = invitePhoto != null ? invitePhoto
                                : new TLRPC.TL_photoEmpty();
                        res.participants_count = 0;
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 400, "INVITE_HASH_INVALID");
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

    private static void getDialogFilters(RequestDelegate cb) {
        FlashBridge.client().select("chat_folders",
                "user_id=eq." + FlashBridge.client().getUserId() + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLRPC.TL_messages_dialogFilters res =
                                new TLRPC.TL_messages_dialogFilters();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            TLRPC.TL_dialogFilter filter = new TLRPC.TL_dialogFilter();
                            filter.id = FlashBridge.intId(row.optString("id"));
                            if (filter.title == null) {
                                filter.title = new TLRPC.TL_textWithEntities();
                            }
                            String filterTitle = row.optString("title", "");
                            filter.title.text = filterTitle == null
                                    || "null".equals(filterTitle) ? "" : filterTitle;
                            String filterEmoticon = row.optString("emoticon", "");
                            filter.emoticon = filterEmoticon == null
                                    || "null".equals(filterEmoticon)
                                    ? "" : filterEmoticon;
                            if (!filter.emoticon.isEmpty()) {
                                filter.flags |= 1 << 25;
                            }
                            JSONObject rules = row.optJSONObject("rules");
                            if (rules != null) {
                                filter.contacts = rules.optBoolean("contacts", false);
                                filter.non_contacts =
                                        rules.optBoolean("non_contacts", false);
                                filter.groups = rules.optBoolean("groups", false);
                                filter.broadcasts =
                                        rules.optBoolean("broadcasts", false);
                                filter.bots = rules.optBoolean("bots", false);
                                filter.exclude_muted =
                                        rules.optBoolean("exclude_muted", false);
                                filter.exclude_read =
                                        rules.optBoolean("exclude_read", false);
                                filter.exclude_archived =
                                        rules.optBoolean("exclude_archived", false);
                            }
                            res.filters.add(filter);
                        }
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TLRPC.TL_messages_dialogFilters());
                    }
                });
    }

    private static void updateDialogFilter(TLRPC.TL_messages_updateDialogFilter req,
                                           RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (req.filter == null) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return;
        }
        try {
            JSONObject rules = new JSONObject()
                    .put("contacts", req.filter.contacts)
                    .put("non_contacts", req.filter.non_contacts)
                    .put("groups", req.filter.groups)
                    .put("broadcasts", req.filter.broadcasts)
                    .put("bots", req.filter.bots)
                    .put("exclude_muted", req.filter.exclude_muted)
                    .put("exclude_read", req.filter.exclude_read)
                    .put("exclude_archived", req.filter.exclude_archived);
            JSONObject row = new JSONObject()
                    .put("user_id", me)
                    .put("title", req.filter.title == null ? ""
                            : req.filter.title.text)
                    .put("emoticon", req.filter.emoticon == null ? ""
                            : req.filter.emoticon)
                    .put("rules", rules);
            FlashBridge.client().insert("chat_folders", row,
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

    private static void saveDraft(TLRPC.InputPeer peer, String message,
                                  RequestDelegate cb) {
        FlashBridge.peerIds(peer, (authorId, chatId, peerTl) -> {
            if (chatId == null) {
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                return;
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
                                        final int[] remaining = {rows.length()};
                                        if (rows.length() == 0) {
                                            FlashBridge.ok(cb, new TLRPC.TL_updates());
                                            return;
                                        }
                                        for (int i = 0; i < rows.length(); i++) {
                                            JSONObject original = rows.optJSONObject(i);
                                            if (original == null) {
                                                if (--remaining[0] == 0) {
                                                    FlashBridge.ok(cb,
                                                            new TLRPC.TL_updates());
                                                }
                                                continue;
                                            }
                                            FlashBridge.sendToChat(chatId, peer,
                                                    original.optString("text", ""),
                                                    original.optString("kind", "text"),
                                                    original.optJSONObject("media"),
                                                    null, null, req.silent, 0, null,
                                                    (response, error) -> {
                                                        if (--remaining[0] == 0) {
                                                            FlashBridge.ok(cb, response
                                                                    == null
                                                                    ? new TLRPC.TL_updates()
                                                                    : response);
                                                        }
                                                    });
                                        }
                                    }
                                    @Override public void onError() {
                                        FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void sendMedia(TLRPC.InputPeer peer, TLRPC.InputMedia media,
                                  String caption, TLRPC.InputReplyTo replyTo,
                                  ArrayList<TLRPC.MessageEntity> entities,
                                  boolean silent, int scheduleDate, String grouped,
                                  RequestDelegate cb) {
        FlashBridge.resolveChat(peer, new FlashBridge.ChatResolver() {
            @Override public void onChat(String chatId, TLRPC.Peer peerTl) {
                FlashBridge.uploadInputMedia(media, "media", chatId,
                        (mediaJson, kind) -> {
                            if (mediaJson == null) {
                                FlashBridge.err(cb, 400, "MEDIA_INVALID");
                                return;
                            }
                            FlashBridge.sendToChat(chatId, peerTl, caption, kind,
                                    mediaJson, replyTo, entities, silent,
                                    scheduleDate, grouped, cb);
                        });
            }
            @Override public void onError() {
                FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            }
        });
    }

    private static void searchMessages(TLRPC.InputPeer peer, String query, int limit,
                                       RequestDelegate cb) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
            return;
        }
        String filter = "text=ilike.*" + FlashExtra.encode(q) + "*&select=*"
                + "&order=created_at.desc&limit=" + (limit > 0 ? Math.min(limit, 100) : 50);
        FlashBridge.client().select("messages", filter,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        buildMessagesResult(rows, cb);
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
        TLRPC.TL_messages_messages res = new TLRPC.TL_messages_messages();
        Set<String> chatIds = new HashSet<>();
        Set<String> userIds = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            chatIds.add(row.optString("chat_id"));
            String sender = row.optString("sender_id", null);
            if (sender != null && !"null".equals(sender)) userIds.add(sender);
        }
        FlashBridge.loadChats(new ArrayList<>(chatIds), chats -> {
            res.chats.addAll(chats);
            FlashBridge.loadProfiles(new ArrayList<>(userIds), users -> {
                res.users.addAll(users);
                java.util.Map<String, TLRPC.Chat> chatById =
                        new java.util.HashMap<>();
                for (TLRPC.Chat loaded : chats) {
                    String uuid = FlashBridge.uuidForLong(loaded.id);
                    if (uuid != null) chatById.put(uuid, loaded);
                }
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null) continue;
                    TLRPC.Chat loaded = chatById.get(row.optString("chat_id"));
                    String peerType = loaded instanceof TLRPC.TL_channel
                            ? (((TLRPC.TL_channel) loaded).broadcast
                                    ? "channel" : "megagroup")
                            : "group";
                    TLRPC.Peer peer = FlashBridge.peerFor(peerType,
                            row.optString("chat_id"), null);
                    res.messages.add(FlashBridge.toMessage(row, peer));
                }
                res.count = res.messages.size();
                FlashBridge.ok(cb, res);
            });
        });
    }

    // ---------- contacts / block ----------

    static void getContacts(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashBridge.client().select("contacts",
                "owner_id=eq." + me + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ArrayList<String> ids = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row != null) ids.add(row.optString("contact_id"));
                        }
                        FlashBridge.loadProfiles(ids, users -> {
                            TLRPC.TL_contacts_contacts res =
                                    new TLRPC.TL_contacts_contacts();
                            for (TLRPC.User user : users) {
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
                                   String phone, RequestDelegate cb) {
        String userId = user instanceof TLRPC.TL_inputUserSelf
                ? FlashBridge.client().getUserId()
                : FlashBridge.uuidForLong(user.user_id);
        if (userId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        try {
            JSONObject row = new JSONObject()
                    .put("owner_id", FlashBridge.client().getUserId())
                    .put("contact_id", userId)
                    .put("first_name", first == null ? "" : first)
                    .put("last_name", last == null ? "" : last);
            FlashBridge.client().upsert("contacts", "owner_id,contact_id", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.loadProfiles(single(userId), users -> {
                                TLRPC.TL_updates res = new TLRPC.TL_updates();
                                res.users.addAll(users);
                                FlashBridge.ok(cb, res);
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

    private static void setBlock(TLRPC.InputPeer peer, boolean block,
                                 RequestDelegate cb) {
        FlashBridge.peerIds(peer, (authorId, chatId, peerTl) -> {
            if (authorId == null) {
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                return;
            }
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
        });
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
                        FlashBridge.loadProfiles(ids, users -> {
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
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TLRPC.TL_contacts_blocked());
                    }
                });
    }

    private static void importContacts(ArrayList<TLRPC.TL_inputPhoneContact> contacts,
                                       RequestDelegate cb) {
        // Phone matching happens server-side with privacy; without a match we
        // return an honest empty import instead of inventing contacts.
        TLRPC.TL_contacts_importedContacts res =
                new TLRPC.TL_contacts_importedContacts();
        FlashBridge.ok(cb, res);
    }

    // ---------- stickers / emoji ----------

    private static void availableReactions(RequestDelegate cb) {
        TLRPC.TL_messages_availableReactions res =
                new TLRPC.TL_messages_availableReactions();
        res.hash = 1;
        String[] emojis = {"❤", "👍", "👎", "🔥", "🥰", "👏", "😁", "🤔", "🤯",
                "😱", "🤬", "😢", "🎉", "🤩", "🤮", "💩", "🙏", "👌", "🕊", "🤡",
                "🥱", "🥴", "😍", "🐳", "❤‍🔥", "🌚", "🌭", "💯", "🤣", "⚡",
                "🍌", "🏆", "💔", "🤨", "😐", "🍓", "🍾", "💋", "🖕", "😈",
                "😴", "😭", "🤓", "👻", "👨‍💻", "👀", "🎃", "🙈", "😇", "😨",
                "🤝", "✍", "🤗", "🫡", "🎅", "🎄", "☃", "💅", "🤪", "🗿",
                "🆒", "💘", "🙉", "🦄", "😘", "💊", "🙊", "😎", "👾", "🤷‍♂",
                "🤷", "🤷‍♀", "😡"};
        for (String emoji : emojis) {
            TLRPC.TL_availableReaction reaction = new TLRPC.TL_availableReaction();
            reaction.reaction = emoji;
            reaction.title = emoji;
            reaction.static_icon = emptyDocument();
            reaction.select_animation = emptyDocument();
            reaction.appear_animation = emptyDocument();
            reaction.activate_animation = emptyDocument();
            reaction.effect_animation = emptyDocument();
            reaction.around_animation = emptyDocument();
            reaction.center_icon = emptyDocument();
            reaction.flags |= 1 << 1; // around_animation + center_icon
            res.reactions.add(reaction);
        }
        FlashBridge.ok(cb, res);
    }

    private static TLRPC.TL_documentEmpty emptyDocument() {
        TLRPC.TL_documentEmpty document = new TLRPC.TL_documentEmpty();
        document.id = 0;
        return document;
    }

    private static void allStickers(boolean emojiOnly, RequestDelegate cb) {
        String filter = "select=*" + (emojiOnly ? "&kind=eq.emoji" : "");
        FlashBridge.client().select("sticker_packs", filter,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        if (emojiOnly) {
                            TLRPC.TL_messages_allStickers res =
                                    new TLRPC.TL_messages_allStickers();
                            res.hash = "1";
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row != null) res.sets.add(toStickerSet(row));
                            }
                            FlashBridge.ok(cb, res);
                        } else {
                            TLRPC.TL_messages_allStickers res =
                                    new TLRPC.TL_messages_allStickers();
                            res.hash = "1";
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row != null) res.sets.add(toStickerSet(row));
                            }
                            FlashBridge.ok(cb, res);
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        TLRPC.TL_messages_allStickers res =
                                new TLRPC.TL_messages_allStickers();
                        res.hash = "1";
                        FlashBridge.ok(cb, res);
                    }
                });
    }

    private static TLRPC.TL_stickerSet toStickerSet(JSONObject row) {
        TLRPC.TL_stickerSet set = new TLRPC.TL_stickerSet();
        set.id = FlashBridge.longId(row.optString("id"));
        set.access_hash = set.id;
        set.title = row.optString("title", "");
        set.short_name = row.optString("short_name", "");
        set.count = row.optInt("count", 0);
        set.hash = 1;
        set.official = row.optBoolean("official", false);
        set.emojis = "emoji".equals(row.optString("kind", ""));
        set.installed = true;
        return set;
    }

    private static void getStickerSet(TLRPC.InputStickerSet input,
                                      RequestDelegate cb) {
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
                        FlashBridge.client().select("sticker_items",
                                "pack_id=eq." + pack.optString("id") + "&select=*",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray items) {
                                        TLRPC.TL_messages_stickerSet res =
                                                new TLRPC.TL_messages_stickerSet();
                                        res.set = toStickerSet(pack);
                                        res.set.count = items.length();
                                        for (int i = 0; i < items.length(); i++) {
                                            JSONObject item = items.optJSONObject(i);
                                            if (item == null) continue;
                                            JSONObject media =
                                                    item.optJSONObject("media");
                                            if (media != null) {
                                                TLRPC.TL_document doc =
                                                        FlashFiles.document(media);
                                                if (doc != null) {
                                                    res.documents.add(doc);
                                                }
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
        String packId = input instanceof TLRPC.TL_inputStickerSetID
                ? FlashBridge.uuidForLong(((TLRPC.TL_inputStickerSetID) input).id)
                : null;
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
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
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
                            JSONObject media = row.optJSONObject("media");
                            if (media != null) {
                                TLRPC.TL_document doc =
                                        FlashFiles.document(media);
                                if (doc != null) result.objects.add(doc);
                            }
                        }
                        FlashBridge.ok(cb, result);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, result);
                    }
                });
    }

    private static void report(TLRPC.InputPeer peer, ArrayList<Integer> messageIds,
                               String reason, String message, RequestDelegate cb) {
        FlashBridge.peerIds(peer, (authorId, chatId, peerTl) -> {
            try {
                JSONObject row = new JSONObject()
                        .put("reporter_id", FlashBridge.client().getUserId())
                        .put("reason", reason == null ? "" : reason)
                        .put("details", message == null ? "" : message)
                        .put("status", "open");
                if (authorId != null) row.put("target_user_id", authorId);
                if (chatId != null) row.put("target_chat_id", chatId);
                if (messageIds != null && !messageIds.isEmpty()) {
                    String messageId = FlashBridge.uuidForInt(messageIds.get(0));
                    if (messageId != null) row.put("target_message_id", messageId);
                }
                FlashBridge.client().insert("reports", row,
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
        });
    }
}
