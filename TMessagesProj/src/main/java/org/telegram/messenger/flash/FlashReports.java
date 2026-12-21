package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_ephemeral;
import org.telegram.tgnet.tl.TL_stories;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/**
 * Reports end-to-end behind the ORIGINAL report surfaces only
 * (ReportBottomSheet, profile-photo alert, report-spam bar, reaction
 * report, channel participant report). No new screens.
 *
 * Root cause fixed here: the old handler inserted a non-existent
 * "reason" column and omitted the NOT NULL target_type/category
 * columns, so PostgREST rejected every report and Admin stayed empty,
 * while some original surfaces still showed a fake "sent" bulletin.
 *
 * Flow mirrors the original server protocol: empty option ->
 * reportResultChooseOption (original reason list) -> chosen option ->
 * reportResultAddComment (optional comment) -> only then is the row
 * written and reportResultReported returned. Any server failure is a
 * TL error, never a fake success, so the original sheet stays usable
 * for retry.
 *
 * Writes go through submit_report (migration v39: validates the
 * reporter, resolves message/story sender + chat, snapshots ONLY the
 * reported context for Admin, de-duplicates retries). Until v39 is
 * applied the RPC is missing (PGRST202/404) and we fall back to a
 * direct insert with the exact live columns, so reports still reach
 * Admin instead of being lost.
 */
final class FlashReports {

    private FlashReports() {}

    // Category keys stored in reports.category. The first eight are the
    // live check constraint; pornography/illegal_drugs/personal_details/
    // geo_irrelevant are added by v39 (fallback insert maps them to
    // "other" with the exact key prefixed to details, losing nothing).
    private static final String[][] OPTIONS = {
            {"spam", null},
            {"scam", "Scam or fraud"},
            {"fake", null},
            {"violence", null},
            {"child_safety", null},
            {"pornography", null},
            {"illegal_drugs", null},
            {"personal_details", null},
            {"copyright", "Copyright"},
            {"other", null},
    };

    private static String optionText(String category, String literal) {
        if (literal != null) return literal;
        switch (category) {
            case "spam": return LocaleController.getString(R.string.ReportChatSpam);
            case "fake": return LocaleController.getString(R.string.ReportChatFakeAccount);
            case "violence": return LocaleController.getString(R.string.ReportChatViolence);
            case "child_safety": return LocaleController.getString(R.string.ReportChatChild);
            case "pornography": return LocaleController.getString(R.string.ReportChatPornography);
            case "illegal_drugs": return LocaleController.getString(R.string.ReportChatIllegalDrugs);
            case "personal_details": return LocaleController.getString(R.string.ReportChatPersonalDetails);
            default: return LocaleController.getString(R.string.ReportChatOther);
        }
    }

