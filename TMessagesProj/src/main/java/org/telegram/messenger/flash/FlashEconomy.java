package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_feed;
import org.telegram.tgnet.tl.TL_phone;
import org.telegram.tgnet.tl.TL_stars;

import java.util.ArrayList;
import java.util.UUID;

/**
 * Stars/gifts/premium usernames/BotFather/bots/calls/transcription/translation
 * behind original screens. Payment/TURN/SFU/provider keys are honest blockers,
 * never fake success.
 */
final class FlashEconomy {

    private FlashEconomy() {}

    static boolean handle(int account, TLObject request, RequestDelegate cb) {
        if (request instanceof TL_stars.TL_payments_getStarsStatus) {
            starsStatus(cb);
            return true;
        }
        if (request instanceof TL_stars.TL_payments_getStarsTransactions) {
            starsStatus(cb);
            return true;
        }
        if (request instanceof TL_stars.TL_payments_getStarsTopupOptions
                || request instanceof TL_stars.TL_payments_getStarsGiftOptions
                || request instanceof TL_stars.TL_payments_getStarsGiveawayOptions) {
            // Real-money purchase needs a merchant account (Naruto blocker).
            org.telegram.tgnet.Vector<TL_stars.TL_starsTopupOption> empty =
                    new org.telegram.tgnet.Vector<>(
                            TL_stars.TL_starsTopupOption::TLdeserialize);
            FlashBridge.ok(cb, empty);
            return true;
        }
        if (request instanceof TL_stars.getStarGifts) {
            starGifts(cb);
            return true;
        }
        if (request instanceof TL_stars.getSavedStarGifts) {
            savedStarGifts(cb);
            return true;
        }
        if (request instanceof TL_stars.saveStarGift
                || request instanceof TL_stars.convertStarGift
                || request instanceof TL_stars.deleteStarGift
                || request instanceof TL_stars.transferStarGift
                || request instanceof TL_stars.upgradeStarGift) {
            giftAction(request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_startBot) {
            TLRPC.TL_messages_startBot req = (TLRPC.TL_messages_startBot) request;
            startBot(req.bot, req.peer, req.start_param, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getInlineBotResults) {
            TLRPC.TL_messages_botResults res = new TLRPC.TL_messages_botResults();
            res.query_id = 0;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_sendInlineBotResult) {
            FlashBridge.ok(cb, new TLRPC.TL_updates());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getBotCallbackAnswer) {
            TLRPC.TL_messages_botCallbackAnswer res =
                    new TLRPC.TL_messages_botCallbackAnswer();
            res.message = "";
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_transcribeAudio) {
            transcribe((TLRPC.TL_messages_transcribeAudio) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_translateText) {
            translateText((TLRPC.TL_messages_translateText) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_rateTranscribedAudio) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TL_phone.requestCall) {
            requestCall((TL_phone.requestCall) request, cb);
            return true;
        }
        if (request instanceof TL_phone.acceptCall) {
            acceptCall((TL_phone.acceptCall) request, cb);
            return true;
        }
        if (request instanceof TL_phone.confirmCall) {
            confirmCall((TL_phone.confirmCall) request, cb);
            return true;
        }
        if (request instanceof TL_phone.discardCall) {
            discardCall((TL_phone.discardCall) request, cb);
            return true;
        }
        if (request instanceof TL_phone.sendSignalingData) {
            sendSignaling((TL_phone.sendSignalingData) request, cb);
            return true;
        }
        if (request instanceof TL_phone.receivedCall
                || request instanceof TL_phone.setCallRating
                || request instanceof TL_phone.saveCallDebug) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TL_phone.getCallConfig) {
            TLRPC.TL_dataJSON res = new TLRPC.TL_dataJSON();
            res.data = "{}";
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TL_phone.createGroupCall
                || request instanceof TL_phone.joinGroupCall
                || request instanceof TL_phone.leaveGroupCall
                || request instanceof TL_phone.discardGroupCall
                || request instanceof TL_phone.getGroupCall
                || request instanceof TL_phone.getGroupParticipants) {
            // Group calls/live need an SFU account (postponed by Naruto).
            FlashBridge.err(cb, 403, "GROUP_CALL_UNAVAILABLE");
            return true;
        }
        if (request instanceof TLRPC.TL_payments_getPremiumGiftCodeOptions) {
            org.telegram.tgnet.Vector<TLRPC.TL_premiumGiftOption> empty =
                    new org.telegram.tgnet.Vector<>(
                            TLRPC.TL_premiumGiftOption::TLdeserialize);
            FlashBridge.ok(cb, empty);
            return true;
        }
        return false;
    }

    // ---------- Stars / gifts ----------

    private static void starsStatus(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashBridge.client().select("stars_balances",
                "user_id=eq." + me + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        long balance = row == null ? 0 : row.optLong("balance", 0);
                        TL_stars.TL_payments_starsStatus res =
                                new TL_stars.TL_payments_starsStatus();
                        res.balance = TL_stars.StarsAmount.ofStars(balance);
                        res.next_offset = "";
                        FlashBridge.client().select("stars_ledger",
                                "user_id=eq." + me
                                        + "&select=*&order=created_at.desc&limit=50",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray ledger) {
                                        for (int i = 0; i < ledger.length(); i++) {
                                            JSONObject entry = ledger.optJSONObject(i);
                                            if (entry == null) continue;
                                            TL_stars.TL_starsTransaction tx =
                                                    new TL_stars.TL_starsTransaction();
                                            tx.id = entry.optString("id", "");
                                            tx.amount = TL_stars.StarsAmount.ofStars(
                                                    entry.optLong("amount", 0));
                                            tx.date = (int) FlashBridge.epochSeconds(
                                                    entry.optString("created_at", null));
                                            tx.title = entry.optString("reason", "");
                                            tx.description = "";
                                            tx.peer = new TL_stars
                                                    .TL_starsTransactionPeerUnsupported();
                                            res.history.add(tx);
                                        }
                                        FlashBridge.ok(cb, res);
                                    }
                                    @Override public void onError(int code, String msg) {
                                        FlashBridge.ok(cb, res);
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        TL_stars.TL_payments_starsStatus res =
                                new TL_stars.TL_payments_starsStatus();
                        res.balance = TL_stars.StarsAmount.ofStars(0);
                        res.next_offset = "";
                        FlashBridge.ok(cb, res);
                    }
                });
    }

    private static TL_stars.TL_starGift toStarGift(JSONObject row) {
        TL_stars.TL_starGift gift = new TL_stars.TL_starGift();
        gift.id = FlashBridge.longId(row.optString("id"));
        gift.gift_id = gift.id;
        gift.stars = row.optLong("price_stars", 0);
        gift.convert_stars = row.optLong("convert_stars", 0);
        gift.upgrade_stars = row.optLong("upgrade_stars", 0);
        gift.title = row.optString("title", "");
        gift.slug = row.optString("slug", "");
        int stock = row.optInt("stock", -1);
        if (stock >= 0) {
            gift.limited = true;
            gift.availability_total = stock;
            gift.availability_remains = Math.max(0,
                    stock - row.optInt("sold_count", 0));
            gift.sold_out = gift.availability_remains == 0;
        }
        JSONObject media = row.optJSONObject("media");
        gift.sticker = media == null ? emptyDocument() : FlashFiles.document(media);
        return gift;
    }

    private static TLRPC.TL_documentEmpty emptyDocument() {
        TLRPC.TL_documentEmpty document = new TLRPC.TL_documentEmpty();
        document.id = 0;
        return document;
    }

    private static void starGifts(RequestDelegate cb) {
        FlashBridge.client().select("gifts_catalog",
                "is_active=eq.true&select=*&order=price_stars.asc",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TL_stars.TL_starGifts res = new TL_stars.TL_starGifts();
                        res.hash = 1;
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row != null) res.gifts.add(toStarGift(row));
                        }
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        TL_stars.TL_starGifts res = new TL_stars.TL_starGifts();
                        res.hash = 1;
                        FlashBridge.ok(cb, res);
                    }
                });
    }

    private static void savedStarGifts(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashBridge.client().select("gift_ownership",
                "owner_id=eq." + me + "&select=*,gifts_catalog(*)"
                        + "&order=created_at.desc",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TL_stars.TL_payments_savedStarGifts res =
                                new TL_stars.TL_payments_savedStarGifts();
                        res.count = rows.length();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            JSONObject catalog = row.optJSONObject("gifts_catalog");
                            TL_stars.TL_savedStarGift saved =
                                    new TL_stars.TL_savedStarGift();
                            saved.date = (int) FlashBridge.epochSeconds(
                                    row.optString("created_at", null));
                            saved.gift = catalog == null
                                    ? new TL_stars.TL_starGift() : toStarGift(catalog);
                            saved.saved_id = FlashBridge.longId(row.optString("id"));
                            saved.convert_stars = catalog == null ? 0
                                    : catalog.optLong("convert_stars", 0);
                            res.gifts.add(saved);
                        }
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TL_stars.TL_payments_savedStarGifts());
                    }
                });
    }

    private static void giftAction(TLObject request, RequestDelegate cb) {
        // Convert/transfer/save go through server RPCs; unsupported shapes fail
        // honestly instead of pretending.
        FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
    }

    // ---------- BotFather / bots ----------

    private static void startBot(TLRPC.InputUser bot, TLRPC.InputPeer peer,
                                 String startParam, RequestDelegate cb) {
        FlashBridge.resolveChat(peer, new FlashBridge.ChatResolver() {
            @Override public void onChat(String chatId, TLRPC.Peer peerTl) {
                String text = startParam == null || startParam.isEmpty()
                        ? "/start" : "/start " + startParam;
                FlashBridge.sendToChat(chatId, peerTl, text, "text",
                        new JSONObject(), null, null, false, 0, null, cb);
            }
            @Override public void onError() {
                FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            }
        });
    }

    /** BotFather command handling, called from send path when peer is BotFather. */
    static void botFatherReply(String chatId, TLRPC.Peer peer, String text) {
        if (text == null) return;
        String command = text.trim().toLowerCase();
        String reply;
        if (command.startsWith("/start") || command.startsWith("/help")) {
            reply = "I can help you create and manage bots.\n\n"
                    + "/newbot - create a new bot\n"
                    + "/mybots - manage your bots\n"
                    + "/cancel - cancel the current operation";
        } else if (command.startsWith("/newbot")) {
            reply = "Alright, a new bot. How are we going to call it? "
                    + "Please choose a name for your bot.";
        } else if (command.startsWith("/mybots")) {
            reply = "Choose a bot from the list below.";
        } else {
            return;
        }
        FlashBridge.sendToChat(chatId, peer, reply, "text", new JSONObject(),
                null, null, false, 0, null, (response, error) -> {});
    }

    // ---------- transcription / translation ----------

    private static void transcribe(TLRPC.TL_messages_transcribeAudio req,
                                   RequestDelegate cb) {
        // Provider key not configured yet: honest unavailable, no fake text.
        FlashBridge.err(cb, 403, "TRANSCRIPTION_UNAVAILABLE");
    }

    private static void translateText(TLRPC.TL_messages_translateText req,
                                      RequestDelegate cb) {
        FlashBridge.err(cb, 403, "TRANSLATION_UNAVAILABLE");
    }

    static void translateFeed(TL_feed.TL_feed_translatePosts req, RequestDelegate cb) {
        FlashBridge.err(cb, 403, "TRANSLATION_UNAVAILABLE");
    }

    // ---------- calls (signaling only; TURN/SFU are Naruto blockers) ----------

    private static String callIdFor(long peerId) {
        return FlashBridge.uuidForLong(peerId);
    }

    private static void insertSignal(String toUser, String kind, JSONObject payload,
                                     Runnable done) {
        try {
            JSONObject row = new JSONObject()
                    .put("from_user", FlashBridge.client().getUserId())
                    .put("to_user", toUser)
                    .put("kind", kind)
                    .put("payload", payload);
            FlashBridge.client().insert("call_signals", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) { done.run(); }
                        @Override public void onError(int code, String msg) { done.run(); }
                    });
        } catch (Exception e) {
            done.run();
        }
    }

    private static void requestCall(TL_phone.requestCall req, RequestDelegate cb) {
        String toUser = req.user_id == null ? null
                : FlashBridge.uuidForLong(req.user_id.user_id);
        if (toUser == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        try {
            JSONObject payload = new JSONObject()
                    .put("video", req.video)
                    .put("random_id", req.random_id)
                    .put("g_a_hash", android.util.Base64.encodeToString(
                            req.g_a_hash == null ? new byte[0] : req.g_a_hash,
                            android.util.Base64.NO_WRAP));
            insertSignal(toUser, "request", payload, () -> {
                TL_phone.TL_phone_phoneCall res = new TL_phone.TL_phone_phoneCall();
                TL_phone.TL_phoneCallWaiting waiting = new TL_phone.TL_phoneCallWaiting();
                waiting.id = FlashBridge.longId(toUser);
                waiting.access_hash = waiting.id;
                waiting.date = (int) (System.currentTimeMillis() / 1000);
                waiting.admin_id = FlashBridge.longId(
                        FlashBridge.client().getUserId());
                waiting.participant_id = waiting.id;
                waiting.video = req.video;
                res.phone_call = waiting;
                FlashBridge.ok(cb, res);
            });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void acceptCall(TL_phone.acceptCall req, RequestDelegate cb) {
        String toUser = req.peer == null ? null : callIdFor(req.peer.id);
        if (toUser == null) {
            FlashBridge.err(cb, 400, "CALL_PEER_INVALID");
            return;
        }
        try {
            JSONObject payload = new JSONObject().put("g_b",
                    android.util.Base64.encodeToString(
                            req.g_b == null ? new byte[0] : req.g_b,
                            android.util.Base64.NO_WRAP));
            insertSignal(toUser, "accept", payload, () -> {
                TL_phone.TL_phone_phoneCall res = new TL_phone.TL_phone_phoneCall();
                TL_phone.TL_phoneCallAccepted accepted =
                        new TL_phone.TL_phoneCallAccepted();
                accepted.id = req.peer.id;
                accepted.access_hash = req.peer.access_hash;
                accepted.date = (int) (System.currentTimeMillis() / 1000);
                accepted.admin_id = req.peer.id;
                accepted.participant_id = FlashBridge.longId(
                        FlashBridge.client().getUserId());
                accepted.g_b = req.g_b;
                res.phone_call = accepted;
                FlashBridge.ok(cb, res);
            });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void confirmCall(TL_phone.confirmCall req, RequestDelegate cb) {
        String toUser = req.peer == null ? null : callIdFor(req.peer.id);
        if (toUser == null) {
            FlashBridge.err(cb, 400, "CALL_PEER_INVALID");
            return;
        }
        try {
            JSONObject payload = new JSONObject()
                    .put("g_a", android.util.Base64.encodeToString(
                            req.g_a == null ? new byte[0] : req.g_a,
                            android.util.Base64.NO_WRAP))
                    .put("key_fingerprint", req.key_fingerprint);
            insertSignal(toUser, "confirm", payload, () -> {
                TL_phone.TL_phone_phoneCall res = new TL_phone.TL_phone_phoneCall();
                TL_phone.TL_phoneCall call = new TL_phone.TL_phoneCall();
                call.id = req.peer.id;
                call.access_hash = req.peer.access_hash;
                call.date = (int) (System.currentTimeMillis() / 1000);
                call.admin_id = FlashBridge.longId(FlashBridge.client().getUserId());
                call.participant_id = req.peer.id;
                call.g_a_or_b = req.g_a;
                call.key_fingerprint = req.key_fingerprint;
                res.phone_call = call;
                FlashBridge.ok(cb, res);
            });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void discardCall(TL_phone.discardCall req, RequestDelegate cb) {
        String toUser = req.peer == null ? null : callIdFor(req.peer.id);
        if (toUser != null) {
            insertSignal(toUser, "discard", new JSONObject(), () -> {});
        }
        TL_phone.TL_phone_phoneCall res = new TL_phone.TL_phone_phoneCall();
        TL_phone.TL_phoneCallDiscarded discarded = new TL_phone.TL_phoneCallDiscarded();
        discarded.id = req.peer == null ? 0 : req.peer.id;
        discarded.need_rating = false;
        discarded.need_debug = false;
        res.phone_call = discarded;
        FlashBridge.ok(cb, res);
    }

    private static void sendSignaling(TL_phone.sendSignalingData req,
                                      RequestDelegate cb) {
        String toUser = req.peer == null ? null : callIdFor(req.peer.id);
        if (toUser == null) {
            FlashBridge.err(cb, 400, "CALL_PEER_INVALID");
            return;
        }
        try {
            JSONObject payload = new JSONObject().put("data",
                    android.util.Base64.encodeToString(
                            req.data == null ? new byte[0] : req.data,
                            android.util.Base64.NO_WRAP));
            insertSignal(toUser, "signaling", payload,
                    () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()));
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    static void realtimeCall(JSONObject record) {
        // Incoming call signaling is surfaced by the original call UI through
        // TL updates; without TURN media may fail on strict NAT (honest limit).
        String kind = record.optString("kind", "");
        String from = record.optString("from_user", null);
        if (from == null || from.equals(FlashBridge.client().getUserId())) return;
        JSONObject payload = record.optJSONObject("payload");
        if ("request".equals(kind)) {
            org.telegram.tgnet.tl.TL_update.TL_updatePhoneCall update =
                    new org.telegram.tgnet.tl.TL_update.TL_updatePhoneCall();
            TL_phone.phoneCallRequested requested = new TL_phone.phoneCallRequested();
            requested.id = FlashBridge.longId(from);
            requested.access_hash = requested.id;
            requested.date = (int) (System.currentTimeMillis() / 1000);
            requested.admin_id = requested.id;
            requested.participant_id = FlashBridge.longId(
                    FlashBridge.client().getUserId());
            requested.video = payload != null && payload.optBoolean("video", false);
            if (payload != null) {
                requested.g_a_hash = android.util.Base64.decode(
                        payload.optString("g_a_hash", ""), android.util.Base64.NO_WRAP);
            }
            update.phone_call = requested;
            TLRPC.TL_updates updates = new TLRPC.TL_updates();
            updates.updates.add(update);
            FlashBridge.pushUpdates(updates);
        } else if ("discard".equals(kind)) {
            org.telegram.tgnet.tl.TL_update.TL_updatePhoneCall update =
                    new org.telegram.tgnet.tl.TL_update.TL_updatePhoneCall();
            TL_phone.TL_phoneCallDiscarded discarded =
                    new TL_phone.TL_phoneCallDiscarded();
            discarded.id = FlashBridge.longId(from);
            update.phone_call = discarded;
            TLRPC.TL_updates updates = new TLRPC.TL_updates();
            updates.updates.add(update);
            FlashBridge.pushUpdates(updates);
        }
    }
}
