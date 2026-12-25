package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;

/**
 * Audit-wired reachable controls (stage-fix-0413): these original
 * requests previously fell through to silent FLASH_UNSUPPORTED even
 * though our server can answer them truthfully. Anything that would
 * need a fake success stays unhandled and is inventoried in the
 * stage README with its blocker.
 */
public final class FlashUnwired {
    private FlashUnwired() {}

    public static boolean handle(Object object, RequestDelegate cb) {
        try {
            if (object instanceof TLRPC.TL_channels_exportMessageLink) {
                TLRPC.TL_channels_exportMessageLink req =
                        (TLRPC.TL_channels_exportMessageLink) object;
                exportMessageLink(req, cb);
            } else if (object instanceof TLRPC.TL_messages_clearAllDrafts) {
                clearAllDrafts(cb);
            } else if (object instanceof TLRPC.TL_help_getSupportName) {
                supportName(cb);
            } else if (object instanceof TLRPC.TL_channels_getInactiveChannels) {
                // No inactive-channel eviction on our server: the
                // truthful answer is an empty list, not an error.
                FlashBridge.ok(cb, new TLRPC.TL_messages_inactiveChats());
            } else if (object instanceof TLRPC.TL_contacts_getTopPeers) {
                // No top-peer rating is stored; empty categories is
                // the original shape for "no suggestions yet".
                FlashBridge.ok(cb, new TLRPC.TL_contacts_topPeers());
            } else if (object instanceof TLRPC.TL_contacts_resetTopPeerRating) {
                // Nothing stored to reset (see getTopPeers above).
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            } else if (object instanceof TLRPC.TL_messages_getAllChats) {
                allChats((TLRPC.TL_messages_getAllChats) object, cb);
            } else if (object instanceof TLRPC.TL_messages_getWebPage) {
                webPage((TLRPC.TL_messages_getWebPage) object, cb);
            } else if (object instanceof TLRPC.TL_channels_getSendAs) {
                sendAs(cb);
            } else {
                return false;
            }
        } catch (Throwable e) {
            FileLog.e(e);
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
        return true;
    }

    /** Post link on our domain: flash.deltadev.me/<username>/<seq>
     *  (private channel: /c/<chat>/<seq> shape the deep-link router
     *  already resolves), never t.me. */
    private static void exportMessageLink(
            TLRPC.TL_channels_exportMessageLink req, RequestDelegate cb) {
        String chatId = req.channel instanceof TLRPC.TL_inputChannel
                ? FlashBridge.uuidForLong(
                        ((TLRPC.TL_inputChannel) req.channel).channel_id)
                : null;
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        FlashBridge.client().select("chats",
                "id=eq." + chatId + "&select=username,is_public",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        String username = chat == null ? null
                                : FlashBridge.cleanText(
                                        chat.optString("username", null));
                        TLRPC.TL_exportedMessageLink res =
                                new TLRPC.TL_exportedMessageLink();
                        res.link = FlashBridge.profileLinkBase()
                                + (username != null
                                        ? username + "/" + req.id
                                        : "c/" + chatId + "/" + req.id);
                        res.html = "<a href=\"" + res.link + "\">"
                                + res.link + "</a>";
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.errSilent(cb, "FLASH_ERROR");
                    }
                });
    }

    private static void clearAllDrafts(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null) {
            FlashBridge.errSilent(cb, "AUTH_REQUIRED");
            return;
        }
        try {
            FlashBridge.client().update("chat_members",
                    "user_id=eq." + me,
                    new JSONObject().put("draft_text", JSONObject.NULL),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.errSilent(cb, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void supportName(RequestDelegate cb) {
        // Name of the server-configured support account (@xxx today),
        // the same account Ask a volunteer opens.
        FlashBridge.client().rpc("get_support_account", new JSONObject(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        TLRPC.TL_help_supportName res =
                                new TLRPC.TL_help_supportName();
                        res.name = row == null ? "Flash X Support"
                                : row.optString("display_name",
                                        row.optString("username",
                                                "Flash X Support"));
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.errSilent(cb, "FLASH_ERROR");
                    }
                });
    }

    private static void allChats(TLRPC.TL_messages_getAllChats req,
                                 RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null) {
            FlashBridge.errSilent(cb, "AUTH_REQUIRED");
            return;
        }
        FlashBridge.client().select("chat_members",
                "user_id=eq." + me + "&select=chat_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ArrayList<String> ids = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            String id = row == null ? null
                                    : FlashBridge.cleanText(
                                            row.optString("chat_id", null));
                            if (id != null
                                    && (req.except_ids == null
                                        || !req.except_ids.contains(
                                                FlashBridge.longId(id)))) {
                                ids.add(id);
                            }
                        }
                        FlashBridge.loadChatsIdentity(ids, chats -> {
                            TLRPC.TL_messages_chats res =
                                    new TLRPC.TL_messages_chats();
                            res.chats.addAll(chats);
                            FlashBridge.ok(cb, res);
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.errSilent(cb, "FLASH_ERROR");
                    }
                });
    }

    private static void webPage(TLRPC.TL_messages_getWebPage req,
                                RequestDelegate cb) {
        FlashBridge.fetchWebPage(req.url, webpage -> {
            TLRPC.TL_messages_webPage res = new TLRPC.TL_messages_webPage();
            TLRPC.MessageMedia media = FlashBridge.webPageMedia(webpage);
            res.webpage = media instanceof TLRPC.TL_messageMediaWebPage
                    ? ((TLRPC.TL_messageMediaWebPage) media).webpage
                    : new TLRPC.TL_webPageEmpty();
            res.chats = new ArrayList<>();
            res.users = new ArrayList<>();
            FlashBridge.ok(cb, res);
        });
    }

    /** Send-as: only myself until anonymous-admin posting is wired
     *  server-side; returning other peers would be a fake control. */
    private static void sendAs(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        TLRPC.TL_channels_sendAsPeers res =
                new TLRPC.TL_channels_sendAsPeers();
        if (me == null) {
            FlashBridge.ok(cb, res);
            return;
        }
        ArrayList<String> ids = new ArrayList<>();
        ids.add(me);
        FlashBridge.loadProfiles(ids, users -> {
            TLRPC.TL_sendAsPeer peer = new TLRPC.TL_sendAsPeer();
            TLRPC.TL_peerUser user = new TLRPC.TL_peerUser();
            user.user_id = FlashBridge.longId(me);
            peer.peer = user;
            res.peers.add(peer);
            res.users.addAll(users);
            FlashBridge.ok(cb, res);
        });
    }
}
