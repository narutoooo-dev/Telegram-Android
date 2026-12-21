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
        // Calls/live + transcription/translation live in FlashCalls/FlashAi
        // (v23: fixed call_signals columns/kinds, TURN/SFU config, quotas).
        if (FlashAi.handle(request, cb)) return true;
        if (FlashCalls.handle(request, cb)) return true;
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
                if (configured) {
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
            // Giveaways are not sold on our server; honest empty list.
            org.telegram.tgnet.Vector<TL_stars.TL_starsGiveawayWinnersOption> empty =
                    new org.telegram.tgnet.Vector<>(
                            TL_stars.TL_starsGiveawayWinnersOption::TLdeserialize);
            FlashBridge.ok(cb, empty);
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
            starGifts(cb);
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
        if (request instanceof TL_stars.getResaleStarGifts
                || request instanceof TL_stars.getResaleStarGiftsMerged) {
            // No resale market on our server yet: honest empty list so
            // the original market/collectible tabs finish loading
            // instead of erroring. Catalog gifts are bought from the
            // gift store (getStarGifts), not faked as resale lots.
            TL_stars.resaleStarGifts res = new TL_stars.resaleStarGifts();
            res.count = 0;
            res.next_offset = "";
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TL_stars.getStarGiftCollections) {
            // No gift collections on our server yet: honest empty list.
            FlashBridge.ok(cb, new TL_stars.TL_starGiftCollections());
            return true;
        }
        if (request instanceof TL_stars.checkCanSendGift) {
            FlashBridge.ok(cb, new TL_stars.checkCanSendGiftResultOk());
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
        if (request instanceof TLRPC.TL_payments_getPremiumGiftCodeOptions) {
            paymentPlans("premium", (configured, provider, plans) -> {
                org.telegram.tgnet.Vector<TLRPC.TL_premiumGiftOption> options =
                        new org.telegram.tgnet.Vector<>(
                                TLRPC.TL_premiumGiftOption::TLdeserialize);
                if (configured) {
                    for (int i = 0; i < plans.length(); i++) {
                        JSONObject plan = plans.optJSONObject(i);
                        if (plan == null) continue;
                        TLRPC.TL_premiumGiftOption option =
                                new TLRPC.TL_premiumGiftOption();
                        option.months = Math.max(1, Math.round(
                                plan.optInt("premium_days", 30) / 30f));
                        option.currency = plan.optString("currency", "EGP");
                        option.amount = plan.optLong("amount_minor", 0);
                        options.objects.add(option);
                    }
                }
                FlashBridge.ok(cb, options);
            });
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
                                                    entry.optLong("delta", 0));
                                            tx.date = (int) FlashBridge.epochSeconds(
                                                    entry.optString("created_at", null));
                                            tx.title = entry.optString("note", "");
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
        gift.sticker = giftDocument(row);
        return gift;
    }

    /**
     * Original animated-gift sticker document backed by our storage:
     * animation_url is a public content-bucket URL (gifts/<slug>.tgs);
     * FlashFiles turns bucket/path into the file_reference the original
     * downloader + RLottie renderer already understand.
     */
    private static TLRPC.Document giftDocument(JSONObject row) {
        String url = row.optString("animation_url", "");
        if (url.isEmpty() || "null".equals(url)) {
            url = row.optString("media_url", "");
        }
        String marker = "/storage/v1/object/public/";
        int at = url.indexOf(marker);
        if (at < 0) return emptyDocument();
        String rest = url.substring(at + marker.length());
        int slash = rest.indexOf('/');
        if (slash <= 0) return emptyDocument();
        String bucket = rest.substring(0, slash);
        String path = rest.substring(slash + 1);
        String name = path.substring(path.lastIndexOf('/') + 1);
        String mime = FlashFiles.mime(name,
                "tgs".equals(row.optString("animation_type", ""))
                        ? "application/x-tgsticker" : "");
        JSONObject media = FlashFiles.mediaJson(bucket, path, mime,
                512, 512, 0, row.optLong("animation_size", 0), name, "sticker");
        TLRPC.TL_document document = FlashFiles.document(media);
        return document != null ? document : emptyDocument();
    }

    private static TLRPC.TL_documentEmpty emptyDocument() {
        TLRPC.TL_documentEmpty document = new TLRPC.TL_documentEmpty();
        document.id = 0;
        return document;
    }

    private static void starGifts(RequestDelegate cb) {
        // Catalog is read from our server every time the original gift
        // sheet opens, so Admin publish/stop-sale/price edits and new
        // seeded gifts appear without an app update.
        FlashBridge.client().select("gifts_catalog",
                "is_active=eq.true&select=*&order=stars_price.asc",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TL_stars.TL_starGifts res = new TL_stars.TL_starGifts();
                        long hash = rows.length();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            res.gifts.add(toStarGift(row));
                            hash = hash * 1000003L
                                    + FlashBridge.epochSeconds(
                                            row.optString("updated_at", null))
                                    + row.optLong("stars_price", 0);
                        }
                        res.hash = (int) (hash & 0x7fffffffL);
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        TL_stars.TL_starGifts res = new TL_stars.TL_starGifts();
                        res.hash = 1;
                        FlashBridge.ok(cb, res);
                    }
                });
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
        String message = row.optString("message", "");
        if (!message.isEmpty() && !"null".equals(message)) {
            TLRPC.TL_textWithEntities text = new TLRPC.TL_textWithEntities();
            text.text = message;
            saved.message = text;
            saved.flags |= 4;
        }
        saved.unsaved = !row.optBoolean("is_displayed", true);
        if (saved.unsaved) saved.flags |= 1 << 5;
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
        if (!owner.isEmpty() && !"null".equals(owner)) {
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = FlashBridge.longId(owner);
            gift.owner_id = peer;
            gift.flags |= 1; // owner_id present
        }
        TL_stars.starGiftAttributeModel model =
                new TL_stars.starGiftAttributeModel();
        model.name = gift.title;
        model.document = gift.sticker;
        TL_stars.TL_starGiftAttributeRarity rarity =
                new TL_stars.TL_starGiftAttributeRarity();
        String r = catalog.optString("rarity", "common");
        rarity.permille = "legendary".equals(r) ? 10
                : "epic".equals(r) ? 50
                : "rare".equals(r) ? 200 : 1000;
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
        backdropAttr.rarity = rarity;
        gift.attributes.add(backdropAttr);
        TL_stars.starGiftAttributePattern pattern =
                new TL_stars.starGiftAttributePattern();
        pattern.name = gift.title;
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
        peerColor.accent_color = backdrop.center_color;
        peerColor.dark_accent_color = backdrop.edge_color;
        peerColor.flags |= 1;
        peerColor.flags |= 1 << 1;
        peerColor.colors = new ArrayList<>();
        peerColor.colors.add(backdrop.center_color);
        peerColor.colors.add(backdrop.edge_color);
        peerColor.colors.add(backdrop.pattern_color);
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

    private static void savedStarGifts(TL_stars.getSavedStarGifts req,
                                       RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        String owner = me;
        if (req != null && req.peer instanceof TLRPC.TL_inputPeerUser) {
            String uuid = FlashBridge.uuidForLong(
                    ((TLRPC.TL_inputPeerUser) req.peer).user_id);
            if (uuid != null) owner = uuid;
        }
        boolean ownProfile = owner.equals(me);
        // Other people's profiles show displayed gifts only (RLS also
        // enforces this server-side); your own list shows everything owned.
        String filter = "owner_id=eq." + owner + "&status=eq.owned"
                + (ownProfile ? "" : "&is_displayed=eq.true")
                + "&select=*,gifts_catalog(*)&order=created_at.desc&limit=100";
        FlashBridge.client().select("gift_ownership", filter,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TL_stars.TL_payments_savedStarGifts res =
                                new TL_stars.TL_payments_savedStarGifts();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null
                                    || savedGiftExcluded(req, row)) continue;
                            res.gifts.add(toSavedGift(row));
                        }
                        res.count = res.gifts.size();
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TL_stars.TL_payments_savedStarGifts());
                    }
                });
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
                            + "&select=*,gifts_catalog(*)",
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
                        + "&select=*,gifts_catalog!inner(*)",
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
     * gift_ownership + catalog slug/serial. TL_inputSavedStarGiftUser
     * (msg_id) has no server row yet: gift service messages are not
     * created, so it resolves to null.
     */
    private static void resolveOwnership(TL_stars.InputSavedStarGift input,
                                         UuidCallback callback) {
        String sync = ownershipUuid(input);
        if (sync != null) {
            callback.run(sync);
            return;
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
        FlashBridge.client().rpc(fn, args,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        if (boolResult) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        } else {
                            FlashBridge.ok(cb, new TLRPC.TL_updates());
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 400, giftError(msg));
                    }
                });
    }

    private static String giftError(String msg) {
        String m = msg == null ? "" : msg;
        if (m.contains("insufficient_stars")) return "BALANCE_TOO_LOW";
        if (m.contains("sold_out")) return "STARGIFT_USAGE_LIMITED";
        if (m.contains("gift_unavailable")) return "STARGIFT_UNAVAILABLE";
        return "GIFT_ACTION_FAILED";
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
                fn = "transfer_gift";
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
                        String to = req.to_id instanceof TLRPC.TL_inputPeerUser
                                ? FlashBridge.uuidForLong(
                                        ((TLRPC.TL_inputPeerUser) req.to_id)
                                                .user_id)
                                : null;
                        if (to == null) {
                            FlashBridge.err(cb, 400, "GIFT_NOT_FOUND");
                            return;
                        }
                        args.put("p_recipient", to);
                    }
                    giftRpc(fn, args, boolResult, cb);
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
     * catalog row, never from the client. sendStarsForm then settles
     * the same invoice in our ledger.
     */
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
                        long total = row.optLong("stars_price", 0);
                        if (invoice.include_upgrade
                                && !row.isNull("upgrade_stars")) {
                            total += row.optLong("upgrade_stars", 0);
                        }
                        TLRPC.TL_payments_paymentFormStarGift form =
                                new TLRPC.TL_payments_paymentFormStarGift();
                        form.form_id = FlashBridge.longId(giftUuid);
                        form.invoice = new TLRPC.TL_invoice();
                        form.invoice.currency = "XTR";
                        TLRPC.TL_labeledPrice price =
                                new TLRPC.TL_labeledPrice();
                        price.label = row.optString("name", "Gift");
                        price.amount = total;
                        form.invoice.prices.add(price);
                        FlashBridge.ok(cb, form);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void sendStarsForm(TL_stars.TL_payments_sendStarsForm req,
                                      RequestDelegate cb) {
        try {
            if (req.invoice instanceof TLRPC.TL_inputInvoiceStarGift) {
                TLRPC.TL_inputInvoiceStarGift invoice =
                        (TLRPC.TL_inputInvoiceStarGift) req.invoice;
                String giftUuid = FlashBridge.uuidForLong(invoice.gift_id);
                String recipient = invoice.peer instanceof TLRPC.TL_inputPeerUser
                        ? FlashBridge.uuidForLong(
                                ((TLRPC.TL_inputPeerUser) invoice.peer).user_id)
                        : FlashBridge.client().getUserId();
                if (giftUuid == null || recipient == null) {
                    FlashBridge.err(cb, 400, "STARGIFT_UNAVAILABLE");
                    return;
                }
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
                                TLRPC.TL_payments_paymentResult result =
                                        new TLRPC.TL_payments_paymentResult();
                                result.updates = new TLRPC.TL_updates();
                                FlashBridge.ok(cb, result);
                            }
                            @Override public void onError(int code, String msg) {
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
                        giftRpc("upgrade_gift", new JSONObject()
                                .put("p_ownership", own), false, cb);
                    } catch (Exception e) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
            } else if (req.invoice
                    instanceof TLRPC.TL_inputInvoiceStarGiftTransfer) {
                TLRPC.TL_inputInvoiceStarGiftTransfer invoice =
                        (TLRPC.TL_inputInvoiceStarGiftTransfer) req.invoice;
                String to = invoice.to_id instanceof TLRPC.TL_inputPeerUser
                        ? FlashBridge.uuidForLong(
                                ((TLRPC.TL_inputPeerUser) invoice.to_id).user_id)
                        : null;
                if (to == null) {
                    FlashBridge.err(cb, 400, "GIFT_NOT_FOUND");
                    return;
                }
                resolveOwnership(invoice.stargift, own -> {
                    if (own == null) {
                        FlashBridge.err(cb, 400, "GIFT_NOT_FOUND");
                        return;
                    }
                    try {
                        giftRpc("transfer_gift", new JSONObject()
                                .put("p_ownership", own)
                                .put("p_recipient", to), false, cb);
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
        if (req.invoice instanceof TLRPC.TL_inputInvoiceStarGift) {
            starGiftPaymentForm(
                    (TLRPC.TL_inputInvoiceStarGift) req.invoice, cb);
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
                            form.title = plan.optString("title", "Flash");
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

    // BotFather chat ids seen this session (positive + negative cache so the
    // send path does not query the server for every message).
    private static final java.util.Set<String> botFatherChats =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private static final java.util.Set<String> nonBotFatherChats =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /**
     * Called from the send path after a text message is stored. If the chat
     * is the BotFather chat, the server state machine (botfather_handle,
     * migration v24) processes the full command set (/newbot flow, /mybots,
     * /setname, /setdescription, /setabouttext, /setuserpic, /setcommands,
     * /setinline, /setjoingroups, /setprivacy, /token, /revoke, /deletebot)
     * and inserts the reply as a BotFather message in the original chat.
     * Bot tokens are returned once inside that reply; only hashes are stored.
     */
    static void maybeBotFather(String chatId, String text) {
        if (chatId == null || text == null || nonBotFatherChats.contains(chatId)) return;
        if (botFatherChats.contains(chatId)) {
            botFatherReply(chatId, text);
            return;
        }
        FlashBridge.client().select("chats",
                "select=bot_id&id=eq." + chatId,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        String botId = chat == null ? "" : chat.optString("bot_id", "");
                        if (botId.isEmpty() || "null".equals(botId)) {
                            nonBotFatherChats.add(chatId);
                            return;
                        }
                        FlashBridge.client().select("bots",
                                "select=username&id=eq." + botId,
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray bots) {
                                        JSONObject bot = bots.length() > 0
                                                ? bots.optJSONObject(0) : null;
                                        if (bot != null && "botfather".equals(
                                                bot.optString("username"))) {
                                            botFatherChats.add(chatId);
                                            botFatherReply(chatId, text);
                                        } else {
                                            nonBotFatherChats.add(chatId);
                                        }
                                    }
                                    @Override public void onError(int code, String msg) {}
                                });
                    }
                    @Override public void onError(int code, String msg) {}
                });
    }

    static void botFatherReply(String chatId, String text) {
        try {
            FlashBridge.client().rpc("botfather_handle",
                    new JSONObject().put("p_chat", chatId).put("p_text", text),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            // Reply message is already inserted server-side as
                            // BotFather (sender_bot_id); realtime/history in the
                            // original chat renders it. Nothing to fake locally.
                        }
                        @Override public void onError(int code, String msg) {}
                    });
        } catch (Exception ignored) {}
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
                                new android.os.Handler(
                                        android.os.Looper.getMainLooper())
                                        .postDelayed(() -> pollInlineResults(
                                                qid, attempt + 1, cb), 700);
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
}