    static boolean handle(TLObject request, RequestDelegate cb) {
        if (request instanceof TLRPC.TL_messages_report) {
            TLRPC.TL_messages_report req = (TLRPC.TL_messages_report) request;
            reportFlow(req.peer, req.id, req.option, req.message, "message", cb);
            return true;
        }
        if (request instanceof TL_stories.TL_stories_report) {
            TL_stories.TL_stories_report req = (TL_stories.TL_stories_report) request;
            reportFlow(req.peer, req.id, req.option, req.message, "story", cb);
            return true;
        }
        if (request instanceof TL_ephemeral.TL_reportMessage) {
            TL_ephemeral.TL_reportMessage req = (TL_ephemeral.TL_reportMessage) request;
            ArrayList<Integer> ids = new ArrayList<>();
            if (req.id != 0) ids.add(req.id);
            reportFlow(req.peer, ids, req.option, req.message, "message", cb);
            return true;
        }
        if (request instanceof TL_account.reportPeer) {
            TL_account.reportPeer req = (TL_account.reportPeer) request;
            submitPeer(req.peer, null, null, categoryOf(req.reason),
                    req.message, "user", cb);
            return true;
        }
        if (request instanceof TL_account.reportProfilePhoto) {
            TL_account.reportProfilePhoto req =
                    (TL_account.reportProfilePhoto) request;
            String ref = req.photo_id == null ? null
                    : "photo:" + req.photo_id.id;
            submitPeer(req.peer, null, ref, categoryOf(req.reason),
                    req.message, "photo", cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_reportSpam) {
            // Report-spam bar / block+report: a real spam report row.
            submitPeer(((TLRPC.TL_messages_reportSpam) request).peer,
                    null, null, "spam", "", "user", cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_reportNotSpam) {
            // "Not spam" only hides the bar locally in the original app;
            // it must not create (or delete) a moderation report.
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TLRPC.TL_channels_reportSpam) {
            TLRPC.TL_channels_reportSpam req =
                    (TLRPC.TL_channels_reportSpam) request;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            String messageId = req.id == null || req.id.isEmpty() ? null
                    : FlashBridge.uuidForInt(req.id.get(0));
            FlashBridge.peerIds(req.participant, (authorId, peerChatId, peer) ->
                    submit("message", authorId, chatId, messageId, null,
                            "spam", "", cb, true));
            return true;
        }
        if (request instanceof TLRPC.TL_messages_reportReaction) {
            TLRPC.TL_messages_reportReaction req =
                    (TLRPC.TL_messages_reportReaction) request;
            String authorId = req.user_id == null ? null
                    : FlashBridge.uuidForLong(req.user_id.user_id);
            String messageId = FlashBridge.uuidForInt(req.id);
            FlashBridge.peerIds(req.peer, (peerAuthorId, chatId, peer) ->
                    submit("reaction", authorId, chatId, messageId, null,
                            "spam", "", cb, true));
            return true;
        }
        if (request instanceof TLRPC.TL_messages_reportEncryptedSpam) {
            // Secret chats do not exist on our server; fail honestly
            // instead of pretending a report was filed.
            FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            return true;
        }
        return false;
    }

    /** Original two-step ReportResult protocol. */
    private static void reportFlow(TLRPC.InputPeer peer,
                                   ArrayList<Integer> ids, byte[] option,
                                   String message, String kind,
                                   RequestDelegate cb) {
        String chosen = option == null || option.length == 0 ? ""
                : new String(option, StandardCharsets.UTF_8).trim();
        if (chosen.isEmpty()) {
            TLRPC.TL_reportResultChooseOption res =
                    new TLRPC.TL_reportResultChooseOption();
            res.title = LocaleController.getString(R.string.ReportChat);
            for (String[] o : OPTIONS) {
                TLRPC.TL_messageReportOption item =
                        new TLRPC.TL_messageReportOption();
                item.text = optionText(o[0], o[1]);
                item.option = o[0].getBytes(StandardCharsets.UTF_8);
                res.options.add(item);
            }
            FlashBridge.ok(cb, res);
            return;
        }
        boolean finalStep = chosen.endsWith(":comment");
        String category = finalStep
                ? chosen.substring(0, chosen.length() - ":comment".length())
                : chosen;
        if (!isCategory(category)) category = "other";
        String details = message == null ? "" : message.trim();
        if (!finalStep && details.isEmpty()) {
            // Reason chosen, no comment yet: original optional-comment
            // page. The ":comment" suffix marks the real submission so
            // an empty optional comment still files the report.
            TLRPC.TL_reportResultAddComment res =
                    new TLRPC.TL_reportResultAddComment();
            res.optional = true;
            res.option = (category + ":comment")
                    .getBytes(StandardCharsets.UTF_8);
            FlashBridge.ok(cb, res);
            return;
        }
        String messageId = ids == null || ids.isEmpty() ? null
                : FlashBridge.uuidForInt(ids.get(0));
        // Chat/message report with no message selected is a peer report
        // (user / group / channel / bot profile "Report" entry point).
        String type = "story".equals(kind) ? "story"
                : messageId != null ? "message" : "user";
        String ref = "story".equals(kind) && messageId != null
                ? "story:" + messageId : null;
        submitPeer(peer, "message".equals(type) ? messageId : null, ref,
                category, details, type, cb, false);
    }

    private static void submitPeer(TLRPC.InputPeer peer, String messageId,
                                   String ref, String category,
                                   String details, String type,
                                   RequestDelegate cb) {
        submitPeer(peer, messageId, ref, category, details, type, cb, true);
    }

    private static void submitPeer(TLRPC.InputPeer peer, String messageId,
                                   String ref, String category,
                                   String details, String type,
                                   RequestDelegate cb, boolean boolResult) {
        FlashBridge.peerIds(peer, (authorId, chatId, peerTl) -> {
            String targetType = type;
            if (chatId != null && ("user".equals(type)
                    || "photo".equals(type))) {
                targetType = "chat";
            }
            submit(targetType, authorId, chatId, messageId, ref,
                    category, details, cb, boolResult);
        });
    }

    private static void submit(String targetType, String authorId,
                               String chatId, String messageId, String ref,
                               String category, String details,
                               RequestDelegate cb, boolean boolResult) {
        String me = FlashBridge.client().getUserId();
        if (me == null) {
            FlashBridge.err(cb, 401, "AUTH_KEY_UNREGISTERED");
            return;
        }
        if (authorId != null && authorId.equals(me)
                && chatId == null && messageId == null) {
            FlashBridge.err(cb, 400, "REPORT_SELF");
            return;
        }
        // A bot peer id is a bots.id, not a profiles.id: filing it as
        // target_user_id would violate the FK and lose the report.
        // Resolve it to a bot report (target_ref = bot username/id,
        // which admin_report_action already understands).
        if (authorId != null) {
            FlashBridge.client().select("bots",
                    "id=eq." + authorId + "&select=id,username",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject bot = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (bot == null) {
                                write(targetType, authorId, chatId,
                                        messageId, ref, category, details,
                                        cb, boolResult);
                            } else {
                                String botRef = bot.optString("username", "");
                                if (botRef.isEmpty() || "null".equals(botRef)) {
                                    botRef = bot.optString("id", authorId);
                                }
                                String type = "user".equals(targetType)
                                        ? "bot" : targetType;
                                write(type, null, chatId, messageId,
                                        ref != null ? ref : botRef,
                                        category, details, cb, boolResult);
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            write(targetType, authorId, chatId, messageId,
                                    ref, category, details, cb, boolResult);
                        }
                    });
        } else {
            write(targetType, null, chatId, messageId, ref, category,
                    details, cb, boolResult);
        }
    }

    private static void write(String targetType, String authorId,
                              String chatId, String messageId, String ref,
                              String category, String details,
                              RequestDelegate cb, boolean boolResult) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_target_type", targetType)
                    .put("p_category", category)
                    .put("p_details", details == null ? "" : details);
            args.put("p_target_user",
                    authorId == null ? JSONObject.NULL : authorId);
            args.put("p_target_chat",
                    chatId == null ? JSONObject.NULL : chatId);
            args.put("p_target_message",
                    messageId == null ? JSONObject.NULL : messageId);
            args.put("p_target_ref", ref == null ? JSONObject.NULL : ref);
            FlashBridge.client().rpc("submit_report", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            done(cb, boolResult);
                        }
                        @Override public void onError(int code, String msg) {
                            String m = msg == null ? "" : msg;
                            // v39 not applied yet: fall back to the
                            // exact live columns so the report is
                            // never lost. Any other error is real.
                            if (code == 404 || m.contains("PGRST202")
                                    || m.contains("submit_report")) {
                                insertDirect(targetType, authorId, chatId,
                                        messageId, ref, category, details,
                                        cb, boolResult);
                            } else {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void insertDirect(String targetType, String authorId,
                                     String chatId, String messageId,
                                     String ref, String category,
                                     String details, RequestDelegate cb,
                                     boolean boolResult) {
        try {
            // Live check constraints (pre-v39): map newer types /
            // categories onto allowed values, keeping the exact key
            // in details/target_ref so Admin loses no information.
            String type = targetType;
            String exactRef = ref;
            if ("story".equals(type) || "reaction".equals(type)
                    || "photo".equals(type) || "sticker".equals(type)) {
                if (exactRef == null) {
                    exactRef = type + ":" + (messageId != null
                            ? messageId : String.valueOf(authorId));
                }
                type = messageId != null && !"story".equals(targetType)
                        ? "message" : authorId != null ? "user"
                        : chatId != null ? "chat" : "message";
            }
            String cat = category;
            String text = details == null ? "" : details;
            if (!isLiveCategory(cat)) {
                text = ("[" + cat + "] " + text).trim();
                cat = "other";
            }
            if (text.length() > 2000) text = text.substring(0, 2000);
            if (exactRef != null && exactRef.length() > 128) {
                exactRef = exactRef.substring(0, 128);
            }
            JSONObject row = new JSONObject()
                    .put("reporter_id", FlashBridge.client().getUserId())
                    .put("target_type", type)
                    .put("category", cat)
                    .put("details", text)
                    .put("status", "open");
            if (authorId != null) row.put("target_user_id", authorId);
            if (chatId != null) row.put("target_chat_id", chatId);
            if (messageId != null && !"story".equals(targetType)) {
                row.put("target_message_id", messageId);
            }
            if (exactRef != null) row.put("target_ref", exactRef);
            FlashBridge.client().insert("reports", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            done(cb, boolResult);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void done(RequestDelegate cb, boolean boolResult) {
        if (boolResult) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
        } else {
            FlashBridge.ok(cb, new TLRPC.TL_reportResultReported());
        }
    }

    private static boolean isCategory(String c) {
        return isLiveCategory(c) || "pornography".equals(c)
                || "illegal_drugs".equals(c)
                || "personal_details".equals(c)
                || "geo_irrelevant".equals(c);
    }

    private static boolean isLiveCategory(String c) {
        return "spam".equals(c) || "scam".equals(c) || "fake".equals(c)
                || "violence".equals(c) || "child_safety".equals(c)
                || "copyright".equals(c) || "impersonation".equals(c)
                || "other".equals(c);
    }

    private static String categoryOf(TLRPC.ReportReason reason) {
        if (reason instanceof TLRPC.TL_inputReportReasonSpam) return "spam";
        if (reason instanceof TLRPC.TL_inputReportReasonFake) return "fake";
        if (reason instanceof TLRPC.TL_inputReportReasonViolence) return "violence";
        if (reason instanceof TLRPC.TL_inputReportReasonChildAbuse) return "child_safety";
        if (reason instanceof TLRPC.TL_inputReportReasonPornography) return "pornography";
        if (reason instanceof TLRPC.TL_inputReportReasonIllegalDrugs) return "illegal_drugs";
        if (reason instanceof TLRPC.TL_inputReportReasonPersonalDetails) return "personal_details";
        if (reason instanceof TLRPC.TL_inputReportReasonCopyright) return "copyright";
        if (reason instanceof TLRPC.TL_inputReportReasonGeoIrrelevant) return "geo_irrelevant";
        return "other";
    }
}
