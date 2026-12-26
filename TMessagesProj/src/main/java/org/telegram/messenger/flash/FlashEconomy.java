package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_feed;
import org.telegram.tgnet.tl.TL_stats;
import org.telegram.tgnet.tl.TL_payments;
import org.telegram.tgnet.tl.TL_phone;
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.tgnet.tl.TL_update;

import java.util.ArrayList;
import java.util.UUID;

/**
 * Stars/gifts/premium usernames/BotFather/bots/calls/transcription/translation
 * behind original screens. Payment/TURN/SFU/provider keys are honest blockers,
 * never fake success.
 */
public final class FlashEconomy {

    private FlashEconomy() {}

    static boolean handle(int account, TLObject request, RequestDelegate cb) {
        // Calls/live + transcription/translation live in FlashCalls/FlashAi
        // (v23: fixed call_signals columns/kinds, TURN/SFU config, quotas).
        if (FlashAi.handle(request, cb)) return true;
        if (FlashCalls.handle(request, cb)) return true;
        if (request instanceof TLRPC.TL_payments_getStarsRevenueStats) {
            earningsStatus((TLRPC.TL_payments_getStarsRevenueStats) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_payments_withdrawStarsRevenueToWallet) {
            earningsWithdraw(cb);
            return true;
        }
        if (request instanceof TL_account.getTmpPassword) {
            // Internal earnings withdraw is authorised by the live
            // server session itself; there is no separate 2FA
            // password on this server, so the original password
            // screen must not dead-end the Withdraw button
            // (2026-12-26: tap did nothing). Issue the temporary
            // token the original flow expects; the withdraw RPC
            // re-checks the session and balance atomically.
            TL_account.tmpPassword res = new TL_account.tmpPassword();
            res.tmp_password = new byte[16];
            new java.security.SecureRandom().nextBytes(res.tmp_password);
            res.valid_until = (int) (System.currentTimeMillis() / 1000) + 300;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TL_stars.TL_payments_getStarsStatus) {
            starsStatus(cb);
            return true;
        }
        if (request instanceof TL_stars.TL_payments_getStarsTransactions) {
            starsStatus(cb);
            return true;
        }
        if (request instanceof TL_stars.TL_payments_getStarsTopupOptions) {
            // Real-money Stars plans from our server (v22). Until the owner
            // enables a provider + plans in Admin, list_payment_plans
            // returns configured=false and no plans, so the original
            // screen honestly shows no purchasable options.
            paymentPlans("stars", (configured, provider, plans) -> {
                org.telegram.tgnet.Vector<TL_stars.TL_starsTopupOption> options =
                        new org.telegram.tgnet.Vector<>(
                                TL_stars.TL_starsTopupOption::TLdeserialize);
                // Admin Stars prices always show in the original
                // screen; checkout itself is gated by the provider
                // (Vodafone Cash wallet set in Admin / Kashier).
                {
                    for (int i = 0; i < plans.length(); i++) {
                        JSONObject plan = plans.optJSONObject(i);
                        if (plan == null) continue;
                        TL_stars.TL_starsTopupOption option =
                                new TL_stars.TL_starsTopupOption();
                        option.stars = plan.optLong("stars_amount", 0);
                        option.currency = plan.optString("currency", "EGP");
                        option.amount = plan.optLong("amount_minor", 0);
                        options.objects.add(option);
                    }
                }
                FlashBridge.ok(cb, options);
            });
            return true;
        }
        if (request instanceof TL_stars.TL_payments_getStarsGiftOptions) {
            paymentPlans("stars", (configured, provider, plans) -> {
                org.telegram.tgnet.Vector<TL_stars.TL_starsGiftOption> options =
                        new org.telegram.tgnet.Vector<>(
                                TL_stars.TL_starsGiftOption::TLdeserialize);
                if (configured) {
                    for (int i = 0; i < plans.length(); i++) {
                        JSONObject plan = plans.optJSONObject(i);
                        if (plan == null) continue;
                        TL_stars.TL_starsGiftOption option =
                                new TL_stars.TL_starsGiftOption();
                        option.stars = plan.optLong("stars_amount", 0);
                        option.currency = plan.optString("currency", "EGP");
                        option.amount = plan.optLong("amount_minor", 0);
                        options.objects.add(option);
                    }
                }
                FlashBridge.ok(cb, options);
            });
            return true;
        }
        if (request instanceof TL_stars.TL_payments_getStarsGiveawayOptions) {
            // Stars-prize giveaways are not sold on our server (v1 is
            // Premium prizes only); honest empty list.
            org.telegram.tgnet.Vector<TL_stars.TL_starsGiveawayWinnersOption> empty =
                    new org.telegram.tgnet.Vector<>(
                            TL_stars.TL_starsGiveawayWinnersOption::TLdeserialize);
            FlashBridge.ok(cb, empty);
            return true;
        }
        if (request instanceof TLRPC.TL_payments_getGiveawayInfo) {
            giveawayInfo((TLRPC.TL_payments_getGiveawayInfo) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_payments_checkGiftCode) {
            checkGiftCode(((TLRPC.TL_payments_checkGiftCode) request).slug, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_payments_applyGiftCode) {
            applyGiftCode(((TLRPC.TL_payments_applyGiftCode) request).slug, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_payments_launchPrepaidGiveaway) {
            // Prepaid giveaways have no server model in v1: honest
            // refusal, never a fake launch.
            FlashBridge.err(cb, 400, "GIVEAWAY_PREPAID_UNAVAILABLE");
            return true;
        }
        if (request instanceof TLRPC.TL_payments_getPaymentForm) {
            paymentForm((TLRPC.TL_payments_getPaymentForm) request, cb);
            return true;
        }
        if (request instanceof TL_stars.TL_payments_sendStarsForm) {
            // Star-gift invoices are settled in our own Stars ledger on
            // our server (buy_gift_v2 / upgrade_gift / transfer_gift).
            sendStarsForm((TL_stars.TL_payments_sendStarsForm) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_payments_sendPaymentForm) {
            // Card data never goes through our server and a purchase is
            // never faked: activation is webhook-only after hosted checkout.
            FlashBridge.err(cb, 403, "PAYMENT_NOT_CONFIGURED");
            return true;
        }
        if (request instanceof TL_stars.getStarGifts) {
            starGifts(((TL_stars.getStarGifts) request).hash, cb);
            return true;
        }
        if (request instanceof TL_stars.getSavedStarGifts) {
            savedStarGifts((TL_stars.getSavedStarGifts) request, cb);
            return true;
        }
        if (request instanceof TL_stars.getSavedStarGift) {
            savedStarGiftByInputs((TL_stars.getSavedStarGift) request, cb);
            return true;
        }
        if (request instanceof TL_stars.getUniqueStarGift) {
            uniqueStarGift((TL_stars.getUniqueStarGift) request, cb);
            return true;
        }
        if (request instanceof TL_stars.getResaleStarGifts) {
            resaleStarGifts((TL_stars.getResaleStarGifts) request, cb);
            return true;
        }
        if (request instanceof TL_stars.getResaleStarGiftsMerged) {
            resaleStarGiftsMerged(
                    (TL_stars.getResaleStarGiftsMerged) request, cb);
            return true;
        }
        if (request instanceof TL_stars.updateStarGiftPrice) {
            updateGiftPrice((TL_stars.updateStarGiftPrice) request, cb);
            return true;
        }
        if (request instanceof TL_stars.toggleStarGiftsPinnedToTop) {
            pinGifts((TL_stars.toggleStarGiftsPinnedToTop) request, cb);
            return true;
        }
        if (request instanceof TL_stars.toggleChatStarGiftNotifications) {
            chatGiftNotifications(
                    (TL_stars.toggleChatStarGiftNotifications) request, cb);
            return true;
        }
        if (request instanceof TL_stars.getStarGiftUpgradeAttributes) {
            upgradeAttributes(
                    (TL_stars.getStarGiftUpgradeAttributes) request, cb);
            return true;
        }
        if (request instanceof TL_stars.getUniqueStarGiftValueInfo) {
            uniqueGiftValueInfo(
                    (TL_stars.getUniqueStarGiftValueInfo) request, cb);
            return true;
        }
        if (request instanceof TL_payments.TL_sendStarGiftOffer
                || request instanceof TL_payments.TL_resolveStarGiftOffer) {
            // Gift offers are deferred: the internal marketplace is
            // fixed-price only, so the original offer sheet gets an
            // honest refusal instead of a fake success.
            FlashBridge.err(cb, 403, "STARGIFT_OFFER_UNAVAILABLE");
            return true;
        }
        if (request instanceof TL_payments.TL_getStarGiftActiveAuctions) {
            // No auction gifts in the exact 12-gift catalog: honest
            // empty list so the original auctions tab finishes loading.
            FlashBridge.ok(cb,
                    new TL_payments.TL_starGiftActiveAuctions());
            return true;
        }
        if (request instanceof TL_payments.TL_getStarGiftAuctionState
                || request instanceof TL_payments
                        .TL_getStarGiftAuctionAcquiredGifts) {
            FlashBridge.err(cb, 400, "STARGIFT_AUCTION_UNAVAILABLE");
            return true;
        }
        if (request instanceof TL_stars.displayStarGift) {
            // Wallet hosting is the on-chain (TON) surface; our gifts
            // live on the profile already. Honest error, never fake.
            FlashBridge.err(cb, 403, "STARGIFT_WALLET_UNSUPPORTED");
            return true;
        }
        if (request instanceof TL_stars.getStarGiftCollections) {
            // No gift collections on our server yet: honest empty list.
            FlashBridge.ok(cb, new TL_stars.TL_starGiftCollections());
            return true;
        }
        if (request instanceof TL_stars.createStarGiftCollection
                || request instanceof TL_stars.updateStarGiftCollection
                || request instanceof TL_stars.deleteStarGiftCollection
                || request instanceof TL_stars.reorderStarGiftCollections) {
            FlashBridge.err(cb, 403, "GIFT_COLLECTIONS_UNAVAILABLE");
            return true;
        }
        if (request instanceof TL_stars.getCraftStarGifts) {
            craftStarGifts((TL_stars.getCraftStarGifts) request, cb);
            return true;
        }
        if (request instanceof TL_stars.craftStarGift) {
            craftStarGift((TL_stars.craftStarGift) request, cb);
            return true;
        }
        if (request instanceof TL_stars.checkCanSendGift) {
            checkCanSendGift((TL_stars.checkCanSendGift) request, cb);
            return true;
        }
        if (request instanceof TL_stars.getStarGiftUpgradePreview) {
            upgradePreview((TL_stars.getStarGiftUpgradePreview) request, cb);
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
            inlineBotResults((TLRPC.TL_messages_getInlineBotResults) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_sendInlineBotResult) {
            // Was a fake empty success: the chosen inline result was
            // never sent and the pending bubble hung.
            sendInlineBotResult(
                    (TLRPC.TL_messages_sendInlineBotResult) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getBotCallbackAnswer) {
            TLRPC.TL_messages_botCallbackAnswer res =
                    new TLRPC.TL_messages_botCallbackAnswer();
            res.message = "";
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_payments_getPremiumGiftCodeOptions) {
            premiumGiftCodeOptions(cb);
            return true;
        }
        return false;
    }

    // ---------- Stars / gifts ----------

    // ---------- Gram Earnings (internal, original screens) ----------
    // Earnings are the server Stars balance shown on the original
    // Gram Earnings screen; Withdraw moves the available part into
    // the internal GRAM wallet atomically on the server
    // (gram_earnings_withdraw: ledger both sides, idempotent, fee/
    // minimum/rate from Admin wallet config). No TON, no external
    // withdrawal is faked. Previously these TL requests were
    // unhandled (silent 406), so the balance showed but Withdraw
    // did nothing at all.
    private static TL_stars.StarsAmount tonAmount(long nano) {
        TL_stars.TL_starsTonAmount a = new TL_stars.TL_starsTonAmount();
        a.amount = nano;
        return a;
    }

    private static void earningsStatus(
            TLRPC.TL_payments_getStarsRevenueStats req,
            RequestDelegate cb) {
        try {
            FlashBridge.client().rpc("gram_earnings_status",
                    new JSONObject(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject o = rows != null && rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (o == null && rows != null
                                    && rows.length() > 0) {
                                try {
                                    o = new JSONObject(rows.optString(0));
                                } catch (Exception ignored) {}
                            }
                            TLRPC.TL_payments_starsRevenueStats res =
                                    new TLRPC.TL_payments_starsRevenueStats();
                            res.revenue_graph =
                                    new TL_stats.TL_statsGraphError();
                            TLRPC.TL_starsRevenueStatus st =
                                    new TLRPC.TL_starsRevenueStatus();
                            long available = o == null ? 0
                                    : o.optLong("available_nano", 0);
                            long current = o == null ? 0
                                    : o.optLong("current_nano", available);
                            long overall = o == null ? 0
                                    : o.optLong("overall_nano", current);
                            if (req.ton) {
                                st.available_balance = tonAmount(available);
                                st.current_balance = tonAmount(current);
                                st.overall_revenue = tonAmount(overall);
                            } else {
                                long rate = o == null ? 1_000_000_000L
                                        : Math.max(1, o.optLong(
                                                "nano_per_star",
                                                1_000_000_000L));
                                st.available_balance =
                                        TL_stars.StarsAmount.ofStars(
                                                available / rate);
                                st.current_balance =
                                        TL_stars.StarsAmount.ofStars(
                                                current / rate);
                                st.overall_revenue =
                                        TL_stars.StarsAmount.ofStars(
                                                overall / rate);
                            }
                            st.withdrawal_enabled = o != null
                                    && o.optBoolean("withdrawal_enabled",
                                            true);
                            res.status = st;
                            res.usd_rate = 0;
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500,
                                    "EARNINGS_STATUS_FAILED");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "EARNINGS_STATUS_FAILED");
        }
    }

    private static String earningsIdempotencyKey;

    private static void earningsWithdraw(RequestDelegate cb) {
        final int slot = FlashBridge.currentAccount();
        synchronized (FlashEconomy.class) {
            if (earningsIdempotencyKey == null) {
                earningsIdempotencyKey = "earnings-" + slot + "-"
                        + java.util.UUID.randomUUID();
            }
        }
        final String key = earningsIdempotencyKey;
        try {
            JSONObject args = new JSONObject()
                    .put("p_idempotency", key);
            FlashBridge.client().rpc("gram_earnings_withdraw", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            synchronized (FlashEconomy.class) {
                                if (key.equals(earningsIdempotencyKey)) {
                                    earningsIdempotencyKey = null;
                                }
                            }
                            JSONObject o = rows != null && rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (o != null && o.has("wallet_balance")) {
                                FlashWallet.noteBalance(slot,
                                        o.optLong("wallet_balance", 0));
                            }
                            FlashWallet.refresh(slot, null);
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                        @Override public void onError(int code, String msg) {
                            String m = msg == null ? "" : msg;
                            if (code > 0) {
                                synchronized (FlashEconomy.class) {
                                    if (key.equals(
                                            earningsIdempotencyKey)) {
                                        earningsIdempotencyKey = null;
                                    }
                                }
                            }
                            if (m.contains("earnings_too_small")
                                    || m.contains("nothing_to_withdraw")) {
                                FlashBridge.err(cb, 400,
                                        "AVAILABLE_BALANCE_TOO_SMALL");
                            } else if (m.contains("wallet_frozen")) {
                                FlashBridge.err(cb, 403,
                                        "WALLET_UNAVAILABLE");
                            } else if (m.contains(
                                    "withdrawal_disabled")) {
                                FlashBridge.err(cb, 403,
                                        "FEATURE_DISABLED");
                            } else {
                                FlashBridge.err(cb, 500,
                                        "EARNINGS_WITHDRAW_FAILED");
                            }
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "EARNINGS_WITHDRAW_FAILED");
        }
    }

    private static void starsStatus(RequestDelegate cb) {
        // Balance + history from flash_stars_history: when the user
        // enabled "hide channel name" in Privacy, the server already
        // replaced channel/post titles with the generic "Channel"
        // (amount and date untouched), so this screen can never
        // render the real name.
        try {
            JSONObject args = new JSONObject()
                    .put("p_limit", 50).put("p_offset", 0);
            FlashBridge.client().rpc("flash_stars_history", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject res0 = null;
                            try {
                                Object v = rows.length() > 0
                                        ? rows.opt(0) : null;
                                if (v instanceof JSONObject) {
                                    res0 = (JSONObject) v;
                                } else if (v instanceof String) {
                                    res0 = new JSONObject((String) v);
                                }
                            } catch (Exception ignored) {}
                            TL_stars.TL_payments_starsStatus res =
                                    new TL_stars.TL_payments_starsStatus();
                            res.balance = TL_stars.StarsAmount.ofStars(
                                    res0 == null ? 0
                                            : res0.optLong("balance", 0));
                            res.next_offset = "";
                            if (res0 != null) {
                                FlashBridge.noteStarsHistoryPrivacy(
                                        res0.optBoolean("hide_channel",
                                                false));
                                JSONArray history =
                                        res0.optJSONArray("history");
                                if (history != null) {
                                    for (int i = 0;
                                            i < history.length(); i++) {
                                        JSONObject entry =
                                                history.optJSONObject(i);
                                        if (entry == null) continue;
                                        TL_stars.TL_starsTransaction tx =
                                                new TL_stars
                                                        .TL_starsTransaction();
                                        tx.id = entry.optString("id", "");
                                        tx.amount = TL_stars.StarsAmount
                                                .ofStars(entry.optLong(
                                                        "delta", 0));
                                        tx.date = (int) FlashBridge
                                                .epochSeconds(entry
                                                        .optString(
                                                                "created_at",
                                                                null));
                                        tx.title = entry.optString(
                                                "title", "");
                                        tx.description = "";
                                        tx.peer = new TL_stars
                                                .TL_starsTransactionPeerUnsupported();
                                        res.history.add(tx);
                                    }
                                }
                            }
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            TL_stars.TL_payments_starsStatus res =
                                    new TL_stars.TL_payments_starsStatus();
                            res.balance = TL_stars.StarsAmount.ofStars(0);
                            res.next_offset = "";
                            FlashBridge.ok(cb, res);
                        }
                    });
        } catch (Exception e) {
            TL_stars.TL_payments_starsStatus res =
                    new TL_stars.TL_payments_starsStatus();
            res.balance = TL_stars.StarsAmount.ofStars(0);
            res.next_offset = "";
            FlashBridge.ok(cb, res);
        }
    }

    private static TL_stars.TL_starGift toStarGift(JSONObject row) {
        return toStarGift(row, 0, 0);
    }

    private static TL_stars.TL_starGift toStarGift(JSONObject row,
                                                   long resaleCount,
                                                   long resaleMin) {
        TL_stars.TL_starGift gift = new TL_stars.TL_starGift();
        gift.id = FlashBridge.longId(row.optString("id"));
        gift.gift_id = gift.id;
        gift.stars = row.optLong("stars_price", 0);
        gift.convert_stars = row.isNull("convert_stars")
                ? 0 : row.optLong("convert_stars", 0);
        gift.title = row.optString("name", "");
        gift.slug = row.optString("slug", "");
        if (!gift.title.isEmpty()) gift.flags |= 1 << 5; // title present
        if (!row.isNull("upgrade_stars")) {
            gift.can_upgrade = true;
            gift.upgrade_stars = row.optLong("upgrade_stars", 0);
            // Upgraded copies can be worn on the profile/name, which is
            // what peer_color_available means to the original screens.
            // availability_resale stays 0: there are no resale listings,
            // so the store never duplicates a gift as a resale lot.
            gift.peer_color_available = true;
        }
        if (!row.isNull("supply_total")) {
            int stock = row.optInt("supply_total", 0);
            gift.limited = true;
            gift.availability_total = stock;
            gift.availability_issued = row.optInt("supply_minted", 0);
            gift.availability_remains = Math.max(0,
                    stock - gift.availability_issued);
            gift.sold_out = gift.availability_remains == 0;
        }
        if (resaleCount > 0) {
            // flag 16 carries availability_resale + resell_min_stars;
            // without it the store never shows the market entry.
            gift.flags |= 16;
            gift.availability_resale = resaleCount;
            gift.resell_min_stars = resaleMin;
        }
        gift.crafted = row.optBoolean("is_craft_only", false);
        gift.craft_chance_permille =
                row.optInt("craft_chance_permille", 0);
        gift.sticker = giftDocument(row);
        return gift;
    }

    /**
     * Original animated-gift sticker document backed by our storage:
     * animation_url is a public content-bucket URL (gifts/<slug>.tgs);
     * FlashFiles turns bucket/path into the file_reference the original
     * downloader + RLottie renderer already understand.
     *
     * Gift-artwork fix (2026-12-22): the catalog PNG (preview_url /
     * media_url, gifts/<slug>.png) is attached as the document thumb.
     * Without thumbs every original gift cell (profile grid, catalog,
     * send sheet, resale, chat tile) painted only the backdrop until
     * the .tgs finished downloading through the file pool -- blank
     * coloured cards, artwork appearing only after opening detail.
     * With the thumb the real artwork paints instantly from the same
     * original cell while the animation loads / from cache after.
     * A gift with only a PNG (no animation) uses it as the sticker
     * document itself instead of an empty document.
     */
    // Package-private: FlashThemes resolves worn/apply-style gift
    // document ids (getCustomEmojiDocuments) through the same mapping.
    static TLRPC.Document giftDocument(JSONObject row) {
        if (row == null) return emptyDocument();
        String[] anim = storageParts(row.optString("animation_url", ""));
        String[] thumb = storageParts(row.optString("preview_url", ""));
        if (thumb == null) {
            thumb = storageParts(row.optString("media_url", ""));
        }
        if (thumb == null && anim != null
                && (anim[1].endsWith(".tgs")
                    || anim[1].endsWith(".json"))) {
            // Old chat gift snapshots carry only animation_url; the
            // catalog PNG sits beside it (gifts/<slug>.png).
            thumb = new String[]{anim[0], anim[1].substring(0,
                    anim[1].lastIndexOf('.')) + ".png"};
        }
        if (anim == null) anim = thumb;
        if (anim == null) return emptyDocument();
        String bucket = anim[0];
        String path = anim[1];
        String name = path.substring(path.lastIndexOf('/') + 1);
        String mime = FlashFiles.mime(name,
                "tgs".equals(row.optString("animation_type", ""))
                        ? "application/x-tgsticker" : "");
        long size = row.optLong("animation_size", 0);
        if (!name.endsWith(".tgs") && !name.endsWith(".json")) size = 0;
        JSONObject media = FlashFiles.mediaJson(bucket, path, mime,
                512, 512, 0, size, name, "sticker");
        if (thumb != null && !thumb[1].equals(path)) {
            try {
                media.put("thumb_bucket", thumb[0])
                        .put("thumb_path", thumb[1])
                        .put("thumb_mime", "image/png")
                        .put("thumb_width", 512)
                        .put("thumb_height", 512)
                        .put("thumb_size_bytes",
                                Math.max(1, row.optLong(
                                        "preview_size", 10240)));
            } catch (Exception ignored) {}
        }
        TLRPC.TL_document document = FlashFiles.document(media);
        return document != null ? document : emptyDocument();
    }

    /** Public storage URL -> {bucket, path}, or null. */
    static String[] storageParts(String url) {
        if (url == null || url.isEmpty() || "null".equals(url)) return null;
        if (url.startsWith("asset://")) {
            // Artwork bundled in the APK (seeded crafted gifts until
            // animated artwork is uploaded from the Admin app).
            return new String[]{"flashassets",
                    url.substring("asset://".length())};
        }
        String marker = "/storage/v1/object/public/";
        int at = url.indexOf(marker);
        if (at < 0) return null;
        String rest = url.substring(at + marker.length());
        int query = rest.indexOf('?');
        if (query >= 0) rest = rest.substring(0, query);
        int slash = rest.indexOf('/');
        if (slash <= 0 || slash == rest.length() - 1) return null;
        return new String[]{rest.substring(0, slash),
                rest.substring(slash + 1)};
    }

    // Gift artwork already asked of FileLoader this process, by
    // document id + thumb location id, so grid/catalog/detail/chat
    // re-opens paint from the on-disk cache instead of re-queueing.
    private static final java.util.Set<Long> giftArtworkPrefetched =
            java.util.Collections.newSetFromMap(
                    new java.util.concurrent.ConcurrentHashMap<>());

    /**
     * Warm the original file cache for gift artwork (animation +
     * PNG thumb) as soon as catalog/owned rows land -- bootstrap
     * gifts home, catalog, profile grid, resale -- so the first
     * paint is the real artwork, never a blank backdrop card.
     * Low priority: visible cells still jump the queue, and
     * FileLoader dedupes by file name against cell downloads.
     */
    static void prefetchGiftArtwork(JSONArray catalogRows,
                                    JSONArray ownedRows) {
        try {
            FileLoader loader = FileLoader.getInstance(
                    FlashBridge.currentAccount());
            if (catalogRows != null) {
                for (int i = 0; i < catalogRows.length(); i++) {
                    JSONObject row = catalogRows.optJSONObject(i);
                    if (row != null) prefetchGiftDocument(loader,
                            giftDocument(row));
                }
            }
            if (ownedRows != null) {
                for (int i = 0; i < ownedRows.length(); i++) {
                    JSONObject row = ownedRows.optJSONObject(i);
                    JSONObject catalog = row == null ? null
                            : row.optJSONObject("gifts_catalog");
                    if (catalog != null) prefetchGiftDocument(loader,
                            giftDocument(catalog));
                }
            }
        } catch (Throwable ignored) {
            // Prefetch is best-effort; cells load on demand as before.
        }
    }

    private static void prefetchGiftDocument(FileLoader loader,
                                             TLRPC.Document document) {
        if (document == null || document.id == 0) return;
        if (giftArtworkPrefetched.add(document.id)) {
            loader.loadFile(document, "flash-gift-prefetch",
                    FileLoader.PRIORITY_LOW, 1);
        }
        if (document.thumbs != null) {
            for (TLRPC.PhotoSize thumb : document.thumbs) {
                ImageLocation location = ImageLocation.getForDocument(
                        thumb, document);
                if (location != null && location.location != null
                        && giftArtworkPrefetched.add(
                                -location.location.volume_id)) {
                    loader.loadFile(location, "flash-gift-prefetch",
                            "png", FileLoader.PRIORITY_LOW, 1);
                }
            }
        }
    }

    private static TLRPC.TL_documentEmpty emptyDocument() {
        TLRPC.TL_documentEmpty document = new TLRPC.TL_documentEmpty();
        document.id = 0;
        return document;
    }

    // Gift store cache (speed round 2): catalog + resale lots are
    // independent reads that used to chain sequentially on every
    // gift-sheet open, and the hash check happened only after
    // both fetches. Parallel wave + 20 s cache/coalesce now;
    // Admin publish/price edits appear within 20 s (or instantly
    // on a fresh process), resale changes likewise.
    private static volatile JSONArray[] starGiftsCache;
    private static volatile long starGiftsCacheAt;
    private static boolean starGiftsInFlight;
    private static final java.util.List<Object[]> starGiftsWaiters =
            new java.util.ArrayList<>();

    private static void starGifts(int clientHash, RequestDelegate cb) {
        JSONArray[] cached = starGiftsCache;
        if (cached != null && System.currentTimeMillis()
                - starGiftsCacheAt < 20_000L) {
            buildStarGifts(cached[0], cached[1], clientHash, cb);
            return;
        }
        synchronized (FlashEconomy.class) {
            if (starGiftsInFlight) {
                starGiftsWaiters.add(new Object[]{clientHash, cb,
                        FlashBridge.currentAccount()});
                return;
            }
            starGiftsInFlight = true;
            starGiftsWaiters.add(new Object[]{clientHash, cb,
                    FlashBridge.currentAccount()});
        }
        final JSONArray[] rowsHolder = new JSONArray[1];
        final JSONArray[] lotsHolder = new JSONArray[1];
        java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger(2);
        Runnable join = () -> {
            if (pending.decrementAndGet() > 0) return;
            java.util.List<Object[]> waiters;
            synchronized (FlashEconomy.class) {
                if (rowsHolder[0] != null) {
                    starGiftsCache = new JSONArray[]{
                            rowsHolder[0],
                            lotsHolder[0] == null
                                    ? new JSONArray() : lotsHolder[0]};
                    starGiftsCacheAt = System.currentTimeMillis();
                }
                starGiftsInFlight = false;
                waiters = new java.util.ArrayList<>(starGiftsWaiters);
                starGiftsWaiters.clear();
            }
            for (Object[] waiter : waiters) {
                int hash = (Integer) waiter[0];
                RequestDelegate waiterCb = (RequestDelegate) waiter[1];
                int waiterAccount = waiter.length > 2
                        ? (Integer) waiter[2]
                        : FlashBridge.currentAccount();
                // Deliver as the waiter's account, not the fetcher's.
                FlashSupabaseClient.withAccount(waiterAccount, () -> {
                    if (rowsHolder[0] == null) {
                        TL_stars.TL_starGifts res =
                                new TL_stars.TL_starGifts();
                        res.hash = 1;
                        FlashBridge.ok(waiterCb, res);
                    } else {
                        buildStarGifts(rowsHolder[0],
                                lotsHolder[0] == null
                                        ? new JSONArray() : lotsHolder[0],
                                hash, waiterCb);
                    }
                });
            }
        };
        FlashBridge.client().select("gifts_catalog",
                "is_active=eq.true&select=*&order=stars_price.asc",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        rowsHolder[0] = rows;
                        join.run();
                    }
                    @Override public void onError(int code, String msg) {
                        join.run();
                    }
                });
        FlashBridge.client().select("gift_ownership",
                "status=eq.owned&resale_stars=not.is.null"
                        + "&serial_number=not.is.null"
                        + "&select=gift_id,resale_stars"
                        + "&limit=1000",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray lots) {
                        lotsHolder[0] = lots;
                        join.run();
                    }
                    @Override public void onError(int code, String msg) {
                        lotsHolder[0] = new JSONArray();
                        join.run();
                    }
                });
    }

    private static void buildStarGifts(JSONArray rows, JSONArray lots,
                                       int clientHash,
                                       RequestDelegate cb) {
        java.util.HashMap<String, long[]> resale =
                new java.util.HashMap<>();
        for (int i = 0; i < lots.length(); i++) {
            JSONObject lot = lots.optJSONObject(i);
            if (lot == null) continue;
            String giftId = lot.optString("gift_id", "");
            long price = lot.optLong("resale_stars", 0);
            long[] agg = resale.get(giftId);
            if (agg == null) {
                resale.put(giftId, new long[]{1, price});
            } else {
                agg[0]++;
                if (price > 0 && (agg[1] == 0 || price < agg[1])) {
                    agg[1] = price;
                }
            }
        }
        TL_stars.TL_starGifts res = new TL_stars.TL_starGifts();
        long hash = rows.length();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            long[] agg = resale.get(row.optString("id", ""));
            res.gifts.add(toStarGift(row,
                    agg == null ? 0 : agg[0],
                    agg == null ? 0 : agg[1]));
            hash = hash * 1000003L
                    + FlashBridge.epochSeconds(
                            row.optString("updated_at", null))
                    + row.optLong("stars_price", 0)
                    + row.optLong("supply_minted", 0)
                    + (agg == null ? 0 : agg[0] * 31 + agg[1]);
        }
        prefetchGiftArtwork(rows, null);
        res.hash = (int) (hash & 0x7fffffffL);
        if (clientHash != 0 && clientHash == res.hash) {
            FlashBridge.ok(cb, new TL_stars.TL_starGiftsNotModified());
            return;
        }
        FlashBridge.ok(cb, res);
    }

    /**
     * Gift caption as original textWithEntities, or null when there is
     * no caption. Whitespace-only = no caption (never an empty bubble);
     * entities (bold/custom emoji/mention...) ride along from
     * message_entities (v65) -- they used to be dropped at send time,
     * so a formatted caption lost its formatting everywhere.
     */
    static TLRPC.TL_textWithEntities giftCaption(JSONObject row) {
        if (row == null) return null;
        String message = row.optString("message", "");
        if (message == null || message.trim().isEmpty()
                || "null".equals(message)) {
            return null;
        }
        return FlashBridge.textWithEntities(message,
                row.optJSONArray("message_entities"));
    }

    /** One owned gift row (+ its catalog row) as an original SavedStarGift. */
    private static TL_stars.TL_savedStarGift toSavedGift(JSONObject row) {
        JSONObject catalog = row.optJSONObject("gifts_catalog");
        TL_stars.TL_savedStarGift saved = new TL_stars.TL_savedStarGift();
        saved.date = (int) FlashBridge.epochSeconds(
                row.optString("created_at", null));
        boolean collectible = !row.isNull("serial_number");
        if (collectible && catalog != null) {
            saved.gift = toUniqueGift(row, catalog);
        } else if (catalog != null) {
            TL_stars.TL_starGift gift = toStarGift(catalog);
            // A plain owned gift is addressed by saved_id, never by slug:
            // getInputStarGift prefers slug when present, and the catalog
            // slug alone does not identify this ownership row.
            gift.slug = "";
            saved.gift = gift;
        } else {
            saved.gift = new TL_stars.TL_starGift();
            saved.gift.sticker = emptyDocument();
            saved.gift.title = "";
            saved.gift.slug = "";
        }
        saved.saved_id = FlashBridge.longId(row.optString("id"));
        saved.flags |= 1 << 11; // saved_id present
        // Gift-action identity fix (2026-12-22): the original detail
        // sheet addresses a user-profile gift as
        // TL_inputSavedStarGiftUser(msg_id = savedStarGift.msg_id).
        // msg_id was never set, so Hide/Transfer/Convert/Delete/
        // Upgrade from the profile grid resolved ownership null ->
        // GIFT_NOT_FOUND ("This gift is not available right now.")
        // for a gift the user plainly owns. Carry the ownership
        // identity in msg_id (intId registers the reverse mapping);
        // resolveOwnership checks gift_ownership before the chat
        // service-message path, so both origins resolve.
        saved.msg_id = FlashBridge.intId(row.optString("id"));
        saved.flags |= 8; // msg_id present
        boolean hidden = row.optBoolean("name_hidden", false);
        saved.name_hidden = hidden;
        if (hidden) saved.flags |= 1;
        String from = row.optString("acquired_from", "");
        if (!hidden && !from.isEmpty() && !"null".equals(from)) {
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = FlashBridge.longId(from);
            saved.from_id = peer;
            saved.flags |= 2;
        }
        TLRPC.TL_textWithEntities caption = giftCaption(row);
        if (caption != null) {
            saved.message = caption;
            saved.flags |= 4;
        }
        saved.unsaved = !row.optBoolean("is_displayed", true);
        if (saved.unsaved) saved.flags |= 1 << 5;
        saved.pinned_to_top = row.optBoolean("pinned_to_top", false)
                && !saved.unsaved;
        if (saved.pinned_to_top) saved.flags |= 1 << 12;
        if (collectible) {
            saved.gift_num = row.optInt("serial_number", 0);
            saved.flags |= 1 << 19;
            // Transferring our collectibles costs no Stars.
            saved.transfer_stars = 0;
            saved.flags |= 1 << 8;
        } else if (catalog != null && !catalog.isNull("convert_stars")) {
            saved.convert_stars = catalog.optLong("convert_stars", 0);
            saved.flags |= 16;
        }
        if (!collectible && catalog != null
                && !catalog.isNull("upgrade_stars")) {
            saved.can_upgrade = true;
            saved.flags |= 1 << 10;
            saved.upgrade_stars = catalog.optLong("upgrade_stars", 0);
            saved.flags |= 1 << 6;
        }
        // Craft entry: the original sheet shows Craft only when
        // can_craft_at > 0 on a non-crafted unique gift we own.
        if (collectible && !row.optBoolean("is_crafted", false)
                && !row.isNull("can_craft_at")) {
            saved.can_craft_at = (int) FlashBridge.epochSeconds(
                    row.optString("can_craft_at", null));
            if (saved.can_craft_at > 0) saved.flags |= 1 << 20;
        }
        return saved;
    }

    /**
     * An upgraded (serial-numbered) owned gift as an original unique
     * collectible. Without this the profile/name color picker and the
     * gift store "Mine" tab, which only list TL_starGiftUnique, could
     * never show an upgraded gift. Slug is "<catalog slug>-<serial>".
     */
    // Package-private: FlashThemes rebuilds the QR share-theme gift
    // from the same mapping, so the tile, the profile and the QR
    // backdrop can never disagree about one collectible.
    static TL_stars.TL_starGiftUnique toUniqueGift(
            JSONObject own, JSONObject catalog) {
        TL_stars.TL_starGiftUnique gift = new TL_stars.TL_starGiftUnique();
        gift.id = FlashBridge.longId(own.optString("id"));
        gift.gift_id = FlashBridge.longId(catalog.optString("id"));
        gift.title = catalog.optString("name", "");
        int serial = own.optInt("serial_number", 0);
        gift.num = serial;
        gift.slug = catalog.optString("slug", "") + "-" + serial;
        gift.stars = catalog.optLong("stars_price", 0);
        gift.limited = true;
        gift.peer_color_available = true;
        gift.availability_issued = catalog.optInt("supply_minted", 0);
        gift.availability_total = catalog.optInt("supply_total", 0);
        gift.availability_remains = Math.max(0,
                gift.availability_total - gift.availability_issued);
        gift.sticker = giftDocument(catalog);
        String owner = own.optString("owner_id", "");
        String ownerChat = own.optString("owner_chat_id", "");
        if (!owner.isEmpty() && !"null".equals(owner)) {
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = FlashBridge.longId(owner);
            gift.owner_id = peer;
            gift.flags |= 1; // owner_id present
            gift.my_sale = owner.equals(FlashBridge.client().getUserId())
                    && !own.isNull("resale_stars");
        } else if (!ownerChat.isEmpty() && !"null".equals(ownerChat)) {
            // Channel/group-owned collectible: owner peer is the chat.
            TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
            peer.channel_id = FlashBridge.longId(ownerChat);
            gift.owner_id = peer;
            gift.flags |= 1;
        }
        if (!own.isNull("resale_stars")) {
            gift.resell_amount = new ArrayList<>();
            gift.resell_amount.add(TL_stars.StarsAmount.ofStars(
                    own.optLong("resale_stars", 0)));
        }
        gift.crafted = own.optBoolean("is_crafted", false);
        int craftChance = own.isNull("craft_chance_permille")
                ? catalog.optInt("craft_chance_permille", 0)
                : own.optInt("craft_chance_permille", 0);
        if (!gift.crafted && craftChance > 0) {
            gift.craft_chance_permille = craftChance;
            gift.flags |= 1 << 16; // craft_chance_permille present
        }
        if (!own.isNull("value_stars")) {
            gift.value_amount = own.optLong("value_stars", 0);
            gift.value_currency = "XTR";
            gift.flags |= 1 << 8; // value present
        }
        JSONObject craftModel = own.optJSONObject("gift_craft_models");
        TL_stars.starGiftAttributeModel model =
                new TL_stars.starGiftAttributeModel();
        model.name = craftModel != null
                ? craftModel.optString("name", gift.title) : gift.title;
        model.crafted = gift.crafted;
        model.document = gift.sticker;
        TL_stars.TL_starGiftAttributeRarity rarity =
                new TL_stars.TL_starGiftAttributeRarity();
        String r = craftModel != null
                ? craftModel.optString("rarity",
                        catalog.optString("rarity", "common"))
                : catalog.optString("rarity", "common");
        rarity.permille = "legendary".equals(r) ? 10
                : "epic".equals(r) ? 50
                : "rare".equals(r) ? 200
                : "uncommon".equals(r) ? 400 : 1000;
        model.rarity = rarity;
        gift.attributes.add(model);
        // Backdrop + pattern, without which a collectible styles
        // nothing: the QR sheet fell back to grey with no floating
        // symbols, and profile/name colour had no colours to take.
        // The backdrop is one of the original share-theme palette
        // entries, chosen deterministically by catalog slug (same
        // gift, same colours, every device); the pattern symbol is
        // the gift's own animation, as its model is.
        TLRPC.TL_shareThemeBackdropOption backdrop =
                FlashThemes.shareBackdropFor(catalog.optString("slug", ""));
        TL_stars.starGiftAttributeBackdrop backdropAttr =
                new TL_stars.starGiftAttributeBackdrop();
        backdropAttr.name = backdrop.name;
        backdropAttr.backdrop_id = backdrop.backdrop_id;
        backdropAttr.center_color = backdrop.center_color;
        backdropAttr.edge_color = backdrop.edge_color;
        backdropAttr.pattern_color = backdrop.pattern_color;
        backdropAttr.text_color = backdrop.text_color;
        // A crafted copy wears its model's backdrop/pattern (admin-set),
        // falling back to the deterministic catalog backdrop.
        JSONObject modelBackdrop = craftModel == null ? null
                : craftModel.optJSONObject("backdrop");
        if (modelBackdrop != null && modelBackdrop.length() > 0) {
            backdropAttr.name = modelBackdrop.optString("name",
                    backdropAttr.name);
            backdropAttr.center_color = modelBackdrop.optInt(
                    "center_color", backdropAttr.center_color);
            backdropAttr.edge_color = modelBackdrop.optInt(
                    "edge_color", backdropAttr.edge_color);
            backdropAttr.pattern_color = modelBackdrop.optInt(
                    "pattern_color", backdropAttr.pattern_color);
            backdropAttr.text_color = modelBackdrop.optInt(
                    "text_color", backdropAttr.text_color);
        }
        backdropAttr.crafted = gift.crafted;
        backdropAttr.rarity = rarity;
        gift.attributes.add(backdropAttr);
        TL_stars.starGiftAttributePattern pattern =
                new TL_stars.starGiftAttributePattern();
        pattern.name = craftModel != null
                && !craftModel.optString("pattern_name", "").isEmpty()
                ? craftModel.optString("pattern_name") : gift.title;
        pattern.crafted = gift.crafted;
        pattern.document = gift.sticker;
        pattern.rarity = rarity;
        gift.attributes.add(pattern);
        // PeerColorActivity (My Gifts / Apply Style) only accepts a
        // gift whose peer_color is a TL_peerColorCollectible; without
        // it tapping an owned collectible silently did nothing.
        TLRPC.TL_peerColorCollectible peerColor =
                new TLRPC.TL_peerColorCollectible();
        peerColor.collectible_id = gift.id;
        peerColor.gift_emoji_id = gift.sticker == null ? 0 : gift.sticker.id;
        // profile-emoji: accent/background/dark + FLAG_11, else
        // peer_color vanished on DB round-trip / colours were black.
        peerColor.background_emoji_id = peerColor.gift_emoji_id;
        peerColor.accent_color = backdropAttr.center_color;
        peerColor.dark_accent_color = backdropAttr.edge_color;
        peerColor.flags |= 1;
        peerColor.flags |= 1 << 1;
        peerColor.colors = new ArrayList<>();
        peerColor.colors.add(backdropAttr.center_color);
        peerColor.colors.add(backdropAttr.edge_color);
        peerColor.colors.add(backdropAttr.pattern_color);
        peerColor.dark_colors = new ArrayList<>(peerColor.colors);
        gift.peer_color = peerColor;
        gift.flags |= 1 << 11; // peer_color present
        return gift;
    }

    /** Original getSavedStarGifts category of one owned row. */
    private static boolean savedGiftExcluded(TL_stars.getSavedStarGifts req,
                                             JSONObject row) {
        if (req == null) return false;
        JSONObject catalog = row.optJSONObject("gifts_catalog");
        boolean unique = !row.isNull("serial_number");
        boolean upgradable = !unique && catalog != null
                && !catalog.isNull("upgrade_stars");
        boolean limited = !unique && !upgradable && catalog != null
                && !catalog.isNull("supply_total");
        boolean unlimited = !unique && !upgradable && !limited;
        if (unique && req.exclude_unique) return true;
        if (upgradable && req.exclude_upgradable) return true;
        if (limited && req.exclude_unupgradable) return true;
        if (unlimited && req.exclude_unlimited) return true;
        // Only upgraded collectibles can color a profile/name.
        if (req.peer_color_available && !unique) return true;
        boolean displayed = row.optBoolean("is_displayed", true);
        if (displayed && req.exclude_saved) return true;
        if (!displayed && req.exclude_unsaved) return true;
        return false;
    }

    /** Peer of a gift request: {userUuid, chatUuid}, either may be null. */
    private static String[] giftPeer(TLRPC.InputPeer peer) {
        String me = FlashBridge.client().getUserId();
        if (peer instanceof TLRPC.TL_inputPeerUser) {
            String uuid = FlashBridge.uuidForLong(
                    ((TLRPC.TL_inputPeerUser) peer).user_id);
            return new String[]{uuid != null ? uuid : me, null};
        }
        if (peer instanceof TLRPC.TL_inputPeerSelf) {
            return new String[]{me, null};
        }
        if (peer instanceof TLRPC.TL_inputPeerChannel) {
            return new String[]{null, FlashBridge.uuidForLong(
                    ((TLRPC.TL_inputPeerChannel) peer).channel_id)};
        }
        if (peer instanceof TLRPC.TL_inputPeerChat) {
            return new String[]{null, FlashBridge.uuidForLong(
                    ((TLRPC.TL_inputPeerChat) peer).chat_id)};
        }
        return new String[]{me, null};
    }

    private static void savedStarGifts(TL_stars.getSavedStarGifts req,
                                       RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        String[] peer = giftPeer(req == null ? null : req.peer);
        boolean chatPeer = peer[1] != null;
        boolean ownProfile = !chatPeer && peer[0] != null
                && peer[0].equals(me);
        if (chatPeer && peer[1] == null) {
            FlashBridge.ok(cb, new TL_stars.TL_payments_savedStarGifts());
            return;
        }
        // Other people's profiles show displayed gifts only (RLS also
        // enforces this server-side); your own list shows everything
        // owned. Channel/group profiles show their displayed gifts.
        String filter = (chatPeer
                ? "owner_chat_id=eq." + peer[1]
                : "owner_id=eq." + peer[0])
                + "&status=eq.owned"
                + (ownProfile ? "" : "&is_displayed=eq.true")
                + "&select=*,gifts_catalog(*),gift_craft_models(*)"
                + "&order=pinned_to_top.desc,pinned_order.asc.nullslast,"
                + "created_at.desc&limit=200";
        // Channel gift-notification opt-in fetched in parallel
        // with the gifts themselves (was a chained third RTT).
        final boolean[] chatNotify = new boolean[2];
        final java.util.concurrent.atomic.AtomicInteger notifyPending =
                new java.util.concurrent.atomic.AtomicInteger(
                        chatPeer ? 1 : 0);
        final Runnable[] finishHolder = new Runnable[1];
        if (chatPeer) {
            FlashBridge.client().select("chat_members",
                    "chat_id=eq." + peer[1]
                            + "&user_id=eq." + me
                            + "&select=notify_settings",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray members) {
                            JSONObject member = members.length() > 0
                                    ? members.optJSONObject(0) : null;
                            JSONObject notify = member == null ? null
                                    : member.optJSONObject("notify_settings");
                            chatNotify[0] = true;
                            chatNotify[1] = notify != null && notify
                                    .optBoolean("star_gifts", false);
                            if (notifyPending.decrementAndGet() <= 0
                                    && finishHolder[0] != null) {
                                finishHolder[0].run();
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            if (notifyPending.decrementAndGet() <= 0
                                    && finishHolder[0] != null) {
                                finishHolder[0].run();
                            }
                        }
                    });
        }
        FlashBridge.client().select("gift_ownership", filter,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TL_stars.TL_payments_savedStarGifts res =
                                new TL_stars.TL_payments_savedStarGifts();
                        ArrayList<String> userIds = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null
                                    || savedGiftExcluded(req, row)) continue;
                            res.gifts.add(toSavedGift(row));
                            String from = row.optString(
                                    "acquired_from", "");
                            if (!from.isEmpty() && !"null".equals(from)
                                    && !row.optBoolean("name_hidden", false)
                                    && !userIds.contains(from)) {
                                userIds.add(from);
                            }
                        }
                        if (req != null && req.sort_by_value) {
                            java.util.Collections.sort(res.gifts,
                                    (a, b) -> Long.compare(
                                            giftValue(b), giftValue(a)));
                        }
                        res.count = res.gifts.size();
                        prefetchGiftArtwork(null, rows);
                        Runnable finish = () -> {
                            if (chatPeer && chatNotify[0]) {
                                res.flags |= 2;
                                res.chat_notifications_enabled =
                                        chatNotify[1];
                            }
                            FlashBridge.ok(cb, res);
                        };
                        finishHolder[0] = () -> {
                            // Re-enter through the same finish once
                            // the parallel notify read lands.
                            if (chatPeer && chatNotify[0]) {
                                res.flags |= 2;
                                res.chat_notifications_enabled =
                                        chatNotify[1];
                            }
                            FlashBridge.ok(cb, res);
                        };
                        Runnable gatedFinish = () -> {
                            if (notifyPending.get() > 0) {
                                // finishHolder runs when notify lands.
                                return;
                            }
                            finish.run();
                        };
                        if (userIds.isEmpty()) {
                            gatedFinish.run();
                        } else {
                            FlashBridge.loadProfiles(userIds, users -> {
                                res.users.addAll(users);
                                gatedFinish.run();
                            });
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        // profile-gifts: an empty SUCCESS here made
                        // every gift vanish from the original grid
                        // on one transient failure. A real error
                        // keeps the cached gifts and offers retry.
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static long giftValue(TL_stars.SavedStarGift saved) {
        if (saved == null || saved.gift == null) return 0;
        if (saved.gift instanceof TL_stars.TL_starGiftUnique) {
            TL_stars.TL_starGiftUnique unique =
                    (TL_stars.TL_starGiftUnique) saved.gift;
            if (unique.resell_amount != null
                    && !unique.resell_amount.isEmpty()) {
                return unique.resell_amount.get(0).amount;
            }
        }
        return saved.gift.stars;
    }

    /** getSavedStarGift: the exact owned rows behind the given inputs. */
    private static void savedStarGiftByInputs(TL_stars.getSavedStarGift req,
                                              RequestDelegate cb) {
        ArrayList<String> uuids = new ArrayList<>();
        resolveOwnerships(req.stargift, 0, uuids, () -> {
            if (uuids.isEmpty()) {
                FlashBridge.ok(cb, new TL_stars.TL_payments_savedStarGifts());
                return;
            }
            StringBuilder in = new StringBuilder();
            for (String uuid : uuids) {
                if (in.length() > 0) in.append(',');
                in.append(uuid);
            }
            FlashBridge.client().select("gift_ownership",
                    "id=in.(" + in + ")&status=eq.owned"
                            + "&select=*,gifts_catalog(*),gift_craft_models(*)",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            TL_stars.TL_payments_savedStarGifts res =
                                    new TL_stars.TL_payments_savedStarGifts();
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row != null) res.gifts.add(toSavedGift(row));
                            }
                            res.count = res.gifts.size();
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.ok(cb,
                                    new TL_stars.TL_payments_savedStarGifts());
                        }
                    });
        });
    }

    /** getUniqueStarGift by "<catalog slug>-<serial>". */
    private static void uniqueStarGift(TL_stars.getUniqueStarGift req,
                                       RequestDelegate cb) {
        String[] parts = parseUniqueSlug(req.slug);
        if (parts == null) {
            FlashBridge.err(cb, 400, "STARGIFT_NOT_FOUND");
            return;
        }
        FlashBridge.client().select("gift_ownership",
                "serial_number=eq." + parts[1] + "&status=eq.owned"
                        + "&gifts_catalog.slug=eq." + parts[0]
                        + "&select=*,gifts_catalog!inner(*),gift_craft_models(*)",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        JSONObject catalog = row == null ? null
                                : row.optJSONObject("gifts_catalog");
                        if (row == null || catalog == null) {
                            FlashBridge.err(cb, 400, "STARGIFT_NOT_FOUND");
                            return;
                        }
                        TL_stars.TL_payments_uniqueStarGift res =
                                new TL_stars.TL_payments_uniqueStarGift();
                        res.gift = toUniqueGift(row, catalog);
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 400, "STARGIFT_NOT_FOUND");
                    }
                });
    }

    /** Upgrade preview: sample model + the catalog upgrade price. */
    private static void upgradePreview(TL_stars.getStarGiftUpgradePreview req,
                                       RequestDelegate cb) {
        String giftUuid = FlashBridge.uuidForLong(req.gift_id);
        if (giftUuid == null) {
            FlashBridge.ok(cb, new TL_stars.starGiftUpgradePreview());
            return;
        }
        FlashBridge.client().select("gifts_catalog",
                "id=eq." + giftUuid + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TL_stars.starGiftUpgradePreview res =
                                new TL_stars.starGiftUpgradePreview();
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (row != null && !row.isNull("upgrade_stars")) {
                            TL_stars.starGiftAttributeModel model =
                                    new TL_stars.starGiftAttributeModel();
                            model.name = row.optString("name", "");
                            model.document = giftDocument(row);
                            TL_stars.TL_starGiftAttributeRarity rarity =
                                    new TL_stars.TL_starGiftAttributeRarity();
                            rarity.permille = 1000;
                            model.rarity = rarity;
                            res.sample_attributes.add(model);
                            // preview the colours/symbols the upgraded
                            // collectible will actually wear (QR/profile)
                            TLRPC.TL_shareThemeBackdropOption backdrop =
                                    FlashThemes.shareBackdropFor(
                                            row.optString("slug", ""));
                            TL_stars.starGiftAttributeBackdrop backdropAttr =
                                    new TL_stars.starGiftAttributeBackdrop();
                            backdropAttr.name = backdrop.name;
                            backdropAttr.backdrop_id = backdrop.backdrop_id;
                            backdropAttr.center_color = backdrop.center_color;
                            backdropAttr.edge_color = backdrop.edge_color;
                            backdropAttr.pattern_color = backdrop.pattern_color;
                            backdropAttr.text_color = backdrop.text_color;
                            backdropAttr.rarity = rarity;
                            res.sample_attributes.add(backdropAttr);
                            TL_stars.starGiftAttributePattern pattern =
                                    new TL_stars.starGiftAttributePattern();
                            pattern.name = model.name;
                            pattern.document = model.document;
                            pattern.rarity = rarity;
                            res.sample_attributes.add(pattern);
                            TL_stars.StarGiftUpgradePrice price =
                                    new TL_stars.StarGiftUpgradePrice();
                            price.date = (int) (System.currentTimeMillis()
                                    / 1000);
                            price.upgrade_stars =
                                    row.optLong("upgrade_stars", 0);
                            res.prices.add(price);
                        }
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb,
                                new TL_stars.starGiftUpgradePreview());
                    }
                });
    }

    // ---------- resale market / pin / notifications ----------

    private static void resaleStarGifts(TL_stars.getResaleStarGifts req,
                                        RequestDelegate cb) {
        String giftUuid = req.gift_id == 0 ? null
                : FlashBridge.uuidForLong(req.gift_id);
        resaleQuery(giftUuid, null, req.sort_by_price, req.sort_by_num,
                false, req.offset, req.limit, cb);
    }

    private static void resaleStarGiftsMerged(
            TL_stars.getResaleStarGiftsMerged req, RequestDelegate cb) {
        ArrayList<String> giftUuids = new ArrayList<>();
        if (req.gift_ids != null) {
            for (Long id : req.gift_ids) {
                String uuid = id == null ? null
                        : FlashBridge.uuidForLong(id);
                if (uuid != null) giftUuids.add(uuid);
            }
        }
        resaleQuery(null, giftUuids, req.sort_by_price, req.sort_by_num,
                req.sort_desc, req.offset, req.limit, cb);
    }

    private static void resaleQuery(String giftUuid,
                                    ArrayList<String> giftUuids,
                                    boolean sortByPrice, boolean sortByNum,
                                    boolean sortDesc, String offset,
                                    int limit, RequestDelegate cb) {
        int page = limit > 0 ? Math.min(limit, 100) : 50;
        int from = 0;
        try {
            from = offset == null || offset.isEmpty()
                    ? 0 : Math.max(0, Integer.parseInt(offset));
        } catch (Exception ignored) {}
        StringBuilder filter = new StringBuilder(
                "status=eq.owned&resale_stars=not.is.null"
                        + "&serial_number=not.is.null");
        if (giftUuid != null) {
            filter.append("&gift_id=eq.").append(giftUuid);
        } else if (giftUuids != null && !giftUuids.isEmpty()) {
            filter.append("&gift_id=in.(");
            for (int i = 0; i < giftUuids.size(); i++) {
                if (i > 0) filter.append(',');
                filter.append(giftUuids.get(i));
            }
            filter.append(')');
        }
        String order = sortByNum
                ? "serial_number." + (sortDesc ? "desc" : "asc")
                : "resale_stars." + (sortDesc ? "desc" : "asc")
                        + ",listed_at.desc";
        filter.append("&select=*,gifts_catalog(*),gift_craft_models(*)&order=").append(order)
                .append("&limit=").append(page + 1)
                .append("&offset=").append(from);
        final int fromFinal = from;
        final int pageFinal = page;
        FlashBridge.client().select("gift_ownership", filter.toString(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TL_stars.resaleStarGifts res =
                                new TL_stars.resaleStarGifts();
                        ArrayList<String> userIds = new ArrayList<>();
                        int take = Math.min(rows.length(), pageFinal);
                        for (int i = 0; i < take; i++) {
                            JSONObject row = rows.optJSONObject(i);
                            JSONObject catalog = row == null ? null
                                    : row.optJSONObject("gifts_catalog");
                            if (row == null || catalog == null) continue;
                            res.gifts.add(toUniqueGift(row, catalog));
                            String owner = row.optString("owner_id", "");
                            if (!owner.isEmpty()
                                    && !"null".equals(owner)
                                    && !userIds.contains(owner)) {
                                userIds.add(owner);
                            }
                        }
                        prefetchGiftArtwork(null, rows);
                        res.count = res.gifts.size()
                                + (rows.length() > pageFinal ? 1 : 0);
                        if (rows.length() > pageFinal) {
                            res.flags |= 1;
                            res.next_offset =
                                    String.valueOf(fromFinal + pageFinal);
                        } else {
                            res.next_offset = "";
                        }
                        if (userIds.isEmpty()) {
                            FlashBridge.ok(cb, res);
                        } else {
                            FlashBridge.loadProfiles(userIds, users -> {
                                res.users.addAll(users);
                                FlashBridge.ok(cb, res);
                            });
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        // Pre-v40 server has no resale columns: honest
                        // empty market instead of a stuck tab.
                        TL_stars.resaleStarGifts res =
                                new TL_stars.resaleStarGifts();
                        res.count = 0;
                        res.next_offset = "";
                        FlashBridge.ok(cb, res);
                    }
                });
    }

    private static void updateGiftPrice(TL_stars.updateStarGiftPrice req,
                                        RequestDelegate cb) {
        // Price in TON screen: our market is internal (no external
        // TON/blockchain). The entered TON amount is the internal
        // GRAM amount; at the server rate 1 GRAM = 1 Star it lists
        // for that many Stars and settles atomically on our server.
        // Rejecting it left Put for Sale with a generic error.
        long price;
        if (req.resell_amount instanceof TL_stars.TL_starsTonAmount) {
            long nano = req.resell_amount.amount;
            price = nano <= 0 ? 0 : Math.max(1, nano / 1000000000L);
        } else {
            price = req.resell_amount == null ? 0
                    : req.resell_amount.amount;
        }
        resolveOwnership(req.stargift, own -> {
            if (own == null) {
                FlashBridge.err(cb, 400, "GIFT_NOT_FOUND");
                return;
            }
            try {
                JSONObject args = new JSONObject()
                        .put("p_ownership", own)
                        .put("p_price", price <= 0
                                ? JSONObject.NULL : price);
                giftRpc("set_gift_resale", args, false, own, cb);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static void pinGifts(TL_stars.toggleStarGiftsPinnedToTop req,
                                 RequestDelegate cb) {
        String[] peer = giftPeer(req.peer);
        ArrayList<String> uuids = new ArrayList<>();
        resolveOwnerships(req.stargift, 0, uuids, () -> {
            try {
                JSONArray ids = new JSONArray();
                for (String uuid : uuids) ids.put(uuid);
                JSONObject args = new JSONObject()
                        .put("p_peer_user", peer[0] == null
                                ? JSONObject.NULL : peer[0])
                        .put("p_peer_chat", peer[1] == null
                                ? JSONObject.NULL : peer[1])
                        .put("p_ownerships", ids);
                giftRpc("set_gifts_pinned", args, true, cb);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static void chatGiftNotifications(
            TL_stars.toggleChatStarGiftNotifications req,
            RequestDelegate cb) {
        String[] peer = giftPeer(req.peer);
        if (peer[1] == null) {
            FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            return;
        }
        try {
            giftRpc("set_chat_gift_notifications", new JSONObject()
                    .put("p_chat", peer[1])
                    .put("p_enabled", req.enabled), true, cb);
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    /** Upgrade attribute set (model/backdrop/pattern) for previews. */
    private static void upgradeAttributes(
            TL_stars.getStarGiftUpgradeAttributes req,
            RequestDelegate cb) {
        String giftUuid = FlashBridge.uuidForLong(req.gift_id);
        if (giftUuid == null) {
            FlashBridge.ok(cb, new TL_stars.starGiftUpgradeAttributes());
            return;
        }
        FlashBridge.client().select("gifts_catalog",
                "id=eq." + giftUuid + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TL_stars.starGiftUpgradeAttributes res =
                                new TL_stars.starGiftUpgradeAttributes();
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (row != null) {
                            JSONObject own = new JSONObject();
                            try {
                                own.put("id", giftUuid);
                                own.put("serial_number", 1);
                            } catch (Exception ignored) {}
                            TL_stars.TL_starGiftUnique sample =
                                    toUniqueGift(own, row);
                            res.attributes.addAll(sample.attributes);
                        }
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb,
                                new TL_stars.starGiftUpgradeAttributes());
                    }
                });
    }

    /** Floor/average from our own resale listings, in Stars. */
    private static void uniqueGiftValueInfo(
            TL_stars.getUniqueStarGiftValueInfo req,
            RequestDelegate cb) {
        String[] parts = parseUniqueSlug(req.slug);
        if (parts == null) {
            FlashBridge.err(cb, 400, "STARGIFT_NOT_FOUND");
            return;
        }
        FlashBridge.client().select("gift_ownership",
                "status=eq.owned&resale_stars=not.is.null"
                        + "&gifts_catalog.slug=eq." + parts[0]
                        + "&select=resale_stars,gifts_catalog!inner"
                        + "(stars_price,created_at)&limit=1000",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TL_stars.UniqueStarGiftValueInfo res =
                                new TL_stars.UniqueStarGiftValueInfo();
                        res.currency = "XTR";
                        long floor = 0;
                        long sum = 0;
                        long initial = 0;
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            long price = row.optLong("resale_stars", 0);
                            if (price > 0) {
                                if (floor == 0 || price < floor) {
                                    floor = price;
                                }
                                sum += price;
                            }
                            JSONObject catalog =
                                    row.optJSONObject("gifts_catalog");
                            if (catalog != null) {
                                initial = catalog.optLong(
                                        "stars_price", 0);
                                res.initial_sale_date = (int)
                                        FlashBridge.epochSeconds(catalog
                                                .optString("created_at",
                                                        null));
                            }
                        }
                        res.listed_count = rows.length();
                        res.floor_price = floor;
                        res.average_price = rows.length() == 0 ? 0
                                : sum / rows.length();
                        res.value = floor;
                        res.value_is_average = false;
                        res.initial_sale_stars = initial;
                        res.initial_sale_price = initial;
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 400, "STARGIFT_NOT_FOUND");
                    }
                });
    }

    private static void checkCanSendGift(TL_stars.checkCanSendGift req,
                                         RequestDelegate cb) {
        String giftUuid = FlashBridge.uuidForLong(req.gift_id);
        if (giftUuid == null) {
            FlashBridge.ok(cb, new TL_stars.checkCanSendGiftResultOk());
            return;
        }
        FlashBridge.client().select("gifts_catalog",
                "id=eq." + giftUuid + "&select=is_active,supply_total,"
                        + "supply_minted,sale_starts_at,sale_ends_at",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        boolean ok = row != null
                                && row.optBoolean("is_active", false)
                                && (row.isNull("supply_total")
                                    || row.optLong("supply_minted", 0)
                                            < row.optLong("supply_total",
                                                    0));
                        if (ok) {
                            FlashBridge.ok(cb,
                                    new TL_stars.checkCanSendGiftResultOk());
                        } else {
                            TL_stars.checkCanSendGiftResultFail fail =
                                    new TL_stars
                                            .checkCanSendGiftResultFail();
                            fail.reason = new TLRPC.TL_textWithEntities();
                            fail.reason.text = "STARGIFT_UNAVAILABLE";
                            FlashBridge.ok(cb, fail);
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb,
                                new TL_stars.checkCanSendGiftResultOk());
                    }
                });
    }

    /** Ownership UUID behind a saved_id input, or null (slug needs a query). */
    private static String ownershipUuid(TL_stars.InputSavedStarGift input) {
        if (input instanceof TL_stars.TL_inputSavedStarGiftChat) {
            return FlashBridge.uuidForLong(
                    ((TL_stars.TL_inputSavedStarGiftChat) input).saved_id);
        }
        return null;
    }

    /** "<catalog slug>-<serial>" -> {slug, serial}, or null. */
    private static String[] parseUniqueSlug(String slug) {
        if (slug == null) return null;
        int dash = slug.lastIndexOf('-');
        if (dash <= 0 || dash == slug.length() - 1) return null;
        String serial = slug.substring(dash + 1);
        for (int i = 0; i < serial.length(); i++) {
            if (!Character.isDigit(serial.charAt(i))) return null;
        }
        return new String[]{slug.substring(0, dash), serial};
    }

    interface UuidCallback {
        void run(String uuid);
    }

    /**
     * Ownership UUID behind any original InputSavedStarGift: saved_id
     * inputs resolve locally, unique-gift slug inputs resolve through
     * gift_ownership + catalog slug/serial; TL_inputSavedStarGiftUser
     * (msg_id) resolves through the gift service message media.
     */
    private static void resolveOwnership(TL_stars.InputSavedStarGift input,
                                         UuidCallback callback) {
        String sync = ownershipUuid(input);
        if (sync != null) {
            callback.run(sync);
            return;
        }
        if (input instanceof TL_stars.TL_inputSavedStarGiftUser) {
            // Gift opened from its chat service message: msg_id is our
            // deterministic int id; the message media carries the
            // ownership uuid (v40).
            String messageUuid = FlashBridge.uuidForInt(
                    ((TL_stars.TL_inputSavedStarGiftUser) input).msg_id);
            if (messageUuid != null) {
                // Profile-grid origin: msg_id carries the ownership
                // uuid itself (see toSavedGift). Chat origin: msg_id
                // is the gift service message, whose media carries
                // ownership_id. Check ownership first, then message.
                FlashBridge.client().select("gift_ownership",
                        "id=eq." + messageUuid + "&select=id",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                if (rows.length() > 0) {
                                    callback.run(messageUuid);
                                    return;
                                }
                                resolveOwnershipFromMessage(
                                        messageUuid, callback);
                            }
                            @Override public void onError(int code,
                                                          String msg) {
                                resolveOwnershipFromMessage(
                                        messageUuid, callback);
                            }
                        });
                return;
            }
        }
        if (input instanceof TL_stars.TL_inputSavedStarGiftSlug) {
            String[] parts = parseUniqueSlug(
                    ((TL_stars.TL_inputSavedStarGiftSlug) input).slug);
            if (parts != null) {
                FlashBridge.client().select("gift_ownership",
                        "serial_number=eq." + parts[1] + "&status=eq.owned"
                                + "&gifts_catalog.slug=eq." + parts[0]
                                + "&select=id,gifts_catalog!inner(slug)",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject row = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                callback.run(row == null ? null
                                        : row.optString("id", null));
                            }
                            @Override public void onError(int code,
                                                          String msg) {
                                callback.run(null);
                            }
                        });
                return;
            }
        }
        callback.run(null);
    }

    /** Chat-origin gift: ownership uuid from the service message media. */
    private static void resolveOwnershipFromMessage(String messageUuid,
                                                    UuidCallback callback) {
        FlashBridge.client().select("messages",
                "id=eq." + messageUuid + "&select=media",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        JSONObject media = row == null ? null
                                : row.optJSONObject("media");
                        String own = media == null ? null
                                : media.optString("ownership_id", null);
                        callback.run(own == null || own.isEmpty()
                                || "null".equals(own) ? null : own);
                    }
                    @Override public void onError(int code, String msg) {
                        callback.run(null);
                    }
                });
    }

    private static void resolveOwnerships(
            ArrayList<TL_stars.InputSavedStarGift> inputs, int index,
            ArrayList<String> out, Runnable done) {
        if (inputs == null || index >= inputs.size()) {
            done.run();
            return;
        }
        resolveOwnership(inputs.get(index), uuid -> {
            if (uuid != null && !uuid.isEmpty()) out.add(uuid);
            resolveOwnerships(inputs, index + 1, out, done);
        });
    }

    private static void giftRpc(String fn, JSONObject args,
                                boolean boolResult, RequestDelegate cb) {
        giftRpc(fn, args, boolResult, null, cb);
    }

    /**
     * RPC whose result may carry the star-gift service message
     * (message_id/chat_id/ownership_id): the original upgrade/transfer
     * sheets read the new gift out of updateNewMessage, so an empty
     * Updates made a finished upgrade look like a silent close.
     */
    private static void giftRpc(String fn, JSONObject args,
                                boolean boolResult, String ownershipUuid,
                                RequestDelegate cb) {
        FlashBridge.client().rpc(fn, args,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        if (boolResult) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            return;
                        }
                        JSONObject result = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        String own = ownershipUuid;
                        if (own == null && result != null) {
                            own = result.optString("ownership_id", null);
                        }
                        giftUpdates(own, result, updates ->
                                FlashBridge.ok(cb, updates));
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 400, giftError(msg));
                    }
                });
    }

    interface UpdatesCallback {
        void run(TLRPC.TL_updates updates);
    }

    /** Updates with the gift service message, or empty when unknown. */
    static void giftUpdates(String ownershipUuid, JSONObject result,
                            UpdatesCallback callback) {
        String messageUuid = result == null ? null
                : result.optString("message_id", null);
        if (ownershipUuid == null || ownershipUuid.isEmpty()
                || "null".equals(ownershipUuid)) {
            callback.run(new TLRPC.TL_updates());
            return;
        }
        FlashBridge.client().select("gift_ownership",
                "id=eq." + ownershipUuid
                        + "&select=*,gifts_catalog(*),gift_craft_models(*)",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        JSONObject catalog = row == null ? null
                                : row.optJSONObject("gifts_catalog");
                        if (row == null || catalog == null) {
                            callback.run(new TLRPC.TL_updates());
                            return;
                        }
                        TLRPC.Peer peer = giftOwnerPeer(row);
                        TLRPC.TL_messageService message =
                                giftServiceMessage(row, catalog,
                                        messageUuid,
                                        FlashBridge.client().getUserId(),
                                        peer, null);
                        TL_update.TL_updateNewMessage update =
                                new TL_update.TL_updateNewMessage();
                        update.message = message;
                        update.pts = 1;
                        update.pts_count = 1;
                        TLRPC.TL_updates updates = new TLRPC.TL_updates();
                        updates.updates.add(update);
                        updates.date = message.date;
                        callback.run(updates);
                    }
                    @Override public void onError(int code, String msg) {
                        callback.run(new TLRPC.TL_updates());
                    }
                });
    }

    private static TLRPC.Peer giftOwnerPeer(JSONObject own) {
        String ownerChat = own.optString("owner_chat_id", "");
        if (!ownerChat.isEmpty() && !"null".equals(ownerChat)) {
            TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
            peer.channel_id = FlashBridge.longId(ownerChat);
            return peer;
        }
        String owner = own.optString("owner_id", "");
        if (owner.isEmpty() || "null".equals(owner)) {
            owner = FlashBridge.client().getUserId();
        }
        TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
        peer.user_id = FlashBridge.longId(owner);
        return peer;
    }

    /**
     * Original star-gift service message for one ownership row.
     * mediaAction is the server media.action ('gift'/'unique'/null);
     * collectibles always render the unique action.
     */
    static TLRPC.TL_messageService giftServiceMessage(
            JSONObject own, JSONObject catalog, String messageUuid,
            String senderUuid, TLRPC.Peer peer, JSONObject media) {
        TLRPC.TL_messageService message = new TLRPC.TL_messageService();
        message.id = messageUuid != null && !messageUuid.isEmpty()
                && !"null".equals(messageUuid)
                ? FlashBridge.intId(messageUuid)
                : FlashBridge.intId(own.optString("id"));
        message.date = (int) FlashBridge.epochSeconds(
                own.optString("created_at", null));
        message.peer_id = peer;
        String me = FlashBridge.client().getUserId();
        message.out = senderUuid != null && senderUuid.equals(me);
        // Anonymous gift: nobody but the sender themself gets the
        // sender peer on the service message (the tile/detail read
        // name_hidden + action.from_id, already omitted below; the
        // message-level from_id used to leak the sender to the
        // recipient and every group member).
        boolean anonymous = own.optBoolean("name_hidden", false)
                && !message.out;
        if (!anonymous && senderUuid != null && !senderUuid.isEmpty()
                && !"null".equals(senderUuid)) {
            TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
            from.user_id = FlashBridge.longId(senderUuid);
            message.from_id = from;
            message.flags |= 1 << 8;
        }
        boolean collectible = !own.isNull("serial_number");
        boolean transferred = media != null
                && media.optBoolean("transferred", false);
        boolean upgraded = media != null
                && (media.optBoolean("upgrade", false)
                    || media.optBoolean("upgraded", false));
        String fromUuid = own.optString("acquired_from", "");
        if (media != null && !media.optString("from_id", "").isEmpty()
                && !"null".equals(media.optString("from_id", ""))) {
            fromUuid = media.optString("from_id", "");
        }
        TLRPC.TL_textWithEntities caption = giftCaption(own);
        if (collectible) {
            TLRPC.TL_messageActionStarGiftUnique action =
                    new TLRPC.TL_messageActionStarGiftUnique();
            action.gift = toUniqueGift(own, catalog);
            action.saved = own.optBoolean("is_displayed", true);
            action.upgrade = upgraded;
            action.craft = own.optBoolean("is_crafted", false)
                    || (media != null && media.optBoolean("craft", false));
            if (action.craft) action.flags |= 1 << 16;
            if (!own.optBoolean("is_crafted", false)
                    && !own.isNull("can_craft_at")) {
                action.can_craft_at = (int) FlashBridge.epochSeconds(
                        own.optString("can_craft_at", null));
                if (action.can_craft_at > 0) action.flags |= 1 << 20;
            }
            action.transferred = transferred;
            action.name_hidden = own.optBoolean("name_hidden", false);
            action.saved_id = FlashBridge.longId(own.optString("id"));
            action.peer = peer;
            if (!fromUuid.isEmpty() && !"null".equals(fromUuid)
                    && !action.name_hidden) {
                TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
                from.user_id = FlashBridge.longId(fromUuid);
                action.from_id = from;
            }
            if (caption != null) {
                action.message = caption;
                action.flags |= 1 << 18; // message present
            }
            message.action = action;
        } else {
            TLRPC.TL_messageActionStarGift action =
                    new TLRPC.TL_messageActionStarGift();
            TL_stars.TL_starGift gift = toStarGift(catalog);
            gift.slug = "";
            action.gift = gift;
            action.name_hidden = own.optBoolean("name_hidden", false);
            action.saved = own.optBoolean("is_displayed", true);
            action.transferred = transferred;
            action.can_upgrade = !catalog.isNull("upgrade_stars");
            if (!catalog.isNull("convert_stars")) {
                action.convert_stars = catalog.optLong("convert_stars", 0);
                action.flags |= 1 << 4;
            }
            if (action.can_upgrade) {
                action.upgrade_stars =
                        catalog.optLong("upgrade_stars", 0);
                action.flags |= 1 << 8;
            }
            if (!fromUuid.isEmpty() && !"null".equals(fromUuid)
                    && !action.name_hidden) {
                TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
                from.user_id = FlashBridge.longId(fromUuid);
                action.from_id = from;
                action.flags |= 1 << 11;
            }
            action.peer = peer;
            action.saved_id = FlashBridge.longId(own.optString("id"));
            action.flags |= 1 << 12;
            if (caption != null) {
                action.message = caption;
                action.flags |= 1 << 1;
            }
            message.action = action;
        }
        return message;
    }

    private static String giftError(String msg) {
        String m = msg == null ? "" : msg;
        if (m.contains("insufficient_stars")) return "BALANCE_TOO_LOW";
        if (m.contains("sold_out")) return "STARGIFT_USAGE_LIMITED";
        if (m.contains("gift_unavailable")) return "STARGIFT_UNAVAILABLE";
        if (m.contains("blocked")) return "USER_BLOCKED";
        if (m.contains("bad_recipient")) return "PEER_ID_INVALID";
        if (m.contains("not_collectible")) return "STARGIFT_NOT_COLLECTIBLE";
        if (m.contains("marketplace_disabled")) return "MARKETPLACE_DISABLED";
        if (m.contains("already_listed")) return "STARGIFT_ALREADY_LISTED";
        if (m.contains("own_listing")) return "STARGIFT_OWN_GIFT";
        if (m.contains("bad_price")) return "STARGIFT_PRICE_INVALID";
        if (m.contains("too_many_listings")) return "MARKETPLACE_LIMIT";
        if (m.contains("listing_not_available")
                || m.contains("username_unavailable")
                || m.contains("listing_not_found")) {
            return "STARGIFT_UNAVAILABLE";
        }
        if (m.contains("auction_unavailable")) {
            return "STARGIFT_AUCTION_UNAVAILABLE";
        }
        if (m.contains("account_banned")) return "USER_BANNED";
        if (m.contains("economy_frozen") || m.contains("account_frozen")) {
            return "ECONOMY_FROZEN";
        }
        if (m.contains("username_not_sellable")
                || m.contains("username_not_owned")) {
            return "USERNAME_NOT_SELLABLE";
        }
        if (m.contains("own_gift")) return "STARGIFT_OWN_GIFT";
        if (m.contains("pin_limit")) return "STARGIFT_PIN_LIMIT";
        if (m.contains("craft_unavailable")
                || m.contains("craft_sold_out")) {
            return "STARGIFT_CRAFT_UNAVAILABLE";
        }
        if (m.contains("craft_input_unavailable")
                || m.contains("craft_mixed")
                || m.contains("craft_bad_count")
                || m.contains("craft_duplicate")) {
            return "STARGIFT_CRAFT_UNAVAILABLE";
        }
        return "GIFT_ACTION_FAILED";
    }


    /** getCraftStarGifts: my eligible unique copies of one collection. */
    private static void craftStarGifts(TL_stars.getCraftStarGifts req,
                                       RequestDelegate cb) {
        String giftUuid = FlashBridge.uuidForLong(req.gift_id);
        if (giftUuid == null) {
            FlashBridge.ok(cb, new TL_stars.TL_payments_savedStarGifts());
            return;
        }
        try {
            JSONObject args = new JSONObject().put("p_gift_id", giftUuid);
            FlashBridge.client().rpc("flash_craft_gifts", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            TL_stars.TL_payments_savedStarGifts res =
                                    new TL_stars.TL_payments_savedStarGifts();
                            // RPC returns one jsonb array row.
                            JSONArray list = rows.length() > 0
                                    && rows.optJSONArray(0) != null
                                    ? rows.optJSONArray(0) : rows;
                            for (int i = 0; i < list.length(); i++) {
                                JSONObject row = list.optJSONObject(i);
                                if (row != null) {
                                    res.gifts.add(toSavedGift(row));
                                }
                            }
                            res.count = res.gifts.size();
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.ok(cb,
                                    new TL_stars.TL_payments_savedStarGifts());
                        }
                    });
        } catch (Exception e) {
            FlashBridge.ok(cb, new TL_stars.TL_payments_savedStarGifts());
        }
    }

    /**
     * craftStarGift: 1..4 unique copies of one collection -> chance roll
     * on our server (craft_gift RPC, idempotent, inputs consumed either
     * way as the original sheet states). Success returns Updates with
     * the crafted gift service message; failure returns empty Updates,
     * which the original sheet renders as "Crafting Failed".
     */
    private static void craftStarGift(TL_stars.craftStarGift req,
                                      RequestDelegate cb) {
        ArrayList<String> uuids = new ArrayList<>();
        resolveOwnerships(req.stargift, 0, uuids, () -> {
            if (uuids.isEmpty() || uuids.size() > 4) {
                FlashBridge.err(cb, 400, "STARGIFT_CRAFT_UNAVAILABLE");
                return;
            }
            try {
                JSONArray ids = new JSONArray();
                for (String uuid : uuids) ids.put(uuid);
                JSONObject args = new JSONObject()
                        .put("p_ownership_ids", ids)
                        .put("p_idempotency_key",
                                "craft-" + java.util.UUID.randomUUID());
                FlashBridge.client().rpc("craft_gift", args,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override
                            public void onSuccess(JSONArray rows) {
                                JSONObject result = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                boolean success = result != null
                                        && result.optBoolean("success",
                                                false);
                                if (!success) {
                                    // Failed roll: inputs consumed,
                                    // original sheet shows the failure.
                                    FlashBridge.ok(cb,
                                            new TLRPC.TL_updates());
                                    return;
                                }
                                giftUpdates(result.optString(
                                                "ownership_id", null),
                                        result,
                                        updates -> FlashBridge.ok(cb,
                                                updates));
                            }
                            @Override
                            public void onError(int code, String msg) {
                                FlashBridge.err(cb, 400, giftError(msg));
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static void giftAction(TLObject request, RequestDelegate cb) {
        try {
            final TL_stars.InputSavedStarGift input;
            final String fn;
            final boolean boolResult;
            if (request instanceof TL_stars.saveStarGift) {
                input = ((TL_stars.saveStarGift) request).stargift;
                fn = "set_gift_displayed";
                boolResult = true;
            } else if (request instanceof TL_stars.convertStarGift) {
                input = ((TL_stars.convertStarGift) request).stargift;
                fn = "convert_gift";
                boolResult = true;
            } else if (request instanceof TL_stars.deleteStarGift) {
                input = ((TL_stars.deleteStarGift) request).stargift;
                fn = "delete_gift";
                boolResult = true;
            } else if (request instanceof TL_stars.upgradeStarGift) {
                input = ((TL_stars.upgradeStarGift) request).stargift;
                fn = "upgrade_gift";
                boolResult = false;
            } else if (request instanceof TL_stars.transferStarGift) {
                input = ((TL_stars.transferStarGift) request).stargift;
                fn = "transfer_gift_v2";
                boolResult = false;
            } else {
                FlashBridge.err(cb, 403, "GIFT_ACTION_UNAVAILABLE");
                return;
            }
            resolveOwnership(input, own -> {
                if (own == null) {
                    FlashBridge.err(cb, 400, "GIFT_NOT_FOUND");
                    return;
                }
                try {
                    JSONObject args = new JSONObject()
                            .put("p_ownership", own);
                    if (request instanceof TL_stars.saveStarGift) {
                        args.put("p_displayed",
                                !((TL_stars.saveStarGift) request).unsave);
                    } else if (request instanceof TL_stars.transferStarGift) {
                        TL_stars.transferStarGift req =
                                (TL_stars.transferStarGift) request;
                        String[] to = giftPeer(req.to_id);
                        if (to[0] == null && to[1] == null) {
                            FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                            return;
                        }
                        args.put("p_recipient", to[0] == null
                                ? JSONObject.NULL : to[0]);
                        args.put("p_recipient_chat", to[1] == null
                                ? JSONObject.NULL : to[1]);
                        args.put("p_idempotency_key",
                                UUID.randomUUID().toString());
                    }
                    giftRpc(fn, args, boolResult, own, cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    /**
     * Original Stars payment form for a gift: price comes from our
     * catalog row, never from the client. form_id is unique per form
     * (it was the deterministic gift id, so every purchase of the same
     * gift shared one id); sendStarsForm reuses it as the server
     * idempotency key, so a retry/double-tap settles exactly once.
     */
    private static long newFormId() {
        long id = UUID.randomUUID().getMostSignificantBits()
                & ((1L << 53) - 1);
        return id == 0 ? 1 : id;
    }

    private static TLRPC.TL_payments_paymentFormStarGift starForm(
            String label, long total) {
        TLRPC.TL_payments_paymentFormStarGift form =
                new TLRPC.TL_payments_paymentFormStarGift();
        form.form_id = newFormId();
        form.invoice = new TLRPC.TL_invoice();
        form.invoice.currency = "XTR";
        TLRPC.TL_labeledPrice price = new TLRPC.TL_labeledPrice();
        price.label = label;
        price.amount = total;
        form.invoice.prices.add(price);
        return form;
    }

    private static void starGiftPaymentForm(
            TLRPC.TL_inputInvoiceStarGift invoice, RequestDelegate cb) {
        String giftUuid = FlashBridge.uuidForLong(invoice.gift_id);
        if (giftUuid == null) {
            FlashBridge.err(cb, 400, "STARGIFT_UNAVAILABLE");
            return;
        }
        FlashBridge.client().select("gifts_catalog",
                "id=eq." + giftUuid + "&is_active=eq.true&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (row == null) {
                            FlashBridge.err(cb, 400, "STARGIFT_UNAVAILABLE");
                            return;
                        }
                        if (!row.isNull("supply_total")
                                && row.optLong("supply_minted", 0)
                                        >= row.optLong("supply_total", 0)) {
                            FlashBridge.err(cb, 400,
                                    "STARGIFT_USAGE_LIMITED");
                            return;
                        }
                        long total = row.optLong("stars_price", 0);
                        if (invoice.include_upgrade) {
                            if (row.isNull("upgrade_stars")) {
                                FlashBridge.err(cb, 400,
                                        "STARGIFT_UNAVAILABLE");
                                return;
                            }
                            total += row.optLong("upgrade_stars", 0);
                        }
                        FlashBridge.ok(cb, starForm(
                                row.optString("name", "Gift"), total));
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    /** Resale form: price is the seller's listing, from our server. */
    private static void resalePaymentForm(
            TLRPC.TL_inputInvoiceStarGiftResale invoice,
            RequestDelegate cb) {
        String[] parts = parseUniqueSlug(invoice.slug);
        if (parts == null || invoice.ton) {
            FlashBridge.err(cb, 400, "STARGIFT_UNAVAILABLE");
            return;
        }
        FlashBridge.client().select("gift_ownership",
                "serial_number=eq." + parts[1] + "&status=eq.owned"
                        + "&resale_stars=not.is.null"
                        + "&gifts_catalog.slug=eq." + parts[0]
                        + "&select=resale_stars,gifts_catalog!inner(name)",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (row == null) {
                            FlashBridge.err(cb, 400, "STARGIFT_UNAVAILABLE");
                            return;
                        }
                        JSONObject catalog =
                                row.optJSONObject("gifts_catalog");
                        FlashBridge.ok(cb, starForm(catalog == null
                                ? "Gift" : catalog.optString("name", "Gift"),
                                row.optLong("resale_stars", 0)));
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 400, "STARGIFT_UNAVAILABLE");
                    }
                });
    }

    /** Upgrade/transfer forms (Stars-settled, price from catalog). */
    private static void giftActionPaymentForm(
            TLRPC.InputInvoice invoice, RequestDelegate cb) {
        final TL_stars.InputSavedStarGift input;
        final boolean upgrade;
        if (invoice instanceof TLRPC.TL_inputInvoiceStarGiftUpgrade) {
            input = ((TLRPC.TL_inputInvoiceStarGiftUpgrade) invoice)
                    .stargift;
            upgrade = true;
        } else if (invoice
                instanceof TLRPC.TL_inputInvoiceStarGiftTransfer) {
            input = ((TLRPC.TL_inputInvoiceStarGiftTransfer) invoice)
                    .stargift;
            upgrade = false;
        } else {
            FlashBridge.err(cb, 403, "PAYMENT_NOT_CONFIGURED");
            return;
        }
        resolveOwnership(input, own -> {
            if (own == null) {
                FlashBridge.err(cb, 400, "GIFT_NOT_FOUND");
                return;
            }
            FlashBridge.client().select("gift_ownership",
                    "id=eq." + own + "&select=id,gifts_catalog(name,"
                            + "upgrade_stars)",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            JSONObject catalog = row == null ? null
                                    : row.optJSONObject("gifts_catalog");
                            if (catalog == null) {
                                FlashBridge.err(cb, 400, "GIFT_NOT_FOUND");
                                return;
                            }
                            long total = upgrade
                                    ? catalog.optLong("upgrade_stars", 0)
                                    : 0;
                            FlashBridge.ok(cb, starForm(
                                    catalog.optString("name", "Gift"),
                                    total));
                        }
                        @Override public void onError(int code,
                                                      String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        });
    }

    private static void paymentResult(JSONObject result,
                                      RequestDelegate cb) {
        // Gift service message push (caption + anonymous semantics in
        // push-send); normal sends already request this, gift
        // purchases never did, so a killed-app recipient got nothing.
        String giftMessageId = result == null ? null
                : result.optString("message_id", null);
        if (giftMessageId != null && !giftMessageId.isEmpty()
                && !"null".equals(giftMessageId)) {
            try { FlashPush.requestMessagePush(giftMessageId); }
            catch (Exception ignored) {}
        }
        String own = result == null ? null
                : result.optString("ownership_id", null);
        giftUpdates(own, result, updates -> {
            TLRPC.TL_payments_paymentResult payment =
                    new TLRPC.TL_payments_paymentResult();
            payment.updates = updates;
            FlashBridge.ok(cb, payment);
        });
    }

    private static void sendStarsForm(TL_stars.TL_payments_sendStarsForm req,
                                      RequestDelegate cb) {
        try {
            // One payment form = one settlement, however often the
            // original screen retries it.
            String idempotency = "form-" + req.form_id;
            if (req.invoice instanceof TLRPC.TL_inputInvoiceStarGift) {
                TLRPC.TL_inputInvoiceStarGift invoice =
                        (TLRPC.TL_inputInvoiceStarGift) req.invoice;
                String giftUuid = FlashBridge.uuidForLong(invoice.gift_id);
                String[] recipient = giftPeer(invoice.peer);
                if (giftUuid == null
                        || (recipient[0] == null && recipient[1] == null)) {
                    FlashBridge.err(cb, 400, "STARGIFT_UNAVAILABLE");
                    return;
                }
                JSONObject args = new JSONObject()
                        .put("p_gift", giftUuid)
                        .put("p_recipient", recipient[0] == null
                                ? JSONObject.NULL : recipient[0])
                        .put("p_recipient_chat", recipient[1] == null
                                ? JSONObject.NULL : recipient[1])
                        .put("p_message", invoice.message != null
                                && invoice.message.text != null
                                ? invoice.message.text : "")
                        .put("p_hide_name", invoice.hide_name)
                        .put("p_include_upgrade", invoice.include_upgrade)
                        .put("p_idempotency_key", idempotency)
                        .put("p_message_entities", invoice.message == null
                                ? new JSONArray()
                                : FlashBridge.entitiesJson(
                                        invoice.message.entities));
                FlashBridge.client().rpc("buy_gift_v4", args,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                paymentResult(rows.length() > 0
                                        ? rows.optJSONObject(0) : null, cb);
                            }
                            @Override public void onError(int code,
                                                          String msg) {
                                // Pre-v40 server: fall back to the old
                                // user-only RPC rather than failing the
                                // purchase outright.
                                if ((code == 404 || msg != null
                                        && (msg.contains("buy_gift_v4")
                                            || msg.contains("buy_gift_v3")))
                                        && recipient[1] == null) {
                                    buyGiftLegacy(giftUuid, recipient[0],
                                            invoice, cb);
                                    return;
                                }
                                FlashBridge.err(cb, 400, giftError(msg));
                            }
                        });
            } else if (req.invoice
                    instanceof TLRPC.TL_inputInvoiceStarGiftResale) {
                TLRPC.TL_inputInvoiceStarGiftResale invoice =
                        (TLRPC.TL_inputInvoiceStarGiftResale) req.invoice;
                String[] parts = parseUniqueSlug(invoice.slug);
                String[] recipient = giftPeer(invoice.to_id);
                if (parts == null || invoice.ton
                        || (recipient[0] == null && recipient[1] == null)) {
                    FlashBridge.err(cb, 400, "STARGIFT_UNAVAILABLE");
                    return;
                }
                JSONObject args = new JSONObject()
                        .put("p_slug", parts[0])
                        .put("p_serial", Integer.parseInt(parts[1]))
                        .put("p_recipient", recipient[0] == null
                                ? JSONObject.NULL : recipient[0])
                        .put("p_recipient_chat", recipient[1] == null
                                ? JSONObject.NULL : recipient[1])
                        .put("p_message", invoice.message != null
                                && invoice.message.text != null
                                ? invoice.message.text : "")
                        .put("p_hide_name", !invoice.show_name)
                        .put("p_idempotency_key", idempotency)
                        .put("p_message_entities", invoice.message == null
                                ? new JSONArray()
                                : FlashBridge.entitiesJson(
                                        invoice.message.entities));
                FlashBridge.client().rpc("buy_resale_gift_v2", args,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                paymentResult(rows.length() > 0
                                        ? rows.optJSONObject(0) : null, cb);
                            }
                            @Override public void onError(int code,
                                                          String msg) {
                                if (code == 404 || msg != null
                                        && msg.contains(
                                                "buy_resale_gift_v2")) {
                                    // Pre-v65 server: caption text
                                    // still lands via the old RPC.
                                    try {
                                        args.remove(
                                                "p_message_entities");
                                    } catch (Exception ignored) {}
                                    FlashBridge.client().rpc(
                                            "buy_resale_gift", args,
                                            new FlashSupabaseClient
                                                    .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray rows) {
                                            paymentResult(rows.length() > 0
                                                    ? rows.optJSONObject(0)
                                                    : null, cb);
                                        }
                                        @Override public void onError(
                                                int c2, String m2) {
                                            FlashBridge.err(cb, 400,
                                                    giftError(m2));
                                        }
                                    });
                                    return;
                                }
                                FlashBridge.err(cb, 400, giftError(msg));
                            }
                        });
            } else if (req.invoice
                    instanceof TLRPC.TL_inputInvoiceStarGiftUpgrade) {
                resolveOwnership(((TLRPC.TL_inputInvoiceStarGiftUpgrade)
                        req.invoice).stargift, own -> {
                    if (own == null) {
                        FlashBridge.err(cb, 400, "GIFT_NOT_FOUND");
                        return;
                    }
                    try {
                        FlashBridge.client().rpc("upgrade_gift",
                                new JSONObject().put("p_ownership", own),
                                new FlashSupabaseClient
                                        .Callback<JSONArray>() {
                                    @Override public void onSuccess(
                                            JSONArray rows) {
                                        paymentResult(rows.length() > 0
                                                ? rows.optJSONObject(0)
                                                : null, cb);
                                    }
                                    @Override public void onError(
                                            int code, String msg) {
                                        FlashBridge.err(cb, 400,
                                                giftError(msg));
                                    }
                                });
                    } catch (Exception e) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
            } else if (req.invoice
                    instanceof TLRPC.TL_inputInvoiceStarGiftTransfer) {
                TLRPC.TL_inputInvoiceStarGiftTransfer invoice =
                        (TLRPC.TL_inputInvoiceStarGiftTransfer) req.invoice;
                String[] to = giftPeer(invoice.to_id);
                if (to[0] == null && to[1] == null) {
                    FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                    return;
                }
                resolveOwnership(invoice.stargift, own -> {
                    if (own == null) {
                        FlashBridge.err(cb, 400, "GIFT_NOT_FOUND");
                        return;
                    }
                    try {
                        JSONObject args = new JSONObject()
                                .put("p_ownership", own)
                                .put("p_recipient", to[0] == null
                                        ? JSONObject.NULL : to[0])
                                .put("p_recipient_chat", to[1] == null
                                        ? JSONObject.NULL : to[1])
                                .put("p_idempotency_key", idempotency);
                        FlashBridge.client().rpc("transfer_gift_v2", args,
                                new FlashSupabaseClient
                                        .Callback<JSONArray>() {
                                    @Override public void onSuccess(
                                            JSONArray rows) {
                                        paymentResult(rows.length() > 0
                                                ? rows.optJSONObject(0)
                                                : null, cb);
                                    }
                                    @Override public void onError(
                                            int code, String msg) {
                                        FlashBridge.err(cb, 400,
                                                giftError(msg));
                                    }
                                });
                    } catch (Exception e) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
            } else {
                // Stars top-up / premium gift-code invoices are real-money
                // purchases: never faked, webhook activation only (v22).
                FlashBridge.err(cb, 403, "PAYMENT_NOT_CONFIGURED");
            }
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void buyGiftLegacy(String giftUuid, String recipient,
                                      TLRPC.TL_inputInvoiceStarGift invoice,
                                      RequestDelegate cb) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_gift", giftUuid)
                    .put("p_recipient", recipient)
                    .put("p_message", invoice.message != null
                            && invoice.message.text != null
                            ? invoice.message.text : "")
                    .put("p_hide_name", invoice.hide_name)
                    .put("p_include_upgrade", invoice.include_upgrade);
            FlashBridge.client().rpc("buy_gift_v2", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            paymentResult(rows.length() > 0
                                    ? rows.optJSONObject(0) : null, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400, giftError(msg));
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    // ---------- real-money payments (v22) ----------

    interface PlansCallback {
        void onPlans(boolean configured, String provider, JSONArray plans);
    }

    /** Server plans; configured=false (no merchant yet) means unavailable. */
    static void paymentPlans(String kind, PlansCallback callback) {
        try {
            JSONObject args = new JSONObject();
            if (kind != null) args.put("p_kind", kind);
            FlashBridge.client().rpc("list_payment_plans", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject root = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (root == null) {
                                callback.onPlans(false, null, new JSONArray());
                                return;
                            }
                            JSONArray plans = root.optJSONArray("plans");
                            callback.onPlans(root.optBoolean("configured", false),
                                    root.optString("provider", null),
                                    plans == null ? new JSONArray() : plans);
                        }
                        @Override public void onError(int code, String msg) {
                            callback.onPlans(false, null, new JSONArray());
                        }
                    });
        } catch (Exception e) {
            callback.onPlans(false, null, new JSONArray());
        }
    }

    /**
     * Original payment form backed by our hosted checkout: match the
     * invoice purpose to an active server plan, create the order through
     * the payment-webhook Edge Function (which creates the Kashier
     * session server-side), and hand the original PaymentFormActivity
     * the hosted checkout URL. Paid state is NEVER claimed here;
     * activation happens only from the signed webhook.
     */
    private static void paymentForm(TLRPC.TL_payments_getPaymentForm req,
                                    RequestDelegate cb) {
        TLRPC.TL_inputStorePaymentPremiumGiveaway giveaway =
                giveawayPurpose(req.invoice);
        if (giveaway != null) {
            giveawayPaymentForm(
                    (TLRPC.TL_inputInvoicePremiumGiftCode) req.invoice,
                    giveaway, cb);
            return;
        }
        if (req.invoice instanceof TLRPC.TL_inputInvoiceStars
                && ((TLRPC.TL_inputInvoiceStars) req.invoice).purpose
                        instanceof TLRPC.TL_inputStorePaymentStarsGiveaway) {
            // Stars-prize giveaways deferred (Premium only in v1).
            FlashBridge.err(cb, 403, "PAYMENT_NOT_CONFIGURED");
            return;
        }
        if (req.invoice instanceof TLRPC.TL_inputInvoiceStarGift) {
            starGiftPaymentForm(
                    (TLRPC.TL_inputInvoiceStarGift) req.invoice, cb);
            return;
        }
        if (req.invoice instanceof TLRPC.TL_inputInvoiceStarGiftResale) {
            resalePaymentForm(
                    (TLRPC.TL_inputInvoiceStarGiftResale) req.invoice, cb);
            return;
        }
        if (req.invoice instanceof TLRPC.TL_inputInvoiceStarGiftUpgrade
                || req.invoice
                        instanceof TLRPC.TL_inputInvoiceStarGiftTransfer) {
            giftActionPaymentForm(req.invoice, cb);
            return;
        }
        String kind = null;
        long matchStars = -1;
        long matchAmount = -1;
        String recipient = null;
        if (req.invoice instanceof TLRPC.TL_inputInvoiceStars) {
            TLRPC.InputStorePaymentPurpose purpose =
                    ((TLRPC.TL_inputInvoiceStars) req.invoice).purpose;
            if (purpose instanceof TLRPC.TL_inputStorePaymentStarsTopup) {
                TLRPC.TL_inputStorePaymentStarsTopup topup =
                        (TLRPC.TL_inputStorePaymentStarsTopup) purpose;
                kind = "stars";
                matchStars = topup.stars;
                matchAmount = topup.amount;
            } else if (purpose instanceof TLRPC.TL_inputStorePaymentStarsGift) {
                TLRPC.TL_inputStorePaymentStarsGift gift =
                        (TLRPC.TL_inputStorePaymentStarsGift) purpose;
                kind = "stars";
                matchStars = gift.stars;
                matchAmount = gift.amount;
                if (gift.user_id != null) {
                    recipient = FlashBridge.uuidForLong(gift.user_id.user_id);
                }
            }
        } else if (req.invoice instanceof TLRPC.TL_inputInvoicePremiumGiftCode) {
            TLRPC.InputStorePaymentPurpose purpose =
                    ((TLRPC.TL_inputInvoicePremiumGiftCode) req.invoice).purpose;
            if (purpose instanceof TLRPC.TL_inputStorePaymentPremiumGiftCode) {
                TLRPC.TL_inputStorePaymentPremiumGiftCode gift =
                        (TLRPC.TL_inputStorePaymentPremiumGiftCode) purpose;
                kind = "premium";
                matchAmount = gift.amount;
                if (gift.users != null && !gift.users.isEmpty()
                        && gift.users.get(0) != null) {
                    recipient = FlashBridge.uuidForLong(
                            gift.users.get(0).user_id);
                }
            }
        }
        if (kind == null) {
            FlashBridge.err(cb, 403, "PAYMENT_NOT_CONFIGURED");
            return;
        }
        final String planKind = kind;
        final long wantStars = matchStars;
        final long wantAmount = matchAmount;
        final String wantRecipient = recipient;
        paymentPlans(planKind, (configured, provider, plans) -> {
            if (!configured || provider == null) {
                FlashBridge.err(cb, 403, "PAYMENT_NOT_CONFIGURED");
                return;
            }
            JSONObject plan = null;
            for (int i = 0; i < plans.length(); i++) {
                JSONObject candidate = plans.optJSONObject(i);
                if (candidate == null) continue;
                if (wantAmount >= 0
                        && candidate.optLong("amount_minor", -1) != wantAmount) {
                    continue;
                }
                if (wantStars >= 0
                        && candidate.optLong("stars_amount", -1) != wantStars) {
                    continue;
                }
                plan = candidate;
                break;
            }
            if (plan == null) {
                FlashBridge.err(cb, 400, "PAYMENT_PLAN_UNAVAILABLE");
                return;
            }
            startCheckout(plan, provider, wantRecipient, cb);
        });
    }

    private static void startCheckout(JSONObject plan, String provider,
                                      String recipient, RequestDelegate cb) {
        if ("manual".equals(provider)) {
            manualCheckout(plan, recipient, cb);
            return;
        }
        try {
            JSONObject body = new JSONObject()
                    .put("plan_id", plan.optString("id"))
                    .put("provider", provider)
                    .put("idempotency_key",
                            "app-" + UUID.randomUUID().toString());
            if (recipient != null) body.put("recipient_id", recipient);
            FlashBridge.client().request("POST",
                    FlashServerConfig.FUNCTIONS_URL
                            + "/payment-webhook?action=checkout",
                    body, true, new FlashSupabaseClient.Callback<JSONObject>() {
                        @Override public void onSuccess(JSONObject result) {
                            String url = result.optString("checkout_url", "");
                            if (url.isEmpty()) {
                                // Manual route: order exists, activation
                                // waits for owner confirmation. Surface the
                                // owner's instructions, never a fake paid.
                                String instructions = result.optString(
                                        "manual_instructions", "");
                                FlashBridge.err(cb, 403, instructions.isEmpty()
                                        ? "PAYMENT_MANUAL_PENDING"
                                        : instructions);
                                return;
                            }
                            TLRPC.TL_payments_paymentForm form =
                                    new TLRPC.TL_payments_paymentForm();
                            form.form_id = FlashBridge.longId(
                                    result.optString("order_id", ""));
                            form.title = plan.optString("title", "Flash X");
                            form.description = plan.optString("description", "");
                            form.url = url;
                            form.invoice = new TLRPC.TL_invoice();
                            form.invoice.currency =
                                    plan.optString("currency", "EGP");
                            TLRPC.TL_labeledPrice price =
                                    new TLRPC.TL_labeledPrice();
                            price.label = form.title;
                            price.amount = plan.optLong("amount_minor", 0);
                            form.invoice.prices.add(price);
                            FlashBridge.ok(cb, form);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, code == 503 ? 403 : 500,
                                    code == 503 ? "PAYMENT_NOT_CONFIGURED"
                                            : "PAYMENT_CHECKOUT_FAILED");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "PAYMENT_CHECKOUT_FAILED");
        }
    }


    /**
     * Vodafone Cash manual checkout: create the order on our server
     * (wallet number comes from Admin config, never from the app),
     * then open the ORIGINAL payment form showing wallet + amount.
     * The buyer transfers, attaches proof or the transfer reference
     * in that same original form, and the order waits for Admin
     * review (pending_review). Nothing is claimed paid here.
     */
    private static void manualCheckout(JSONObject plan, String recipient,
                                       RequestDelegate cb) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_plan", plan.optString("id"))
                    .put("p_provider", "manual")
                    .put("p_recipient", recipient == null
                            ? JSONObject.NULL : recipient)
                    .put("p_idempotency_key",
                            "app-" + UUID.randomUUID().toString());
            FlashBridge.client().rpc("create_payment_order", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject order = unwrap(rows);
                            if (order == null) {
                                FlashBridge.err(cb, 500,
                                        "PAYMENT_CHECKOUT_FAILED");
                                return;
                            }
                            String wallet = order.optString(
                                    "wallet_number", "");
                            if (wallet.isEmpty()) {
                                FlashBridge.err(cb, 403,
                                        "PAYMENT_NOT_CONFIGURED");
                                return;
                            }
                            String amount = String.format(
                                    java.util.Locale.US, "%.2f",
                                    plan.optLong("amount_minor", 0) / 100.0);
                            TLRPC.TL_payments_paymentForm form =
                                    new TLRPC.TL_payments_paymentForm();
                            form.form_id = FlashBridge.longId(
                                    order.optString("id", ""));
                            form.title = plan.optString("title", "Flash X");
                            StringBuilder desc = new StringBuilder();
                            desc.append("حوّل ").append(amount).append(' ')
                                .append(plan.optString("currency", "EGP"))
                                .append(" عبر فودافون كاش إلى الرقم: ")
                                .append(wallet);
                            String walletName = order.optString(
                                    "wallet_name", "");
                            if (!walletName.isEmpty()) {
                                desc.append(" (").append(walletName)
                                    .append(')');
                            }
                            desc.append("\nثم أدخل رقم العملية أو أرفق "
                                    + "إثبات التحويل واضغط إرسال للمراجعة. "
                                    + "يُفعَّل طلبك بعد اعتماد الإدارة.");
                            String instructions = order.optString(
                                    "manual_instructions", "");
                            if (!instructions.isEmpty()
                                    && !"null".equals(instructions)) {
                                desc.append("\n").append(instructions);
                            }
                            form.description = desc.toString();
                            form.native_provider = "vodafone_cash_manual";
                            form.native_params = new TLRPC.TL_dataJSON();
                            try {
                                form.native_params.data = new JSONObject()
                                        .put("order_id",
                                                order.optString("id", ""))
                                        .put("wallet_number", wallet)
                                        .put("wallet_name", walletName)
                                        .put("amount", amount)
                                        .toString();
                            } catch (Exception ignored) {}
                            form.invoice = new TLRPC.TL_invoice();
                            form.invoice.currency =
                                    plan.optString("currency", "EGP");
                            TLRPC.TL_labeledPrice price =
                                    new TLRPC.TL_labeledPrice();
                            price.label = form.title;
                            price.amount = plan.optLong("amount_minor", 0);
                            form.invoice.prices.add(price);
                            FlashBridge.ok(cb, form);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb,
                                    msg != null && msg.contains(
                                            "wallet_not_set") ? 403 : 500,
                                    msg != null && msg.contains(
                                            "wallet_not_set")
                                            ? "PAYMENT_NOT_CONFIGURED"
                                            : "PAYMENT_CHECKOUT_FAILED");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "PAYMENT_CHECKOUT_FAILED");
        }
    }

    private static JSONObject unwrap(JSONArray rows) {
        if (rows == null || rows.length() == 0) return null;
        JSONObject first = rows.optJSONObject(0);
        if (first == null) return null;
        // PostgREST jsonb RPC: [{fn_name: {...}}] or the object itself.
        if (first.has("id") || first.has("status")
                || first.has("order_id")) return first;
        java.util.Iterator<String> keys = first.keys();
        while (keys.hasNext()) {
            JSONObject inner = first.optJSONObject(keys.next());
            if (inner != null) return inner;
        }
        return first;
    }

    public interface ManualProofCallback {
        void onDone(String error);
    }

    /** Upload proof (private bucket, owner-read only) + submit review. */
    public static void submitManualProof(android.content.Context context,
            String orderId, String txnId, android.net.Uri proofUri,
            ManualProofCallback callback) {
        Runnable submit = () -> submitManualProofRpc(orderId, txnId,
                null, null, callback);
        if (proofUri == null) {
            submit.run();
            return;
        }
        final int proofAccount = FlashBridge.currentAccount();
        new Thread(() -> FlashSupabaseClient.withAccount(
                proofAccount, () -> {
            try {
                String mime = context.getContentResolver()
                        .getType(proofUri);
                if (mime == null) mime = "image/jpeg";
                java.io.InputStream in = context.getContentResolver()
                        .openInputStream(proofUri);
                java.io.ByteArrayOutputStream out =
                        new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while (in != null && (n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > 10 * 1024 * 1024) {
                        throw new IllegalStateException("proof_too_large");
                    }
                }
                if (in != null) in.close();
                String ext = mime.contains("png") ? ".png" : ".jpg";
                String path = FlashBridge.client().getUserId() + "/"
                        + UUID.randomUUID() + ext;
                String finalMime = mime;
                FlashFiles.upload("payment-proofs", path,
                        out.toByteArray(), mime,
                        () -> submitManualProofRpc(orderId, txnId, path,
                                finalMime, callback),
                        () -> callback.onDone("proof_upload_failed"));
            } catch (Exception e) {
                callback.onDone("proof_upload_failed");
            }
        })).start();
    }

    private static void submitManualProofRpc(String orderId, String txnId,
            String proofPath, String proofMime,
            ManualProofCallback callback) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_order", orderId)
                    .put("p_txn_id", txnId == null || txnId.trim().isEmpty()
                            ? JSONObject.NULL : txnId.trim())
                    .put("p_proof_path", proofPath == null
                            ? JSONObject.NULL : proofPath)
                    .put("p_proof_mime", proofMime == null
                            ? JSONObject.NULL : proofMime);
            FlashBridge.client().rpc("submit_manual_payment_proof", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            callback.onDone(null);
                        }
                        @Override public void onError(int code, String msg) {
                            callback.onDone(msg == null
                                    ? "submit_failed" : msg);
                        }
                    });
        } catch (Exception e) {
            callback.onDone("submit_failed");
        }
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

    /**
     * Inline keyboard tap (original chat buttons). BotFather menus are
     * answered by the server state machine (botfather_callback, v42),
     * which edits the menu message or sends the next prompt in the
     * original chat; realtime/history renders it. Other bots get an
     * empty callback answer so the original spinner stops honestly
     * (their callback updates go through the Bot API queue).
     * BotFather text replies need no client call at all: a server
     * trigger on messages answers every message in the @botfather chat.
     */
    static void botCallback(TLRPC.TL_messages_getBotCallbackAnswer req,
                            RequestDelegate cb) {
        final String data = req.data == null ? ""
                : new String(req.data, java.nio.charset.StandardCharsets.UTF_8);
        final String messageUuid = FlashBridge.uuidForInt(req.msg_id);
        FlashBridge.resolveChat(req.peer, new FlashBridge.ChatResolver() {
            @Override public void onChat(String chatId, TLRPC.Peer peerTl) {
                if (!data.startsWith("bf:") || messageUuid == null) {
                    FlashBridge.ok(cb, new TLRPC.TL_messages_botCallbackAnswer());
                    return;
                }
                try {
                    FlashBridge.client().rpc("botfather_callback",
                            new JSONObject().put("p_chat", chatId)
                                    .put("p_message", messageUuid)
                                    .put("p_data", data),
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    JSONObject row = rows.length() > 0
                                            ? rows.optJSONObject(0) : null;
                                    // Paint the edited menu / next
                                    // prompt in the OPEN chat now;
                                    // realtime alone left the tap
                                    // looking ignored on a dead join
                                    // until exit/re-enter (BotFather).
                                    String resultId = row == null ? null
                                            : FlashBridge.cleanText(
                                                    row.optString(
                                                            "message_id",
                                                            null));
                                    FlashBridge.deliverBotCallbackMessage(
                                            chatId, peerTl, messageUuid,
                                            resultId, req.msg_id);
                                    TLRPC.TL_messages_botCallbackAnswer answer =
                                            new TLRPC.TL_messages_botCallbackAnswer();
                                    String text = row == null ? ""
                                            : row.optString("answer", "");
                                    if (text != null && !text.isEmpty()
                                            && !"null".equals(text)) {
                                        answer.message = text;
                                        answer.flags |= 1; // message present
                                    }
                                    answer.cache_time = 0;
                                    FlashBridge.ok(cb, answer);
                                }
                                @Override public void onError(int code, String msg) {
                                    FlashBridge.ok(cb,
                                            new TLRPC.TL_messages_botCallbackAnswer());
                                }
                            });
                } catch (Exception e) {
                    FlashBridge.ok(cb, new TLRPC.TL_messages_botCallbackAnswer());
                }
            }
            @Override public void onError() {
                FlashBridge.ok(cb, new TLRPC.TL_messages_botCallbackAnswer());
            }
        });
    }

    /**
     * Inline mode: enqueue the query as a bot update (bot_inline_query);
     * the bot answers via Bot API answerInlineQuery and results land in
     * bot_inline_results. Mapping article results into the original inline
     * UI cells still needs the bot-peer rendering pass + device test, so an
     * article results are mapped into the original inline cells;
     * anything unmappable stays an honest empty set, never fake.
     */
    private static void inlineBotResults(TLRPC.TL_messages_getInlineBotResults req,
                                         RequestDelegate cb) {
        String botUuid = req.bot == null ? null : FlashBridge.uuidForLong(req.bot.user_id);
        if (botUuid == null) {
            TLRPC.TL_messages_botResults empty = new TLRPC.TL_messages_botResults();
            empty.query_id = 0;
            FlashBridge.ok(cb, empty);
            return;
        }
        FlashBridge.client().select("bots", "select=username&id=eq." + botUuid,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject bot = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        String username = bot == null ? "" : bot.optString("username", "");
                        if ("gif".equals(username)) {
                            gifCatalogResults(req, botUuid, cb);
                            return;
                        }
                        if (username.isEmpty()) {
                            TLRPC.TL_messages_botResults empty =
                                    new TLRPC.TL_messages_botResults();
                            empty.query_id = 0;
                            FlashBridge.ok(cb, empty);
                            return;
                        }
                        try {
                            FlashBridge.client().rpc("bot_inline_query",
                                    new JSONObject().put("p_bot_username", username)
                                            .put("p_query", req.query == null ? "" : req.query),
                                    new FlashSupabaseClient.Callback<JSONArray>() {
                                        @Override public void onSuccess(JSONArray r) {
                                            JSONObject row = r.length() > 0
                                                    ? r.optJSONObject(0) : null;
                                            String qid = row == null ? ""
                                                    : row.optString("query_id", "");
                                            if (qid.isEmpty()) {
                                                TLRPC.TL_messages_botResults res =
                                                        new TLRPC.TL_messages_botResults();
                                                res.query_id = 0;
                                                FlashBridge.ok(cb, res);
                                            } else {
                                                pollInlineResults(qid, 0, cb);
                                            }
                                        }
                                        @Override public void onError(int code, String msg) {
                                            TLRPC.TL_messages_botResults res =
                                                    new TLRPC.TL_messages_botResults();
                                            res.query_id = 0;
                                            FlashBridge.ok(cb, res);
                                        }
                                    });
                        } catch (Exception e) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        TLRPC.TL_messages_botResults empty = new TLRPC.TL_messages_botResults();
                        empty.query_id = 0;
                        FlashBridge.ok(cb, empty);
                    }
                });
    }


    private static final java.util.Map<String, JSONObject> INLINE_RESULTS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static void sendInlineBotResult(
            TLRPC.TL_messages_sendInlineBotResult req,
            RequestDelegate cb) {
        JSONObject item = INLINE_RESULTS.get(FlashBridge.currentAccount() + ":" + req.query_id + ":" + req.id);
        if (item == null) {
            FlashBridge.err(cb, 400, "INLINE_RESULT_INVALID");
            return;
        }
        JSONObject content = item.optJSONObject("input_message_content");
        String text = content == null ? ""
                : content.optString("message_text", "");
        String type = item.optString("type", "article");
        FlashBridge.resolveChat(req.peer, new FlashBridge.ChatResolver() {
            @Override public void onChat(String chatId, TLRPC.Peer peer) {
                try {
                    JSONObject media = new JSONObject()
                            .put("kind", "text");
                    String botId = FlashBridge.cleanText(
                            item.optString("bot_id", null));
                    if (botId != null && !req.hide_via) {
                        media.put("via_bot_id", botId);
                    }
                    JSONObject markup = item.optJSONObject("reply_markup");
                    if (markup != null) media.put("reply_markup", markup);
                    String photoUrl = item.optString("photo_url", "");
                    String gifUrl = item.optString("gif_url", "");
                    String kind = "text";
                    JSONObject snapshot = item.optJSONObject("media");
                    if (snapshot != null
                            && !snapshot.optString("path", "").isEmpty()) {
                        // Catalog GIF: stored media snapshot keeps
                        // bucket/path/mime/dims, so the sent row
                        // types as GIF on every account (an
                        // external-url-only row lost dims/type).
                        kind = FlashFiles.effectiveKind(snapshot, "gif");
                        media = new JSONObject(snapshot.toString());
                        media.put("kind", kind);
                        if (botId != null && !req.hide_via) {
                            media.put("via_bot_id", botId);
                        }
                        if (markup != null) {
                            media.put("reply_markup", markup);
                        }
                        FlashBridge.sendToChat(chatId, peer, text, kind,
                                media, req.reply_to, null, req.silent,
                                req.schedule_date, null, req.random_id,
                                0, cb);
                        return;
                    }
                    if (!gifUrl.isEmpty()) {
                        kind = "gif";
                        boolean mp4 = gifUrl.toLowerCase()
                                .contains(".mp4");
                        media = FlashFiles.mediaJson("external", gifUrl,
                                mp4 ? "video/mp4" : "image/gif",
                                item.optInt("width", 320),
                                item.optInt("height", 240), 0,
                                item.optLong("size_bytes", 0), "", "gif");
                        media.put("external_url", gifUrl);
                        media.put("animated", true);
                        if (botId != null && !req.hide_via) {
                            media.put("via_bot_id", botId);
                        }
                        if (markup != null) {
                            media.put("reply_markup", markup);
                        }
                    } else if (!photoUrl.isEmpty()
                            && ("photo".equals(type)
                                    || text.isEmpty())) {
                        kind = "photo";
                        media = FlashFiles.mediaJson("external", photoUrl,
                                "image/jpeg", 0, 0, 0, 0, "", "photo");
                        media.put("external_url", photoUrl);
                        if (botId != null && !req.hide_via) {
                            media.put("via_bot_id", botId);
                        }
                        if (markup != null) {
                            media.put("reply_markup", markup);
                        }
                    }
                    FlashBridge.sendToChat(chatId, peer, text, kind, media,
                            req.reply_to, null, req.silent,
                            req.schedule_date, null, req.random_id, 0, cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            }
            @Override public void onError() {
                FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            }
        });
    }

    /** @gif search/trending from our own gif_catalog (Admin-managed,
     *  like sticker packs). Empty query = trending (uses_count).
     *  Results are original TL_botInlineResult type=gif with a
     *  WebDocument content/thumb, so EmojiView autoplay/mute/loop
     *  and tap-to-send behave exactly as original. */
    private static void gifCatalogResults(
            TLRPC.TL_messages_getInlineBotResults req, String botUuid,
            RequestDelegate cb) {
        String q = req.query == null ? "" : req.query.trim();
        int offset = 0;
        try {
            offset = Math.max(0, Integer.parseInt(
                    req.offset == null ? "0" : req.offset));
        } catch (Exception ignored) {}
        StringBuilder query = new StringBuilder(
                "is_active=eq.true&select=*&order=uses_count.desc,"
                        + "created_at.desc&limit=50&offset=" + offset);
        if (!q.isEmpty()) {
            String needle = FlashExtra.encode(q);
            query.append("&or=(title.ilike.*").append(needle)
                    .append("*,tags.ilike.*").append(needle)
                    .append("*,emoji.eq.").append(needle).append(")");
        }
        final int pageOffset = offset;
        FlashBridge.client().select("gif_catalog", query.toString(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLRPC.TL_messages_botResults res =
                                new TLRPC.TL_messages_botResults();
                        res.query_id = ("gif:" + q + ":" + pageOffset)
                                .hashCode() & 0x7fffffffL;
                        res.cache_time = 300;
                        res.gallery = true;
                        res.flags |= 1;
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            String external = row.optString(
                                    "external_url", "");
                            String bucket = row.optString("bucket",
                                    "content");
                            String path = row.optString("path", "");
                            String url = !external.isEmpty() ? external
                                    : !path.isEmpty()
                                            ? FlashServerConfig.STORAGE_URL
                                                    + "/object/public/"
                                                    + bucket + "/" + path
                                            : "";
                            if (url.isEmpty()) continue;
                            String mime = row.optString("mime_type",
                                    url.toLowerCase().contains(".mp4")
                                            ? "video/mp4" : "image/gif");
                            int w = Math.max(1, row.optInt("width", 320));
                            int h = Math.max(1, row.optInt("height", 240));
                            long size = row.optLong("size_bytes", 0);
                            JSONObject media = !external.isEmpty()
                                    && path.isEmpty()
                                    ? FlashFiles.mediaJson("external",
                                            external, mime, w, h, 0, size,
                                            "", "gif")
                                    : FlashFiles.mediaJson(bucket, path,
                                            mime, w, h, 0, size, "", "gif");
                            try {
                                media.put("animated", true);
                                if (!external.isEmpty()) {
                                    media.put("external_url", external);
                                }
                                JSONObject cached = new JSONObject()
                                        .put("id", row.optString("id"))
                                        .put("type", "gif")
                                        .put("bot_id", botUuid)
                                        .put("media", media)
                                        .put("gif_url", external);
                                INLINE_RESULTS.put(FlashBridge.currentAccount() + ":" + res.query_id + ":"
                                        + row.optString("id"), cached);
                            } catch (Exception ignored) {}
                            TLRPC.TL_botInlineResult result =
                                    new TLRPC.TL_botInlineResult();
                            result.id = row.optString("id");
                            result.type = "gif";
                            result.query_id = res.query_id;
                            String title = row.optString("title", "");
                            if (!title.isEmpty()) {
                                result.title = title;
                                result.flags |= 1 << 1;
                            }
                            TLRPC.TL_webDocument content =
                                    new TLRPC.TL_webDocument();
                            content.url = url;
                            content.access_hash =
                                    FlashFiles.stableId(url);
                            content.size = (int) Math.min(
                                    Integer.MAX_VALUE, Math.max(1, size));
                            content.mime_type = mime;
                            TLRPC.TL_documentAttributeAnimated animated =
                                    new TLRPC.TL_documentAttributeAnimated();
                            content.attributes.add(animated);
                            TLRPC.TL_documentAttributeImageSize imageSize =
                                    new TLRPC.TL_documentAttributeImageSize();
                            imageSize.w = w;
                            imageSize.h = h;
                            content.attributes.add(imageSize);
                            if (mime.startsWith("video/")) {
                                TLRPC.TL_documentAttributeVideo video =
                                        new TLRPC.TL_documentAttributeVideo();
                                video.w = w;
                                video.h = h;
                                video.supports_streaming = true;
                                content.attributes.add(video);
                            }
                            result.content = content;
                            result.thumb = content;
                            result.flags |= (1 << 4) | (1 << 5);
                            TLRPC.TL_botInlineMessageMediaAuto send =
                                    new TLRPC.TL_botInlineMessageMediaAuto();
                            send.message = "";
                            result.send_message = send;
                            res.results.add(result);
                        }
                        if (rows.length() == 50) {
                            res.next_offset =
                                    String.valueOf(pageOffset + 50);
                            res.flags |= 1 << 1;
                        }
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        // Pre-v60 server / empty catalog: completed
                        // empty page in original shape, never an
                        // error banner in the GIF tab.
                        TLRPC.TL_messages_botResults res =
                                new TLRPC.TL_messages_botResults();
                        res.query_id = 0;
                        res.gallery = true;
                        FlashBridge.ok(cb, res);
                    }
                });
    }

    /** Poll bot_inline_results briefly, map article results to original TL. */
    private static void pollInlineResults(String qid, int attempt,
                                          RequestDelegate cb) {
        try {
            FlashBridge.client().rpc("bot_inline_results",
                    new JSONObject().put("p_query_id", qid),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray r) {
                            JSONObject row = r.length() > 0
                                    ? r.optJSONObject(0) : null;
                            JSONArray results = row == null ? null
                                    : row.optJSONArray("results");
                            boolean pending = row != null
                                    && row.optBoolean("pending", false);
                            if ((results == null || results.length() == 0)
                                    && pending && attempt < 6) {
                                final int inlineAccount =
                                        FlashBridge.currentAccount();
                                new android.os.Handler(
                                        android.os.Looper.getMainLooper())
                                        .postDelayed(() ->
                                                FlashSupabaseClient
                                                        .withAccount(
                                                                inlineAccount,
                                                                () -> pollInlineResults(
                                                                        qid,
                                                                        attempt + 1,
                                                                        cb)),
                                                700);
                                return;
                            }
                            TLRPC.TL_messages_botResults res =
                                    new TLRPC.TL_messages_botResults();
                            res.query_id = qid.hashCode() & 0x7fffffffL;
                            res.cache_time = row == null ? 0
                                    : row.optInt("cache_time", 0);
                            if (results != null) {
                                for (int i = 0; i < results.length(); i++) {
                                    JSONObject item = results.optJSONObject(i);
                                    if (item == null) continue;
                                    JSONObject content = item.optJSONObject(
                                            "input_message_content");
                                    String text = content == null ? ""
                                            : content.optString("message_text", "");
                                    if (text.isEmpty()) continue;
                                    try {
                                        JSONObject cached =
                                                new JSONObject(item.toString());
                                        cached.put("bot_id",
                                                row.optString("bot_id", ""));
                                        INLINE_RESULTS.put(
                                                FlashBridge.currentAccount()
                                                        + ":" + res.query_id + ":"
                                                        + item.optString("id",
                                                                String.valueOf(i)),
                                                cached);
                                    } catch (Exception ignored) {}
                                    TLRPC.TL_botInlineResult result =
                                            new TLRPC.TL_botInlineResult();
                                    result.id = item.optString("id",
                                            String.valueOf(i));
                                    result.type = item.optString("type",
                                            "article");
                                    result.query_id = res.query_id;
                                    String title = item.optString("title", "");
                                    if (!title.isEmpty()) {
                                        result.title = title;
                                        result.flags |= 1 << 1;
                                    }
                                    String desc = item.optString(
                                            "description", "");
                                    if (!desc.isEmpty()) {
                                        result.description = desc;
                                        result.flags |= 1 << 2;
                                    }
                                    String url = item.optString("url", "");
                                    if (!url.isEmpty()) {
                                        result.url = url;
                                        result.flags |= 1 << 3;
                                    }
                                    TLRPC.TL_botInlineMessageText send =
                                            new TLRPC.TL_botInlineMessageText();
                                    send.message = text;
                                    send.no_webpage = content.optBoolean(
                                            "disable_web_page_preview", false);
                                    result.send_message = send;
                                    res.results.add(result);
                                }
                            }
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            TLRPC.TL_messages_botResults res =
                                    new TLRPC.TL_messages_botResults();
                            res.query_id = 0;
                            FlashBridge.ok(cb, res);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    // ---------- transcription / translation / calls ----------
    // Implemented in FlashAi / FlashCalls; kept as delegating entry
    // points for existing callers (FlashExtra feed translation,
    // FlashBridge realtime call_signals).

    static void translateFeed(TL_feed.TL_feed_translatePosts req, RequestDelegate cb) {
        FlashAi.translateFeed(req, cb);
    }

    static void realtimeCall(JSONObject record) {
        FlashCalls.realtimeCall(record);
    }

    // ---------- Channel Giveaways (original channel-tools screens) ----------
    // Premium prizes only, single channel, prepaid from the channel
    // admin's internal Stars balance. Stars prizes / additional
    // channels / countries / prepaid giveaways are not faked: the
    // original rows are hidden by app config and any such payload is
    // refused honestly below.

    private static String giveawayError(String msg) {
        String m = msg == null ? "" : msg;
        if (m.contains("insufficient_stars")) return "BALANCE_TOO_LOW";
        if (m.contains("giveaways_disabled")) return "GIVEAWAY_DISABLED";
        if (m.contains("channel_admin_only")) return "CHAT_ADMIN_REQUIRED";
        if (m.contains("bad_winners_count") || m.contains("bad_end_time")
                || m.contains("bad_premium_plan")
                || m.contains("channel_not_found")) {
            return "GIVEAWAY_BAD_PARAMS";
        }
        if (m.contains("account_banned")) return "USER_BANNED";
        if (m.contains("economy_frozen") || m.contains("account_frozen")) {
            return "ECONOMY_FROZEN";
        }
        if (m.contains("prize_expired")) return "GIFT_CODE_EXPIRED";
        if (m.contains("prize_not_redeemable")
                || m.contains("prize_not_found")) {
            return "GIFT_CODE_INVALID";
        }
        if (m.contains("giveaway_closed") || m.contains("giveaway_not_active")
                || m.contains("giveaway_not_due")) {
            return "GIVEAWAY_CLOSED";
        }
        if (m.contains("giveaway_not_found")) return "GIVEAWAY_NOT_FOUND";
        return "GIVEAWAY_FAILED";
    }

    /** Premium plan (days -> Stars) from server app_config. */
    private interface PremiumPlansCallback {
        void run(JSONArray plans, JSONObject extra);
    }

    private static void premiumPlans(PremiumPlansCallback callback) {
        FlashBridge.client().select("app_config",
                "select=key,value&key=in.(premium_plans,extra_features)",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONArray plans = new JSONArray();
                        JSONObject extra = new JSONObject();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            if ("premium_plans".equals(row.optString("key"))) {
                                JSONArray v = row.optJSONArray("value");
                                if (v != null) plans = v;
                            } else if ("extra_features".equals(
                                    row.optString("key"))) {
                                JSONObject v = row.optJSONObject("value");
                                if (v != null) extra = v;
                            }
                        }
                        callback.run(plans, extra);
                    }
                    @Override public void onError(int code, String msg) {
                        callback.run(new JSONArray(), new JSONObject());
                    }
                });
    }

    private static long premiumPlanStars(JSONArray plans, int days) {
        for (int i = 0; i < plans.length(); i++) {
            JSONObject plan = plans.optJSONObject(i);
            if (plan != null && plan.optInt("days", 0) == days) {
                return plan.optLong("stars", 0);
            }
        }
        return 0;
    }

    private static int premiumDaysForMonths(JSONArray plans, int months) {
        for (int i = 0; i < plans.length(); i++) {
            JSONObject plan = plans.optJSONObject(i);
            if (plan == null) continue;
            int days = plan.optInt("days", 0);
            if (days > 0 && Math.max(1, Math.round(days / 30f)) == months) {
                return days;
            }
        }
        return 0;
    }

    /** Original gift-code options, priced in internal Stars (XTR). */
    private static void premiumGiftCodeOptions(RequestDelegate cb) {
        premiumPlans((plans, extra) -> {
            org.telegram.tgnet.Vector<TLRPC.TL_premiumGiftCodeOption> options =
                    new org.telegram.tgnet.Vector<>(
                            TLRPC.TL_premiumGiftCodeOption::TLdeserialize);
            if (extra.optBoolean("giveaways_enabled", false)) {
                int cap = extra.optInt("giveaway_max_winners", 100);
                int[] users = {1, 3, 5, 7, 10, 25, 50, 100};
                for (int count : users) {
                    if (count > cap && count != 100) continue;
                    for (int i = 0; i < plans.length(); i++) {
                        JSONObject plan = plans.optJSONObject(i);
                        if (plan == null) continue;
                        int days = plan.optInt("days", 0);
                        long stars = plan.optLong("stars", 0);
                        if (days <= 0 || stars <= 0) continue;
                        TLRPC.TL_premiumGiftCodeOption option =
                                new TLRPC.TL_premiumGiftCodeOption();
                        option.users = count;
                        option.months = Math.max(1, Math.round(days / 30f));
                        option.currency = "XTR";
                        option.amount = stars * count;
                        options.objects.add(option);
                    }
                }
            }
            FlashBridge.ok(cb, options);
        });
    }

    private static TLRPC.TL_inputStorePaymentPremiumGiveaway giveawayPurpose(
            TLRPC.InputInvoice invoice) {
        if (invoice instanceof TLRPC.TL_inputInvoicePremiumGiftCode
                && ((TLRPC.TL_inputInvoicePremiumGiftCode) invoice).purpose
                        instanceof TLRPC.TL_inputStorePaymentPremiumGiveaway) {
            return (TLRPC.TL_inputStorePaymentPremiumGiveaway)
                    ((TLRPC.TL_inputInvoicePremiumGiftCode) invoice).purpose;
        }
        return null;
    }

    /**
     * Original PaymentFormActivity confirmation for a giveaway: the
     * form is priced in Stars from the server plan; confirming it
     * (native_provider flash_stars_giveaway) calls createGiveaway.
     */
    private static void giveawayPaymentForm(
            TLRPC.TL_inputInvoicePremiumGiftCode invoice,
            TLRPC.TL_inputStorePaymentPremiumGiveaway purpose,
            RequestDelegate cb) {
        if ((purpose.additional_peers != null
                    && !purpose.additional_peers.isEmpty())
                || (purpose.countries_iso2 != null
                    && !purpose.countries_iso2.isEmpty())) {
            FlashBridge.err(cb, 400, "GIVEAWAY_BAD_PARAMS");
            return;
        }
        int winners = invoice.option == null ? 0 : invoice.option.users;
        int months = invoice.option == null ? 0 : invoice.option.months;
        premiumPlans((plans, extra) -> {
            if (!extra.optBoolean("giveaways_enabled", false)) {
                FlashBridge.err(cb, 403, "GIVEAWAY_DISABLED");
                return;
            }
            int days = premiumDaysForMonths(plans, months);
            long perSlot = premiumPlanStars(plans, days);
            if (winners < 1 || days <= 0 || perSlot <= 0) {
                FlashBridge.err(cb, 400, "GIVEAWAY_BAD_PARAMS");
                return;
            }
            TLRPC.TL_payments_paymentForm form =
                    new TLRPC.TL_payments_paymentForm();
            form.form_id = newFormId();
            form.title = "سحب Premium في القناة";
            form.description = "سيُحجز " + (perSlot * winners)
                    + " نجمة من رصيدك الداخلي مقدمًا: " + winners
                    + " فائز × " + months + " شهر Premium. "
                    + "تُسترد الجوائز غير المستخدمة بعد السحب.";
            form.native_provider = "flash_stars_giveaway";
            form.invoice = new TLRPC.TL_invoice();
            form.invoice.currency = "XTR";
            TLRPC.TL_labeledPrice price = new TLRPC.TL_labeledPrice();
            price.label = "Premium giveaway";
            price.amount = perSlot * winners;
            form.invoice.prices.add(price);
            FlashBridge.ok(cb, form);
        });
    }

    public interface GiveawayCreateCallback {
        void run(String error);
    }

    /** Confirm step from the original payment form (Stars escrow). */
    public static void createGiveaway(TLRPC.InputInvoice invoice,
                                      GiveawayCreateCallback callback) {
        TLRPC.TL_inputStorePaymentPremiumGiveaway purpose =
                giveawayPurpose(invoice);
        TLRPC.TL_inputInvoicePremiumGiftCode giftCode =
                invoice instanceof TLRPC.TL_inputInvoicePremiumGiftCode
                        ? (TLRPC.TL_inputInvoicePremiumGiftCode) invoice
                        : null;
        if (purpose == null || giftCode == null || giftCode.option == null) {
            callback.run("GIVEAWAY_BAD_PARAMS");
            return;
        }
        if ((purpose.additional_peers != null
                    && !purpose.additional_peers.isEmpty())
                || (purpose.countries_iso2 != null
                    && !purpose.countries_iso2.isEmpty())) {
            callback.run("GIVEAWAY_BAD_PARAMS");
            return;
        }
        String chatUuid = purpose.boost_peer == null ? null
                : FlashBridge.uuidForLong(
                        purpose.boost_peer instanceof TLRPC.TL_inputPeerChannel
                                ? ((TLRPC.TL_inputPeerChannel)
                                        purpose.boost_peer).channel_id
                                : purpose.boost_peer instanceof
                                        TLRPC.TL_inputPeerChat
                                        ? ((TLRPC.TL_inputPeerChat)
                                                purpose.boost_peer).chat_id
                                        : 0);
        if (chatUuid == null) {
            callback.run("PEER_ID_INVALID");
            return;
        }
        premiumPlans((plans, extra) -> {
            int days = premiumDaysForMonths(plans, giftCode.option.months);
            if (days <= 0) {
                callback.run("GIVEAWAY_BAD_PARAMS");
                return;
            }
            try {
                JSONObject args = new JSONObject()
                        .put("p_chat", chatUuid)
                        .put("p_winners", giftCode.option.users)
                        .put("p_premium_days", days)
                        .put("p_ends_at", java.time.Instant.ofEpochSecond(
                                purpose.until_date).toString())
                        .put("p_only_new_subscribers",
                                purpose.only_new_subscribers)
                        .put("p_idempotency_key",
                                "giveaway:" + purpose.random_id)
                        .put("p_winners_are_visible",
                                purpose.winners_are_visible)
                        .put("p_prize_description",
                                purpose.prize_description == null
                                        ? JSONObject.NULL
                                        : purpose.prize_description);
                FlashBridge.client().rpc("flash_giveaway_create", args,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.loadDialogs(null);
                                callback.run(null);
                            }
                            @Override public void onError(int code, String msg) {
                                callback.run(giveawayError(msg));
                            }
                        });
            } catch (Exception e) {
                callback.run("GIVEAWAY_FAILED");
            }
        });
    }

    private static JSONObject rpcObject(JSONArray rows) {
        if (rows == null || rows.length() == 0) return null;
        JSONObject first = rows.optJSONObject(0);
        if (first == null) return null;
        if (first.has("id") || first.has("status")
                || first.has("giveaway_id") || first.has("prize_id")) {
            return first;
        }
        java.util.Iterator<String> keys = first.keys();
        while (keys.hasNext()) {
            JSONObject inner = first.optJSONObject(keys.next());
            if (inner != null) return inner;
        }
        return first;
    }

    private static void giveawayInfo(
            TLRPC.TL_payments_getGiveawayInfo req, RequestDelegate cb) {
        String chatUuid = req.peer == null ? null
                : FlashBridge.uuidForLong(
                        req.peer instanceof TLRPC.TL_inputPeerChannel
                                ? ((TLRPC.TL_inputPeerChannel) req.peer).channel_id
                                : req.peer instanceof TLRPC.TL_inputPeerChat
                                        ? ((TLRPC.TL_inputPeerChat) req.peer).chat_id
                                        : 0);
        String messageUuid = FlashBridge.uuidForInt(req.msg_id);
        if (chatUuid == null || messageUuid == null) {
            FlashBridge.err(cb, 400, "GIVEAWAY_NOT_FOUND");
            return;
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_chat", chatUuid)
                    .put("p_message", messageUuid);
            FlashBridge.client().rpc("flash_giveaway_info_for_message", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject info = rpcObject(rows);
                            if (info == null) {
                                FlashBridge.err(cb, 400, "GIVEAWAY_NOT_FOUND");
                                return;
                            }
                            String status = info.optString("status", "");
                            long endsAt = FlashBridge.epochSeconds(
                                    info.optString("ends_at", null));
                            boolean due = "active".equals(status)
                                    && endsAt > 0
                                    && endsAt <= System.currentTimeMillis() / 1000;
                            if (due) {
                                // Lazy draw, then re-read the results.
                                drawThenInfo(info.optString("id"), args, cb);
                            } else if ("active".equals(status)
                                    && info.optBoolean("is_subscribed")
                                    && info.isNull("my_status")) {
                                enterThenInfo(info.optString("id"), args, cb);
                            } else {
                                FlashBridge.ok(cb, buildGiveawayInfo(info));
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400, giveawayError(msg));
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "GIVEAWAY_FAILED");
        }
    }

    private static void drawThenInfo(String giveawayId, JSONObject args,
                                     RequestDelegate cb) {
        try {
            FlashBridge.client().rpc("flash_giveaway_draw",
                    new JSONObject().put("p_giveaway", giveawayId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.loadDialogs(null);
                            reReadGiveawayInfo(args, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            reReadGiveawayInfo(args, cb);
                        }
                    });
        } catch (Exception e) {
            reReadGiveawayInfo(args, cb);
        }
    }

    private static void enterThenInfo(String giveawayId, JSONObject args,
                                      RequestDelegate cb) {
        try {
            FlashBridge.client().rpc("flash_giveaway_enter",
                    new JSONObject().put("p_giveaway", giveawayId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            reReadGiveawayInfo(args, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            reReadGiveawayInfo(args, cb);
                        }
                    });
        } catch (Exception e) {
            reReadGiveawayInfo(args, cb);
        }
    }

    private static void reReadGiveawayInfo(JSONObject args,
                                           RequestDelegate cb) {
        FlashBridge.client().rpc("flash_giveaway_info_for_message", args,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject info = rpcObject(rows);
                        if (info == null) {
                            FlashBridge.err(cb, 400, "GIVEAWAY_NOT_FOUND");
                        } else {
                            FlashBridge.ok(cb, buildGiveawayInfo(info));
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 400, giveawayError(msg));
                    }
                });
    }

    private static TLObject buildGiveawayInfo(JSONObject info) {
        String status = info.optString("status", "");
        int start = (int) FlashBridge.epochSeconds(
                info.optString("created_at", null));
        if ("active".equals(status)) {
            TLRPC.TL_payments_giveawayInfo result =
                    new TLRPC.TL_payments_giveawayInfo();
            result.start_date = start;
            String myStatus = info.isNull("my_status") ? null
                    : info.optString("my_status", null);
            result.participating = "entered".equals(myStatus);
            if (!result.participating
                    && info.optBoolean("only_new_subscribers")
                    && info.optBoolean("is_subscribed")) {
                long joined = FlashBridge.epochSeconds(
                        info.optString("my_joined_channel_at", null));
                if (joined > 0 && joined < start) {
                    result.joined_too_early_date = (int) joined;
                }
            }
            return result;
        }
        TLRPC.TL_payments_giveawayInfoResults result =
                new TLRPC.TL_payments_giveawayInfoResults();
        result.start_date = start;
        long finish = FlashBridge.epochSeconds(
                info.optString("drawn_at", null));
        if (finish <= 0) {
            finish = FlashBridge.epochSeconds(
                    info.optString("ends_at", null));
        }
        result.finish_date = (int) finish;
        result.winners_count = info.optInt("winners_drawn", 0);
        result.activated_count = info.optInt("activated_count", 0);
        result.refunded = info.optBoolean("refunded", false)
                || "cancelled".equals(status);
        JSONObject prize = info.optJSONObject("my_prize");
        result.winner = prize != null;
        if (prize != null) {
            result.gift_code_slug = prize.optString("prize_id", null);
        }
        return result;
    }

    private static void checkGiftCode(String slug, RequestDelegate cb) {
        if (slug == null || slug.isEmpty()) {
            FlashBridge.err(cb, 400, "GIFT_CODE_INVALID");
            return;
        }
        try {
            FlashBridge.client().rpc("flash_giveaway_prize_by_slug",
                    new JSONObject().put("p_prize", slug),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject prize = rpcObject(rows);
                            if (prize == null
                                    || !prize.optBoolean("mine")) {
                                FlashBridge.err(cb, 400, "GIFT_CODE_INVALID");
                                return;
                            }
                            TLRPC.TL_payments_checkedGiftCode result =
                                    new TLRPC.TL_payments_checkedGiftCode();
                            result.via_giveaway = true;
                            result.days = prize.optInt("premium_days", 0);
                            result.months = Math.max(1,
                                    Math.round(result.days / 30f));
                            result.date = (int) FlashBridge.epochSeconds(
                                    prize.optString("issued_at", null));
                            result.used_date = (int) FlashBridge.epochSeconds(
                                    prize.optString("redeemed_at", null));
                            FlashBridge.ok(cb, result);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400, giveawayError(msg));
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 400, "GIFT_CODE_INVALID");
        }
    }

    private static void applyGiftCode(String slug, RequestDelegate cb) {
        if (slug == null || slug.isEmpty()) {
            FlashBridge.err(cb, 400, "GIFT_CODE_INVALID");
            return;
        }
        try {
            FlashBridge.client().rpc("flash_giveaway_redeem_prize",
                    new JSONObject().put("p_prize", slug),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject result = rpcObject(rows);
                            if (result != null
                                    && !result.optBoolean("ok", true)) {
                                FlashBridge.err(cb, 400, "expired".equals(
                                        result.optString("status"))
                                        ? "GIFT_CODE_EXPIRED"
                                        : "GIFT_CODE_INVALID");
                                return;
                            }
                            FlashBridge.loadDialogs(null);
                            FlashBridge.ok(cb, new TLRPC.TL_updates());
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400, giveawayError(msg));
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 400, "GIFT_CODE_INVALID");
        }
    }

}
