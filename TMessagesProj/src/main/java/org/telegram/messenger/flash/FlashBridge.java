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
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_iv;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.tgnet.tl.TL_stories;
import org.telegram.tgnet.tl.TL_feed;
import org.telegram.tgnet.tl.TL_phone;
import org.telegram.tgnet.tl.TL_ephemeral;
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.tgnet.tl.TL_bots;
import org.telegram.tgnet.tl.TL_fragment;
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
    // Official-representative verification (distinct from the blue
    // verified badge): upstream TL mechanism is bot_verification_icon
    // (custom-emoji mark before the name) + UserFull/ChatFull
    // bot_verification {icon, description} (profile banner row).
    // Server flag: is_official (profiles/bots/chats), Admin-granted.
    // Icon item seeded by migration v43_media_official with this UUID.
    static final String OFFICIAL_ICON_UUID =
            "f1a50000-0000-4000-8000-000000000044";

    static long officialIconId() {
        return longId(OFFICIAL_ICON_UUID);
    }

    // Original Telegram profile warning for SCAM/FAKE peers
    // (PeerInfo.ScamWarning): the server bio of a flagged account,
    // bot, group or channel is this text, shown in the original
    // profile about row. The badge beside the name stays the
    // separate SCAM/FAKE drawable; this is only the bio text.
    static final String SCAM_WARNING =
            "\u26a0\ufe0f Warning: Many users reported this account "
                    + "as a scam or a fake account. Please be careful, "
                    + "especially if it asks you for money.";

    static String scamAbout(boolean scam, boolean fake, String about) {
        if (scam || fake) return SCAM_WARNING;
        // A cached warning from before the flag was removed must not
        // survive as the bio once Admin clears SCAM/FAKE.
        if (SCAM_WARNING.equals(about)) return "";
        return about == null ? "" : about;
    }

    static TL_bots.BotVerification officialVerification(String noun) {
        TL_bots.BotVerification value = new TL_bots.BotVerification();
        value.bot_id = 0;
        value.icon = officialIconId();
        value.description = new TLRPC.TL_textWithEntities();
        value.description.text = "This " + noun
                + " is verified as official by the representatives of"
                + " Flash Team.";
        return value;
    }

    // Multi-account (2026-12-25): login-in-progress and identity
    // state are PER account slot. They used to be single globals, so
    // adding a second account overwrote the first account's session
    // and profile (old slot took the new name/number/photo, kept its
    // chats). currentAccount() is the slot bound to this thread by
    // ConnectionsManager / async callbacks, else the selected slot.
    private static final String[] pendingPhone = {"", "", "", ""};
    private static final String[] pendingSessionId = {"", "", "", ""};
    private static final String[] pendingCode = {"", "", "", ""};
    private static final String[] pendingRecoveryEmail = {"", "", "", ""};
    private static final boolean[] viewerIsOwner = new boolean[4];
    private static final String[] viewerRoleUid = new String[4];
    private static final JSONObject[] selfProfiles = new JSONObject[4];

    static int currentAccount() {
        int bound = FlashSupabaseClient.contextAccount();
        // Unbound threads (UI resume, push, player) act as the
        // selected account. This used to recurse into itself, so
        // every unbound call died with StackOverflowError and the
        // foreground resync / dead-session routing never ran.
        return FlashSupabaseClient.clampAccount(bound >= 0 ? bound
                : UserConfig.selectedAccount);
    }

    // Viewer-scoped caches are PER account slot: two signed-in
    // accounts in the same group/channel must never share seen-id
    // dedup, read markers, peer/member/phone/history state, or one
    // account's realtime delivery would suppress the other's
    // update, badge and notification (2026-12-25 multi-account).
    @SuppressWarnings("unchecked")
    private static <K, V> Map<K, V>[] perAccountMaps() {
        Map<K, V>[] maps = new Map[4];
        for (int i = 0; i < maps.length; i++) {
            maps[i] = new java.util.concurrent.ConcurrentHashMap<>();
        }
        return maps;
    }

    @SuppressWarnings("unchecked")
    private static <T> Set<T>[] perAccountSets() {
        Set<T>[] sets = new Set[4];
        for (int i = 0; i < sets.length; i++) {
            sets[i] = java.util.Collections.newSetFromMap(
                    new java.util.concurrent.ConcurrentHashMap<>());
        }
        return sets;
    }

    static JSONObject selfProfile() {
        return selfProfiles[currentAccount()];
    }

    static void setSelfProfile(JSONObject profile) {
        selfProfiles[currentAccount()] = profile;
    }

    // Viewer-scoped caches (phone visibility, member roles, history
    // prefetch, peer/type, read markers) are keyed by chat/user uuid,
    // which is only safe for ONE viewer: account B must never read
    // what account A was allowed to see. When the bound account's
    // uid differs from the uid that filled them, clear them. The
    // server refills them for the new viewer; identity/bootstrap/
    // dialogs state above is already per-slot and survives.
    private static volatile String cacheOwnerUid;

    static void clearForeignCachesIfNeeded() {
        // Viewer caches are per-slot arrays now, and settings/stories
        // caches are per-slot too, so a switch (or a background
        // account's request) clears nothing and can never paint one
        // account's state into another. Kept as the single hook
        // callers already invoke on switch/login/request.
        String me = client().getUserId();
        if (me != null) cacheOwnerUid = me;
    }

    /** Logout/delete-from-device for ONE slot: drop only that
     *  slot's identity + viewer caches. Other accounts keep their
     *  sessions, chats, badges and notifications untouched. The
     *  server account itself is never deleted here. */
    static void clearAccountState(int account) {
        int slot = FlashSupabaseClient.clampAccount(account);
        viewerIsOwner[slot] = false;
        viewerRoleUid[slot] = null;
        selfProfiles[slot] = null;
        selfFreezes[slot] = null;
        bootstrapCaches[slot] = null;
        giftsHomeCaches[slot] = null;
        bootstrapLoaded[slot] = false;
        bootstrapInFlight[slot] = false;
        dialogsLoadInFlight[slot] = false;
        dialogsLoadPending[slot] = false;
        dialogsDebounceArmed[slot] = false;
        lastStartupSyncAt[slot] = 0;
        lastSelfProfileFetchAt[slot] = 0;
        lastFreezeLoadAt[slot] = 0;
        pendingPhone[slot] = "";
        pendingSessionId[slot] = "";
        pendingCode[slot] = "";
        pendingRecoveryEmail[slot] = "";
        presenceOnline[slot] = false;
        presenceBeatAt[slot] = 0;
        globalMaxSeq[slot].set(0);
        for (Map<?, ?>[] perAccount : new Map<?, ?>[][]{
                phoneByUser, phoneFetchedAt, botRowCache, botRowCacheAt,
                avatarPathCache, avatarPathCacheAt, storiesMaxByUser,
                peerCache, chatTypeCache, outboxSeqByChat, inboxSeqByChat,
                topSeqByChat, pinnedMsgByChat, historyPrefetch,
                historyPrefetchAt, memberCache, nameByUser,
                signaturesByChat, noforwardsByChat, channelPtsById,
                readMarksVisibleCache, presenceGateCache, presenceByUser,
                identityHealAt, collectibleInfoCache}) {
            perAccount[slot].clear();
        }
        for (Set<?>[] perAccount : new Set<?>[][]{
                seenMessageIds, suppressedScheduledIds, deletedMessageIds,
                memberChatsLoaded}) {
            perAccount[slot].clear();
        }
        FlashSupabaseClient.withAccount(slot, () -> {
            FlashExtra.invalidateSettingsCache();
            FlashExtra.clearAccountCaches(slot);
            FlashStories.clearCachedRows();
            FlashChats.invalidateStickerCache();
            FlashThemes.invalidateEmojiItemsCache();
            FlashCommunities.clearAccount(slot);
        });
        beforeAfterEnabled[slot] = false;
        beforeAfterFlagAt[slot] = 0;
        pollingSessionId[slot] = "";
        // Direct-chat pairs belonging to the departing account.
        String uid = clientFor(slot).getUserId();
        if (uid != null) {
            directChatCache.keySet().removeIf(
                    k -> k.startsWith(uid + ":"));
        }
    }

    /** Local logout / delete-from-device for ONE slot (original
     *  performLogout types 0/2: auth-key drop, session revoke, ToS
     *  decline). Ends only this slot's Flash session, socket, push
     *  row and identity caches; other accounts stay signed in and
     *  the server account itself is never deleted here. Without
     *  this the stored session resurrected the removed account on
     *  the next cold start. */
    public static void onLocalLogout(int account) {
        int slot = FlashSupabaseClient.clampAccount(account);
        FlashSupabaseClient.withAccount(slot, () -> {
            try {
                FlashRealtimeTransport.stop(slot);
                try {
                    FlashPush.clearAccountNotifications(slot);
                } catch (Throwable ignored) {}
                clearAccountState(slot);
                FlashWallet.clearAccount(slot);
                FlashConnection.clearAccount(slot);
                FlashCalls.clearAccount(slot);
                new FlashAuth(client()).signOut();
            } catch (Throwable e) {
                if (e instanceof VirtualMachineError) {
                    throw (VirtualMachineError) e;
                }
                FileLog.e(e);
            }
        });
    }
    // Freeze ban (v46): own freeze status from my_freeze_status(),
    // rendered ONLY through the original restriction surface
    // (TL_user.restricted + restriction_reason) on the self user.
    // No new screen/design; server triggers are the enforcement.
    private static final JSONObject[] selfFreezes = new JSONObject[4];
    private static final long[] lastFreezeLoadAt = new long[4];

    static JSONObject selfFreeze() { return selfFreezes[currentAccount()]; }
    static void setSelfFreeze(JSONObject freeze) {
        selfFreezes[currentAccount()] = freeze;
    }


    // ---------- multiple usernames (v59), original Username screen ----------
    private static FlashSupabaseClient.Callback<JSONArray> boolRpcCallback(
            RequestDelegate cb) {
        return new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray rows) {
                loadDialogs(null);
                ok(cb, new TLRPC.TL_boolTrue());
            }
            @Override public void onError(int code, String msg) {
                String m = msg == null ? "" : msg;
                if (m.contains("USERNAMES_ACTIVE_TOO_MUCH")) {
                    err(cb, 400, "USERNAMES_ACTIVE_TOO_MUCH");
                } else if (m.contains("username_taken")
                        || m.contains("username_reserved")
                        || m.contains("username_in_use")
                        || m.contains("username_owned")) {
                    err(cb, 400, "USERNAME_OCCUPIED");
                } else if (m.contains("bad_username")) {
                    err(cb, 400, "USERNAME_INVALID");
                } else {
                    err(cb, 500, "FLASH_ERROR");
                }
            }
        };
    }

    private static void usernameRpc(String fn, String k1, Object v1,
            String k2, Object v2, RequestDelegate cb) {
        try {
            client().rpc(fn, new JSONObject().put(k1, v1).put(k2, v2),
                    boolRpcCallback(cb));
        } catch (Exception e) { err(cb, 500, "FLASH_ERROR"); }
    }

    // Collectible (premium) usernames: the original profile / also-
    // usernames row sends TL_fragment.getCollectibleInfo for a
    // non-editable username and opens FragmentUsernameBottomSheet with
    // the answer. That request was never wired, so tapping a premium
    // username silently did nothing. The server is the truth for
    // price (Stars), owner and purchase/reserve/auction state; the
    // last answer is cached so the original sheet can render the
    // state TL_collectibleInfo itself cannot carry.
    private static final Map<String, JSONObject>[]
            collectibleInfoCache = perAccountMaps();

    public static JSONObject collectibleUsernameInfo(String username) {
        if (username == null) return null;
        return collectibleInfoCache[currentAccount()].get(
                username.trim().toLowerCase(java.util.Locale.ROOT)
                        .replace("@", ""));
    }

    static void rememberCollectibleInfo(JSONObject info) {
        if (info == null) return;
        String name = info.optString("username", "");
        if (!name.isEmpty()) {
            collectibleInfoCache[currentAccount()].put(
                    name.toLowerCase(java.util.Locale.ROOT), info);
        }
    }

    /** Fetch collectible info; callback gets the json or null when the
     *  name is ordinary / system / unknown (never purchasable). */
    public static void fetchCollectibleUsernameInfo(String username,
            java.util.function.Consumer<JSONObject> done) {
        String name = username == null ? ""
                : username.trim().toLowerCase(java.util.Locale.ROOT)
                        .replace("@", "");
        if (!name.matches("[a-z][a-z0-9_]{2,31}")) {
            if (done != null) done.accept(null);
            return;
        }
        try {
            client().rpc("flash_username_listing",
                    new JSONObject().put("p_username", name),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject info = null;
                            try {
                                Object v = rows.length() > 0
                                        ? rows.opt(0) : null;
                                if (v instanceof JSONObject) {
                                    info = (JSONObject) v;
                                } else if (v instanceof String) {
                                    info = new JSONObject((String) v);
                                }
                            } catch (Exception ignored) {}
                            if (info != null
                                    && !info.optBoolean("collectible",
                                            false)) {
                                info = null;
                            }
                            if (info != null) {
                                rememberCollectibleInfo(info);
                            } else {
                                collectibleInfoCache[currentAccount()].remove(name);
                            }
                            if (done != null) done.accept(info);
                        }
                        @Override public void onError(int c, String m) {
                            if (done != null) done.accept(null);
                        }
                    });
        } catch (Exception e) {
            if (done != null) done.accept(null);
        }
    }

    private static void getCollectibleInfo(
            TL_fragment.TL_getCollectibleInfo req, RequestDelegate cb) {
        if (!(req.collectible
                instanceof TL_fragment.TL_inputCollectibleUsername)) {
            // Collectible phone numbers are not part of our server.
            errSilent(cb, "COLLECTIBLE_NOT_FOUND");
            return;
        }
        String name = ((TL_fragment.TL_inputCollectibleUsername)
                req.collectible).username;
        fetchCollectibleUsernameInfo(name, info -> {
            if (info == null) {
                errSilent(cb, "COLLECTIBLE_NOT_FOUND");
                return;
            }
            ok(cb, collectibleInfoObject(info, name));
        });
    }

    /** TL_collectibleInfo from server json: real Stars price only,
     *  no invented fiat/TON amount. */
    public static TL_fragment.TL_collectibleInfo collectibleInfoObject(
            JSONObject info, String fallbackName) {
        TL_fragment.TL_collectibleInfo res =
                new TL_fragment.TL_collectibleInfo();
        String when = info == null ? "" : info.optString("acquired_at", "");
        if (when.isEmpty() || "null".equals(when)) {
            when = info == null ? "" : info.optString("created_at", "");
        }
        res.purchase_date = (int) epochSeconds(when);
        long price = info == null || info.isNull("price_stars") ? 0
                : info.optLong("price_stars", 0);
        res.crypto_currency = price > 0 ? "XTR" : "";
        res.crypto_amount = price;
        res.currency = "";
        res.amount = 0;
        res.url = "https://flash.deltadev.me/"
                + (info == null ? fallbackName
                        : info.optString("username", fallbackName));
        return res;
    }

    /** Buy an available collectible username with Stars (server
     *  deducts atomically). Callback: null on success, else the
     *  server error text (insufficient_stars / username_unavailable). */
    public static void buyCollectibleUsername(String username,
            java.util.function.Consumer<String> done) {
        String name = username == null ? ""
                : username.trim().toLowerCase(java.util.Locale.ROOT)
                        .replace("@", "");
        try {
            client().rpc("buy_premium_username",
                    new JSONObject().put("p_username", name),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            collectibleInfoCache[currentAccount()].remove(name);
                            lastSelfProfileFetchAt[currentAccount()] = 0;
                            ensureSelfProfile(null);
                            loadDialogs(null);
                            if (done != null) done.accept(null);
                        }
                        @Override public void onError(int c, String m) {
                            if (done != null) {
                                done.accept(m == null ? "" : m);
                            }
                        }
                    });
        } catch (Exception e) {
            if (done != null) done.accept(String.valueOf(e.getMessage()));
        }
    }

    // ---------- Internal marketplace (fixed price, Stars only) ----------
    // Server settles atomically (buyer debit, seller net, owner
    // commission snapshot). Callbacks: null on success, else the
    // server error text. No TON/blockchain anywhere in this path.

    public static void buyMarketplaceListing(String listingId,
            java.util.function.Consumer<String> done) {
        marketplaceRpc("flash_marketplace_buy",
                "p_listing", listingId,
                "p_idempotency_key",
                "username-buy:" + java.util.UUID.randomUUID(), done);
    }

    public static void listUsernameForSale(String username, long priceStars,
            java.util.function.Consumer<String> done) {
        String name = username == null ? ""
                : username.trim().toLowerCase(java.util.Locale.ROOT)
                        .replace("@", "");
        try {
            JSONObject args = new JSONObject()
                    .put("p_username", name)
                    .put("p_price", priceStars)
                    .put("p_sale_type", "fixed")
                    .put("p_idempotency_key",
                            "username-list:"
                                    + java.util.UUID.randomUUID());
            client().rpc("flash_marketplace_list_username", args,
                    marketplaceCallback(name, done));
        } catch (Exception e) {
            if (done != null) done.accept(String.valueOf(e.getMessage()));
        }
    }

    public static void cancelMarketplaceListing(String listingId,
            String username,
            java.util.function.Consumer<String> done) {
        marketplaceRpc("flash_marketplace_cancel_listing",
                "p_listing", listingId, null, null,
                username, done);
    }

    private static void marketplaceRpc(String fn, String k1, Object v1,
            String k2, Object v2,
            java.util.function.Consumer<String> done) {
        marketplaceRpc(fn, k1, v1, k2, v2, null, done);
    }

    private static void marketplaceRpc(String fn, String k1, Object v1,
            String k2, Object v2, String username,
            java.util.function.Consumer<String> done) {
        try {
            JSONObject args = new JSONObject().put(k1, v1);
            if (k2 != null) args.put(k2, v2);
            client().rpc(fn, args, marketplaceCallback(username, done));
        } catch (Exception e) {
            if (done != null) done.accept(String.valueOf(e.getMessage()));
        }
    }

    private static FlashSupabaseClient.Callback<JSONArray>
            marketplaceCallback(String username,
                    java.util.function.Consumer<String> done) {
        return new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray rows) {
                if (username != null) {
                    collectibleInfoCache[currentAccount()].remove(
                            username.trim()
                                    .toLowerCase(java.util.Locale.ROOT)
                                    .replace("@", ""));
                }
                lastSelfProfileFetchAt[currentAccount()] = 0;
                ensureSelfProfile(null);
                loadDialogs(null);
                if (done != null) done.accept(null);
            }
            @Override public void onError(int c, String m) {
                if (done != null) done.accept(m == null ? "" : m);
            }
        };
    }

    // ---------- Stars history privacy (hide channel name) ----------
    // Cached per account for the original Privacy screen switch; the
    // server is the truth and does the scrubbing in flash_stars_history.
    private static final boolean[] starsHistoryHideChannel =
            new boolean[4];
    private static final boolean[] starsHistoryPrivacyLoaded =
            new boolean[4];

    public static boolean starsHistoryHideChannel() {
        return starsHistoryHideChannel[currentAccount()];
    }

    static void noteStarsHistoryPrivacy(boolean hide) {
        starsHistoryHideChannel[currentAccount()] = hide;
        starsHistoryPrivacyLoaded[currentAccount()] = true;
    }

    public static void loadStarsHistoryPrivacy(Runnable done) {
        if (starsHistoryPrivacyLoaded[currentAccount()]) {
            if (done != null) done.run();
            return;
        }
        try {
            client().rpc("flash_stars_history_privacy", new JSONObject(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            try {
                                Object v = rows.length() > 0
                                        ? rows.opt(0) : null;
                                JSONObject o = v instanceof JSONObject
                                        ? (JSONObject) v
                                        : v instanceof String
                                                ? new JSONObject((String) v)
                                                : null;
                                if (o != null) {
                                    noteStarsHistoryPrivacy(o.optBoolean(
                                            "hide_channel", false));
                                }
                            } catch (Exception ignored) {}
                            if (done != null) done.run();
                        }
                        @Override public void onError(int c, String m) {
                            if (done != null) done.run();
                        }
                    });
        } catch (Exception e) {
            if (done != null) done.run();
        }
    }

    public static void setStarsHistoryPrivacy(boolean hide,
            java.util.function.Consumer<String> done) {
        noteStarsHistoryPrivacy(hide);
        try {
            client().rpc("flash_set_stars_history_privacy",
                    new JSONObject().put("p_hide", hide),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            if (done != null) done.accept(null);
                        }
                        @Override public void onError(int c, String m) {
                            if (done != null) {
                                done.accept(m == null ? "" : m);
                            }
                        }
                    });
        } catch (Exception e) {
            if (done != null) done.accept(String.valueOf(e.getMessage()));
        }
    }

    private static void checkUsername(String raw, RequestDelegate cb) {
        String name = raw == null ? ""
                : raw.trim().toLowerCase().replace("@", "");
        // 3-4 character names are collectible-only on our server:
        // they still get a real answer (purchase-available / occupied)
        // instead of a blanket invalid, exactly like the original
        // Username screen's USERNAME_PURCHASE_AVAILABLE state.
        if (!name.matches("[a-z][a-z0-9_]{2,31}")) {
            err(cb, 400, "USERNAME_INVALID"); return;
        }
        try {
            client().rpc("resolve_username",
                    new JSONObject().put("p_username", name),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            Object v = rows.length() > 0 ? rows.opt(0)
                                    : null;
                            boolean taken = v != null
                                    && v != JSONObject.NULL
                                    && !"null".equals(String.valueOf(v));
                            fetchCollectibleUsernameInfo(name, info -> {
                                boolean purchasable = info != null
                                        && (info.optBoolean("purchasable",
                                                false)
                                            || !info.isNull("auction"));
                                if (purchasable && !taken) {
                                    err(cb, 400,
                                            "USERNAME_PURCHASE_AVAILABLE");
                                } else if (taken || info != null) {
                                    err(cb, 400, "USERNAME_OCCUPIED");
                                } else if (name.length() < 5) {
                                    err(cb, 400, "USERNAME_INVALID");
                                } else {
                                    // Reserved/available premium rows
                                    // also block a free claim; resolve
                                    // only covers owned, collectible
                                    // info covers the rest. A row the
                                    // info call cannot see (ordinary
                                    // primary of a chat/bot) is still
                                    // blocked by the direct select.
                                    client().select("premium_usernames",
                                            "username=eq." + name
                                                    + "&select=username",
                                            new FlashSupabaseClient
                                                    .Callback<JSONArray>() {
                                                @Override public void
                                                        onSuccess(
                                                        JSONArray r) {
                                                    if (r.length() > 0) {
                                                        err(cb, 400,
                                                                "USERNAME_OCCUPIED");
                                                    } else {
                                                        ok(cb, new TLRPC
                                                                .TL_boolTrue());
                                                    }
                                                }
                                                @Override public void
                                                        onError(int c,
                                                                String m) {
                                                    err(cb, 500,
                                                            "FLASH_ERROR");
                                                }
                                            });
                                }
                            });
                        }
                        @Override public void onError(int c, String m) {
                            err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) { err(cb, 500, "FLASH_ERROR"); }
    }

    private static void updateEditableUsername(String raw,
            RequestDelegate cb) {
        String name = raw == null ? ""
                : raw.trim().toLowerCase().replace("@", "");
        try {
            client().rpc("update_editable_username",
                    new JSONObject().put("p_username", name),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            String me = client().getUserId();
                            client().select("profiles", "id=eq." + me
                                            + "&select=" + PROFILE_SELECT,
                                    new FlashSupabaseClient.Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray r) {
                                            JSONObject p = r.length() > 0
                                                    ? r.optJSONObject(0)
                                                    : null;
                                            if (p == null) {
                                                err(cb, 500, "FLASH_ERROR");
                                                return;
                                            }
                                            ok(cb, toUser(p, true));
                                            loadDialogs(null);
                                        }
                                        @Override public void onError(
                                                int c, String m) {
                                            err(cb, 500, "FLASH_ERROR");
                                        }
                                    });
                        }
                        @Override public void onError(int code, String msg) {
                            boolRpcCallback(cb).onError(code, msg);
                        }
                    });
        } catch (Exception e) { err(cb, 500, "FLASH_ERROR"); }
    }

    static void loadMyFreeze() {
        long now = System.currentTimeMillis();
        if (now - lastFreezeLoadAt[currentAccount()] < 30000) return;
        lastFreezeLoadAt[currentAccount()] = now;
        try {
            client().rpc("my_freeze_status", new JSONObject(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            setSelfFreeze(rows.length() > 0
                                    ? rows.optJSONObject(0) : null);
                        }
                        @Override public void onError(int code, String msg) {
                            // Background status load: never banner.
                            lastFreezeLoadAt[currentAccount()] = 0;
                        }
                    });
        } catch (Exception ignored) { lastFreezeLoadAt[currentAccount()] = 0; }
    }

    /** Map server freeze codes to original TL errors the existing
     *  screens already render (USER_RESTRICTED restriction dialog,
     *  CHAT_WRITE_FORBIDDEN write banner). Background callers keep
     *  using errSilent; this is for user-initiated actions only. */
    static String freezeErrorText(String msg, String fallback) {
        String m = msg == null ? "" : msg;
        if (m.contains("account_frozen")) return "USER_RESTRICTED";
        if (m.contains("chat_frozen")) return "CHAT_WRITE_FORBIDDEN";
        if (m.contains("bot_frozen")) return "USER_BOT";
        if (m.contains("economy_frozen")) return "USER_RESTRICTED";
        return fallback;
    }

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
        if (me.equals(viewerRoleUid[currentAccount()])) return viewerIsOwner[currentAccount()];
        if (selfProfile() != null && me.equals(selfProfile().optString("id"))) {
            rememberViewerRole(selfProfile());
            return viewerIsOwner[currentAccount()];
        }
        // Cold start before any profile load: per-uid cache only, so an
        // account switch can never inherit the previous owner's pencil.
        viewerIsOwner[currentAccount()] = idMapBool("role_owner_" + me, false);
        viewerRoleUid[currentAccount()] = me;
        return viewerIsOwner[currentAccount()];
    }

    /** Server-verified Premium (or owner) for download parallelism:
     *  free downloads run at full normal speed, Premium fetches each
     *  range with two parallel connections (double). Cached per uid
     *  so cold start keeps it; refreshed from every self profile. */
    static boolean viewerIsPremium() {
        if (viewerIsOwner()) return true;
        String me = client().getUserId();
        if (me == null) return false;
        JSONObject profile = selfProfile();
        if (profile != null && me.equals(profile.optString("id"))
                && profile.has("is_premium")) {
            boolean premium = profile.optBoolean("is_premium", false);
            String until = profile.optString("premium_until", "");
            if (premium && until != null && !until.isEmpty()
                    && !"null".equals(until)) {
                premium = epochSeconds(until)
                        > System.currentTimeMillis() / 1000;
            }
            return premium;
        }
        return idMapBool("premium_" + me, false);
    }

    static void rememberViewerRole(JSONObject profile) {
        if (profile == null) return;
        String me = client().getUserId();
        if (me == null || !me.equals(profile.optString("id"))) return;
        // profile-identity: a PARTIAL row (realtime record, subset
        // select, RPC summary) must never replace the full self
        // profile. Absent key = unknown, keep the known value; an
        // explicit JSON null is a real removal and is respected.
        // Without this merge one partial row poisoned selfProfile(),
        // ensureSelfProfile then never refetched (non-null), and
        // startupSync overwrote the cached self user without a
        // username/photo/badges: "@username disappears by itself".
        if (selfProfile() != null
                && me.equals(selfProfile().optString("id"))) {
            try {
                JSONArray newNames = profile.optJSONArray("usernames");
                if (newNames == null) {
                    newNames = profile.optJSONArray("premium_usernames");
                }
                JSONArray oldNames = selfProfile().optJSONArray("usernames");
                if (oldNames == null) {
                    oldNames = selfProfile().optJSONArray("premium_usernames");
                }
                if ((newNames == null || newNames.length() == 0)
                        && oldNames != null && oldNames.length() > 0) {
                    profile.put("usernames", oldNames);
                }
                java.util.Iterator<String> keys = selfProfile().keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    if (!profile.has(key)) {
                        profile.put(key, selfProfile().opt(key));
                    }
                }
            } catch (Exception ignored) {}
        }
        setSelfProfile( profile);
        viewerIsOwner[currentAccount()] = "owner".equals(profile.optString("role"));
        viewerRoleUid[currentAccount()] = me;
        try {
            SharedPreferences.Editor editor = idMap().edit()
                    .putBoolean("role_owner_" + me, viewerIsOwner[currentAccount()]);
            if (profile.has("is_premium")) {
                boolean premium = profile.optBoolean("is_premium", false);
                String until = profile.optString("premium_until", "");
                if (premium && until != null && !until.isEmpty()
                        && !"null".equals(until)) {
                    premium = epochSeconds(until)
                            > System.currentTimeMillis() / 1000;
                }
                editor.putBoolean("premium_" + me, premium);
            }
            // Durable identity cache for cold start / in-place
            // update: the full safe profile row, keyed by uid so an
            // account switch can never inherit it.
            if (profile.has("username")) {
                editor.putString("self_profile_" + me,
                        profile.toString());
            }
            editor.apply();
        } catch (Exception ignored) {}
        loadMyFreeze();
    }

    /** Last full self profile persisted on this device, or null. */
    static JSONObject cachedSelfProfile() {
        String me = client().getUserId();
        if (me == null) return null;
        if (selfProfile() != null && me.equals(selfProfile().optString("id"))) {
            return selfProfile();
        }
        try {
            String json = idMapString("self_profile_" + me);
            if (json == null || json.isEmpty()) return null;
            JSONObject profile = new JSONObject(json);
            return me.equals(profile.optString("id")) ? profile : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Load the signed-in profile once if role is still unknown. */
    private static final long[] lastSelfProfileFetchAt = new long[4];

    static void ensureSelfProfile(Runnable done) {
        String me = client().getUserId();
        // profile-identity: a cached profile that lacks the username
        // KEY is a partial row, not proof of "no username": refetch.
        // A complete row is also refreshed when stale, so an Admin
        // grant (verified/official/Premium/username) reaches the own
        // profile without a relogin. Explicit null username is a
        // complete answer and is not refetched in a loop.
        JSONArray knownNames = selfProfile() == null ? null
                : selfProfile().optJSONArray("usernames");
        if (knownNames == null && selfProfile() != null) {
            knownNames = selfProfile().optJSONArray("premium_usernames");
        }
        boolean complete = selfProfile() != null
                && me != null && me.equals(selfProfile().optString("id"))
                && selfProfile().has("username")
                && (selfProfile().isNull("username")
                    || (knownNames != null && knownNames.length() > 0));
        boolean fresh = System.currentTimeMillis()
                - lastSelfProfileFetchAt[currentAccount()] < 60_000;
        if (me == null || (complete && fresh)) {
            if (done != null) done.run();
            return;
        }
        lastSelfProfileFetchAt[currentAccount()] = System.currentTimeMillis();
        client().select("profiles", "id=eq." + me + "&select=" + PROFILE_SELECT,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        if (rows.length() > 0) {
                            JSONObject profile = rows.optJSONObject(0);
                            rememberViewerRole(profile);
                            // Apply to the current user object too:
                            // caching alone left the original
                            // Username/profile screens showing the
                            // stale single username after an Admin
                            // grant until a full restart.
                            try {
                                TLRPC.TL_user self = toUser(profile, true);
                                if (self.id != 0) {
                                    UserConfig config = UserConfig
                                            .getInstance(
                                                    currentAccount());
                                    config.setCurrentUser(self);
                                    config.saveConfig(true);
                                    MessagesController.getInstance(
                                            currentAccount())
                                            .putUser(self, true);
                                }
                            } catch (Throwable e) {
                                if (e instanceof VirtualMachineError) {
                                    throw (VirtualMachineError) e;
                                }
                                FileLog.e(e);
                            }
                        }
                        if (done != null) done.run();
                    }
                    @Override public void onError(int code, String msg) {
                        if (done != null) done.run();
                    }
                });
    }
    static String selfPhone() {
        String me = client().getUserId();
        String phone = me == null ? null : phoneByUser[currentAccount()].get(me);
        return phone == null ? "" : phone;
    }
    private static String profileLinkBase = "https://flash.deltadev.me/";
    // Min-version / forced update (Admin: admin_set_min_version_v2, v24).
    static volatile int minAppVersionCode = 0;
    static volatile String minVersionName = "";
    static volatile String updateUrl = "";
    static volatile String forceUpdateMessage = "";
    static volatile boolean forceUpdate = false;
    static final Map<String, String> phoneByUser[] = perAccountMaps();
    // Speed round 2 caches: phone visibility, bot rows and avatar
    // paths were re-queried on every profile/chat/search render
    // (loadProfiles chained profiles -> phones -> bots = 3 RTTs;
    // every avatar download re-resolved its path from the DB).
    private static final Map<String, Long> phoneFetchedAt[] = perAccountMaps();
    private static final Map<String, JSONObject> botRowCache[] = perAccountMaps();
    private static final Map<String, Long> botRowCacheAt[] = perAccountMaps();
    private static final Map<String, String> avatarPathCache[] = perAccountMaps();
    private static final Map<String, Long> avatarPathCacheAt[] = perAccountMaps();
    static final Map<String, Integer> storiesMaxByUser[] = perAccountMaps();

    private FlashBridge() {}

    // Realtime caches: chat uuid -> peer/type/other, populated from dialogs.
    private static final Map<String, TLRPC.Peer> peerCache[] = perAccountMaps();
    private static final Map<String, String> chatTypeCache[] = perAccountMaps();
    // Direct chat uuid per (me, other) pair. resolveChat used to pay a
    // create_direct_chat/bot_open_chat RPC before EVERY private/bot
    // send/history open, so that RPC was a per-send failure point the
    // channel path never had. Keyed by my own uuid too, so an account
    // switch in the same process can never reuse the old pair's chat.
    // Invalidated when send_message answers 'chat not found'.
    private static final Map<String, String> directChatCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Set<String> seenMessageIds[] = perAccountSets();
    // Message ids whose realtime delivery threw once and was retried
    // via fetchNewerMessages; a second failure is not retried again
    // (deterministic bad row), history/re-entry remains the heal.
    private static final Set<String> realtimeRecoveredIds[] =
            perAccountSets();
    private static final long[] lastDeltaResyncAt = new long[4];
    // Last truthful read markers seen per chat (dialogs/history/realtime),
    // so a dialogs snapshot taken before a realtime receipt cannot
    // regress ticks, and history can render ticks before its marker
    // query returns. Only ever set from server markers / recipient
    // replies, never from my own sends.
    static final Map<String, Integer> outboxSeqByChat[] = perAccountMaps();
    static final Map<String, Integer> inboxSeqByChat[] = perAccountMaps();
    // Sync correctness (stage-fix-0252-sync): highest message seq seen
    // per chat + globally, for seq-delta resync after reconnect and for
    // catching realtime INSERTs missed while the socket was down.
    static final Map<String, Integer> topSeqByChat[] = perAccountMaps();
    static final Map<String, Integer> pinnedMsgByChat[] = perAccountMaps();
    private static final java.util.concurrent.atomic.AtomicLong[]
            globalMaxSeq = {
                    new java.util.concurrent.atomic.AtomicLong(0),
                    new java.util.concurrent.atomic.AtomicLong(0),
                    new java.util.concurrent.atomic.AtomicLong(0),
                    new java.util.concurrent.atomic.AtomicLong(0)};
    // Prefetch caches (server-perf track): top-dialog history pages and
    // gifts home, warmed after bootstrap/dialogs so the original chat
    // and gifts screens paint from cache, then refresh in background.
    private static final Map<String, JSONObject> historyPrefetch[] = perAccountMaps();
    private static final Map<String, Long> historyPrefetchAt[] = perAccountMaps();
    // Chats whose history page is being prefetched right now, with
    // chat-open waiters attached. Opening a chat while its prefetch
    // is in flight used to fire a SECOND identical RPC queued
    // behind the whole prefetch wave on the shared network pool:
    // the lone cached top message sat alone until both landed.
    // Waiters now ride the in-flight page (limit 50, a superset of
    // the open page) and only fetch fresh if it fails.
    private static final Map<String,
            java.util.List<java.util.function.Consumer<JSONObject>>>
            historyFetchWaiters[] = perAccountMaps();
    private static final JSONObject[] giftsHomeCaches = new JSONObject[4];
    private static final JSONObject[] bootstrapCaches = new JSONObject[4];
    private static final boolean[] bootstrapLoaded = new boolean[4];

    static JSONObject bootstrapCache() {
        return bootstrapCaches[currentAccount()];
    }

    static JSONObject giftsHomeCache() {
        return giftsHomeCaches[currentAccount()];
    }
    private static final Set<String> suppressedScheduledIds[] = perAccountSets();
    // Tombstones (v50): message uuids known deleted for me / for
    // everyone this session. A late realtime UPDATE, a history page
    // raced against the delete, or a reconnect resync must never
    // reinsert them into MessagesStorage (the resurrection bug:
    // soft-delete arrived as UPDATE and was pushed as an edit).
    private static final Set<String> deletedMessageIds[] = perAccountSets();

    static boolean isDeletedRow(JSONObject msg) {
        if (msg == null) return false;
        if (cleanText(msg.optString("deleted_at", null)) != null
                || deletedMessageIds[currentAccount()]
                        .contains(msg.optString("id"))) {
            return true;
        }
        // Auto-delete expiry is enforced on the server (RLS hide +
        // purge + realtime DELETE), but a row cached before expiry
        // or raced against the purge must still never reinsert:
        // past expire_at it is a deleted row on this device too.
        String expireAt = cleanText(msg.optString("expire_at", null));
        return expireAt != null
                && epochSeconds(expireAt) > 0
                && epochSeconds(expireAt)
                        <= System.currentTimeMillis() / 1000;
    }

    /** Original delete update shape + pts; also refreshes the dialog
     *  preview/unread from the server (processUpdates alone keeps a
     *  stale top message). Channel-shaped peers (channel/megagroup/
     *  forum) get updateDeleteChannelMessages, everything else
     *  updateDeleteMessages. */
    private static void pushDeleteUpdate(String chatUuid, TLRPC.Peer peer,
                                         int seq) {
        // A cached history page still containing the deleted row was
        // served on re-entry; sortMessageRows dropped the row but
        // count still included it, so the original screen kept a
        // loading placeholder forever ("قاعد يحمل ع الفاضي").
        historyPrefetch[currentAccount()].clear();
        historyPrefetchAt[currentAccount()].clear();
        if (chatUuid != null) {
            try { FlashPush.clearChatNotification(chatUuid); }
            catch (Throwable ignored) {}
        }
        if (seq <= 0) { loadDialogs(null); return; }
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        if (peer instanceof TLRPC.TL_peerChannel) {
            TL_update.TL_updateDeleteChannelMessages update =
                    new TL_update.TL_updateDeleteChannelMessages();
            update.channel_id = peer.channel_id;
            update.messages.add(seq);
            update.pts = seq;
            update.pts_count = 1;
            updates.updates.add(update);
        } else {
            TL_update.TL_updateDeleteMessages update =
                    new TL_update.TL_updateDeleteMessages();
            update.messages.add(seq);
            update.pts = seq;
            update.pts_count = 1;
            updates.updates.add(update);
        }
        pushUpdates(updates);
        loadDialogs(null);
    }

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
    private static final Map<String, MemberInfo> memberCache[] = perAccountMaps();
    private static final Set<String> memberChatsLoaded[] = perAccountSets();
    private static final Map<String, String> nameByUser[] = perAccountMaps();
    private static final Map<String, Boolean> signaturesByChat[] = perAccountMaps();
    // Disable Sharing (v55): effective restriction per chat uuid, fed by
    // every chats row the client sees (dialogs chat_json, toChat,
    // realtime, toggle RPC). toMessage stamps the original
    // message.noforwards flag from it so search/downloads/shared-media
    // surfaces block copy/forward/save even when no UserFull/Chat object
    // for that peer is loaded yet.
    static final Map<String, Boolean> noforwardsByChat[] = perAccountMaps();

    static void noteNoForwards(JSONObject chat) {
        if (chat == null || !chat.has("noforwards")) return;
        String id = cleanText(chat.optString("id", null));
        if (id != null) {
            noforwardsByChat[currentAccount()].put(id, chat.optBoolean("noforwards", false));
        }
    }

    static boolean isNoForwardsChat(String chatUuid) {
        return chatUuid != null
                && Boolean.TRUE.equals(noforwardsByChat[currentAccount()].get(chatUuid));
    }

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
        memberCache[currentAccount()].put(chatUuid + "|" + userId, info);
    }

    static void registerMembers(String chatUuid, JSONArray members) {
        if (chatUuid == null || members == null) return;
        for (int i = 0; i < members.length(); i++) {
            registerMember(chatUuid, members.optJSONObject(i));
        }
        memberChatsLoaded[currentAccount()].add(chatUuid);
    }

    static void markMembersLoaded(String chatUuid) {
        if (chatUuid != null) memberChatsLoaded[currentAccount()].add(chatUuid);
    }

    static MemberInfo memberInfo(String chatUuid, String userId) {
        if (chatUuid == null || userId == null) return null;
        return memberCache[currentAccount()].get(chatUuid + "|" + userId);
    }

    static void invalidateMembers(String chatUuid) {
        if (chatUuid == null) return;
        memberChatsLoaded[currentAccount()].remove(chatUuid);
        String prefix = chatUuid + "|";
        memberCache[currentAccount()].keySet().removeIf(key -> key.startsWith(prefix));
    }

    /** Load chat_members once per chat so history bubbles carry the exact
     *  sender label / anonymous flag; failure still builds history. */
    static void ensureMembers(String chatUuid, Runnable done) {
        if (chatUuid == null || memberChatsLoaded[currentAccount()].contains(chatUuid)) {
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
        return chatUuid == null ? null : chatTypeCache[currentAccount()].get(chatUuid);
    }

    static void cachePeer(String chatUuid, String type, TLRPC.Peer peer) {
        if (chatUuid == null || peer == null) return;
        peerCache[currentAccount()].put(chatUuid, peer);
        if (type != null) {
            String old = chatTypeCache[currentAccount()].get(chatUuid);
            // A generic peer-shape guess ("channel" for every
            // TL_peerChannel) must never overwrite the real server type:
            // that guess is what turned megagroup messages into channel
            // posts headed by the group title.
            boolean downgrade = ("megagroup".equals(old) || "forum".equals(old))
                    && ("channel".equals(type) || "group".equals(type));
            if (!downgrade) chatTypeCache[currentAccount()].put(chatUuid, type);
        }
        FlashRealtimeTransport.joinChat(chatUuid);
    }

    private static final boolean[] labelsHealChecked = new boolean[4];
    private static final boolean[] seqHealChecked = new boolean[4];
    private static final boolean[] receiptsHealChecked = new boolean[4];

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
        if (labelsHealChecked[currentAccount()] && receiptsHealChecked[currentAccount()] && (!seqSeen || seqHealChecked[currentAccount()])) return;
        try {
            SharedPreferences prefs = idMap();
            final boolean needLabels;
            final boolean needSeq;
            final boolean needReceipts;
            if (!labelsHealChecked[currentAccount()]) {
                labelsHealChecked[currentAccount()] = true;
                // v2, not v1: v1 set its flag with apply() BEFORE the
                // async table deletes ran, so a crash/process death in
                // between left the flag set, the poisoned cache in
                // place, and no heal ever again (2026-12-21 crash
                // loop). v2 re-runs once on those installs and only
                // commits its flag after the deletes complete.
                needLabels = !idMapBool("heal_labels_v2_" + currentAccount(), false);
            } else {
                needLabels = false;
            }
            if (seqSeen && !seqHealChecked[currentAccount()]) {
                seqHealChecked[currentAccount()] = true;
                needSeq = !idMapBool("heal_seq_v2_" + currentAccount(), false);
            } else {
                needSeq = false;
            }
            if (!receiptsHealChecked[currentAccount()]) {
                receiptsHealChecked[currentAccount()] = true;
                // Older builds faked read markers; original maps only
                // move forward, so clear message/dialog cache once and
                // let server rebuild with real recipient read marker.
                // Flag commits only after deletes (crash-loop lesson).
                needReceipts = !idMapBool("heal_receipts_order_v2_" + currentAccount(), false);
            } else {
                needReceipts = false;
            }
            if (needLabels || needSeq || needReceipts) {
                // If the storage reset never calls back (corrupt DB /
                // process death mid-delete), the flag never commits and
                // every reopen cleared the dialog cache again (skeleton
                // flash, possible storage crash loop). Cap attempts:
                // after 3 cold starts without completion, stop clearing
                // and let the server dialogs resync overwrite rows.
                int attempts = idMapInt("heal_attempts_v1_" + currentAccount(), 0);
                if (attempts >= 3) {
                    FileLog.e("healIdentityCache: giving up after "
                            + attempts + " attempts");
                    SharedPreferences.Editor editor = prefs.edit();
                    editor.putBoolean("heal_labels_v2_" + currentAccount(), true);
                    editor.putBoolean("heal_seq_v2_" + currentAccount(), true);
                    editor.putBoolean("heal_receipts_order_v2_" + currentAccount(), true);
                    editor.remove("heal_attempts_v1_" + currentAccount());
                    editor.commit();
                    return;
                }
                prefs.edit().putInt("heal_attempts_v1_" + currentAccount(), attempts + 1).commit();
                final int healAccount = currentAccount();
                MessagesStorage.getInstance(
                        UserConfig.clampAccount(healAccount))
                        .flashResetMessageIdentityCache(() ->
                                FlashSupabaseClient.withAccount(healAccount, () -> {
                            SharedPreferences.Editor editor = prefs.edit();
                            if (needLabels) editor.putBoolean("heal_labels_v2_" + currentAccount(), true);
                            if (needSeq) editor.putBoolean("heal_seq_v2_" + currentAccount(), true);
                            if (needReceipts) editor.putBoolean("heal_receipts_order_v2_" + currentAccount(), true);
                            editor.remove("heal_attempts_v1_" + currentAccount());
                            editor.commit();
                        }));
            }
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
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
        Integer known = seqByUuidCache.get(uuid);
        if (known == null || known != (int) seq) {
            seqByUuidCache.put(uuid, (int) seq);
            uuidBySeqCache.put((int) seq, uuid);
            if (idMapInt("m" + uuid, 0) != (int) seq) {
                queueIdWrite("m" + uuid, (int) seq);
                queueIdWrite("i" + seq, uuid);
            }
        }
        healIdentityCache(true);
        long prevMax;
        do {
            prevMax = globalMaxSeq[currentAccount()].get();
            if (seq <= prevMax) break;
        } while (!globalMaxSeq[currentAccount()].compareAndSet(prevMax, seq));
        return (int) seq;
    }

    /** Topic root service message: TL topic id = its seq (v45). */
    static void registerTopicRoot(String rootUuid, int rootSeq) {
        if (rootUuid == null || rootSeq <= 0) return;
        queueIdWrite("m" + rootUuid, rootSeq);
        queueIdWrite("i" + rootSeq, rootUuid);
    }

    static void markReadMessage(String chatUuid, String messageUuid) {
        markReadOnServer(chatUuid, messageUuid, null);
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
                // History/search/getMessages/comments all funnel here:
                // a tombstoned row must never reach the original
                // screens, whichever query raced the delete.
                if (isDeletedRow(row)) continue;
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
        // Offline deletes queued in a previous session replay before
        // any resync can resurrect them.
        replayPendingDeletes();
        FlashRealtimeTransport.start(client(), new FlashRealtimeTransport.Listener() {
            @Override public void onPostgresChange(String table, String event,
                    JSONObject record, JSONObject oldRecord) {
                handleRealtimeChange(table, event, record, oldRecord);
            }
            @Override public void onTyping(String chatId, String userId,
                                           boolean typing, String action) {
                handleTyping(chatId, userId, typing, action);
            }
            public void onReconnectResync() {
                // Replay queued offline deletes first so the resync
                // below cannot resurrect them, then seq-delta resync
                // (server-perf track): only messages newer than the
                // highest seq already seen, plus my read markers.
                // Full dialogs refetch only on cold start (no seq yet),
                // a large gap, or a delta row for an unknown chat.
                replayPendingDeletes();
                deltaResync();
            }
        });
    }

    // Channel pts the original controller currently believes in, per
    // channel dialog id. Dialog/history answers refresh it (they are
    // what the controller copies into channelsPts); normalized updates
    // keep it unchanged.
    private static final Map<Long, Integer> channelPtsById[] = perAccountMaps();

    static void noteChannelPts(long channelId, int pts) {
        if (channelId != 0 && pts > 0) {
            channelPtsById[currentAccount()].put(channelId, pts);
        }
    }

    private static int currentChannelPts(long channelId) {
        Integer cached = channelPtsById[currentAccount()].get(channelId);
        if (cached != null && cached > 0) return cached;
        int pts = 1;
        try {
            pts = Math.max(1, MessagesStorage.getInstance(
                    currentAccount())
                    .getChannelPtsSync(channelId));
        } catch (Throwable ignored) {}
        channelPtsById[currentAccount()].put(channelId, pts);
        return pts;
    }

    /**
     * ROOT FIX (2026-12-25, folders/ticks/delete-stuck/slow-chat):
     * our server has no MTProto pts log, but fabricated updates used
     * pts = message seq with pts_count = 1 (or pts = 0 for read
     * markers). The original processUpdates only applies an update
     * immediately when lastPts + pts_count == pts; a global seq
     * almost never satisfies that, so new messages, read ticks and
     * deletes sat in updatesQueuePts for 1.5 s, then triggered
     * getDifference, whose empty answer never advances pts -- the
     * update was dropped/delayed and only a dialogs/history reload
     * eventually painted it (one tick while the peer was in the
     * chat typing, spinner after delete, messages out of order).
     * Normalize every pts-bearing update to pts = current pts,
     * pts_count = 0: lastPts + 0 == pts always applies at once, in
     * arrival order, and pts itself never moves. Message order is
     * the server seq (message id), not pts.
     */
    static void normalizeUpdatePts(TLRPC.TL_updates updates) {
        if (updates == null || updates.updates == null) return;
        int lastPts;
        try {
            lastPts = MessagesStorage.getInstance(
                    currentAccount()).getLastPtsValue();
        } catch (Throwable e) {
            lastPts = 1;
        }
        for (TLRPC.Update update : updates.updates) {
            if (update instanceof TL_update.TL_updateNewMessage) {
                TL_update.TL_updateNewMessage u =
                        (TL_update.TL_updateNewMessage) update;
                u.pts = lastPts; u.pts_count = 0;
            } else if (update instanceof TL_update.TL_updateEditMessage) {
                TL_update.TL_updateEditMessage u =
                        (TL_update.TL_updateEditMessage) update;
                u.pts = lastPts; u.pts_count = 0;
            } else if (update instanceof TL_update.TL_updateDeleteMessages) {
                TL_update.TL_updateDeleteMessages u =
                        (TL_update.TL_updateDeleteMessages) update;
                u.pts = lastPts; u.pts_count = 0;
            } else if (update instanceof TL_update.TL_updateReadHistoryInbox) {
                TL_update.TL_updateReadHistoryInbox u =
                        (TL_update.TL_updateReadHistoryInbox) update;
                u.pts = lastPts; u.pts_count = 0;
            } else if (update instanceof TL_update.TL_updateReadHistoryOutbox) {
                TL_update.TL_updateReadHistoryOutbox u =
                        (TL_update.TL_updateReadHistoryOutbox) update;
                u.pts = lastPts; u.pts_count = 0;
            } else if (update instanceof TL_update.TL_updateReadMessagesContents) {
                TL_update.TL_updateReadMessagesContents u =
                        (TL_update.TL_updateReadMessagesContents) update;
                u.pts = lastPts; u.pts_count = 0;
            } else if (update instanceof TL_update.TL_updatePinnedMessages) {
                TL_update.TL_updatePinnedMessages u =
                        (TL_update.TL_updatePinnedMessages) update;
                u.pts = lastPts; u.pts_count = 0;
            } else if (update instanceof TL_update.TL_updateFolderPeers) {
                TL_update.TL_updateFolderPeers u =
                        (TL_update.TL_updateFolderPeers) update;
                u.pts = lastPts; u.pts_count = 0;
            } else if (update instanceof TL_update.TL_updateNewChannelMessage) {
                TL_update.TL_updateNewChannelMessage u =
                        (TL_update.TL_updateNewChannelMessage) update;
                long channelId = u.message != null
                        && u.message.peer_id != null
                        ? u.message.peer_id.channel_id : 0;
                u.pts = currentChannelPts(channelId);
                u.pts_count = 0;
            } else if (update instanceof TL_update.TL_updateEditChannelMessage) {
                TL_update.TL_updateEditChannelMessage u =
                        (TL_update.TL_updateEditChannelMessage) update;
                long channelId = u.message != null
                        && u.message.peer_id != null
                        ? u.message.peer_id.channel_id : 0;
                u.pts = currentChannelPts(channelId);
                u.pts_count = 0;
            } else if (update instanceof TL_update.TL_updateDeleteChannelMessages) {
                TL_update.TL_updateDeleteChannelMessages u =
                        (TL_update.TL_updateDeleteChannelMessages) update;
                u.pts = currentChannelPts(u.channel_id);
                u.pts_count = 0;
            } else if (update instanceof TL_update.TL_updatePinnedChannelMessages) {
                TL_update.TL_updatePinnedChannelMessages u =
                        (TL_update.TL_updatePinnedChannelMessages) update;
                u.pts = currentChannelPts(u.channel_id);
                u.pts_count = 0;
            }
        }
        updates.pts = lastPts;
        updates.pts_count = 0;
        updates.seq = 0;
    }

    static void pushUpdates(TLRPC.TL_updates updates) {
        sanitizeIdentityResult(updates);
        AndroidUtilitiesRun(() -> {
            try {
                // Normalize on the UI thread, serialized with
                // processUpdates, so lastPts/channelPts are read at
                // apply time, not at enqueue time.
                normalizeUpdatePts(updates);
                MessagesController.getInstance(currentAccount())
                        .processUpdates(updates, false);
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
    }

    private static void AndroidUtilitiesRun(Runnable r) {
        // Capture the account NOW: a UI post for account A landing
        // after the user switched to B must still apply to A.
        final int account = currentAccount();
        org.telegram.messenger.AndroidUtilities.runOnUIThread(
                () -> FlashSupabaseClient.withAccount(account, r));
    }

    /** Original SendMessageAction shapes by TL class name (typing,
     *  recording voice, uploading photo, ...): the broadcast carries
     *  the class name so the original header shows the exact action,
     *  not generic typing for everything. */
    static TLRPC.SendMessageAction typingActionOf(String name) {
        if (name == null) return new TLRPC.TL_sendMessageTypingAction();
        switch (name) {
            case "TL_sendMessageRecordAudioAction":
                return new TLRPC.TL_sendMessageRecordAudioAction();
            case "TL_sendMessageUploadAudioAction":
                return new TLRPC.TL_sendMessageUploadAudioAction();
            case "TL_sendMessageRecordRoundAction":
                return new TLRPC.TL_sendMessageRecordRoundAction();
            case "TL_sendMessageUploadRoundAction":
                return new TLRPC.TL_sendMessageUploadRoundAction();
            case "TL_sendMessageUploadPhotoAction":
                return new TLRPC.TL_sendMessageUploadPhotoAction();
            case "TL_sendMessageUploadVideoAction":
                return new TLRPC.TL_sendMessageUploadVideoAction();
            case "TL_sendMessageUploadDocumentAction":
                return new TLRPC.TL_sendMessageUploadDocumentAction();
            case "TL_sendMessageChooseStickerAction":
                return new TLRPC.TL_sendMessageChooseStickerAction();
            case "TL_sendMessageGeoLocationAction":
                return new TLRPC.TL_sendMessageGeoLocationAction();
            case "TL_sendMessageChooseContactAction":
                return new TLRPC.TL_sendMessageChooseContactAction();
            case "TL_sendMessageRecordVideoAction":
                return new TLRPC.TL_sendMessageRecordVideoAction();
            case "TL_sendMessageGamePlayAction":
                return new TLRPC.TL_sendMessageGamePlayAction();
            default:
                return new TLRPC.TL_sendMessageTypingAction();
        }
    }

    private static void handleTyping(String chatId, String userId, boolean typing) {
        handleTyping(chatId, userId, typing, null);
    }

    static void handleTyping(String chatId, String userId, boolean typing,
                             String actionName) {
        if (chatId == null || userId == null || userId.equals(client().getUserId())) return;
        TLRPC.Peer peer = peerCache[currentAccount()].get(chatId);
        if (peer == null) {
            // Chat not in dialog cache yet (opened from search/profile):
            // resync dialogs so the peer exists; the sender repeats
            // typing every few seconds while composing.
            loadDialogs(null);
            return;
        }
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        TLRPC.SendMessageAction action = !typing
                ? new TLRPC.TL_sendMessageCancelAction()
                : typingActionOf(actionName);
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

    // reader userId -> [visible?1:0, fetchedAtMs] for hide-read-marks.
    private static final Map<String, long[]> readMarksVisibleCache[] = perAccountMaps();

    /** Push an outbox read marker unless either side hid read marks
     *  (original Premium privacy; dialogs already gate this, realtime
     *  did not, so ticks leaked live then vanished on reload). */
    private static void pushOutboxMarker(String chatUuid, TLRPC.Peer peer,
                                         String readerId, int seq) {
        long[] cached = readMarksVisibleCache[currentAccount()].get(readerId);
        if (cached != null
                && System.currentTimeMillis() - cached[1] < 60_000) {
            if (cached[0] == 1) pushReadMarkers(chatUuid, peer, 0, seq);
            return;
        }
        try {
            client().rpc("flash_read_marks_visible",
                    new JSONObject().put("p_reader", readerId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            boolean visible = rows.length() > 0
                                    && (rows.optBoolean(0, true)
                                    || (rows.optJSONObject(0) != null
                                        && rows.optJSONObject(0)
                                                .optBoolean(
                                                "flash_read_marks_visible",
                                                true)));
                            readMarksVisibleCache[currentAccount()].put(readerId,
                                    new long[]{visible ? 1 : 0,
                                            System.currentTimeMillis()});
                            if (visible) {
                                pushReadMarkers(chatUuid, peer, 0, seq);
                            }
                        }
                        @Override public void onError(int c, String m) {
                            // Pre-migration server: keep old behaviour
                            // rather than losing ticks entirely.
                            pushReadMarkers(chatUuid, peer, 0, seq);
                        }
                    });
        } catch (Exception e) {
            pushReadMarkers(chatUuid, peer, 0, seq);
        }
    }

    /** True when a chat_members change is ONLY a read marker (caller
     *  then skips the dialogs reload). The marker itself is pushed
     *  live in every case where last_read_seq advanced -- the old
     *  code returned false without pushing whenever any identity
     *  field changed in the same update, and resolved the seq via
     *  an extra HTTP select, so two ticks lagged or never landed
     *  while the recipient was inside the chat. */
    private static boolean handleMemberReadChange(String event,
            JSONObject record, JSONObject oldRecord) {
        if (record == null || !"UPDATE".equals(event)) {
            return false;
        }
        String chatUuid = cleanText(record.optString("chat_id", null));
        String userId = cleanText(record.optString("user_id", null));
        long seqLong = record.optLong("last_read_seq", 0);
        long oldSeq = oldRecord == null ? 0
                : oldRecord.optLong("last_read_seq", 0);
        if (chatUuid != null && userId != null && seqLong > oldSeq
                && seqLong <= Integer.MAX_VALUE) {
            int seq = (int) seqLong;
            TLRPC.Peer peer = peerCache[currentAccount()].get(chatUuid);
            boolean mine = userId.equals(client().getUserId());
            if (peer == null) {
                Map<String, Integer> cache = mine
                        ? inboxSeqByChat[currentAccount()]
                        : outboxSeqByChat[currentAccount()];
                Integer prev = cache.get(chatUuid);
                cache.put(chatUuid,
                        prev == null ? seq : Math.max(prev, seq));
            } else if (mine) {
                pushReadMarkers(chatUuid, peer, seq, 0);
                try { FlashPush.clearChatNotification(chatUuid); }
                catch (Throwable ignored) {}
            } else {
                pushOutboxMarker(chatUuid, peer, userId, seq);
            }
        }
        if (oldRecord == null) return false;
        String[] identityFields = {"role", "custom_title", "admin_rights",
                "banned_rights", "in_news", "is_muted", "is_pinned",
                "is_archived", "folder_id", "draft_text", "is_unread_marked",
                "notify_settings", "unread_mention_count"};
        for (String field : identityFields) {
            String now = String.valueOf(record.opt(field));
            String before = String.valueOf(oldRecord.opt(field));
            if (!now.equals(before)) return false;
        }
        return true;
    }

    /** message_receipts change: another member read/played a message. */
    private static void handleReceiptChange(JSONObject record,
                                            JSONObject oldRecord) {
        JSONObject row = record != null ? record : oldRecord;
        if (row == null) return;
        String chatUuid = cleanText(row.optString("chat_id", null));
        String userId = cleanText(row.optString("user_id", null));
        String messageId = cleanText(row.optString("message_id", null));
        if (chatUuid == null || userId == null || messageId == null
                || userId.equals(client().getUserId())) {
            return;
        }
        if (cleanText(row.optString("read_at", null)) == null
                && cleanText(row.optString("content_read_at", null))
                        == null) {
            return;
        }
        TLRPC.Peer peer = peerCache[currentAccount()].get(chatUuid);
        resolveMessageSeq(messageId, seq -> {
            if (seq <= 0) return;
            if (peer == null) {
                Integer prev = outboxSeqByChat[currentAccount()].get(chatUuid);
                outboxSeqByChat[currentAccount()].put(chatUuid,
                        prev == null ? seq : Math.max(prev, seq));
                return;
            }
            pushOutboxMarker(chatUuid, peer, userId, seq);
        });
    }

    interface SeqCallback { void onSeq(int seq); }

    private static void resolveMessageSeq(String messageUuid,
                                          SeqCallback callback) {
        int known = idMap().getInt("m" + messageUuid, 0);
        if (known > 0) {
            callback.onSeq(known);
            return;
        }
        client().select("messages",
                "id=eq." + messageUuid + "&select=id,seq",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        callback.onSeq(row == null ? 0
                                : registerMessageRow(row));
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onSeq(0);
                    }
                });
    }

    private static void handleRealtimeChange(String table, String event,
            JSONObject record, JSONObject oldRecord) {
        try {
            if (table != null && table.startsWith("secret_")) {
                // Secret chats: ordered qts sync delivers, realtime
                // only triggers it (typing/read push directly).
                FlashSecret.onRealtime(table, event, record);
                return;
            }
            if ("messages".equals(table)) {
                JSONObject msg = record != null ? record : oldRecord;
                if (msg == null) return;
                String chatUuid = cleanText(msg.optString("chat_id", null));
                String sender = cleanText(msg.optString("sender_id", null));
                int msgSeq = registerMessageRow(msg);
                if (chatUuid != null) {
                    historyPrefetch[currentAccount()].remove(chatUuid);
                    historyPrefetchAt[currentAccount()].remove(chatUuid);
                }
                if (chatUuid != null && msgSeq > 0
                        && !"DELETE".equals(event) && !isDeletedRow(msg)) {
                    Integer prevTop = topSeqByChat[currentAccount()].get(chatUuid);
                    topSeqByChat[currentAccount()].put(chatUuid, prevTop == null ? msgSeq
                            : Math.max(prevTop, msgSeq));
                }
                // Delete-for-everyone is a soft delete: it arrives as
                // an UPDATE carrying deleted_at, not a DELETE event.
                // Pushing it as updateEditMessage (the old path)
                // reinserted the bubble into MessagesStorage on every
                // account, so it returned after leaving/re-entering.
                if ("DELETE".equals(event) || isDeletedRow(msg)) {
                    deletedMessageIds[currentAccount()].add(msg.optString("id"));
                    seenMessageIds[currentAccount()].remove(msg.optString("id"));
                    suppressedScheduledIds[currentAccount()].remove(msg.optString("id"));
                    pushDeleteUpdate(chatUuid, peerCache[currentAccount()].get(chatUuid),
                            messageIdOf(msg));
                    return;
                }
                // Own messages sent from another device/session are real
                // new messages here; the old sender==me skip hid them
                // until a history reload. Dedup is by message id (the
                // send response registers its id too), and original
                // processUpdates dedups by the same seq id.
                if ("INSERT".equals(event)
                        && !seenMessageIds[currentAccount()].add(msg.optString("id"))) return;
                if ("INSERT".equals(event) && sender != null
                        && !sender.equals(client().getUserId())) {
                    // Realtime delivered it: a push for the same
                    // message must not also notify (duplicate).
                    try {
                        FlashPush.noteRealtimeMessage(
                                msg.optString("id"), chatUuid);
                    } catch (Throwable ignored) {}
                }
                String scheduledAt = cleanText(
                        msg.optString("scheduled_at", null));
                boolean futureScheduled = scheduledAt != null
                        && epochSeconds(scheduledAt)
                                > System.currentTimeMillis() / 1000;
                boolean mine = sender != null
                        && sender.equals(client().getUserId());
                if (futureScheduled && !mine) {
                    // Scheduled message must not appear for recipients
                    // before its time (history/dialog queries filter
                    // it too).
                    suppressedScheduledIds[currentAccount()].add(msg.optString("id"));
                    return;
                }
                // Send-now clears scheduled_at: recipients who never
                // saw the row (suppressed INSERT, or RLS hid it) must
                // get it as a new message, not an edit of nothing.
                boolean scheduledReleased = "UPDATE".equals(event)
                        && !futureScheduled && !mine
                        && (suppressedScheduledIds[currentAccount()].remove(
                                    msg.optString("id"))
                            || (!seenMessageIds[currentAccount()].contains(
                                        msg.optString("id"))
                                && epochSeconds(msg.optString(
                                        "created_at", null))
                                    < System.currentTimeMillis() / 1000
                                            - 30));
                TLRPC.Peer peer = peerCache[currentAccount()].get(chatUuid);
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
                        // Bot/private/group chat not in peer cache yet:
                        // the reply was dropped and only appeared after
                        // exit/re-enter. Retry once dialogs resync has
                        // populated the peer (un-consume dedup first).
                        seenMessageIds[currentAccount()].remove(msg.optString("id"));
                        final JSONObject retryMsg = msg;
                        FlashGuard.delayed("rt-retry-" + msg.optString("id"),
                                1500, () -> {
                                    if (peerCache[currentAccount()].get(chatUuid) != null) {
                                        handleRealtimeChange("messages",
                                                "INSERT", retryMsg, null);
                                    } else {
                                        deltaResync();
                                    }
                                });
                    }
                    return;
                }
                TLRPC.TL_updates updates = new TLRPC.TL_updates();
                String type = chatTypeCache[currentAccount()].get(chatUuid);
                if ("UPDATE".equals(event) && !scheduledReleased) {
                    TLRPC.Message message = toMessage(msg, peer);
                    // An edit/views update must not un-read the message:
                    // toMessage defaults unread=true, so restamp from
                    // the truthful markers.
                    Integer outCache = outboxSeqByChat[currentAccount()].get(chatUuid);
                    Integer inCache = inboxSeqByChat[currentAccount()].get(chatUuid);
                    message.unread = message.out
                            ? outCache == null || message.id > outCache
                            : inCache == null || message.id > inCache;
                    if ("channel".equals(type) && message.out) {
                        message.unread = false;
                    }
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
                    // Incoming = unread for me; my own (other device) =
                    // not yet read by the recipient. Both are one tick /
                    // unread until a real marker passes them.
                    message.unread = true;
                    // A reply is NOT a read receipt: the replier may
                    // answer from a notification/quote without reading
                    // everything above, and in a group one member's
                    // reply says nothing about the others. Two ticks
                    // come only from the recipient's server marker
                    // (chat_members/message_receipts realtime, dialogs,
                    // history). The old id-1 inference faked double
                    // ticks for recipients who never read.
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
                // their member label. But gating EVERY live message on
                // member+profile HTTP (profiles + phones + bots selects)
                // delayed BotFather/bot and ordinary replies in the open
                // chat. Deliver immediately when the sender is a bot /
                // system row or already known to the controller; only a
                // first-seen group sender waits for identity loads.
                final TLRPC.TL_updates finalUpdates = updates;
                boolean senderKnown = sender == null;
                if (!senderKnown) {
                    try {
                        senderKnown = MessagesController.getInstance(
                                currentAccount())
                                .getUser(longId(sender)) != null
                                && (memberChatsLoaded[currentAccount()].contains(chatUuid)
                                        || "direct".equals(type));
                    } catch (Exception ignored) {}
                }
                if (senderKnown) {
                    pushUpdates(finalUpdates);
                } else {
                    ensureMembers(chatUuid, () -> {
                        ArrayList<String> senderIds = new ArrayList<>();
                        senderIds.add(sender);
                        loadProfiles(senderIds, users -> {
                            finalUpdates.users.addAll(users);
                            pushUpdates(finalUpdates);
                        });
                    });
                }
            } else if ("user_settings".equals(table) && record != null
                    && record.optString("user_id")
                            .equals(client().getUserId())) {
                // Settings changed (own write or other device):
                // drop the cached row and resync dialogs
                // (mute/archive/notify), debounced with other
                // internal resyncs.
                FlashExtra.invalidateSettingsCache();
                loadDialogs(null);
            } else if ("profiles".equals(table) && record != null
                    && !record.optString("id").equals(client().getUserId())) {
                // Settings/privacy (track J): realtime row is raw;
                // re-read scrubbed so tightening photo/about/last-seen
                // actually removes it on the second account live.
                invalidateAvatarCache(record.optString("id", null));
                ArrayList<String> one = new ArrayList<>();
                one.add(record.optString("id"));
                loadProfiles(one, users -> {
                    if (users.isEmpty()) return;
                    TLRPC.TL_updates updates = new TLRPC.TL_updates();
                    updates.users.addAll(users);
                    TL_update.TL_updateUserName update =
                            new TL_update.TL_updateUserName();
                    update.user_id = users.get(0).id;
                    update.first_name = users.get(0).first_name;
                    update.last_name = users.get(0).last_name == null
                            ? "" : users.get(0).last_name;
                    updates.updates.add(update);
                    pushUpdates(updates);
                });
            } else if (("chats".equals(table) || "profiles".equals(table)
                    || "bots".equals(table)
                    || "announcements".equals(table))
                    && "DELETE".equals(event)) {
                // Deleted chat/profile/bot/announcement: the branches
                // below require a record, so DELETE used to fall
                // through and the dialog stayed until a manual resync.
                loadDialogs(null);
            } else if ("profiles".equals(table) && record != null) {
                invalidateAvatarCache(record.optString("id", null));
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
                invalidateAvatarCache(record.optString("id", null));
                botRowCache[currentAccount()].put(record.optString("id"), record);
                botRowCacheAt[currentAccount()].put(record.optString("id"),
                        System.currentTimeMillis());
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
            } else if (("user_presence".equals(table)
                    || "user_presence_self".equals(table))
                    && record != null) {
                // Settings/privacy (track J): online presence is
                // last-seen data; don't paint it for viewers the
                // owner hid it from (v48 gate, async check).
                String presenceUser = record.optString("user_id");
                if ("user_presence".equals(table)
                        && !presenceUser.equals(client().getUserId())) {
                    // Privacy gate cached 5 min per user: an RPC per
                    // heartbeat event delayed every online flip.
                    long[] gate = presenceGateCache[currentAccount()].get(presenceUser);
                    if (gate != null && System.currentTimeMillis()
                            - gate[1] < 300_000) {
                        if (gate[0] == 1) {
                            handleRealtimeChange("user_presence_self",
                                    event, record, oldRecord);
                        }
                        return;
                    }
                    try {
                        client().rpc("flash_privacy_allows",
                                new JSONObject()
                                        .put("p_owner", presenceUser)
                                        .put("p_key", "last_seen"),
                                new FlashSupabaseClient
                                        .Callback<JSONArray>() {
                                    @Override public void onSuccess(
                                            JSONArray rows) {
                                        boolean allowed = rows.length() > 0
                                                && (rows.optBoolean(0, false)
                                                || (rows.optJSONObject(0) != null
                                                && rows.optJSONObject(0)
                                                        .optBoolean(
                                                        "flash_privacy_allows",
                                                        false)));
                                        presenceGateCache[currentAccount()].put(presenceUser,
                                                new long[]{allowed ? 1 : 0,
                                                        System.currentTimeMillis()});
                                        if (allowed) {
                                            handleRealtimeChange(
                                                    "user_presence_self",
                                                    event, record,
                                                    oldRecord);
                                        }
                                    }
                                    @Override public void onError(
                                            int c, String m) {}
                                });
                    } catch (Exception ignored) {}
                    return;
                }
                // Raw row is RLS-filtered but not privacy-approx: the
                // v48 RPC is authoritative for last-seen privacy, so
                // refresh through it; cache the online flip meanwhile.
                String presenceUid = cleanText(
                        record.optString("user_id", null));
                boolean online = record.optBoolean("is_online", false);
                long seen = epochSeconds(
                        record.optString("last_seen_at", null));
                long[] prev = presenceUid == null ? null
                        : presenceByUser[currentAccount()].get(presenceUid);
                boolean approx = prev != null && prev[2] == 1;
                notePresence(presenceUid, online, seen, approx);
                TLRPC.TL_updates updates = new TLRPC.TL_updates();
                TL_update.TL_updateUserStatus update = new TL_update.TL_updateUserStatus();
                update.user_id = longId(presenceUid);
                update.status = statusOf(online, seen, approx);
                updates.updates.add(update);
                pushUpdates(updates);
                if (presenceUid != null) {
                    presenceByUser[currentAccount()].remove(presenceUid);
                    ArrayList<String> one = new ArrayList<>();
                    one.add(presenceUid);
                    loadPresence(one);
                }
            } else if ("message_reactions".equals(table)) {
                JSONObject rec = record != null ? record : oldRecord;
                if (rec == null) return;
                String chatUuid = rec.optString("chat_id", null);
                String messageUuid = rec.optString("message_id", null);
                TLRPC.Peer peer = peerCache[currentAccount()].get(chatUuid);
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
            } else if ("stories".equals(table)
                    || "story_audience_events".equals(table)
                    || "story_views".equals(table)
                    || "story_reactions".equals(table)
                    || "story_albums".equals(table)
                    || "story_album_items".equals(table)) {
                FlashStories.realtime(table, event, record, oldRecord);
            } else if ("polls".equals(table) || "poll_votes".equals(table)) {
                // Live results in the open chat: reload the poll
                // message and push updateMessagePoll (dialog reload
                // alone never repainted the bubble percentages).
                JSONObject rec = record != null ? record : oldRecord;
                String pollId = rec == null ? null
                        : cleanText(rec.optString(
                                "polls".equals(table) ? "id" : "poll_id",
                                null));
                if (pollId == null) { loadDialogs(null); return; }
                client().select("polls",
                        "id=eq." + pollId + "&select=message_id,chat_id",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject poll = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                if (poll == null) return;
                                String chatUuid = poll.optString("chat_id", "");
                                TLRPC.Peer peer = peerCache[currentAccount()].get(chatUuid);
                                if (peer == null) { loadDialogs(null); return; }
                                loadMessageRow(poll.optString("message_id", ""),
                                        row -> {
                                            if (row == null) return;
                                            ArrayList<JSONObject> list =
                                                    new ArrayList<>();
                                            list.add(row);
                                            TLRPC.TL_messages_messages holder =
                                                    new TLRPC.TL_messages_messages();
                                            TLRPC.Message message =
                                                    toMessage(row, peer);
                                            holder.messages.add(message);
                                            attachPolls(list, holder, peer,
                                                    () -> {
                                                if (!(message.media instanceof
                                                        TLRPC.TL_messageMediaPoll)) {
                                                    return;
                                                }
                                                TLRPC.TL_messageMediaPoll media =
                                                        (TLRPC.TL_messageMediaPoll)
                                                                message.media;
                                                TL_update.TL_updateMessagePoll update =
                                                        new TL_update.TL_updateMessagePoll();
                                                update.poll_id = media.poll.id;
                                                update.poll = media.poll;
                                                update.results = media.results;
                                                update.peer = peer;
                                                update.msg_id = message.id;
                                                update.flags |= 1;
                                                update.flags |= 1 << 1;
                                                TLRPC.TL_updates updates =
                                                        new TLRPC.TL_updates();
                                                updates.updates.add(update);
                                                updates.date = message.date;
                                                pushUpdates(updates);
                                            });
                                        });
                            }
                            @Override public void onError(int code, String msg) {
                                loadDialogs(null);
                            }
                        });
            } else if ("chats".equals(table) && record != null) {
                invalidateAvatarCache(record.optString("id", null));
                noteNoForwards(record);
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
                if ("direct".equals(type)) {
                    // Disable Sharing flipped on the other side/device:
                    // repaint the cached UserFull my/peer flags now so
                    // FLAG_SECURE + copy/forward/save gates in the open
                    // chat/profile follow without re-entry. The toggle
                    // service message does the same via original
                    // processUpdates; this covers request/accept races
                    // and chats-row-only changes.
                    TLRPC.Peer directPeer = peerCache[currentAccount()].get(
                            record.optString("id"));
                    if (directPeer instanceof TLRPC.TL_peerUser) {
                        try {
                            org.telegram.messenger.MessagesController mc =
                                    org.telegram.messenger.MessagesController
                                            .getInstance(currentAccount());
                            TLRPC.UserFull full = mc.getUserFull(
                                    directPeer.user_id);
                            if (full != null) {
                                boolean nf = record.optBoolean(
                                        "noforwards", false);
                                String by = cleanText(record.optString(
                                        "noforwards_by", null));
                                boolean both = record.optBoolean(
                                        "noforwards_both", false);
                                String me = client().getUserId();
                                String peerUuid = uuidForLong(
                                        directPeer.user_id);
                                full.noforwards_my_enabled = nf
                                        && (both || (by != null
                                                && by.equals(me)));
                                full.noforwards_peer_enabled = nf
                                        && (both || (by != null
                                                && by.equals(peerUuid)));
                                AndroidUtilitiesRun(() ->
                                        org.telegram.messenger.NotificationCenter
                                                .getInstance(currentAccount())
                                                .postNotificationName(
                                                        org.telegram.messenger.NotificationCenter.userInfoDidLoad,
                                                        directPeer.user_id, full));
                            }
                        } catch (Exception ignored) {}
                    }
                }
                if ("channel".equals(type) || "megagroup".equals(type)
                        || "forum".equals(type)
                        || "community".equals(type)) {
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
                // Realtime row has no member count / my role: correct
                // both from the authoritative read, live on the
                // second account, without waiting for dialogs reload.
                if (!"direct".equals(type)) {
                    healChatIdentity(record.optString("id"));
                    // Reactions settings changed by another admin:
                    // refresh the cached ChatFull + notify, so the
                    // open picker/editor on the second account
                    // follows live instead of on re-entry.
                    try {
                        org.telegram.messenger.MessagesController mc =
                                org.telegram.messenger.MessagesController
                                        .getInstance(
                                                currentAccount());
                        TLRPC.ChatFull full = mc.getChatFull(chat.id);
                        if (full != null) {
                            FlashChats.applyAvailableReactions(full,
                                    record,
                                    "channel".equals(type)
                                            || "megagroup".equals(type)
                                            || "forum".equals(type)
                                            || "community".equals(type)
                                            || "monoforum".equals(type));
                            final long chatIdFinal = chat.id;
                            AndroidUtilitiesRun(() ->
                                    org.telegram.messenger
                                            .NotificationCenter
                                            .getInstance(
                                                    currentAccount())
                                            .postNotificationName(
                                                    org.telegram.messenger
                                                            .NotificationCenter
                                                            .chatAvailableReactionsUpdated,
                                                    chatIdFinal, 0L));
                        }
                    } catch (Exception ignored) {}
                }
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
                                    .getInstance(currentAccount())
                                    .setDialogTheme(dialogId, theme, false);
                        } catch (Exception e) { FileLog.e(e); }
                    });
                }
                loadDialogs(null);
            } else if ("chat_members".equals(table)
                    && handleMemberReadChange(event, record, oldRecord)) {
                // Read-marker-only change: ticks updated live above.
                // Previously EVERY chat_members change (including my own
                // mark_read on opening a chat) invalidated member identity
                // and reloaded all dialogs, delaying the next send/reply
                // and regressing markers from a stale snapshot.
            } else if ("message_deletions".equals(table)) {
                // Delete-for-me performed on another device/session of
                // this account (v50 tombstone row): remove it here too.
                JSONObject rec = record != null ? record : oldRecord;
                if (rec != null && "INSERT".equals(event)
                        && client().getUserId() != null
                        && client().getUserId().equals(
                                rec.optString("user_id"))) {
                    String messageUuid = cleanText(
                            rec.optString("message_id", null));
                    String chatUuid = cleanText(
                            rec.optString("chat_id", null));
                    if (messageUuid != null) {
                        deletedMessageIds[currentAccount()].add(messageUuid);
                        seenMessageIds[currentAccount()].remove(messageUuid);
                    }
                    int seq = (int) rec.optLong("seq", 0);
                    if (seq > 0) {
                        pushDeleteUpdate(chatUuid,
                                peerCache[currentAccount()].get(chatUuid), seq);
                    } else if (messageUuid != null) {
                        resolveMessageSeq(messageUuid, resolved ->
                                pushDeleteUpdate(chatUuid,
                                        peerCache[currentAccount()].get(chatUuid), resolved));
                    }
                }
            } else if ("pinned_messages".equals(table)) {
                // Pin/unpin by another admin/device: original pinned
                // update so the open chat bar repaints live (dialog
                // reload alone left it stale). Replica identity full
                // (v50) so DELETE carries chat/message ids.
                JSONObject rec = record != null ? record : oldRecord;
                if (rec != null) {
                    String chatUuid = cleanText(
                            rec.optString("chat_id", null));
                    String messageUuid = cleanText(
                            rec.optString("message_id", null));
                    TLRPC.Peer peer = peerCache[currentAccount()].get(chatUuid);
                    if (peer != null && messageUuid != null) {
                        boolean pinned = "INSERT".equals(event);
                        resolveMessageSeq(messageUuid, seq -> {
                            if (seq <= 0) return;
                            TLRPC.TL_updates updates =
                                    new TLRPC.TL_updates();
                            if (peer instanceof TLRPC.TL_peerChannel) {
                                TL_update.TL_updatePinnedChannelMessages
                                        update = new TL_update
                                        .TL_updatePinnedChannelMessages();
                                update.pinned = pinned;
                                update.channel_id = peer.channel_id;
                                update.messages.add(seq);
                                update.pts = seq;
                                update.pts_count = 1;
                                updates.updates.add(update);
                            } else {
                                TL_update.TL_updatePinnedMessages update =
                                        new TL_update
                                        .TL_updatePinnedMessages();
                                update.pinned = pinned;
                                update.peer = peer;
                                update.messages.add(seq);
                                update.pts = seq;
                                update.pts_count = 1;
                                updates.updates.add(update);
                            }
                            pushUpdates(updates);
                        });
                    }
                }
                loadDialogs(null);
            } else if ("chat_boosts".equals(table)) {
                // Boost granted/removed/expired: dialogs carry the
                // level badge, profile/appearance refetch status.
                loadDialogs(null);
            } else if ("wallet_accounts".equals(table)) {
                // Admin grant/deduct lands realtime on the wallet
                // card instead of waiting for a manual reopen.
                FlashWallet.refresh(currentAccount(), () ->
                        org.telegram.ui.Wallet.GramWallet
                                .refreshIfExists(currentAccount()));
            } else if ("freezes".equals(table)) {
                // Admin freeze/unfreeze (v50 publication): refresh own
                // restriction status + dialogs live instead of waiting
                // for the next send to fail.
                lastFreezeLoadAt[currentAccount()] = 0;
                loadMyFreeze();
                loadDialogs(null);
            } else if ("app_config".equals(table)
                    || "feature_flags".equals(table)
                    || "app_limits".equals(table)) {
                // Before/After scope flip applies realtime, no restart.
                beforeAfterFlagAt[currentAccount()] = 0;
                refreshBeforeAfterFlag();
                // Admin rollout/config change: reload config + dialogs
                // so gated surfaces move without an app restart.
                loadAppConfig(() -> AndroidUtilitiesRun(() -> {
                    try {
                        if (org.telegram.ui.LaunchActivity.instance != null) {
                            org.telegram.ui.LaunchActivity.instance
                                    .checkAppUpdate(true, null);
                        }
                    } catch (Throwable ignored) {}
                }));
                loadDialogs(null);
            } else if ("premium_usernames".equals(table)) {
                // Admin grant/revoke/transfer/reorder of additional
                // usernames: refetch + apply the self profile now so
                // Usernames order/profile/search update realtime,
                // no relogin or manual action.
                lastSelfProfileFetchAt[currentAccount()] = 0;
                ensureSelfProfile(null);
                loadDialogs(null);
            } else if ("saved_music".equals(table)) {
                // Profile song saved/unsaved/reordered (own rows via
                // RLS): refresh the original profile music surface
                // realtime instead of on next profile open.
                try {
                    org.telegram.messenger.NotificationCenter
                            .getInstance(currentAccount())
                            .postNotificationName(
                                    org.telegram.messenger
                                            .NotificationCenter
                                            .profileMusicUpdated);
                } catch (Throwable ignored) {}
                loadDialogs(null);
            } else if ("reports".equals(table)
                    || "user_settings".equals(table)
                    || "sticker_packs".equals(table)
                    || "sticker_items".equals(table)
                    || "installed_sticker_packs".equals(table)
                    || "username_auctions".equals(table)
                    || "username_bids".equals(table)
                    || "feed_hidden_channels".equals(table)
                    || "feed_post_reactions".equals(table)
                    || "story_hidden_peers".equals(table)
                    || "story_read_state".equals(table)
                    || "saved_reaction_tags".equals(table)
                    || "bot_blocks".equals(table)
                    || "forum_topic_members".equals(table)
                    || "group_call_rooms".equals(table)
                    || "message_attachments".equals(table)) {
                // Subscribed tables that previously fell through with
                // no handler at all: resync dialogs (coalesced) so the
                // change is visible without re-entering the screen;
                // detail screens still reload their own data on open.
                loadDialogs(null);
            } else if ("message_receipts".equals(table)) {
                handleReceiptChange(record, oldRecord);
            } else if ("forum_topics".equals(table)) {
                // Topic created/edited/closed/pinned/deleted on another
                // account: the original reload update refetches the
                // topic list with counters (dialog reload alone left
                // an open TopicsFragment stale). The create/edit
                // service message itself arrives via messages realtime.
                JSONObject changed = record != null ? record : oldRecord;
                String topicChat = changed == null ? null
                        : cleanText(changed.optString("chat_id", null));
                TLRPC.Peer topicPeer = topicChat == null ? null
                        : peerCache[currentAccount()].get(topicChat);
                if (topicPeer != null) {
                    TL_update.TL_updatePinnedForumTopics update =
                            new TL_update.TL_updatePinnedForumTopics();
                    update.peer = topicPeer;
                    TLRPC.TL_updates updates = new TLRPC.TL_updates();
                    updates.updates.add(update);
                    pushUpdates(updates);
                }
                loadDialogs(null);
            } else if ("chat_members".equals(table)
                    || "chat_permission_exceptions".equals(table)
                    || "chat_invites".equals(table)
                    || "chat_join_requests".equals(table)
                    || "contacts".equals(table)
                    || "blocks".equals(table) || "chat_folders".equals(table)) {
                if ("chat_folders".equals(table)) {
                    pushDialogFiltersUpdate();
                }
                JSONObject changed = record != null ? record : oldRecord;
                if (changed != null && "chat_members".equals(table)) {
                    // Role/label/anonymous may have changed: drop the
                    // cached member identity so the next history/bubble
                    // uses the exact new label.
                    invalidateMembers(cleanText(
                            changed.optString("chat_id", null)));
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
            } else if (table != null && table.startsWith("community_")) {
                // Link/unlink/request/ban/collapsed changed on another
                // device or by an admin: refresh linked_community_id +
                // dialogs so the sheet/profile/chat list repaint live.
                FlashCommunities.realtime(table);
            } else if ("gift_ownership".equals(table)
                    || "gifts_catalog".equals(table)
                    || "gift_transfers".equals(table)
                    || "stars_ledger".equals(table)) {
                // Gift received/listed/pinned or catalog edited in
                // Admin: profile gift tabs and the store reload from
                // server on open; dialogs resync so a gift service
                // message in an unknown chat still surfaces.
                loadDialogs(null);
                // Star rating (level) is spender-based: a gift
                // purchase/resale/convert or an Admin rating change
                // moves the buyer's badge. Refresh the cached
                // UserFull of every affected user so an OPEN profile
                // (second account watching) repaints the level badge
                // realtime, not only on re-entry.
                JSONObject changed = record != null ? record : oldRecord;
                if (changed != null) {
                    java.util.LinkedHashSet<String> ratingUsers =
                            new java.util.LinkedHashSet<>();
                    for (String key : new String[]{"user_id",
                            "acquired_from", "owner_id"}) {
                        String v = cleanText(changed.optString(key, null));
                        if (v != null) ratingUsers.add(v);
                    }
                    for (String ratingUser : ratingUsers) {
                        refreshStarRating(ratingUser);
                    }
                }
            }
            // usernames/flags/limits/bots/stickers/settings: subscribed;
            // affected original screens reload from server on open, and
            // dialogs/profile/story surfaces above update instantly.
        } catch (Exception e) {
            FileLog.e(e);
            // A throw after the dedup mark (toMessage/push) used to
            // lose this INSERT for the whole session: seenMessageIds
            // dropped the realtime copy and registerMessageRow had
            // already advanced the seq cursor past it, so delta
            // resync never refetched it -- the BotFather reply only
            // appeared after leaving/re-entering. Un-consume dedup
            // and refetch the seq window once.
            if ("messages".equals(table) && "INSERT".equals(event)
                    && record != null) {
                String id = record.optString("id", null);
                String chatUuid = cleanText(
                        record.optString("chat_id", null));
                long seq = record.optLong("seq", 0);
                if (id != null && chatUuid != null && seq > 1
                        && realtimeRecoveredIds[currentAccount()]
                                .add(id)) {
                    seenMessageIds[currentAccount()].remove(id);
                    TLRPC.Peer peer =
                            peerCache[currentAccount()].get(chatUuid);
                    if (peer != null) {
                        FlashGuard.delayed("rt-recover-" + id, 800,
                                () -> fetchNewerMessages(chatUuid, peer,
                                        (int) seq - 1));
                    } else {
                        loadDialogs(null);
                    }
                }
            }
        }
    }

    /**
     * Fetch one user's star rating (level) and repaint the cached
     * UserFull + open profile. Level 0 / no points = no badge
     * (original: stars_rating absent), negative = red badge.
     */
    static void refreshStarRating(String userUuid) {
        if (userUuid == null) return;
        try {
            client().rpc("flash_star_rating",
                    new JSONObject().put("p_user", userUuid),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (row == null) return;
                            long dialogId = longId(userUuid);
                            try {
                                org.telegram.messenger.MessagesController mc =
                                        org.telegram.messenger
                                                .MessagesController
                                                .getInstance(
                                                        currentAccount());
                                TLRPC.UserFull full =
                                        mc.getUserFull(dialogId);
                                if (full == null) return;
                                full.stars_rating = starRatingOf(row);
                                if (full.stars_rating != null) {
                                    full.flags2 |= 1 << 17;
                                } else {
                                    full.flags2 &= ~(1 << 17);
                                }
                                AndroidUtilitiesRun(() ->
                                        org.telegram.messenger
                                                .NotificationCenter
                                                .getInstance(currentAccount())
                                                .postNotificationName(
                                                        org.telegram
                                                                .messenger
                                                                .NotificationCenter
                                                                .userInfoDidLoad,
                                                        dialogId, full));
                            } catch (Exception e) {
                                FileLog.e(e);
                            }
                        }
                        @Override public void onError(int code,
                                                      String msg) {
                            // Profile reload on open still fetches it.
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** Server rating json -> original Tl_starsRating (null at 0). */
    static org.telegram.tgnet.tl.TL_stars.Tl_starsRating starRatingOf(
            JSONObject row) {
        if (row == null) return null;
        long stars = row.optLong("stars", 0);
        int level = row.optInt("level", 0);
        if (stars == 0 && level == 0) return null;
        org.telegram.tgnet.tl.TL_stars.Tl_starsRating rating =
                new org.telegram.tgnet.tl.TL_stars.Tl_starsRating();
        rating.level = level;
        rating.stars = stars;
        rating.current_level_stars =
                row.optLong("current_level_stars", 0);
        if (!row.isNull("next_level_stars")) {
            rating.next_level_stars = row.optLong("next_level_stars", 0);
            rating.flags |= 1;
        }
        return rating;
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
        return FlashSupabaseClient.get(
                ApplicationLoader.applicationContext, currentAccount());
    }

    static FlashSupabaseClient clientFor(int account) {
        return FlashSupabaseClient.get(
                ApplicationLoader.applicationContext, account);
    }

    private static volatile SharedPreferences idMapPrefs;

    private static SharedPreferences idMap() {
        SharedPreferences prefs = idMapPrefs;
        if (prefs != null) return prefs;
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) {
            throw new IllegalStateException("no application context yet");
        }
        prefs = ctx.getSharedPreferences("flash_id_map", Context.MODE_PRIVATE);
        idMapPrefs = prefs;
        return prefs;
    }

    // In-memory id caches: a dialogs/history load resolves the same
    // uuids hundreds of times; none of that may touch SharedPreferences
    // (whose first get also blocks until the whole XML is parsed).
    private static final java.util.concurrent.ConcurrentHashMap<String, Long>
            longIdCache = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Long, String>
            uuidByLongCache = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Integer>
            seqByUuidCache = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Integer, String>
            uuidBySeqCache = new java.util.concurrent.ConcurrentHashMap<>();

    // Batched id-map persistence: mappings are rebuildable from the
    // server (seq ids arrive with every row; long ids are a pure
    // hash), so they never need a disk write per message. Accumulate
    // and flush at most every 2 s / 256 entries in ONE apply().
    private static final java.util.concurrent.ConcurrentHashMap<String, Object>
            pendingIdWrites = new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile boolean idFlushScheduled;

    static void queueIdWrite(String key, Object value) {
        if (key == null || value == null) return;
        pendingIdWrites.put(key, value);
        if (pendingIdWrites.size() >= 256) {
            flushIdWrites();
            return;
        }
        synchronized (FlashBridge.class) {
            if (idFlushScheduled) return;
            idFlushScheduled = true;
        }
        FlashGuard.delayed("id-map-flush", 2000, () -> {
            synchronized (FlashBridge.class) {
                idFlushScheduled = false;
            }
            flushIdWrites();
        });
    }

    private static void flushIdWrites() {
        if (pendingIdWrites.isEmpty()) return;
        java.util.Map<String, Object> batch =
                new java.util.HashMap<>(pendingIdWrites);
        pendingIdWrites.keySet().removeAll(batch.keySet());
        try {
            SharedPreferences.Editor editor = idMap().edit();
            for (java.util.Map.Entry<String, Object> e : batch.entrySet()) {
                if (e.getValue() instanceof Integer) {
                    editor.putInt(e.getKey(), (Integer) e.getValue());
                } else {
                    editor.putString(e.getKey(), String.valueOf(e.getValue()));
                }
            }
            editor.apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    // flash_id_map accumulated keys across builds; a type-drifted value
    // throws ClassCastException from the typed getters, and several of
    // these reads run on the cold-start path (viewer role, message
    // ids, heal flags). Read defensively: wrong type = absent, the
    // next write replaces it. Never crash-loop on our own prefs.
    static boolean idMapBool(String key, boolean fallback) {
        Object pending = pendingIdWrites.get(key);
        if (pending instanceof Boolean) return (Boolean) pending;
        try { return idMap().getBoolean(key, fallback); }
        catch (Exception e) { return fallback; }
    }

    static int idMapInt(String key, int fallback) {
        Object pending = pendingIdWrites.get(key);
        if (pending instanceof Integer) return (Integer) pending;
        try { return idMap().getInt(key, fallback); }
        catch (Exception e) { return fallback; }
    }

    static String idMapString(String key) {
        Object pending = pendingIdWrites.get(key);
        if (pending instanceof String) return (String) pending;
        try { return idMap().getString(key, null); }
        catch (Exception e) { return null; }
    }

    /** Deterministic positive 53-bit id for a Supabase UUID; mapping persisted. */
    public static long longId(String uuid) {
        if (uuid == null) return 0;
        Long cached = longIdCache.get(uuid);
        if (cached != null) return cached;
        try {
            UUID u = UUID.fromString(uuid);
            long id = (u.getMostSignificantBits() ^ u.getLeastSignificantBits())
                    & ((1L << 53) - 1);
            if (id == 0) id = 1;
            longIdCache.put(uuid, id);
            uuidByLongCache.put(id, uuid);
            // Persist reverse mapping only when it is not already on
            // disk, and batched -- never one apply() per call.
            if (!uuid.equals(idMapString("l" + id))) {
                queueIdWrite("l" + id, uuid);
            }
            return id;
        } catch (Exception e) {
            return 0;
        }
    }

    static int intId(String uuid) {
        if (uuid != null) {
            Integer cachedSeq = seqByUuidCache.get(uuid);
            if (cachedSeq != null && cachedSeq > 0) return cachedSeq;
            int seq = idMapInt("m" + uuid, 0);
            if (seq > 0) {
                seqByUuidCache.put(uuid, seq);
                uuidBySeqCache.put(seq, uuid);
                return seq;
            }
        }
        // Fallback for rows without a server seq yet (pre-v38) and for
        // non-message ids (stories/filters): keep the hash in
        // 0x10000000..0x1fffffff, clear of the reserved/ephemeral id
        // bits (0x60000000 mask) that made ordinary messages render
        // "Only visible to @" with a blank recipient.
        long id = 0x10000000L | (longId(uuid) & 0x0fffffffL);
        if (uuid != null) {
            uuidBySeqCache.put((int) id, uuid);
            if (!uuid.equals(idMapString("i" + id))) {
                queueIdWrite("i" + id, uuid);
            }
        }
        return (int) id;
    }

    static String uuidForLong(long id) {
        String cached = uuidByLongCache.get(id);
        if (cached != null) return cached;
        String uuid = idMapString("l" + id);
        if (uuid != null) uuidByLongCache.put(id, uuid);
        return uuid;
    }

    static String uuidForInt(int id) {
        String cached = uuidBySeqCache.get(id);
        if (cached != null) return cached;
        String uuid = idMapString("i" + id);
        if (uuid != null) uuidBySeqCache.put(id, uuid);
        return uuid;
    }


    /**
     * Saved Messages Tags, exactly the original surface
     * (2026-12-24): the original screens render the tag bar, the
     * preset emoji list with Premium locks, filtering by tag and
     * tag naming; they only need messages.getSavedReactionTags /
     * messages.updateSavedReactionTag answered from Naruto's
     * server. Tags ARE the emoji reactions on Saved Messages
     * (counts come from message_reactions in the self chat);
     * naming a tag is Premium in the original and is enforced
     * server-side in flash_update_saved_tag, so a free account
     * keeps the preset tags and sees the locks, while Premium /
     * the owner can name and use them all. Reflection keeps this
     * compiling against the generated TL classes without a
     * hand-copied schema. No new screens, no substitute emoji.
     */
    static void pushDialogFiltersUpdate() {
        try {
            TLRPC.TL_updates updates = new TLRPC.TL_updates();
            updates.updates.add(new TL_update.TL_updateDialogFilters());
            pushUpdates(updates);
        } catch (Throwable ignored) {}
    }

    private static boolean handleSavedTags(TLObject object,
                                           RequestDelegate cb) {
        String name = object.getClass().getSimpleName();
        if ("TL_messages_getSavedReactionTags".equals(name)) {
            client().rpc("flash_saved_tags", new JSONObject(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    try {
                        JSONArray tags = rows != null && rows.length() > 0
                                && rows.optJSONArray(0) != null
                                ? rows.optJSONArray(0) : new JSONArray();
                        Class<?> resCls = Class.forName(
                                "org.telegram.tgnet.TLRPC$"
                                + "TL_messages_savedReactionTags");
                        TLObject res = (TLObject) resCls
                                .getDeclaredConstructor().newInstance();
                        @SuppressWarnings("unchecked")
                        java.util.ArrayList<Object> list =
                                (java.util.ArrayList<Object>) resCls
                                        .getField("tags").get(res);
                        Class<?> tagCls = Class.forName(
                                "org.telegram.tgnet.TLRPC$"
                                + "TL_messages_savedReactionTag");
                        long hash = 0;
                        for (int i = 0; i < tags.length(); i++) {
                            JSONObject row = tags.optJSONObject(i);
                            if (row == null) continue;
                            Object tag = tagCls.getDeclaredConstructor()
                                    .newInstance();
                            tagCls.getField("reaction").set(tag,
                                    reactionOf(row.optString("emoji", "")));
                            String title = cleanText(
                                    row.optString("title", null));
                            if (title != null) {
                                try {
                                    tagCls.getField("title").set(tag, title);
                                } catch (NoSuchFieldException ignored) {}
                                try {
                                    java.lang.reflect.Field flags =
                                            tagCls.getField("flags");
                                    flags.setInt(tag, flags.getInt(tag) | 1);
                                } catch (NoSuchFieldException ignored) {}
                            }
                            tagCls.getField("count").setInt(tag,
                                    row.optInt("count", 0));
                            list.add(tag);
                            hash = hash * 31 + row.optString("emoji", "")
                                    .hashCode() + row.optInt("count", 0);
                        }
                        try {
                            resCls.getField("hash").setLong(res, hash);
                        } catch (NoSuchFieldException ignored) {}
                        ok(cb, res);
                    } catch (Throwable e) {
                        if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
                        FileLog.e(e);
                        errSilent(cb, "FLASH_ERROR");
                    }
                }
                @Override public void onError(int code, String msg) {
                    errSilent(cb, "FLASH_ERROR");
                }
            });
            return true;
        }
        if ("TL_messages_updateSavedReactionTag".equals(name)) {
            try {
                Object reaction = object.getClass()
                        .getField("reaction").get(object);
                String emoji = reaction instanceof TLRPC.Reaction
                        ? storedKeyOf((TLRPC.Reaction) reaction) : "";
                String title = null;
                try {
                    Object t = object.getClass().getField("title")
                            .get(object);
                    title = t == null ? null : String.valueOf(t);
                } catch (NoSuchFieldException ignored) {}
                JSONObject args = new JSONObject()
                        .put("p_emoji", emoji)
                        .put("p_title", title == null
                                ? JSONObject.NULL : title);
                client().rpc("flash_update_saved_tag", args,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ok(cb, new TLRPC.TL_boolTrue());
                    }
                    @Override public void onError(int code, String msg) {
                        if (msg != null && msg.contains("PREMIUM_REQUIRED")) {
                            err(cb, 403, "PREMIUM_REQUIRED");
                        } else {
                            errSilent(cb, "FLASH_ERROR");
                        }
                    }
                });
            } catch (Throwable e) {
                if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
                FileLog.e(e);
                errSilent(cb, "FLASH_ERROR");
            }
            return true;
        }
        return false;
    }


    // Before/After feature flags (2026-12-24): the code ships in
    // EVERY variant including Release; the server flag decides.
    // before_after_beta (default on, 100%) gates Beta variants,
    // before_after_release / before_after_debug (default off, 0%)
    // gate Release/Debug. Admin flips is_enabled + rollout_percent
    // in مفاتيح الميزات and it applies on next foreground sync,
    // no new APK, no logout. Rollout 0% = nobody even when
    // enabled; 100% + enabled = everyone in that variant.
    // Old messages always render (grouped photos fallback) even
    // when sending is off.
    // Rollout bucket is per user: one account's flag answer must
    // never enable/disable the feature for another account.
    private static final boolean[] beforeAfterEnabled = new boolean[4];
    private static final long[] beforeAfterFlagAt = new long[4];

    static String variantFlagKey() {
        try {
            String pkg = org.telegram.messenger.ApplicationLoader
                    .applicationContext.getPackageName();
            if (pkg != null && pkg.contains("beta")) {
                return "before_after_beta";
            }
            if (pkg != null && pkg.contains("debug")) {
                return "before_after_debug";
            }
            // Debug build shares the Release package name; the
            // debuggable flag is the only truthful variant signal.
            android.content.Context ctx = org.telegram.messenger
                    .ApplicationLoader.applicationContext;
            if (ctx != null && (ctx.getApplicationInfo().flags
                    & android.content.pm.ApplicationInfo
                            .FLAG_DEBUGGABLE) != 0) {
                return "before_after_debug";
            }
            return "before_after_release";
        } catch (Throwable e) {
            return "before_after_release";
        }
    }

    public static boolean beforeAfterActive() {
        refreshBeforeAfterFlag();
        return beforeAfterEnabled[currentAccount()];
    }

    static void refreshBeforeAfterFlag() {
        long now = System.currentTimeMillis();
        if (now - beforeAfterFlagAt[currentAccount()] < 30_000) return;
        beforeAfterFlagAt[currentAccount()] = now;
        try {
            client().select("feature_flags",
                    "key=eq." + variantFlagKey()
                            + "&select=is_enabled,rollout_percent",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    JSONObject row = rows != null && rows.length() > 0
                            ? rows.optJSONObject(0) : null;
                    if (row == null) {
                        beforeAfterEnabled[currentAccount()] = false;
                        return;
                    }
                    int rollout = row.optInt("rollout_percent", 0);
                    String me = client().getUserId();
                    int bucket = me == null ? 0
                            : Math.abs(me.hashCode()) % 100;
                    beforeAfterEnabled[currentAccount()] = row.optBoolean("is_enabled", false)
                            && rollout > bucket;
                }
                @Override public void onError(int code, String msg) {
                    // Keep last known state; never break rendering.
                }
            });
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
        }
    }

    static void ok(RequestDelegate cb, TLObject res) {
        if (cb == null) return;
        sanitizeIdentityResult(res);
        // Same pts root fix for request acks: send/delete/read
        // responses feed processNewDifferenceParams, which queued
        // the ack (clock stuck) when pts was the message seq.
        try {
            if (res instanceof TLRPC.TL_updates) {
                normalizeUpdatePts((TLRPC.TL_updates) res);
            } else if (res instanceof TLRPC.TL_updateShortSentMessage) {
                TLRPC.TL_updateShortSentMessage shortRes =
                        (TLRPC.TL_updateShortSentMessage) res;
                shortRes.pts = MessagesStorage.getInstance(
                        currentAccount()).getLastPtsValue();
                shortRes.pts_count = 0;
            } else if (res instanceof TLRPC.TL_messages_affectedMessages) {
                TLRPC.TL_messages_affectedMessages affected =
                        (TLRPC.TL_messages_affectedMessages) res;
                affected.pts = MessagesStorage.getInstance(
                        currentAccount()).getLastPtsValue();
                affected.pts_count = 0;
            } else if (res instanceof TLRPC.TL_messages_affectedHistory) {
                TLRPC.TL_messages_affectedHistory affected =
                        (TLRPC.TL_messages_affectedHistory) res;
                affected.pts = MessagesStorage.getInstance(
                        currentAccount()).getLastPtsValue();
                affected.pts_count = 0;
            }
        } catch (Throwable ignored) {}
        // A throwing original-screen callback must not kill the process
        // (pool/UI thread). It also must not turn a SUCCESSFUL server
        // action into the generic "An error occurred." banner (that was
        // the banner after successful sends/reactions/settings): log it
        // for diagnosis, show nothing. Session untouched.
        try { cb.run(res, null); } catch (VirtualMachineError e) { throw e; }
        catch (Throwable e) {
            FileLog.e("FlashBridge ok callback");
            FileLog.e(e);
        }
    }

    /** Background / not-user-initiated failure: deliver the error so the
     *  original caller stops loading / keeps its cache, but with code
     *  406, which original AlertsCreator.processError and
     *  BulletinFactory.showForError already treat as silent. The text
     *  stays the real code for callers that branch on it and for logs;
     *  it never renders as a banner over a working screen. */
    static void errSilent(RequestDelegate cb, String text) {
        FileLog.d("FlashBridge background error (silent): " + text);
        err(cb, 406, text);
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

    private static final long[] lastStartupSyncAt = new long[4];

    /** True when a Flash session exists in its own store. Never throws:
     *  a decrypt/keystore hiccup reads as "no session" for routing only,
     *  the stored values are left untouched for a later retry/relogin. */
    /** Definitively dead refresh token (see FlashSupabaseClient). */
    public static boolean sessionDead() {
        try {
            return client().isSessionDead();
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            return false;
        }
    }

    public static boolean hasSession() {
        try {
            // Tokens alone are a live session even while userId is
            // still being recovered (partial store read): refresh
            // mints access+userId behind the cached chat list.
            // Requiring userId here routed a stored session to
            // Welcome (2026-12-23 06:01).
            return client().isLoggedIn() || client().hasSessionTokens();
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
            return false;
        }
    }

    /** True when the stored Flash session belongs to this TL user id.
     *  LoginActivity uses it for the original already-logged-in /
     *  Switch dialog: only a LIVE session for that account may block
     *  re-login; an account blob whose session is gone must be able
     *  to verify again into the same slot (no data loss). */
    public static boolean hasLiveSessionFor(long tlUserId) {
        return hasLiveSessionFor(currentAccount(), tlUserId);
    }

    public static boolean hasLiveSessionFor(int account, long tlUserId) {
        try {
            FlashSupabaseClient slotClient = clientFor(account);
            String me = slotClient.getUserId();
            return tlUserId != 0 && me != null
                    && (slotClient.isLoggedIn()
                            || slotClient.hasSessionTokens())
                    && longId(me) == tlUserId;
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
            return false;
        }
    }

    /**
     * Cold-start session restore, called by LaunchActivity BEFORE it
     * chooses Welcome/login vs the chat list (2026-12-21: an in-place
     * update returned to Welcome although the session was alive).
     *
     * Root cause: routing keyed only on UserConfig.currentUser, whose
     * blob is written deferred (doOnIdle + apply) and can be missing
     * after an update/process death or quarantined as corrupt, while
     * the Flash session store (synchronous commit) survived. The old
     * self-heal only ran from handle(TL request) -- which the login
     * screen never issues -- and only once per process, so a failed
     * profile fetch poisoned restore until relogin.
     *
     * Now: synchronously rebuild the self user (cached profile, else a
     * null-safe placeholder carrying the real id) so the original
     * screens open signed-in on the first frame with the cached chat
     * list, then enrich from the server profile, refresh the token,
     * restart Realtime and resync dialogs behind it. Any failure is
     * contained here: restore must never crash cold start, never wipe
     * the session, and never loop -- a later foreground/TL request
     * retries because the in-flight flag always resets.
     *
     * Returns true when the account should open signed-in.
     */
    public static boolean restoreSessionOnColdStart() {
        // Restore EVERY signed-in slot (badges/realtime/push need all
        // accounts alive, like original Telegram), then answer for
        // the selected slot LaunchActivity is routing on.
        migrateLegacySessionIfNeeded();
        boolean selectedRestored = false;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            final int slot = a;
            final boolean[] restored = {false};
            FlashSupabaseClient.withAccount(slot,
                    () -> restored[0] = restoreSlotOnColdStart(slot));
            if (slot == UserConfig.selectedAccount) {
                selectedRestored = restored[0];
            }
        }
        return selectedRestored;
    }

    /** Legacy single-session builds kept the only session in slot
     *  0's store even when it belonged to another slot's saved
     *  account. Move it home once; never overwrite a slot that
     *  already has its own session. */
    private static void migrateLegacySessionIfNeeded() {
        try {
            // Any slot: a session whose uid matches ANOTHER slot's
            // saved identity (and not its own) belongs to that slot.
            // Move it home once; never overwrite a slot that already
            // has its own session (moveSessionTo enforces that), and
            // never merge chats/sessions between accounts. This is
            // also how the account overwritten by the old
            // single-session builds gets its identity back: its
            // chats stay in its slot, the intruding session moves to
            // the intruder's own slot, and the victim slot then
            // verifies again into itself (original login screen).
            for (int from = 0; from < UserConfig.MAX_ACCOUNT_COUNT; from++) {
                FlashSupabaseClient client = clientFor(from);
                String uid = client.getUserId();
                if (uid == null) continue;
                TLRPC.User own = UserConfig.getInstance(from)
                        .getCurrentUser();
                if (own != null && own.id == longId(uid)) continue;
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    if (a == from) continue;
                    TLRPC.User saved = UserConfig.getInstance(a)
                            .getCurrentUser();
                    if (saved != null && saved.id == longId(uid)) {
                        client.moveSessionTo(
                                ApplicationLoader.applicationContext, a);
                        break;
                    }
                }
            }
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
        }
    }

    private static boolean restoreSlotOnColdStart(int account) {
        try {
            if (!hasSession()) return false;
            UserConfig config = UserConfig.getInstance(account);
            String me = client().getUserId();
            TLRPC.User saved = config.getCurrentUser();
            if (saved != null && me != null && saved.id != longId(me)) {
                // Contaminated slot from the single-session builds:
                // the saved identity is another account's. Never
                // keep painting it; rebuild from THIS slot's own
                // session and let the authoritative dialogs sync
                // reconcile the chat list to this account.
                config.setCurrentUser(null);
                saved = null;
            }
            if (saved == null) {
                JSONObject cached = cachedSelfProfile();
                TLRPC.TL_user self = toUser(cached, true);
                if (self.id == 0) return false;
                config.setCurrentUser(self);
                config.saveConfig(true);
                try {
                    MessagesController.getInstance(account)
                            .putUser(self, true);
                } catch (Throwable e) {
                    if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
                    FileLog.e(e);
                }
            }
            startupSync();
            return true;
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
            return false;
        }
    }

    /** Original account switch: the newly selected account resyncs
     *  behind its cached list; other accounts keep their sessions,
     *  realtime sockets and badges untouched. */
    public static void onAccountSwitched(int account) {
        FlashSupabaseClient.withAccount(account, () -> {
            clearForeignCachesIfNeeded();
            startupSync();
        });
    }

    /**
     * Flush the original unsent queue NOW (network return / startup /
     * dialogs landed). No 60 s throttle: that throttle, plus the
     * 15 s startupSync branch skipping this entirely, left a reply
     * sitting for an hour after connectivity returned. Server dedup
     * on p_client_msg_id makes a re-flush safe; only same-500ms
     * bursts coalesce.
     */
    static void flushUnsentMessages() {
        int account = currentAccount();
        long nowMs = System.currentTimeMillis();
        synchronized (FlashBridge.class) {
            if (nowMs - lastUnsentCheckAt[account] < 500) return;
            lastUnsentCheckAt[account] = nowMs;
        }
        try {
            FileLog.d("FlashBridge flushUnsentMessages account=" + account);
            SendMessagesHelper.getInstance(account).checkUnsentMessages();
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) {
                throw (VirtualMachineError) e;
            }
            FileLog.e(e);
        }
    }

    private static final long[] lastNetworkRestoreAt = new long[4];

    /**
     * Android says internet is back (available and/or validated):
     * realtime reconnect, session renewal, unsent flush immediately,
     * then dialogs + wallet refresh. Coalesced to one burst per 2 s
     * per account (onAvailable + validated transition both fire).
     */
    public static void onNetworkRestored() {
        try {
            if (!hasSession()) return;
            int account = currentAccount();
            long nowMs = System.currentTimeMillis();
            synchronized (FlashBridge.class) {
                if (nowMs - lastNetworkRestoreAt[account] < 2_000) return;
                lastNetworkRestoreAt[account] = nowMs;
            }
            FileLog.d("FlashBridge onNetworkRestored account=" + account);
            FlashConnection.refresh();
            client().ensureFreshSession();
            try { startRealtime(); } catch (Throwable e) {
                if (e instanceof VirtualMachineError) {
                    throw (VirtualMachineError) e;
                }
                FileLog.e(e);
            }
            flushUnsentMessages();
            dialogsDebounceUntil[account] = 0;
            loadDialogs(null);
            FlashWallet.refresh(account, null);
            try {
                org.telegram.ui.Wallet.GramWallet.refreshIfExists(account);
            } catch (Throwable ignored) {}
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) {
                throw (VirtualMachineError) e;
            }
            FileLog.e(e);
        }
    }

    /**
     * Foreground/cold-start resync (throttled): token refresh, Realtime
     * (previously only started after a fresh login, so a reopened app
     * had no socket and sat on a false/stuck "Connecting"), profile
     * enrichment and a dialogs resync that also gives FlashConnection
     * truthful HTTP evidence. Cached dialogs render immediately; this
     * only replaces them when the server answer lands.
     */
    public static void startupSync() {
        try {
            if (!hasSession()) return;
            long now = System.currentTimeMillis();
            // Dedupe only same-second bursts (onCreate + onResume +
            // first TL request). The old 60 s throttle meant a
            // Recents reopen inside a minute got NO token refresh,
            // NO realtime restart and NO dialogs resync: false
            // "Connecting" and a stale list -- reported as slow
            // connection/messages on every reopen. loadDialogs and
            // ensureFreshSession already coalesce/single-flight.
            // Coalesce foreground bursts: a full bootstrap on
            // every onResume made each Recents return a heavy
            // cold start on low-end devices. Within 15 s only
            // refresh connection evidence + realtime (idempotent)
            // and keep cached dialogs/photos on screen untouched.
            if (now - lastStartupSyncAt[currentAccount()] < 15_000) {
                FlashConnection.refresh();
                client().ensureFreshSession();
                // Never skip the unsent flush in this branch: a
                // foreground return inside 15 s is exactly when the
                // user expects the stuck reply to go out.
                flushUnsentMessages();
                FlashWallet.refresh(currentAccount(), null);
                try { startRealtime(); } catch (Throwable e) {
                    if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
                    FileLog.e(e);
                }
                // Return from background: the socket can survive
                // frozen with no reconnect event, so missed INSERTs
                // (BotFather/bot replies) need the seq-delta merge
                // here too; deltaResync throttles itself.
                try { deltaResync(); } catch (Throwable e) {
                    if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
                    FileLog.e(e);
                }
                return;
            }
            lastStartupSyncAt[currentAccount()] = now;
            try { FlashSessions.registerOnForeground(); } catch (Throwable ignored) {}
            applyLinkPrefix();
            loadAppConfig(null);
            FlashConnection.refresh();
            client().ensureFreshSession();
            try { startRealtime(); } catch (Throwable e) {
                if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
                FileLog.e(e);
            }
            // Secret chats: invites/accepts/ciphertext missed while
            // closed arrive by ordered qts sync (device-bound keys).
            FlashSecret.start();
            // One-call startup (server v51-v53): flash_bootstrap
            // returns dialogs+me+settings+folders+contacts+flags+
            // limits+freeze+balance+announcements in ONE round trip
            // (~34KB lite), replacing the sequential profile ->
            // dialogs -> freeze chain. Cached dialogs already render;
            // this only replaces them when the answer lands. On any
            // bootstrap failure, fall back to the old chain once.
            bootstrapSync();
            flushUnsentMessages();
            FlashWallet.refresh(currentAccount(), null);
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
        }
    }

    // bootstrapCache (declared with the prefetch caches above) holds
    // the last flash_bootstrap payload for screens to consume
    // without their own startup round trip.
    private static final boolean[] bootstrapInFlight = new boolean[4];

    private static void bootstrapSync() {
        synchronized (FlashBridge.class) {
            if (bootstrapInFlight[currentAccount()]) return;
            bootstrapInFlight[currentAccount()] = true;
            // This IS the one cold-start bootstrap: loadDialogs must
            // not fire a second one (gifts arrive via the prefetch
            // in processDialogsRows instead of p_include_gifts).
            bootstrapLoaded[currentAccount()] = true;
            if (dialogsLoadInFlight[currentAccount()]) {
                dialogsLoadPending[currentAccount()] = true;
            } else {
                dialogsLoadInFlight[currentAccount()] = true;
            }
        }
        FlashGuard.delayed("bootstrap-watchdog", 8_000, () -> {
            if (bootstrapInFlight[currentAccount()]) {
                bootstrapInFlight[currentAccount()] = false;
                finishDialogsLoad();
            }
        });
        try {
            client().rpc("flash_bootstrap",
                    new JSONObject().put("p_include_gifts", false),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            bootstrapInFlight[currentAccount()] = false;
                            try {
                                JSONObject boot = rows != null && rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                if (boot == null) {
                                    onDialogsLoadError(null);
                                    return;
                                }
                                bootstrapCaches[currentAccount()] = boot;
                                // Seed the settings cache from the
                                // bootstrap row: settings/profile
                                // screens then paint without their
                                // own user_settings round trip.
                                FlashExtra.seedSettingsCache(
                                        boot.optJSONObject("settings"));
                                JSONObject me = boot.optJSONObject("me");
                                if (me != null && hasSession()) {
                                    rememberViewerRole(me);
                                    TLRPC.TL_user self = toUser(me, true);
                                    if (self.id != 0) {
                                        UserConfig config = UserConfig.getInstance(
                                                currentAccount());
                                        config.setCurrentUser(self);
                                        config.saveConfig(true);
                                        MessagesController.getInstance(
                                                currentAccount())
                                                .putUser(self, true);
                                    }
                                }
                                Object freeze = boot.opt("freeze");
                                if (freeze instanceof JSONArray) {
                                    JSONArray f = (JSONArray) freeze;
                                    setSelfFreeze(f.length() > 0
                                            ? f.optJSONObject(0) : null);
                                    lastFreezeLoadAt[currentAccount()] = System.currentTimeMillis();
                                } else if (freeze instanceof JSONObject) {
                                    setSelfFreeze((JSONObject) freeze);
                                    lastFreezeLoadAt[currentAccount()] = System.currentTimeMillis();
                                }
                                JSONArray dialogs = boot.optJSONArray("dialogs");
                                if (dialogs != null) {
                                    processDialogsRows(dialogs, null, null);
                                } else {
                                    finishDialogsLoad();
                                }
                                // Bootstrap me now carries usernames;
                                // still refresh the full self profile
                                // once so Usernames order/profile can
                                // never sit on a partial copy, and tell
                                // the original folder tabs to reload.
                                ensureSelfProfile(null);
                                pushDialogFiltersUpdate();
                            } catch (Throwable e) {
                                if (e instanceof VirtualMachineError) {
                                    throw (VirtualMachineError) e;
                                }
                                FileLog.e(e);
                                finishDialogsLoad();
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            bootstrapInFlight[currentAccount()] = false;
                            // Server without v51+ or transient failure:
                            // old chain once, cached list stays up.
                            FileLog.e("flash_bootstrap failed " + code
                                    + " " + msg + "; falling back");
                            finishDialogsLoad();
                            ensureSelfProfile(null);
                            loadDialogs(null);
                        }
                    });
        } catch (Exception e) {
            bootstrapInFlight[currentAccount()] = false;
            finishDialogsLoad();
            FileLog.e(e);
        }
    }

    private static void restoreSelfUserIfNeeded(TLObject object) {
        if (object instanceof TLRPC.TL_auth_sendCode
                || object instanceof TLRPC.TL_auth_signIn
                || object instanceof TLRPC.TL_auth_signUp
                || object instanceof TLRPC.TL_auth_logOut) {
            return; // explicit login/logout is never fought
        }
        restoreSessionOnColdStart();
    }

    /** Returns true always: every TL request is handled here or fails closed. */
    public static boolean handle(TLObject object, RequestDelegate rawCb) {
        return handle(object, rawCb, currentAccount());
    }

    public static boolean handle(TLObject object, RequestDelegate rawCb,
                                 int account) {
        final boolean[] handled = {true};
        FlashSupabaseClient.withAccount(account,
                () -> handled[0] = handleBound(object, rawCb));
        return handled[0];
    }

    private static boolean handleBound(TLObject object,
                                       RequestDelegate rawCb) {
        final RequestDelegate cb = once(rawCb, object);
        if (object == null) {
            errSilent(cb, "FLASH_ERROR");
            return true;
        }
        try {
            FlashConnection.refresh();
            clearForeignCachesIfNeeded();
            healIdentityCache(false);
            restoreSelfUserIfNeeded(object);
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
        }
        try {
            if (FlashWallet.handle(object, cb, currentAccount())) {
                // internal wallet on our server, original Wallet screens
            } else if (object instanceof TLRPC.TL_auth_sendCode) {
                pendingPhone[currentAccount()] = ((TLRPC.TL_auth_sendCode) object).phone_number;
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
                // Logout ends THIS slot only: its session, socket,
                // push token and identity caches. Other accounts
                // stay signed in (original Telegram behaviour); the
                // server account itself is never deleted here.
                if (me != null && me.equals(cacheOwnerUid)) {
                    cacheOwnerUid = null;
                }
                FlashRealtimeTransport.stop(currentAccount());
                try {
                    FlashPush.clearAccountNotifications(currentAccount());
                } catch (Throwable ignored) {}
                clearAccountState(currentAccount());
                new FlashAuth(client()).signOut();
                ok(cb, new TLRPC.TL_auth_loggedOut());
            } else if (object instanceof TLRPC.TL_messages_getDialogs) {
                loadDialogs((TLRPC.TL_messages_getDialogs) object, cb);
                FlashSecret.syncSoon(false);
            } else if (object instanceof TLRPC.TL_messages_getHistory) {
                TLRPC.TL_messages_getHistory req = (TLRPC.TL_messages_getHistory) object;
                loadHistory(req.peer, req.limit <= 0 ? 50 : req.limit,
                        req.offset_id, req.add_offset, req.min_id,
                        req.max_id, cb);
            } else if (FlashBusiness.handleQuickReplySend(object, cb)) {
                // quick-reply template creation (shortcut set)
            } else if (object instanceof TL_ephemeral.TL_getWelcomeMessages) {
                TL_ephemeral.TL_getWelcomeMessages req =
                        (TL_ephemeral.TL_getWelcomeMessages) object;
                welcomeMessages(req.peer, cb);
            } else if (object instanceof TLRPC.TL_messages_sendMessage) {
                TLRPC.TL_messages_sendMessage req = (TLRPC.TL_messages_sendMessage) object;
                if (req.ephemeralReceiverBotId == -1) {
                    // Original Welcome Message template send: store
                    // the template, do not post it to the channel.
                    welcomeSet(req.peer, req.message, cb);
                    return true;
                }
                sendMessageFull(req.peer, req.message, req.reply_to, req.entities,
                        req.silent, req.schedule_date, req.random_id,
                        req.effect, req.no_webpage, req.invert_media,
                        req.rich_message, cb);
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
                                !(req.action instanceof TLRPC.TL_sendMessageCancelAction),
                                req.action == null ? null
                                        : req.action.getClass()
                                                .getSimpleName());
                    }
                    @Override public void onError() {}
                });
                ok(cb, new TLRPC.TL_boolTrue());
            } else if (object instanceof TL_fragment.TL_getCollectibleInfo) {
                getCollectibleInfo(
                        (TL_fragment.TL_getCollectibleInfo) object, cb);
            } else if (object instanceof TL_account.checkUsername) {
                checkUsername(((TL_account.checkUsername) object).username, cb);
            } else if (object instanceof TL_account.updateUsername) {
                updateEditableUsername(
                        ((TL_account.updateUsername) object).username, cb);
            } else if (object instanceof TL_account.toggleUsername) {
                TL_account.toggleUsername req =
                        (TL_account.toggleUsername) object;
                usernameRpc("toggle_username", "p_username", req.username,
                        "p_active", req.active, cb);
            } else if (object instanceof TL_account.reorderUsernames) {
                TL_account.reorderUsernames req =
                        (TL_account.reorderUsernames) object;
                try {
                    JSONArray order = new JSONArray();
                    for (String name : req.order) order.put(name);
                    client().rpc("reorder_usernames",
                            new JSONObject().put("p_order", order),
                            boolRpcCallback(cb));
                } catch (Exception e) { err(cb, 500, "FLASH_ERROR"); }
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
                JSONArray emojis = new JSONArray();
                if (req.reaction != null) {
                    for (TLRPC.Reaction r : req.reaction) {
                        if (r instanceof TLRPC.TL_reactionEmoji) {
                            emojis.put(FlashThemes.normalizeReaction(
                                    ((TLRPC.TL_reactionEmoji) r)
                                            .emoticon));
                        } else if (r instanceof TLRPC.TL_reactionCustomEmoji) {
                            emojis.put("custom:" + ((TLRPC
                                    .TL_reactionCustomEmoji) r)
                                    .document_id);
                        }
                        // TL_reactionPaid travels via
                        // messages.sendPaidReaction, never here.
                    }
                }
                String messageUuid = uuidForInt(req.msg_id);
                resolveChat(req.peer, new ChatResolver() {
                    @Override public void onChat(String chatUuid,
                                                 TLRPC.Peer peer) {
                        if (messageUuid == null) {
                            ok(cb, new TLRPC.TL_updates());
                            return;
                        }
                        // Atomic full-set write (v61): free 1 /
                        // Premium 3, distinct cap 1..11 (default
                        // 11), chat restrictions and the super
                        // (big) flag enforced server-side in one
                        // transaction. The old clear+add steps
                        // raced and dropped req.big.
                        try {
                            client().rpc("flash_set_reactions",
                                    new JSONObject()
                                            .put("p_chat", chatUuid)
                                            .put("p_message", messageUuid)
                                            .put("p_emojis", emojis)
                                            .put("p_big", req.big),
                                    new FlashSupabaseClient
                                            .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray rows) {
                                            ok(cb, new TLRPC
                                                    .TL_updates());
                                        }
                                        @Override public void onError(
                                                int code, String msg) {
                                            // Rejection: realtime
                                            // refresh shows the
                                            // real state; no generic
                                            // banner over the chat.
                                            ok(cb, new TLRPC
                                                    .TL_updates());
                                        }
                                    });
                        } catch (Exception e) {
                            ok(cb, new TLRPC.TL_updates());
                        }
                    }
                    @Override public void onError() {
                        ok(cb, new TLRPC.TL_updates());
                    }
                });
            } else if (object instanceof TLRPC.TL_messages_editMessage) {
                editMessage((TLRPC.TL_messages_editMessage) object, cb);
            } else if (object instanceof TLRPC.TL_messages_deleteMessages
                    || object instanceof TLRPC.TL_channels_deleteMessages) {
                ArrayList<Integer> ids = object instanceof TLRPC.TL_messages_deleteMessages
                        ? ((TLRPC.TL_messages_deleteMessages) object).id
                        : ((TLRPC.TL_channels_deleteMessages) object).id;
                // Original semantics: revoke = delete for everyone,
                // no revoke = delete for me only. Channel deletes are
                // always for everyone. The flag was previously dropped,
                // so delete-for-me of another member's message failed
                // server-side and the message resurrected on re-entry.
                boolean revoke = object instanceof TLRPC.TL_channels_deleteMessages
                        || ((TLRPC.TL_messages_deleteMessages) object).revoke;
                deleteMessages(ids, revoke, cb);
            } else if (object instanceof TLRPC.TL_messages_updatePinnedMessage) {
                TLRPC.TL_messages_updatePinnedMessage req =
                        (TLRPC.TL_messages_updatePinnedMessage) object;
                resolveChat(req.peer, new ChatResolver() {
                    @Override public void onChat(String chatUuid,
                                                 TLRPC.Peer peer) {
                        String messageUuid = uuidForInt(req.id);
                        if (messageUuid != null) {
                            applyPin(chatUuid, peer, req.id, messageUuid,
                                    req.unpin, cb);
                            return;
                        }
                        // Unmapped seq on this device: resolve it instead
                        // of answering ok with no server write (the UI
                        // pinned locally, the server never did, and the
                        // pin vanished/reappeared on re-entry).
                        client().select("messages",
                                "chat_id=eq." + chatUuid + "&seq=eq."
                                        + req.id + "&select=id,seq",
                                new FlashSupabaseClient
                                        .Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject row = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                if (row == null) {
                                    err(cb, 400, "MSG_ID_INVALID");
                                    return;
                                }
                                registerMessageRow(row);
                                applyPin(chatUuid, peer, req.id,
                                        row.optString("id"), req.unpin, cb);
                            }
                            @Override public void onError(int code,
                                                          String msg) {
                                err(cb, 400, "MSG_ID_INVALID");
                            }
                        });
                    }
                    @Override public void onError() {
                        err(cb, 400, "PEER_ID_INVALID");
                    }
                });
            } else if (object instanceof TLRPC.TL_messages_sendVote) {
                sendVote((TLRPC.TL_messages_sendVote) object, cb);
            } else if (object instanceof TLRPC.TL_messages_toggleTodoCompleted) {
                toggleTodo((TLRPC.TL_messages_toggleTodoCompleted) object, cb);
            } else if (object instanceof TLRPC.TL_messages_appendTodoList) {
                appendTodo((TLRPC.TL_messages_appendTodoList) object, cb);
            } else if (object instanceof TLRPC.TL_messages_addPollAnswer) {
                addPollAnswer((TLRPC.TL_messages_addPollAnswer) object, cb);
            } else if (object instanceof TLRPC.TL_messages_deletePollAnswer) {
                deletePollAnswer((TLRPC.TL_messages_deletePollAnswer) object, cb);
            } else if (object instanceof TLRPC.TL_messages_getPollResults) {
                pollResults((TLRPC.TL_messages_getPollResults) object, cb);
            } else if (object instanceof TLRPC.TL_messages_getPollVotes) {
                pollVotes((TLRPC.TL_messages_getPollVotes) object, cb);
            } else if (object instanceof TLRPC.TL_messages_sendScheduledMessages) {
                sendScheduledNow(
                        (TLRPC.TL_messages_sendScheduledMessages) object, cb);
            } else if (object instanceof TLRPC.TL_messages_deleteScheduledMessages) {
                deleteScheduled(
                        (TLRPC.TL_messages_deleteScheduledMessages) object, cb);
            } else if (object instanceof TLRPC.TL_messages_getScheduledHistory
                    || object instanceof TLRPC.TL_messages_getScheduledMessages) {
                scheduledHistory(object, cb);
            } else if (object instanceof TL_account.getWebPagePreview) {
                webPagePreview((TL_account.getWebPagePreview) object, cb);
            } else if (object instanceof TLRPC.TL_messages_getMessageEditData) {
                // Original edit-data probe: caption/text editable on
                // our server for own messages within the edit window
                // the UI already enforced before showing Edit.
                TLRPC.TL_messages_messageEditData data =
                        new TLRPC.TL_messages_messageEditData();
                data.caption = true;
                ok(cb, data);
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
            } else if (object instanceof TLRPC.TL_messages_getOutboxReadDate) {
                TLRPC.TL_messages_getOutboxReadDate req =
                        (TLRPC.TL_messages_getOutboxReadDate) object;
                outboxReadDate(req.peer, req.msg_id, cb);
            } else if (object instanceof TLRPC.TL_messages_getMessageReadParticipants) {
                TLRPC.TL_messages_getMessageReadParticipants req =
                        (TLRPC.TL_messages_getMessageReadParticipants) object;
                messageReadParticipants(req.peer, req.msg_id, cb);
            } else if (object instanceof TLRPC.TL_messages_readMessageContents) {
                readMessageContents(
                        ((TLRPC.TL_messages_readMessageContents) object).id, cb);
            } else if (object instanceof TLRPC.TL_channels_readMessageContents) {
                readMessageContents(
                        ((TLRPC.TL_channels_readMessageContents) object).id, cb);
            } else if (object instanceof TLRPC.TL_messages_getMessagesViews) {
                TLRPC.TL_messages_getMessagesViews req =
                        (TLRPC.TL_messages_getMessagesViews) object;
                messagesViews(req, cb);
            } else if (object instanceof TLRPC.TL_messages_getOnlines) {
                chatOnlines(((TLRPC.TL_messages_getOnlines) object).peer, cb);
            } else if (object instanceof TLRPC.TL_messages_getPollResults) {
                TLRPC.TL_messages_getPollResults req =
                        (TLRPC.TL_messages_getPollResults) object;
                pollResults(req.peer, req.msg_id, cb);
            } else if (object instanceof TLRPC.TL_messages_getSponsoredMessages) {
                // No sponsored messages on our server: the original
                // empty shape, never an error banner in a channel.
                ok(cb, new TLRPC.TL_messages_sponsoredMessagesEmpty());
            } else if (object instanceof TLRPC.TL_messages_hidePeerSettingsBar) {
                ok(cb, new TLRPC.TL_boolTrue());
            } else if (object instanceof TLRPC.TL_updates_getChannelDifference) {
                // No pts log on our server: realtime + dialog resync is
                // the channel sync path. Answering empty/final stops the
                // original difference loop erroring in the background;
                // the resync behind it delivers anything missed.
                TLRPC.TL_updates_getChannelDifference req =
                        (TLRPC.TL_updates_getChannelDifference) object;
                TLRPC.TL_updates_channelDifferenceEmpty empty =
                        new TLRPC.TL_updates_channelDifferenceEmpty();
                empty.isFinal = true;
                empty.pts = Math.max(1, req.pts);
                ok(cb, empty);
                if (client().isLoggedIn()) loadDialogs(null);
            } else if (object instanceof TLRPC.TL_messages_unpinAllMessages) {
                TLRPC.TL_messages_unpinAllMessages req =
                        (TLRPC.TL_messages_unpinAllMessages) object;
                unpinAllMessages(req.peer, cb);
            } else if (object instanceof TLRPC.TL_messages_getMessageReactionsList) {
                TLRPC.TL_messages_getMessageReactionsList req =
                        (TLRPC.TL_messages_getMessageReactionsList) object;
                messageReactionsList(req.peer, req.id, req.reaction,
                        req.limit, cb);
            } else if (object instanceof TLRPC.TL_messages_getMessagesReactions) {
                TLRPC.TL_messages_getMessagesReactions req =
                        (TLRPC.TL_messages_getMessagesReactions) object;
                messagesReactions(req.peer, req.id, cb);
            } else if (FlashSecret.handle(object, cb)) {
                // secret chats: DH/invite/accept/ciphertext relay
            } else if (FlashFiles.handle(object, cb)) {
                // upload/download parts
            } else if (FlashBoosts.handle(object, cb)) {
                // channel/group Boost (v64 chat_boosts)
            } else if (FlashUnwired.handle(object, cb)) {
                // audit-wired reachable controls (drafts/folders/
                // blocks/support/post-link/inactive/top-peers)
            } else if (handleSavedTags(object, cb)) {
                // Saved Messages tags (original bar/filter/naming)
            } else if (FlashStories.handle(object, cb)) {
                // original Stories UI
            } else if (FlashCommunities.handle(object, cb)) {
                // original Communities screens (TL_communities_*)
            } else if (FlashExtra.handle(0, object, cb)) {
                // profile/account/news/settings/chats/contacts/media/stickers/
                // economy/botfather/calls/transcription/translation/help
            } else {
                // Unhandled TL request: most are background probes the
                // original screens fire on chat/channel open (boosts,
                // recommendations, counters, group-call checks...).
                // Answering 500 FLASH_ERROR made whichever caller
                // banners errors show the generic "An error occurred."
                // pill over a working channel (2026-12-21). 406 is the
                // original silent code: caller keeps cache/state, no
                // banner, request type stays in the log for coverage.
                FileLog.d("FlashBridge unsupported TL request: "
                        + object.getClass().getSimpleName());
                errSilent(cb, "FLASH_UNSUPPORTED");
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
            // Unknown local failure: no specific original text exists,
            // so never banner the generic pill (it also fired for
            // background requests on channel open). Silent 406; the
            // screen keeps its cache/retry and the log has the cause.
            errSilent(cb, "FLASH_ERROR");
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
        pendingRecoveryEmail[currentAccount()] = addr;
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
        if (code == null || code.isEmpty() || pendingRecoveryEmail[currentAccount()].isEmpty()) {
            err(cb, 400, "EMAIL_CODE_INVALID");
            return;
        }
        try {
            JSONObject body = new JSONObject()
                    .put("action", "verify")
                    .put("email", pendingRecoveryEmail[currentAccount()])
                    .put("code", code)
                    .put("purpose", purpose);
            client().request("POST",
                    FlashServerConfig.FUNCTIONS_URL + "/flash-email-verify",
                    body, true, new FlashSupabaseClient.Callback<JSONObject>() {
                        @Override public void onSuccess(JSONObject json) {
                            TL_account.TL_emailVerified res =
                                    new TL_account.TL_emailVerified();
                            res.email = pendingRecoveryEmail[currentAccount()];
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
                    new JSONObject().put("p_phone", pendingPhone[currentAccount()]),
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
                            pendingSessionId[currentAccount()] = r.optString("session_id", "");
                            pendingCode[currentAccount()] = r.optString("code", "");
                            String bot = r.optString("bot_username", "");
                            // Verification bot lives on ORIGINAL Telegram:
                            // pin the intent to its package so Android
                            // never shows a chooser (browser / this app /
                            // Flash Admin also claimed t.me). Only when
                            // original Telegram is absent fall back to a
                            // plain https intent (browser/chooser then).
                            // Polling below is untouched either way.
                            String botUrl = "https://t.me/" + bot
                                    + "?start=" + pendingCode[currentAccount()];
                            boolean opened = false;
                            try {
                                android.content.Intent intent = new android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        android.net.Uri.parse("tg://resolve?domain=" + bot
                                                + "&start=" + pendingCode[currentAccount()]));
                                intent.setPackage("org.telegram.messenger");
                                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                                ApplicationLoader.applicationContext.startActivity(intent);
                                opened = true;
                            } catch (Exception e) {
                                FileLog.e(e);
                            }
                            if (!opened) {
                                try {
                                    android.content.Intent intent = new android.content.Intent(
                                            android.content.Intent.ACTION_VIEW,
                                            android.net.Uri.parse(botUrl));
                                    intent.setPackage("org.telegram.messenger");
                                    intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                                    ApplicationLoader.applicationContext.startActivity(intent);
                                    opened = true;
                                } catch (Exception e) {
                                    FileLog.e(e);
                                }
                            }
                            if (!opened) {
                                try {
                                    android.content.Intent intent = new android.content.Intent(
                                            android.content.Intent.ACTION_VIEW,
                                            android.net.Uri.parse(botUrl));
                                    intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                                    ApplicationLoader.applicationContext.startActivity(intent);
                                } catch (Exception e) {
                                    FileLog.e(e);
                                }
                            }
                            TLRPC.TL_auth_sentCode res = new TLRPC.TL_auth_sentCode();
                            res.phone_code_hash = pendingSessionId[currentAccount()];
                            // Bot verification, NOT SMS: original code screen
                            // auto-completes behind itself once the bot
                            // session is verified (pollBotVerification).
                            TLRPC.TL_auth_sentCodeTypeApp type =
                                    new TLRPC.TL_auth_sentCodeTypeApp();
                            type.length = 6;
                            res.type = type;
                            res.timeout = 60;
                            ok(cb, res);
                            pollBotVerification(pendingSessionId[currentAccount()], pendingCode[currentAccount()], 0);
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
        if (pendingSessionId[currentAccount()].isEmpty() || typedCode == null
                || !typedCode.equals(pendingCode[currentAccount()])) {
            err(cb, 400, "PHONE_CODE_INVALID");
            return;
        }
        try {
            client().rpcAnon("check_phone_verification",
                    new JSONObject().put("p_session", pendingSessionId[currentAccount()]),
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
                    .put("session_id", pendingSessionId[currentAccount()])
                    .put("code", pendingCode[currentAccount()]);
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
                        // Same account already live in another slot:
                        // original Telegram never holds one account
                        // twice. Drop the just-saved duplicate
                        // session in THIS slot only and say so on
                        // the original code screen; the live slot
                        // and every other account are untouched.
                        String uidNow = client().getUserId();
                        if (uidNow != null) {
                            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                                if (a == currentAccount()) continue;
                                FlashSupabaseClient other = clientFor(a);
                                if (uidNow.equals(other.getUserId())
                                        && (other.isLoggedIn()
                                                || other.hasSessionTokens())) {
                                    client().clearSession();
                                    clearAccountState(currentAccount());
                                    err(cb, 400,
                                            "ACCOUNT_ALREADY_LOGGED_IN");
                                    return;
                                }
                            }
                        }
                        // Fresh login into THIS slot only: drop any
                        // previous identity caches for the slot and
                        // force its own bootstrap/dialogs sync. Other
                        // accounts' sessions/chats are untouched.
                        bootstrapLoaded[currentAccount()] = false;
                        bootstrapCaches[currentAccount()] = null;
                        clearForeignCachesIfNeeded();
                        rememberViewerRole(profile);
                        try { FlashPush.registerCurrent(); } catch (Exception e) { FileLog.e(e); }
                        try { FlashSessions.registerAfterLogin(); } catch (Exception e) { FileLog.e(e); }
                        try { startRealtime(); } catch (Exception e) { FileLog.e(e); }
                        loadAppConfig(null);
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
            + "is_verified,is_official,is_support,is_premium,premium_until,role,is_banned,"
            + "is_scam,is_fake,is_frozen,last_seen_at,birthday,color_index,profile_color_index,"
            + "emoji_status_document_id,background_emoji_id,"
            + "profile_background_emoji_id,personal_channel_id,"
            + "business,collectible_style,emoji_status_until,created_at,updated_at,"
            + "premium_usernames!premium_usernames_owner_id_fkey"
            + "(username,is_active,is_editable,display_order,status)";

    static String profileLinkBase() { return profileLinkBase; }

    static void applyLinkPrefix() {
        // Original screens build public links from
        // MessagesController.linkPrefix (Direct Messages link showed
        // t.me/<username>?direct). Our domain is flash.deltadev.me;
        // cached upstream config kept the t.me default.
        try {
            String base = profileLinkBase.replace("https://", "")
                    .replace("http://", "");
            while (base.endsWith("/")) {
                base = base.substring(0, base.length() - 1);
            }
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                MessagesController.getInstance(a).linkPrefix = base;
            }
        } catch (Exception ignored) {}
    }

    static void loadAppConfig(Runnable done) {
        client().select("app_config", "select=key,value",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        // Reset first: a key the Admin cleared or a
                        // force flag turned off must stop applying;
                        // stale values kept a dead update sheet (or
                        // a blocking one) alive forever.
                        minAppVersionCode = 0;
                        minVersionName = "";
                        updateUrl = "";
                        forceUpdateMessage = "";
                        forceUpdate = false;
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
                                    applyLinkPrefix();
                                }
                            }
                        }
                        if (done != null) done.run();
                    }
                    @Override public void onError(int code, String msg) {
                        if (done != null) done.run();
                    }
                });
    }

    private static void syncSelfPhone(Runnable done) {
        String uid = client().getUserId();
        SharedPreferences prefs = ApplicationLoader.applicationContext
                .getSharedPreferences("flash_profile", Context.MODE_PRIVATE);
        String local = prefs.getString("phone_" + uid, "");
        if (local != null && !local.isEmpty()) {
            if (uid != null) phoneByUser[currentAccount()].put(uid, local);
        }
        Runnable finish = () -> {
            if (done != null) done.run();
        };
        try {
            if (pendingPhone[currentAccount()] != null && !pendingPhone[currentAccount()].isEmpty()) {
                String digits = pendingPhone[currentAccount()].replaceAll("[^0-9]", "");
                client().rpc("set_my_phone_from_login",
                        new JSONObject().put("p_phone", digits),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                if (uid != null) {
                                    phoneByUser[currentAccount()].put(uid, digits);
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
                            if (uid != null) {
                                phoneByUser[currentAccount()].put(uid, phone);
                                prefs.edit().putString("phone_" + uid, phone).apply();
                            }
                        }
                        done.run();
                    }
                    @Override public void onError(int code, String msg) { done.run(); }
                });
    }

    private static final Map<String, long[]> presenceGateCache[] = perAccountMaps();
    private static final boolean[] presenceOnline = new boolean[4];
    private static final long[] presenceBeatAt = new long[4];

    /** Presence truth: heartbeat RPC (v48) stamps user_presence AND
     *  profiles.last_seen_at server-side; before, only user_presence
     *  was written while toUser read profiles.last_seen_at (always
     *  null = "last seen a long time ago"), and is_online stayed true
     *  forever after a killed app (no heartbeat/expiry). */
    static void setPresence(boolean online) {
        String uid = client().getUserId();
        if (uid == null) return;
        presenceOnline[currentAccount()] = online;
        presenceBeatAt[currentAccount()] = System.currentTimeMillis();
        try {
            client().rpc("flash_presence_heartbeat",
                    new JSONObject().put("p_online", online),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {}
                        @Override public void onError(int code, String msg) {
                            // Pre-v48 fallback: presence row + profile.
                            try {
                                client().upsert("user_presence", "user_id",
                                        new JSONObject().put("user_id", uid)
                                                .put("is_online", online)
                                                .put("last_seen_at",
                                                        Instant.now().toString())
                                                .put("updated_at",
                                                        Instant.now().toString()),
                                        new FlashSupabaseClient.Callback<JSONArray>() {
                                            @Override public void onSuccess(JSONArray r) {}
                                            @Override public void onError(int c, String m) {}
                                        });
                                client().update("profiles", "id=eq." + uid,
                                        new JSONObject().put("last_seen_at",
                                                Instant.now().toString()),
                                        new FlashSupabaseClient.Callback<JSONArray>() {
                                            @Override public void onSuccess(JSONArray r) {}
                                            @Override public void onError(int c, String m) {}
                                        });
                            } catch (Exception ignored) {}
                        }
                    });
        } catch (Exception ignored) {}
    }

    /** Called from the realtime heartbeat (25s): refresh online stamp
     *  at most every 60s so peers can expire us after ~2.5 minutes. */
    static void presenceHeartbeatTick() {
        // 45 s beat vs 150 s server expiry: one missed beat (network
        // blip) no longer flips the user offline for peers.
        if (presenceOnline[currentAccount()]
                && System.currentTimeMillis()
                        - presenceBeatAt[currentAccount()] > 45_000) {
            setPresence(true);
        }
    }

    // userId -> [isOnline?1:0, lastSeenEpoch, approx?1:0, fetchedAtMs]
    static final Map<String, long[]> presenceByUser[] = perAccountMaps();

    static void notePresence(String userId, boolean online,
                             long lastSeenEpoch, boolean approx) {
        if (userId == null) return;
        presenceByUser[currentAccount()].put(userId, new long[]{online ? 1 : 0,
                lastSeenEpoch, approx ? 1 : 0,
                System.currentTimeMillis()});
    }

    /** Server presence for a batch (privacy-filtered, v48 RPC), then
     *  repaint those users with original updateUserStatus. */
    static void loadPresence(ArrayList<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        ArrayList<String> want = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (String id : ids) {
            if (id == null || id.equals(client().getUserId())) continue;
            long[] cached = presenceByUser[currentAccount()].get(id);
            if (cached == null || now - cached[3] > 30_000) want.add(id);
        }
        if (want.isEmpty()) return;
        try {
            JSONArray array = new JSONArray();
            for (String id : want) array.put(id);
            client().rpc("flash_visible_presence",
                    new JSONObject().put("p_users", array),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            TLRPC.TL_updates updates =
                                    new TLRPC.TL_updates();
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row == null) continue;
                                String uid = cleanText(row.optString(
                                        "user_id", null));
                                boolean online = row.optBoolean(
                                        "is_online", false);
                                long seen = epochSeconds(row.optString(
                                        "last_seen_at", null));
                                boolean approx = row.optBoolean(
                                        "approx", false);
                                notePresence(uid, online, seen, approx);
                                TL_update.TL_updateUserStatus update =
                                        new TL_update.TL_updateUserStatus();
                                update.user_id = longId(uid);
                                update.status = statusOf(online, seen,
                                        approx);
                                updates.updates.add(update);
                            }
                            if (!updates.updates.isEmpty()) {
                                pushUpdates(updates);
                            }
                        }
                        @Override public void onError(int c, String m) {}
                    });
        } catch (Exception ignored) {}
    }

    /** Original status shapes: online / offline(expires=last seen) /
     *  recently / last week / last month for privacy-hidden stamps. */
    static TLRPC.UserStatus statusOf(boolean online, long lastSeenEpoch,
                                     boolean approx) {
        if (online && !approx) {
            TLRPC.TL_userStatusOnline status =
                    new TLRPC.TL_userStatusOnline();
            status.expires = (int) (System.currentTimeMillis() / 1000)
                    + 150;
            return status;
        }
        if (approx || lastSeenEpoch <= 0) {
            long age = lastSeenEpoch <= 0 ? Long.MAX_VALUE
                    : System.currentTimeMillis() / 1000 - lastSeenEpoch;
            if (age < 3L * 24 * 3600) {
                return new TLRPC.TL_userStatusRecently();
            }
            if (age < 7L * 24 * 3600) {
                return new TLRPC.TL_userStatusLastWeek();
            }
            return new TLRPC.TL_userStatusLastMonth();
        }
        TLRPC.TL_userStatusOffline status =
                new TLRPC.TL_userStatusOffline();
        status.expires = (int) lastSeenEpoch;
        return status;
    }

    private static void updateProfileName(String name, RequestDelegate cb) {
        if (name == null || name.trim().isEmpty()) {
            err(cb, 400, "FIRSTNAME_INVALID");
            return;
        }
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
            if (self && !selfPhone().isEmpty()) user.phone = selfPhone();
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
            if (!fullName.isEmpty()) nameByUser[currentAccount()].put(uid, fullName);
        }
        {
            // Multiple usernames: owned set from the embed, in
            // display_order; first active is the public username.
            // Parsed even when profiles.username is null (desync must
            // not discard owned names); falls back to the single
            // primary when no embed arrived.
            JSONArray owned = profile.optJSONArray("premium_usernames");
            if (owned == null) owned = profile.optJSONArray("usernames");
            java.util.ArrayList<JSONObject> rows =
                    new java.util.ArrayList<>();
            if (owned != null) {
                java.util.HashSet<String> seen =
                        new java.util.HashSet<>();
                for (int i = 0; i < owned.length(); i++) {
                    JSONObject r = owned.optJSONObject(i);
                    if (r == null) continue;
                    if (!"owned".equals(r.optString("status", "owned"))) {
                        continue;
                    }
                    String name = cleanText(r.optString("username", null));
                    if (name == null || !seen.add(name.toLowerCase(
                            java.util.Locale.ROOT))) continue;
                    rows.add(r);
                }
                rows.sort((a, b) -> Integer.compare(
                        a.optInt("display_order", 0),
                        b.optInt("display_order", 0)));
            }
            for (JSONObject r : rows) {
                String name = cleanText(r.optString("username", null));
                if (name == null) continue;
                TLRPC.TL_username u = new TLRPC.TL_username();
                u.username = name;
                u.active = r.optBoolean("is_active",
                        r.optBoolean("active", true));
                // Original TL_username.editable means "regular
                // editable name" (false = collectible) for every
                // viewer, not "viewer may edit it". Gating on self
                // sent other viewers tapping an ordinary username
                // down the collectible path and hid the price sheet
                // semantics for collectible names.
                u.editable = r.optBoolean("is_editable",
                        r.optBoolean("editable", false));
                user.usernames.add(u);
            }
            if (username != null) {
                boolean present = false;
                for (TLRPC.TL_username u : user.usernames) {
                    if (username.equalsIgnoreCase(u.username)) {
                        present = true;
                        break;
                    }
                }
                if (!present) {
                    TLRPC.TL_username active = new TLRPC.TL_username();
                    active.username = username;
                    active.active = true;
                    // Fallback primary with no premium row is an
                    // ordinary username: editable (tap copies it),
                    // never collectible.
                    active.editable = true;
                    user.usernames.add(0, active);
                }
                user.username = username;
            } else {
                for (TLRPC.TL_username u : user.usernames) {
                    if (u.active) {
                        user.username = u.username;
                        break;
                    }
                }
            }
        }
        // Blue verified badge = is_verified ONLY. is_official is the
        // separate representative mark (icon before the name + profile
        // banner); OR-ing them made the second mark invisible as its
        // own thing and showed a blue badge nobody granted.
        user.verified = profile.optBoolean("is_verified", false);
        if (profile.optBoolean("is_official", false)) {
            user.bot_verification_icon = officialIconId();
        }
        boolean premium = profile.optBoolean("is_premium", false);
        String premiumUntil = profile.optString("premium_until", "");
        if (premium && premiumUntil != null && !premiumUntil.isEmpty()
                && !"null".equals(premiumUntil)) {
            premium = epochSeconds(premiumUntil) > System.currentTimeMillis() / 1000;
        }
        // Owner is Premium on the server (flash_is_premium), so the
        // original Premium/Business screens must open for the owner
        // even without an is_premium flag row.
        if ("owner".equals(profile.optString("role"))) premium = true;
        user.premium = premium;
        user.scam = profile.optBoolean("is_scam", false);
        user.fake = profile.optBoolean("is_fake", false);
        // Original Support badge: server flag is_support, separate
        // from verified/official/premium. Original screens render
        // the "support" status from user.support (chat header,
        // profile, search, chat list) with no new UI.
        user.support = profile.optBoolean("is_support", false);
        // Never mark BotFather self: that swapped the original bot
        // profile menu for the own-profile menu and still showed no
        // pencil (myProfile is dialog-id based). The pencil is
        // bot_can_edit, owner-only, exactly as upstream bots.
        user.self = self;
        user.bot = "botfather".equals(username)
                || profile.optBoolean("is_bot", false);
        user.bot_can_edit = user.bot && viewerIsOwner();
        FlashCommunities.noteRow(profile);
        user.linked_community_id =
                FlashCommunities.linkedCommunityLong(profile);
        user.contact = self || profile.optBoolean("_contact", false);
        user.mutual_contact = profile.optBoolean("_mutual_contact", false);
        user.close_friend = profile.optBoolean("_close_friend", false);
        user.access_hash = user.id;
        String avatarVideo = profile.optString("avatar_video_url", null);
        user.photo = FlashFiles.userPhoto(
                profile.optString("avatar_url", null), uid,
                // Owner-Premium gate (Naruto 2026-12-26): a free
                // owner's profile video never animates for others;
                // a Premium owner's animates for every viewer.
                // Server also strips the path; this is the second
                // line so a stale/leaked path cannot animate.
                premium && avatarVideo != null
                        && !avatarVideo.isEmpty()
                        && !"null".equals(avatarVideo));
        String phone = phoneByUser[currentAccount()].get(uid);
        if (self && (phone == null || phone.isEmpty())) phone = selfPhone();
        // Number only where it belongs (Naruto 2026-12-25: the
        // number appeared instead of the name). The original chat
        // title shows the formatted number for anyone NOT in the
        // local contacts dict whose TL_user carries a phone, even
        // when a real name/username exists. So a visible number
        // (server privacy already gated it in get_visible_phones)
        // rides on the user object only for self, for a saved
        // contact (title = saved name, profile phone row shows),
        // or when there is no name/username at all to show.
        boolean hasName = (user.first_name != null
                    && !user.first_name.isEmpty())
                || (user.username != null && !user.username.isEmpty());
        if (phone != null && !phone.isEmpty()
                && (self || user.contact || !hasName)) {
            user.phone = phone;
        }
        user.color = peerColor(profile, "color_index", "background_emoji_id",
                "name");
        user.profile_color = peerColor(profile, "profile_color_index",
                "profile_background_emoji_id", "profile");
        user.emoji_status = emojiStatusOf(profile);
        Integer storyMax = storiesMaxByUser[currentAccount()].get(uid);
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
        } else if (user.bot) {
            // Bots have no last-seen in the original UI.
            user.status = new TLRPC.TL_userStatusOffline();
        } else {
            long[] presence = uid == null ? null
                    : presenceByUser[currentAccount()].get(uid);
            if (presence != null) {
                user.status = statusOf(presence[0] == 1, presence[1],
                        presence[2] == 1);
            } else if (lastSeen != null && !lastSeen.isEmpty()
                    && !"null".equals(lastSeen)) {
                user.status = statusOf(false, epochSeconds(lastSeen),
                        false);
            } else {
                // Unknown yet (presence fetch in flight): original
                // "recently", never a fake epoch-0 "long time ago".
                user.status = new TLRPC.TL_userStatusRecently();
            }
        }
        if (self && selfFreeze() != null) {
            JSONObject account = selfFreeze().optJSONObject("account");
            if (account != null && account.optBoolean("active")) {
                user.restricted = true;
                TLRPC.RestrictionReason reason =
                        new TLRPC.RestrictionReason();
                reason.platform = "all";
                reason.reason = "freeze";
                StringBuilder text = new StringBuilder(
                        "حسابك مجمّد مؤقتًا: يمكنك تسجيل الدخول والقراءة، "
                        + "ولا يمكنك الإرسال أو الإنشاء أو النشر أو الشراء "
                        + "أو التحويل حتى ينتهي التجميد.");
                if (account.optBoolean("permanent")) {
                    text.append(" التجميد دائم حتى يفكّه المسؤول.");
                } else {
                    text.append(" ينتهي في ")
                            .append(account.optString("ends_at", ""))
                            .append(".");
                }
                String why = account.optString("reason", "");
                if (!why.isEmpty() && !"null".equals(why)) {
                    text.append(" السبب: ").append(why);
                }
                reason.text = text.toString();
                user.restriction_reason.add(reason);
            }
        }
        // profile-identity merge: keys ABSENT from this row are
        // unknown (partial select / RPC summary / realtime record),
        // not removals. The original screens read the username row,
        // badges and photo from the cached TL_user, and
        // processUpdates replaces that cache wholesale, so one
        // partial row made @username (and photo/verified/Premium/
        // emoji status) vanish from the profile by itself.
        // Explicit JSON nulls above were already honoured as real
        // removals; only absent keys inherit the cached user.
        if (!self && profile.optBoolean("is_frozen", false)) {
            // Frozen account (original Telegram, corrected
            // 2026-12-24): photo and all account info stay visible
            // exactly as the app normally renders them -- NOT a
            // Deleted Account. The freeze shows as the snowflake
            // beside the name plus the original frozen texts in
            // profile/chat; restrictions are enforced server-side
            // (talk in existing chats only, no new chats, no bots).
            if (user.first_name != null
                    && !user.first_name.startsWith("\u2744")) {
                user.first_name = "\u2744\uFE0F " + user.first_name;
            }
            try {
                java.lang.reflect.Field frozen =
                        user.getClass().getField("frozen");
                frozen.setBoolean(user, true);
            } catch (Throwable ignored) {}
        }
        preserveCachedIdentity(user, profile);
        // Identity restored from cache above may have brought back
        // a name for a non-contact: the number must not replace it
        // in the original chat title (see phone gate above).
        if (!self && !user.contact && user.phone != null
                && ((user.first_name != null
                        && !user.first_name.isEmpty())
                    || (user.username != null
                        && !user.username.isEmpty()))) {
            user.phone = null;
        }
        applyUserFlags(user);
        return user;
    }

    private static void preserveCachedIdentity(TLRPC.TL_user user,
            JSONObject profile) {
        try {
            boolean needUsername = !profile.has("username")
                    && (user.username == null || user.username.isEmpty());
            boolean needName = (!profile.has("first_name")
                    && !profile.has("display_name"))
                    || user.first_name == null
                    || user.first_name.isEmpty();
            boolean needPhoto = !profile.has("avatar_url");
            boolean needBadges = !profile.has("is_verified")
                    || !profile.has("is_premium")
                    || !profile.has("is_support")
                    || !profile.has("is_official");
            boolean needEmoji = !profile.has("emoji_status_document_id")
                    && !profile.has("collectible_style");
            JSONArray names = profile.optJSONArray("usernames");
            if (names == null) names = profile.optJSONArray("premium_usernames");
            boolean needUsernames = names == null || names.length() == 0;
            // A partial row without _contact is unknown, not
            // "not a contact": dropping the flag (and with it the
            // gated phone) made a saved contact look like a
            // stranger until the next full profile load.
            boolean needContact = !profile.has("_contact");
            if (!needUsername && !needName && !needPhoto
                    && !needBadges && !needEmoji && !needUsernames
                    && !needContact) return;
            TLRPC.User cached = null;
            try {
                cached = MessagesController.getInstance(
                        currentAccount()).getUser(user.id);
            } catch (Exception ignored) {}
            if (cached == null && user.self) {
                JSONObject self = cachedSelfProfile();
                if (self != null && self.has("username")
                        && !self.isNull("username")) {
                    String name = cleanText(self.optString("username", null));
                    if (needUsername && name != null) {
                        user.username = name;
                        TLRPC.TL_username active = new TLRPC.TL_username();
                        active.username = name;
                        active.active = true;
                        active.editable = true;
                        user.usernames.clear();
                        user.usernames.add(active);
                    }
                }
                return;
            }
            if (cached == null || cached.id != user.id) return;
            if (needUsernames && cached.usernames != null
                    && cached.usernames.size() > user.usernames.size()) {
                user.usernames.clear();
                user.usernames.addAll(cached.usernames);
            }
            if ((needUsername || user.username == null)
                    && cached.username != null
                    && !cached.username.isEmpty()) {
                user.username = cached.username;
            }
            if (needName) {
                if ((user.first_name == null || user.first_name.isEmpty())
                        && cached.first_name != null) {
                    user.first_name = cached.first_name;
                }
                if ((user.last_name == null || user.last_name.isEmpty())
                        && cached.last_name != null) {
                    user.last_name = cached.last_name;
                }
            }
            if (needPhoto && cached.photo != null
                    && !(cached.photo
                            instanceof TLRPC.TL_userProfilePhotoEmpty)) {
                user.photo = cached.photo;
            }
            if (!profile.has("is_verified")) user.verified = cached.verified;
            if (!profile.has("is_premium")) user.premium = cached.premium;
            if (!profile.has("is_support")) user.support = cached.support;
            if (!profile.has("is_official")) {
                user.bot_verification_icon = cached.bot_verification_icon;
            }
            if (needEmoji && user.emoji_status == null) {
                user.emoji_status = cached.emoji_status;
            }
            if (needContact && cached.contact) {
                user.contact = true;
                user.mutual_contact = cached.mutual_contact;
                if (user.phone == null && cached.phone != null
                        && !cached.phone.isEmpty()) {
                    user.phone = cached.phone;
                }
            }
            if (!profile.has("color_index")
                    && !profile.has("collectible_style")
                    && user.color == null) {
                user.color = cached.color;
            }
            if (!profile.has("profile_color_index")
                    && !profile.has("collectible_style")
                    && user.profile_color == null) {
                user.profile_color = cached.profile_color;
            }
        } catch (Exception ignored) {}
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
        // flags2 bit 14 = bot_verification_icon on the wire; without it
        // the representative mark vanished on the local DB round-trip.
        if (user.bot_verification_icon != 0) user.flags2 |= 1 << 14;
        // TL_user flags2 bit 21 = linked_community_id (bot/user peer).
        if (user.linked_community_id != 0) user.flags2 |= 1 << 21;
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
        return idMapString("bot" + id);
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
            nameByUser[currentAccount()].put(botId, user.first_name);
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
            // Bot usernames are ordinary names (tap copies); editing
            // is the pencil / bot_can_edit path, not this flag.
            active.editable = true;
            user.usernames.add(active);
            rememberBot(botId, username);
        }
        FlashCommunities.noteRow(bot);
        user.linked_community_id =
                FlashCommunities.linkedCommunityLong(bot);
        user.bot = true;
        user.self = false;
        user.bot_chat_history = true;
        // BotFather cannot be added to groups/channels (original);
        // this hides the Add-to-group row instead of offering a flow
        // the server cannot honour for the system bot.
        user.bot_nochats = system
                || !bot.optBoolean("can_join_groups", false);
        user.verified = bot.optBoolean("is_verified", false);
        if (bot.optBoolean("is_official", false)) {
            user.bot_verification_icon = officialIconId();
        }
        user.scam = bot.optBoolean("is_scam", false);
        user.fake = bot.optBoolean("is_fake", false);
        user.access_hash = user.id;
        JSONObject photoMedia = bot.optJSONObject("photo_media");
        user.photo = photoMedia != null
                && !photoMedia.optString("path", "").isEmpty()
                ? FlashFiles.userPhotoMedia(photoMedia)
                : FlashFiles.userPhoto(bot.optString("photo_url", null), botId);
        user.status = new TLRPC.TL_userStatusOffline();
        // Partial bot row: absent name/username/photo inherit cache.
        try {
            TLRPC.User cachedBot = cachedUser(user.id);
            if (cachedBot != null) {
                if ((user.first_name == null
                        || user.first_name.isEmpty())
                        && cachedBot.first_name != null
                        && !cachedBot.first_name.isEmpty()) {
                    user.first_name = cachedBot.first_name;
                }
                if (!bot.has("username") && user.username == null
                        && cachedBot.username != null
                        && !cachedBot.username.isEmpty()) {
                    user.username = cachedBot.username;
                    if (user.usernames.isEmpty()
                            && cachedBot.usernames != null) {
                        user.usernames.addAll(cachedBot.usernames);
                    }
                }
                if (!bot.has("photo_url") && !bot.has("photo_media")
                        && (user.photo == null || user.photo instanceof
                            TLRPC.TL_userProfilePhotoEmpty)
                        && cachedBot.photo != null
                        && !(cachedBot.photo instanceof
                            TLRPC.TL_userProfilePhotoEmpty)) {
                    user.photo = cachedBot.photo;
                }
                if (!bot.has("is_verified")) {
                    user.verified = cachedBot.verified;
                }
            }
        } catch (Exception ignored) {}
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
        // Bot rows cached 60 s (incl. negative answers): loadProfiles
        // calls this for every sender batch, bot or not.
        long nowMs = System.currentTimeMillis();
        boolean allFresh = true;
        for (String id : ids) {
            Long at = id == null ? null : botRowCacheAt[currentAccount()].get(id);
            if (at == null || nowMs - at > 60_000L) { allFresh = false; break; }
        }
        if (allFresh) {
            ensureSelfProfile(() -> {
                for (String id : ids) {
                    JSONObject bot = botRowCache[currentAccount()].get(id);
                    if (bot != null) result.add(botUser(bot));
                }
                callback.onUsers(result);
            });
            return;
        }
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
                        java.util.Set<String> found = new HashSet<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject bot = rows.optJSONObject(i);
                            if (bot != null) {
                                result.add(botUser(bot));
                                botRowCache[currentAccount()].put(bot.optString("id"), bot);
                                found.add(bot.optString("id"));
                            }
                        }
                        long at = System.currentTimeMillis();
                        for (String id : ids) {
                            botRowCacheAt[currentAccount()].put(id, at);
                            if (!found.contains(id)) botRowCache[currentAccount()].remove(id);
                        }
                        callback.onUsers(result);
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onUsers(result);
                    }
                }));
    }

    /** A peer photo changed server-side: drop the 5-minute avatar
     *  path cache (incl. negative answers) and the 60-second bot row
     *  cache, or the new photo stays a letter avatar until expiry. */
    static void invalidateAvatarCache(String uuid) {
        if (uuid == null || uuid.isEmpty()) return;
        avatarPathCache[currentAccount()].remove("user:" + uuid);
        avatarPathCacheAt[currentAccount()].remove("user:" + uuid);
        avatarPathCache[currentAccount()].remove("chat:" + uuid);
        avatarPathCacheAt[currentAccount()].remove("chat:" + uuid);
        botRowCache[currentAccount()].remove(uuid);
        botRowCacheAt[currentAccount()].remove(uuid);
    }

    /** Push a fresh bot row into the original UI (profile/chat list). */
    static void pushBotRow(JSONObject bot) {
        if (bot == null) return;
        invalidateAvatarCache(bot.optString("id", null));
        botRowCache[currentAccount()].put(bot.optString("id"), bot);
        botRowCacheAt[currentAccount()].put(bot.optString("id"),
                System.currentTimeMillis());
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
        if (username == null || username.trim().isEmpty()) {
            callback.onResult(false, "USERNAME_INVALID");
            return;
        }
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


    // ---------- profile identity merge (v58) ----------
    // A partial row (realtime record without _role/count, RPC summary,
    // search result, edit response with participants=0, placeholder for
    // a failed read) must never blank identity we already know: the
    // original cache replaces objects wholesale and persists them, so
    // one partial object poisoned title/photo/count/type in the chat
    // list, header, profile and edit screens until a full reload.
    // Absent/empty = unknown, inherit cached; explicit server values
    // (including a real photo/username removal, JSON null in a full
    // row) always win. Server title/name can never be blank (v58
    // guard), so an empty title/name is always "unknown", never a
    // removal.
    static TLRPC.Chat cachedChat(long id) {
        try {
            return MessagesController.getInstance(
                    currentAccount()).getChat(id);
        } catch (Exception ignored) { return null; }
    }

    static TLRPC.User cachedUser(long id) {
        try {
            return MessagesController.getInstance(
                    currentAccount()).getUser(id);
        } catch (Exception ignored) { return null; }
    }

    private static boolean emptyPhoto(TLRPC.ChatPhoto photo) {
        return photo == null
                || photo instanceof TLRPC.TL_chatPhotoEmpty;
    }

    /** Last-line merge for any Chat object about to enter the
     *  original cache, whatever constructed it. */
    static void sanitizeChatIdentity(TLRPC.Chat chat) {
        if (chat == null || chat.id == 0) return;
        TLRPC.Chat cached = cachedChat(chat.id);
        if (cached == null || cached == chat) return;
        if ((chat.title == null || chat.title.isEmpty())
                && cached.title != null && !cached.title.isEmpty()) {
            chat.title = cached.title;
        }
        if (emptyPhoto(chat.photo) && !emptyPhoto(cached.photo)
                && chat.min) {
            chat.photo = cached.photo;
        }
        if (chat.participants_count == 0
                && cached.participants_count > 0) {
            chat.participants_count = cached.participants_count;
        }
        if ((chat.username == null || chat.username.isEmpty())
                && cached.username != null
                && !cached.username.isEmpty() && chat.min) {
            chat.username = cached.username;
            if (chat.usernames.isEmpty() && cached.usernames != null) {
                chat.usernames.addAll(cached.usernames);
            }
        }
    }

    static void sanitizeUserIdentity(TLRPC.User user) {
        if (user == null || user.id == 0) return;
        TLRPC.User cached = cachedUser(user.id);
        if (cached == null || cached == user) return;
        if ((user.first_name == null || user.first_name.isEmpty())
                && cached.first_name != null
                && !cached.first_name.isEmpty()) {
            user.first_name = cached.first_name;
            if ((user.last_name == null || user.last_name.isEmpty())
                    && cached.last_name != null) {
                user.last_name = cached.last_name;
            }
        }
        if (user.min) {
            if ((user.username == null || user.username.isEmpty())
                    && cached.username != null
                    && !cached.username.isEmpty()) {
                user.username = cached.username;
                if (user.usernames.isEmpty()
                        && cached.usernames != null) {
                    user.usernames.addAll(cached.usernames);
                }
            }
            if ((user.photo == null || user.photo instanceof
                    TLRPC.TL_userProfilePhotoEmpty)
                    && cached.photo != null && !(cached.photo instanceof
                    TLRPC.TL_userProfilePhotoEmpty)) {
                user.photo = cached.photo;
            }
        }
    }

    /** Scan the result containers original screens putChats/putUsers
     *  from, so no construction path bypasses the merge. */
    static void sanitizeIdentityResult(Object res) {
        try {
            java.util.List<TLRPC.Chat> chats = null;
            java.util.List<TLRPC.User> users = null;
            if (res instanceof TLRPC.TL_updates) {
                chats = ((TLRPC.TL_updates) res).chats;
                users = ((TLRPC.TL_updates) res).users;
            } else if (res instanceof TLRPC.TL_messages_dialogs) {
                chats = ((TLRPC.TL_messages_dialogs) res).chats;
                users = ((TLRPC.TL_messages_dialogs) res).users;
            } else if (res instanceof TLRPC.TL_messages_messages) {
                chats = ((TLRPC.TL_messages_messages) res).chats;
                users = ((TLRPC.TL_messages_messages) res).users;
            } else if (res instanceof TLRPC.TL_messages_chatFull) {
                chats = ((TLRPC.TL_messages_chatFull) res).chats;
                users = ((TLRPC.TL_messages_chatFull) res).users;
                TLRPC.ChatFull full =
                        ((TLRPC.TL_messages_chatFull) res).full_chat;
                if (full != null && full.participants_count == 0) {
                    TLRPC.Chat cached = cachedChat(full.id);
                    if (cached != null
                            && cached.participants_count > 0) {
                        full.participants_count =
                                cached.participants_count;
                    }
                }
            } else if (res instanceof TLRPC.TL_users_userFull) {
                users = ((TLRPC.TL_users_userFull) res).users;
                chats = ((TLRPC.TL_users_userFull) res).chats;
            } else if (res instanceof TLRPC.TL_contacts_found) {
                chats = ((TLRPC.TL_contacts_found) res).chats;
                users = ((TLRPC.TL_contacts_found) res).users;
            } else if (res instanceof TLRPC.TL_messages_chats) {
                chats = ((TLRPC.TL_messages_chats) res).chats;
            } else if (res instanceof TLRPC.TL_channels_channelParticipants) {
                users = ((TLRPC.TL_channels_channelParticipants) res).users;
                chats = ((TLRPC.TL_channels_channelParticipants) res).chats;
            } else if (res instanceof TLRPC.Chat) {
                sanitizeChatIdentity((TLRPC.Chat) res);
            } else if (res instanceof TLRPC.User) {
                sanitizeUserIdentity((TLRPC.User) res);
            }
            if (chats != null) {
                for (TLRPC.Chat chat : chats) sanitizeChatIdentity(chat);
            }
            if (users != null) {
                for (TLRPC.User user : users) sanitizeUserIdentity(user);
            }
        } catch (Exception ignored) {}
    }

    private static final java.util.Map<String, Long> identityHealAt[] = perAccountMaps();

    /** Heal a poisoned/partial cached identity from the authoritative
     *  server read (v58 flash_chats_identity), throttled per chat.
     *  Cached identity renders instantly; this corrects it live. */
    static void healChatIdentity(String chatUuid) {
        if (chatUuid == null || chatUuid.isEmpty()
                || client().getUserId() == null) return;
        long now = System.currentTimeMillis();
        Long last = identityHealAt[currentAccount()].get(chatUuid);
        if (last != null && now - last < 15000) return;
        identityHealAt[currentAccount()].put(chatUuid, now);
        ArrayList<String> ids = new ArrayList<>();
        ids.add(chatUuid);
        loadChatsIdentity(ids, chats -> {
            if (chats.isEmpty()) return;
            TLRPC.TL_updates updates = new TLRPC.TL_updates();
            updates.chats.addAll(chats);
            TLRPC.Chat chat = chats.get(0);
            if (chat instanceof TLRPC.TL_channel
                    || chat instanceof TLRPC.TL_community) {
                TL_update.TL_updateChannel update =
                        new TL_update.TL_updateChannel();
                update.channel_id = chat.id;
                updates.updates.add(update);
            } else {
                TL_update.TL_updateChat update =
                        new TL_update.TL_updateChat();
                update.chat_id = chat.id;
                updates.updates.add(update);
            }
            pushUpdates(updates);
        });
    }

    /** Identity rows via v58 RPC; handles both PostgREST shapes for
     *  setof jsonb. Empty result = not visible / pre-v58 server. */
    static void loadChatsIdentity(ArrayList<String> ids,
            ChatsCallback callback) {
        ArrayList<TLRPC.Chat> result = new ArrayList<>();
        if (ids == null || ids.isEmpty()) {
            callback.onChats(result);
            return;
        }
        try {
            JSONArray array = new JSONArray();
            for (String id : ids) array.put(id);
            client().rpc("flash_chats_identity",
                    new JSONObject().put("p_ids", array),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row == null) continue;
                                JSONObject inner = row.optJSONObject(
                                        "flash_chats_identity");
                                if (inner != null) row = inner;
                                if (row.optString("id", "").isEmpty()) {
                                    continue;
                                }
                                result.add(toChat(row,
                                        row.optInt(
                                                "_participants_count", 0)));
                            }
                            callback.onChats(result);
                        }
                        @Override public void onError(int code, String msg) {
                            callback.onChats(result);
                        }
                    });
        } catch (Exception e) {
            callback.onChats(result);
        }
    }

    static TLRPC.Chat toChat(JSONObject chat, int participants) {
        String chatUuidEarly = cleanText(chat.optString("id", null));
        String type = cleanText(chat.optString("type", null));
        boolean typeKnown = type != null;
        if (type == null && chatUuidEarly != null) {
            // Partial row without type: guessing "group" turned a
            // channel into a basic group in profile/edit (0 members,
            // Add Member, Group name) while description still loaded.
            type = chatTypeCache[currentAccount()].get(chatUuidEarly);
            TLRPC.Chat cachedEarly = cachedChat(longId(chatUuidEarly));
            if (type == null && cachedEarly instanceof TLRPC.TL_community) {
                type = "community";
            } else if (type == null
                    && cachedEarly instanceof TLRPC.TL_channel) {
                TLRPC.TL_channel ch = (TLRPC.TL_channel) cachedEarly;
                type = ch.broadcast ? "channel"
                        : ch.forum ? "forum" : "megagroup";
            }
            if (type == null) type = "group";
        }
        if (type == null) type = "group";
        FlashCommunities.noteRow(chat);
        TLRPC.Chat result;
        if ("community".equals(type)) {
            result = new TLRPC.TL_community();
        } else if ("channel".equals(type) || "megagroup".equals(type) || "forum".equals(type)
                || "monoforum".equals(type)) {
            TLRPC.TL_channel channel = new TLRPC.TL_channel();
            channel.broadcast = "channel".equals(type)
                    || "monoforum".equals(type);
            channel.megagroup = !"channel".equals(type)
                    && !"monoforum".equals(type);
            channel.forum = "forum".equals(type)
                    || "monoforum".equals(type);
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
            chatTypeCache[currentAccount()].put(chatId, type);
            if (chat.has("signatures")) {
                signaturesByChat[currentAccount()].put(chatId,
                        chat.optBoolean("signatures", false));
            }
        }
        // Server count wins: community dialog members are truncated to
        // self+admins, so members.size() understated the real count.
        result.participants_count = chat.has("_participants_count")
                ? chat.optInt("_participants_count", participants)
                : participants;
        result.verified = chat.optBoolean("is_verified", false);
        // Boost level badge (original Chat.level): server sends
        // _boost_level/_boosts with dialogs/full; never setting it
        // hid the boost sign everywhere despite real boosts.
        if (chat.has("_boost_level") || chat.has("boost_level")) {
            result.level = chat.optInt("_boost_level",
                    chat.optInt("boost_level", 0));
        } else {
            TLRPC.Chat cachedLevel = cachedChat(result.id);
            result.level = cachedLevel == null ? 0 : cachedLevel.level;
        }
        if (result.level > 0) result.flags |= 1024;
        if (chat.optBoolean("is_official", false)) {
            result.bot_verification_icon = officialIconId();
        }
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
        noteNoForwards(chat);
        result.slowmode_enabled = chat.optInt("slow_mode_seconds", 0) > 0;
        String username = cleanText(chat.optString("username", null));
        {
            JSONArray owned = chat.optJSONArray("usernames");
            if (owned == null) owned = chat.optJSONArray("premium_usernames");
            java.util.ArrayList<JSONObject> rows =
                    new java.util.ArrayList<>();
            if (owned != null) {
                java.util.HashSet<String> seen =
                        new java.util.HashSet<>();
                for (int i = 0; i < owned.length(); i++) {
                    JSONObject r = owned.optJSONObject(i);
                    if (r == null) continue;
                    if (!"owned".equals(r.optString("status", "owned"))) {
                        continue;
                    }
                    String name = cleanText(r.optString("username", null));
                    if (name == null || !seen.add(name.toLowerCase(
                            java.util.Locale.ROOT))) continue;
                    rows.add(r);
                }
                rows.sort((a, b) -> Integer.compare(
                        a.optInt("display_order", 0),
                        b.optInt("display_order", 0)));
            }
            for (JSONObject r : rows) {
                String name = cleanText(r.optString("username", null));
                if (name == null) continue;
                TLRPC.TL_username u = new TLRPC.TL_username();
                u.username = name;
                u.active = r.optBoolean("is_active",
                        r.optBoolean("active", true));
                u.editable = r.optBoolean("is_editable",
                        r.optBoolean("editable", false));
                result.usernames.add(u);
            }
            if (username != null) {
                boolean present = false;
                for (TLRPC.TL_username u : result.usernames) {
                    if (username.equalsIgnoreCase(u.username)) {
                        present = true;
                        break;
                    }
                }
                if (!present) {
                    TLRPC.TL_username active = new TLRPC.TL_username();
                    active.username = username;
                    active.active = true;
                    active.editable = true;
                    result.usernames.add(0, active);
                }
                result.username = username;
            } else {
                for (TLRPC.TL_username u : result.usernames) {
                    if (u.active) {
                        result.username = u.username;
                        break;
                    }
                }
            }
        }
        result.linked_community_id =
                FlashCommunities.linkedCommunityLong(chat);
        if (result instanceof TLRPC.TL_community) {
            result.collapsed_in_dialogs =
                    chat.optBoolean("_collapsed", false);
            // TL_community wire: FLAG_13 access_hash, FLAG_14
            // admin_rights, FLAG_18 default_banned_rights (set below
            // with the other rights), flags2 FLAG_20 collapsed.
            result.flags |= 1 << 13;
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
        // Direct Messages (monoforum): original PostSuggestions /
        // ChatEdit screens read these off the Chat object; never
        // setting them showed Off/0 and no inbox thread.
        result.broadcast_messages_allowed =
                chat.optBoolean("direct_messages_enabled", false);
        String monoId = cleanText(
                chat.optString("linked_monoforum_chat_id", null));
        if (monoId != null) {
            result.linked_monoforum_id = longId(monoId);
        }
        result.send_paid_messages_stars =
                chat.optLong("direct_messages_stars", 0);
        if ("monoforum".equals(type)) {
            result.monoforum = true;
            String parentId = cleanText(
                    chat.optString("monoforum_parent_chat_id", null));
            if (parentId != null) {
                result.linked_monoforum_id = longId(parentId);
            }
        }
        result.autotranslation =
                !chat.optBoolean("translations_disabled", false);
        // Tabs/sidebar are per-account (v45 chat_members); the chats
        // columns are only the legacy shared fallback.
        result.forum_tabs = chat.has("_my_forum_tabs")
                ? chat.optBoolean("_my_forum_tabs", false)
                : chat.optBoolean("forum_tabs", false);
        result.forum_sidebar = chat.has("_my_forum_sidebar")
                ? chat.optBoolean("_my_forum_sidebar", false)
                : chat.optBoolean("forum_sidebar", false);
        result.default_banned_rights =
                bannedRightsFromJson(chat.optJSONObject("permissions"));
        // Permission exception: my effective rights replace the group
        // default in my own client, so the original UI enables exactly
        // what the server allows (expansion included). Admins/owner
        // keep seeing the true group default for the Permissions
        // screen.
        if (!result.creator && !result.moderator
                && exceptionActive(chat.optJSONObject("_banned_rights"))) {
            result.default_banned_rights = result.banned_rights;
        }
        if (result instanceof TLRPC.TL_channel) {
            ((TLRPC.TL_channel) result).signatures =
                    chat.optBoolean("signatures", false);
            JSONObject perms = chat.optJSONObject("permissions");
            ((TLRPC.TL_channel) result).gigagroup = perms != null
                    && perms.optBoolean("gigagroup", false);
        }
        preserveCachedChatIdentity(result, chat, typeKnown);
        if (result.photo == null) result.photo = new TLRPC.TL_chatPhotoEmpty();
        if (!"direct".equals(type)
                && (result.title == null || result.title.isEmpty())) {
            // Poisoned cache + partial row: heal from server now,
            // cached screen keeps rendering meanwhile.
            healChatIdentity(chatId);
        }
        // Optional TL_chat/TL_channel fields serialize only with their
        // flag bits; without them the DB round-trip dropped username,
        // access_hash, admin/banned/default rights, participants_count,
        // usernames, color and emoji status (null rights/photo fields
        // then crashed original group/channel screens on re-entry).
        if (result instanceof TLRPC.TL_community) {
            // Only creator/left/min/collapsed/admin/default-banned are
            // on the TL_community wire; username/color/etc. do not exist
            // upstream for communities and must not be flagged.
            result.flags |= 1 << 13; // access_hash
            if (result.admin_rights != null) result.flags |= 1 << 14;
            if (result.default_banned_rights != null) {
                result.flags |= 1 << 18;
            }
        } else if (result instanceof TLRPC.TL_channel) {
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
            // TL_channel flags2 bit 13 = bot_verification_icon.
            if (result.bot_verification_icon != 0) result.flags2 |= 1 << 13;
            // TL_channel flags2 bit 20 = linked_community_id; without
            // it the DB round-trip dropped the community link and the
            // profile/sheet entry vanished on re-entry.
            if (result.linked_community_id != 0) result.flags2 |= 1 << 20;
            if (result.broadcast_messages_allowed) result.flags2 |= 1 << 16;
            if (result.send_paid_messages_stars > 0) result.flags2 |= 1 << 14;
        } else {
            if (result.admin_rights != null) result.flags |= 1 << 14;
            if (result.default_banned_rights != null) result.flags |= 1 << 18;
            // TL_chat has no banned_rights/access_hash/username fields
            // on the wire; migrated_to stays null with flag 6 clear.
        }
        return result;
    }


    private static void preserveCachedChatIdentity(TLRPC.Chat result,
            JSONObject chat, boolean typeKnown) {
        try {
            TLRPC.Chat cached = cachedChat(result.id);
            if (cached == null || cached == result) return;
            String type = cleanText(chat.optString("type", null));
            if ((result.title == null || result.title.isEmpty())
                    && cached.title != null && !cached.title.isEmpty()
                    && !"direct".equals(type)) {
                result.title = cached.title;
            }
            // Photo: absent key or empty string = unknown; explicit
            // JSON null in a full row = real removal, honoured.
            boolean avatarUnknown = !chat.has("avatar_url")
                    || "".equals(chat.optString("avatar_url", ""));
            if (emptyPhoto(result.photo) && !emptyPhoto(cached.photo)
                    && avatarUnknown) {
                result.photo = cached.photo;
            }
            JSONArray chatNames = chat.optJSONArray("usernames");
            if (chatNames == null) {
                chatNames = chat.optJSONArray("premium_usernames");
            }
            if ((chatNames == null || chatNames.length() == 0)
                    && cached.usernames != null
                    && cached.usernames.size() > result.usernames.size()) {
                result.usernames.clear();
                result.usernames.addAll(cached.usernames);
            }
            if (result.username == null && cached.username != null
                    && !cached.username.isEmpty()) {
                result.username = cached.username;
                result.has_link = true;
            }
            if (result.participants_count == 0
                    && cached.participants_count > 0) {
                result.participants_count = cached.participants_count;
            }
            if (!chat.has("is_verified")) result.verified = cached.verified;
            if (!chat.has("is_official")) {
                result.bot_verification_icon =
                        cached.bot_verification_icon;
            }
            if (!chat.has("is_scam")) result.scam = cached.scam;
            if (!chat.has("is_fake")) result.fake = cached.fake;
            boolean roleKnown = chat.has("_role") || chat.has("_my_role")
                    || chat.has("_is_admin");
            if (!roleKnown) {
                result.creator = result.creator || cached.creator;
                result.moderator = result.moderator || cached.moderator;
                if (cached.admin_rights != null
                        && (cached.creator || cached.moderator)) {
                    result.admin_rights = cached.admin_rights;
                }
            }
            if (!chat.has("_banned_rights")
                    && cached.banned_rights != null) {
                result.banned_rights = cached.banned_rights;
            }
            if (!chat.has("permissions")
                    && cached.default_banned_rights != null) {
                result.default_banned_rights =
                        cached.default_banned_rights;
            }
            if (!chat.has("_left")) result.left = cached.left;
            if (!chat.has("_in_news")) result.in_news = cached.in_news;
            if (!chat.has("join_to_send")) {
                result.join_to_send = cached.join_to_send;
            }
            if (!chat.has("join_request")) {
                result.join_request = cached.join_request;
            }
            if (!chat.has("noforwards")) {
                result.noforwards = cached.noforwards;
            }
            if (!chat.has("slow_mode_seconds")) {
                result.slowmode_enabled = cached.slowmode_enabled;
            }
            if (!chat.has("created_at") && cached.date != 0) {
                result.date = cached.date;
            }
            if (result.color == null && cached.color != null
                    && !chat.has("color_index")) {
                result.color = cached.color;
            }
            if (result.profile_color == null
                    && cached.profile_color != null
                    && !chat.has("profile_color_index")) {
                result.profile_color = cached.profile_color;
            }
            if (result.emoji_status == null
                    && cached.emoji_status != null
                    && !chat.has("emoji_status_document_id")) {
                result.emoji_status = cached.emoji_status;
            }
            if (result.linked_community_id == 0
                    && cached.linked_community_id != 0
                    && !chat.has("_linked_community_id")) {
                result.linked_community_id =
                        cached.linked_community_id;
            }
            if (!typeKnown) result.min = true;
        } catch (Exception ignored) {}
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
        rights.manage_linked_peers = all;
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
        rights.manage_linked_peers =
                json.optBoolean("manage_linked_peers", false);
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

    /** Active permission exception synced into banned_rights by the
     *  server (_exception/_until/_prev markers). Expired exceptions
     *  fall back to the pre-exception restrict set. */
    static boolean exceptionActive(JSONObject json) {
        if (json == null || !json.optBoolean("_exception", false)) {
            return false;
        }
        long until = json.optLong("_until", 0);
        return until == 0 || until > System.currentTimeMillis() / 1000;
    }

    static TLRPC.TL_chatBannedRights bannedRightsFromJson(JSONObject json) {
        TLRPC.TL_chatBannedRights rights = bannedRights(false);
        if (json == null) return rights;
        if (json.optBoolean("_exception", false)
                && !exceptionActive(json)) {
            json = json.optJSONObject("_prev");
            if (json == null) return rights;
        }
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
        rights.edit_rank = json.optBoolean("edit_rank", false);
        rights.send_reactions = json.optBoolean("send_reactions", false);
        rights.manage_linked_peers =
                json.optBoolean("manage_linked_peers", false);
        if (json.optBoolean("_exception", false)) {
            rights.until_date = (int) json.optLong("_until", 0);
        }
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
                .put("send_plain", rights.send_plain)
                .put("edit_rank", rights.edit_rank)
                .put("send_reactions", rights.send_reactions)
                .put("manage_linked_peers", rights.manage_linked_peers);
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
                || "forum".equals(type) || "community".equals(type)) {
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
        String v = iso.trim().replace(" ", "T");
        try {
            return java.time.OffsetDateTime.parse(v).toEpochSecond();
        } catch (Exception ignored) {}
        try {
            return Instant.parse(v).getEpochSecond();
        } catch (Exception ignored) {}
        // Offset without colon / hour-only offset (realtime payloads):
        // "+0000" / "+00" are not OffsetDateTime-parseable. The old
        // fallback returned NOW, stamping old messages with today's
        // date: Dec 22 section above Dec 21, times out of order.
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("([+-])(\\d{2})(\\d{2})?$").matcher(v);
            if (m.find()) {
                String fixed = v.substring(0, m.start()) + m.group(1)
                        + m.group(2) + ":"
                        + (m.group(3) == null ? "00" : m.group(3));
                return java.time.OffsetDateTime.parse(fixed)
                        .toEpochSecond();
            }
            return java.time.LocalDateTime.parse(v)
                    .toEpochSecond(java.time.ZoneOffset.UTC);
        } catch (Exception e) {
            FileLog.e("FlashBridge epochSeconds unparsable: " + iso);
            return 0;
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
                        .put("message_entities",
                                giftMedia.optJSONArray("message_entities"))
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
                        .put("preview_url",
                                giftMedia.optString("preview_url", ""))
                        .put("media_url",
                                giftMedia.optString("media_url", ""))
                        .put("preview_size",
                                giftMedia.optLong("preview_size", 0))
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
        // Topic create/edit service rows (v45): the create row IS the
        // topic (its seq is the TL topic id), the edit row carries the
        // original "renamed / closed / hid the topic" service line.
        // Without this they rendered as empty text bubbles and
        // TopicsController never learned the topic from realtime.
        JSONObject topicMedia = msg.optJSONObject("media");
        String topicMediaType = topicMedia == null ? ""
                : topicMedia.optString("type", "");
        // Auto-Delete timer service rows: original "set the
        // auto-delete timer" line, in history and realtime alike.
        // auto_setting_from is set when the period came from the
        // creator's Privacy & Security default on a new chat.
        if ("service".equals(msg.optString("kind", ""))
                && "set_messages_ttl".equals(topicMediaType)) {
            TLRPC.TL_messageService service = new TLRPC.TL_messageService();
            service.id = messageIdOf(msg);
            service.peer_id = peer;
            service.date = (int) epochSeconds(
                    msg.optString("created_at", null));
            service.message = "";
            String ttlSender = cleanText(
                    msg.optString("sender_id", null));
            if (ttlSender != null) {
                TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
                from.user_id = longId(ttlSender);
                service.from_id = from;
                service.flags |= 1 << 8;
                service.out = ttlSender.equals(client().getUserId());
            }
            TLRPC.TL_messageActionSetMessagesTTL action =
                    new TLRPC.TL_messageActionSetMessagesTTL();
            action.period = Math.max(0,
                    topicMedia.optInt("period", 0));
            String autoFrom = cleanText(
                    topicMedia.optString("auto_setting_from", null));
            if (autoFrom != null) {
                action.auto_setting_from = longId(autoFrom);
                action.flags |= 1;
            }
            service.action = action;
            return service;
        }
        // Disable Sharing service rows (v55): original toggle line and
        // SharingOffer request tile, in history and realtime alike.
        // Without this they rendered as empty text bubbles and the
        // original processUpdates never flipped UserFull my/peer flags.
        if ("service".equals(msg.optString("kind", ""))
                && ("noforwards_toggle".equals(topicMediaType)
                    || "noforwards_request".equals(topicMediaType))) {
            TLRPC.TL_messageService service = new TLRPC.TL_messageService();
            service.id = messageIdOf(msg);
            service.peer_id = peer;
            service.date = (int) epochSeconds(msg.optString("created_at", null));
            service.message = "";
            String nfSender = cleanText(msg.optString("sender_id", null));
            if (nfSender != null) {
                TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
                from.user_id = longId(nfSender);
                service.from_id = from;
                service.flags |= 1 << 8;
                service.out = nfSender.equals(client().getUserId());
            }
            boolean nfPrev = topicMedia.optBoolean("prev_value", false);
            boolean nfNew = topicMedia.optBoolean("new_value", false);
            if ("noforwards_request".equals(topicMediaType)) {
                TLRPC.TL_messageActionNoForwardsRequest action =
                        new TLRPC.TL_messageActionNoForwardsRequest();
                action.prev_value = nfPrev;
                action.new_value = nfNew;
                action.expired = topicMedia.optBoolean("expired", false);
                if (action.expired) action.flags |= 1;
                service.action = action;
            } else {
                TLRPC.TL_messageActionNoForwardsToggle action =
                        new TLRPC.TL_messageActionNoForwardsToggle();
                action.prev_value = nfPrev;
                action.new_value = nfNew;
                service.action = action;
            }
            return service;
        }
        if ("service".equals(msg.optString("kind", ""))
                && ("forum_topic_create".equals(topicMediaType)
                        || "forum_topic_edit".equals(topicMediaType))) {
            TLRPC.TL_messageService service = new TLRPC.TL_messageService();
            service.id = messageIdOf(msg);
            service.peer_id = peer;
            service.date = (int) epochSeconds(msg.optString("created_at", null));
            service.message = "";
            String topicSender = cleanText(msg.optString("sender_id", null));
            if (topicSender != null) {
                TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
                from.user_id = longId(topicSender);
                service.from_id = from;
                service.flags |= 1 << 8;
                service.out = topicSender.equals(client().getUserId());
            }
            long topicSeq = msg.optLong("topic_seq", 0);
            if ("forum_topic_create".equals(topicMediaType)) {
                TLRPC.TL_messageActionTopicCreate action =
                        new TLRPC.TL_messageActionTopicCreate();
                String title = cleanText(topicMedia.optString("title", null));
                action.title = title == null ? "" : title;
                action.icon_color = topicMedia.optInt("icon_color", 0);
                String emoji = cleanText(
                        topicMedia.optString("icon_emoji_id", null));
                if (emoji != null) {
                    try {
                        action.icon_emoji_id = Long.parseLong(emoji);
                        action.flags |= 1;
                    } catch (Exception ignored) {}
                }
                service.action = action;
            } else {
                TLRPC.TL_messageActionTopicEdit action =
                        new TLRPC.TL_messageActionTopicEdit();
                if (topicMedia.has("title")
                        && !topicMedia.isNull("title")) {
                    action.title = topicMedia.optString("title", "");
                    action.flags |= 1;
                }
                if (topicMedia.has("icon_emoji_id")) {
                    String emoji = cleanText(
                            topicMedia.optString("icon_emoji_id", null));
                    if (emoji != null) {
                        try {
                            action.icon_emoji_id = Long.parseLong(emoji);
                        } catch (Exception ignored) {}
                    }
                    action.flags |= 1 << 1;
                }
                if (topicMedia.has("closed")) {
                    action.closed = topicMedia.optBoolean("closed", false);
                    action.flags |= 1 << 2;
                }
                if (topicMedia.has("hidden")) {
                    action.hidden = topicMedia.optBoolean("hidden", false);
                    action.flags |= 1 << 3;
                }
                service.action = action;
                if (topicSeq > 1) {
                    TLRPC.TL_messageReplyHeader header =
                            new TLRPC.TL_messageReplyHeader();
                    header.forum_topic = true;
                    header.flags |= 1 << 3;
                    header.reply_to_msg_id = (int) topicSeq;
                    header.flags |= 1 << 4;
                    header.reply_to_peer_id = peer;
                    header.flags |= 1;
                    service.reply_to = header;
                    service.flags |= 1 << 3;
                }
            }
            return service;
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
                && Boolean.TRUE.equals(signaturesByChat[currentAccount()].get(chatUuid))
                && sender != null) {
            // Channel signatures on: footer is the author name, exactly
            // as the original channel post surface renders post_author.
            String author = cleanText(nameByUser[currentAccount()].get(sender));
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
        // Before/After: one row, media = before photo,
        // media.after_photo = after photo (order on the server).
        // The cell slider reads params; caption stays the user's.
        // Rendering is never gated: old pairs always show, the flag
        // only gates sending new ones from the attach menu.
        JSONObject baMedia = msg.optJSONObject("media");
        JSONObject afterPhoto = baMedia == null ? null
                : baMedia.optJSONObject("after_photo");
        if ((msg.optBoolean("before_after", false) || afterPhoto != null)
                && afterPhoto != null
                && cleanText(afterPhoto.optString("path", null)) != null) {
            try {
                if (message.params == null) {
                    message.params = new HashMap<>();
                }
                message.params.put("before_after", "1");
                message.params.put("before_after_after",
                        java.net.URLEncoder.encode(
                                afterPhoto.toString(), "UTF-8"));
                message.grouped_id = 0;
            } catch (Exception ignored) {}
        }
        message.out = sender != null && sender.equals(client().getUserId());
        // Original semantics: unread=true until the relevant read marker
        // passes this message (recipient for my messages = two ticks,
        // me for incoming). The old unread=false made every sent message
        // render read (two ticks) the moment it was stored, even with
        // the recipient last seen long ago. History/dialogs/realtime
        // overwrite this from the real server markers; the safe default
        // is "not read yet", never a false read claim.
        message.unread = true;
        // Voice/video-note played state (original played tick): unread
        // content until readMessageContents; history overwrites from
        // message_receipts.content_read_at.
        message.media_unread = "voice".equals(kind)
                || "video_note".equals(kind);
        message.views = (int) msg.optLong("views_count", 0);
        message.forwards = (int) msg.optLong("forwards_count", 0);
        message.silent = msg.optBoolean("silent", false);
        message.post = broadcast;
        // Channel posts always carry views+forwards (shared FLAG_10):
        // with views=0 the flag stayed clear, so the original eye/share
        // counters vanished from the cell and shifted its bottom row.
        // (This check used to run before post was assigned, so it never
        // fired for a zero-view post.)
        if (message.post) message.flags |= 1 << 10;
        String grouped = msg.optString("grouped_id", "");
        if (grouped != null && !grouped.isEmpty() && !"null".equals(grouped)) {
            try {
                message.grouped_id = Long.parseLong(grouped);
            } catch (Exception ignored) {
                // Older album sends stored a UUID grouped_id; the TL
                // field is a long, so parse failure ungrouped every
                // album bubble on the recipient/history. Hash it the
                // same way on every device instead.
                message.grouped_id = longId(grouped);
            }
        }
        String scheduledAt = cleanText(msg.optString("scheduled_at", null));
        if (scheduledAt != null) {
            long when = epochSeconds(scheduledAt);
            // 2147483646 is Telegram's send-when-online sentinel,
            // never a literal January 2038 date.
            if (when > System.currentTimeMillis() / 1000
                    && when < 2147483646L) {
                // Scheduled bubble date is the send time (original
                // scheduled view), not the creation time.
                message.date = (int) when;
            }
        }
        int ttl = msg.optInt("ttl_seconds", 0);
        if (ttl > 0) {
            message.ttl_period = ttl;
            message.expire_date = message.date + ttl;
        }
        // History auto-delete stamp from the server (send time +
        // the chat timer snapshot). The original bubble countdown
        // and local expiry read ttl_period/expire_date, so both
        // accounts show the same remaining time; the server purge
        // is still the enforcement, this is only the display.
        int historyTtl = msg.optInt("history_ttl_period", 0);
        String expireAt = cleanText(msg.optString("expire_at", null));
        if (historyTtl > 0 && expireAt != null) {
            long expire = epochSeconds(expireAt);
            if (expire > 0 && (message.expire_date == 0
                    || expire < message.expire_date)) {
                message.ttl_period = historyTtl;
                message.expire_date = (int) expire;
            }
        }
        JSONObject media = msg.optJSONObject("media");
        String mediaKind = media == null ? kind
                : cleanText(media.optString("kind", null));
        if (mediaKind == null) mediaKind = kind;
        // Heal mistyped rows at read time (history, realtime,
        // search, dialog top, pinned, shared media all funnel
        // here): a tgsticker/webp/webm sticker stored as
        // file/photo/custom_emoji and a gif stored as file/video
        // must type, preview and label as sticker/GIF everywhere,
        // on both accounts, without waiting for a data rewrite.
        if (media != null && cleanText(media.optString("path", null)) != null) {
            mediaKind = FlashFiles.effectiveKind(media, mediaKind);
            try { media.put("kind", mediaKind); }
            catch (Exception ignored) {}
            if (FlashFiles.isStickerKind(mediaKind)
                    || "gif".equals(mediaKind)) {
                // Stickers/GIFs are never album members in original;
                // a grouped_id made image/gif type as a plain file
                // and collapsed sticker bubbles into an album.
                message.grouped_id = 0;
            }
            if (FlashFiles.isStickerKind(mediaKind)) {
                // No caption on a sticker in original; stray text
                // turned the bubble into an ordinary captioned file.
                message.message = "";
            }
        }
        // Rich message (table/checklist-style blocks, headings, math):
        // the TL payload rides in media.rich (see richJson). Without
        // restoring it the row is empty text with no media: the bubble
        // collapsed to a sliver on re-entry and its reply quote lost
        // the Table summary (2026-12-22 screenshots).
        if (media != null && media.optJSONObject("rich") != null) {
            message.rich_message = richFromJson(
                    media.optJSONObject("rich"));
            if (message.rich_message != null) {
                // Original shape: rich body, empty plain message. The
                // server text column holds the flat text only for
                // dialog preview/search/quote fallback.
                message.message = "";
                // flags2 FLAG_13 is set by TL_message serialize
                // itself; flags FLAG_9 is HAS_MEDIA and must stay
                // clear (media is null for a rich body).
            } else if (message.message.isEmpty()) {
                // Unparseable rich payload: flat text beats a blank
                // collapsed bubble.
                String flat = cleanText(media.optJSONObject("rich")
                        .optString("flat", null));
                if (flat != null) message.message = flat;
            }
        }
        if ("giveaway".equals(mediaKind) && media != null) {
            TLRPC.TL_messageMediaGiveaway giveaway =
                    new TLRPC.TL_messageMediaGiveaway();
            giveaway.only_new_subscribers = media.optBoolean(
                    "only_new_subscribers", false);
            giveaway.winners_are_visible = media.optBoolean(
                    "winners_are_visible", true);
            JSONArray channels = media.optJSONArray("channels");
            if (channels != null) {
                for (int i = 0; i < channels.length(); i++) {
                    String channelUuid = cleanText(
                            channels.optString(i, null));
                    if (channelUuid != null) {
                        giveaway.channels.add(longId(channelUuid));
                    }
                }
            }
            if (giveaway.channels.isEmpty() && chatUuid != null) {
                giveaway.channels.add(longId(chatUuid));
            }
            giveaway.prize_description = cleanText(
                    media.optString("prize_description", null));
            giveaway.quantity = media.optInt("quantity", 0);
            giveaway.months = media.optInt("months", 0);
            giveaway.stars = 0;
            giveaway.until_date = media.optInt("until_date", 0);
            message.media = giveaway;
        } else if ("giveaway_results".equals(mediaKind)
                && media != null) {
            TLRPC.TL_messageMediaGiveawayResults results =
                    new TLRPC.TL_messageMediaGiveawayResults();
            results.only_new_subscribers = media.optBoolean(
                    "only_new_subscribers", false);
            results.refunded = media.optBoolean("refunded", false);
            String channelUuid = cleanText(
                    media.optString("channel_id", null));
            results.channel_id = channelUuid != null
                    ? longId(channelUuid)
                    : chatUuid != null ? longId(chatUuid) : 0;
            results.launch_msg_id = media.optInt("launch_msg_seq", 0);
            results.winners_count = media.optInt("winners_count", 0);
            results.unclaimed_count = media.optInt(
                    "unclaimed_count", 0);
            JSONArray winners = media.optJSONArray("winners");
            if (winners != null) {
                for (int i = 0; i < winners.length(); i++) {
                    String winnerUuid = cleanText(
                            winners.optString(i, null));
                    if (winnerUuid != null) {
                        results.winners.add(longId(winnerUuid));
                    }
                }
            }
            results.months = media.optInt("months", 0);
            results.stars = 0;
            results.prize_description = cleanText(
                    media.optString("prize_description", null));
            results.until_date = media.optInt("until_date", 0);
            message.media = results;
        } else if ("poll".equals(mediaKind) && media != null) {
            message.media = pollMedia(msg, media);
        } else if ("todo".equals(mediaKind) && media != null) {
            message.media = todoMedia(msg, media);
        } else if ("dice".equals(mediaKind) && media != null) {
            TLRPC.TL_messageMediaDice dice =
                    new TLRPC.TL_messageMediaDice();
            dice.emoticon = media.optString("emoticon", "\uD83C\uDFB2");
            dice.value = media.optInt("value", 1);
            message.media = dice;
        } else if ("story".equals(mediaKind) && media != null) {
            TLRPC.TL_messageMediaStory story =
                    new TLRPC.TL_messageMediaStory();
            String storyPeer = cleanText(media.optString("peer_id", null));
            story.peer = storyPeer != null
                    ? peerFor(cleanText(media.optString("peer_type", null)),
                            storyPeer,
                            cleanText(media.optString("peer_user", null)))
                    : peer;
            story.id = media.optInt("story_seq", 0);
            if (story.id == 0) {
                String storyUuid = cleanText(
                        media.optString("story_id", null));
                if (storyUuid != null) story.id = intId(storyUuid);
            }
            message.media = story;
        } else if ("game".equals(mediaKind) && media != null) {
            message.media = gameMedia(media);
        } else if ("invoice".equals(mediaKind) && media != null) {
            message.media = invoiceMedia(media);
        } else if (media != null
                && cleanText(media.optString("path", null)) != null) {
            if (!media.has("kind")) {
                try { media.put("kind", kind); } catch (Exception ignored) {}
            }
            message.media = FlashFiles.messageMedia(media, mediaKind);
            if (message.media != null && media.optBoolean("spoiler", false)) {
                message.media.spoiler = true;
            }
        } else if ("location".equals(mediaKind) && media != null) {
            message.media = geoMedia(msg, media);
        } else if ("contact".equals(mediaKind) && media != null) {
            TLRPC.TL_messageMediaContact contact = new TLRPC.TL_messageMediaContact();
            String phone = cleanText(media.optString("phone_number", null));
            String cFirst = cleanText(media.optString("first_name", null));
            String cLast = cleanText(media.optString("last_name", null));
            String vcard = cleanText(media.optString("vcard", null));
            // Privacy: a card naming an app user must not expose a
            // number that user's phone privacy hides from me (server
            // v48 also strips on insert; this covers old rows).
            String cardUser = cleanText(media.optString("user_id", null));
            boolean phoneVisible = cardUser == null
                    || cardUser.equals(client().getUserId())
                    || phoneByUser[currentAccount()].containsKey(cardUser);
            contact.phone_number = phone == null || !phoneVisible
                    ? "" : phone;
            if (!phoneVisible) vcard = null;
            contact.first_name = cFirst == null ? "" : cFirst;
            contact.last_name = cLast == null ? "" : cLast;
            contact.vcard = vcard == null ? "" : vcard;
            String contactUser = cleanText(media.optString("user_id", null));
            if (contactUser != null) contact.user_id = longId(contactUser);
            message.media = contact;
        }
        if (message.media == null && media != null
                && media.optJSONObject("webpage") != null) {
            // Link preview stored with the text message; rendered by
            // the original webpage bubble on every account.
            message.media = webPageMedia(media.optJSONObject("webpage"));
        }
        String viaBot = media == null ? null
                : cleanText(media.optString("via_bot_id", null));
        if (viaBot != null) {
            message.via_bot_id = longId(viaBot);
            message.flags |= 1 << 11;
        }
        if (media != null && media.optBoolean("invert_media", false)) {
            message.invert_media = true;
            message.flags |= 1 << 27;
        }
        if (media != null && media.optLong("effect", 0) != 0) {
            message.effect = media.optLong("effect", 0);
            message.flags2 |= 1 << 2;
        }
        String replyTo = cleanText(msg.optString("reply_to_id", null));
        String replyStory = cleanText(msg.optString("reply_to_story_id", null));
        // Forum topic threading (v45 topic_seq = root service seq,
        // 1 = General): original header shape is forum_topic with
        // reply_to_msg_id = topic id for a plain topic message, and
        // reply_to_top_id = topic id for a reply inside the topic.
        // Without it MessageObject.getTopicId filed every topic
        // message under General and topic history/unread never moved.
        long topicSeq = msg.optLong("topic_seq", 0);
        String threadRoot = cleanText(msg.optString("thread_root_id", null));
        if (topicSeq > 1 && threadRoot != null
                && topicSeq <= Integer.MAX_VALUE) {
            idMap().edit().putInt("m" + threadRoot, (int) topicSeq)
                    .putString("i" + topicSeq, threadRoot).apply();
        }
        JSONObject quote = media == null ? null
                : media.optJSONObject("quote");
        if (replyStory != null) {
            TLRPC.TL_messageReplyStoryHeader header =
                    new TLRPC.TL_messageReplyStoryHeader();
            header.story_id = intId(replyStory);
            header.peer = peer;
            message.reply_to = header;
        } else if (replyTo != null || topicSeq > 1 || quote != null) {
            // Quote-only header too: cross-chat quote and quote of a
            // since-deleted original have no same-chat reply_to_id,
            // but the original bubble still renders the quote block.
            TLRPC.TL_messageReplyHeader header = new TLRPC.TL_messageReplyHeader();
            int quoteMsgId = quote == null ? 0
                    : quote.optInt("reply_msg_id", 0);
            header.reply_to_msg_id = replyTo != null ? intId(replyTo)
                    : topicSeq > 1 ? (int) topicSeq : quoteMsgId;
            long quotePeerDialog = quote == null ? 0
                    : quote.optLong("reply_peer_dialog", 0);
            header.reply_to_peer_id = quotePeerDialog != 0
                    ? peerForDialogId(quotePeerDialog) : peer;
            // Inner optional fields need their own flag bits or the DB
            // round-trip drops them (reply target became 0/null).
            if (header.reply_to_msg_id != 0) header.flags |= 1 << 4;
            if (header.reply_to_peer_id != null) header.flags |= 1;
            if (topicSeq > 1 && topicSeq <= Integer.MAX_VALUE) {
                header.forum_topic = true;
                header.flags |= 1 << 3; // forum_topic
                if (replyTo != null) {
                    header.reply_to_top_id = (int) topicSeq;
                    header.flags |= 1 << 1; // reply_to_top_id
                }
            }
            if (quote != null) {
                String quoteText = cleanText(quote.optString("text", null));
                ArrayList<TL_iv.RichText> quoteRich =
                        quoteRichFromJson(quote);
                if (quoteRich != null && !quoteRich.isEmpty()) {
                    header.quote_rich = quoteRich;
                    header.quote = true;
                    header.flags |= 1 << 9;
                    header.flags |= 1 << 14;
                    // Flat fallback so every original surface that
                    // reads quote_text (search, notifications, older
                    // cells) shows the quoted table/checklist text.
                    if (quoteText == null) {
                        try {
                            quoteText = org.telegram.messenger.RichQuote
                                    .flatText(quoteRich, null);
                        } catch (Exception ignored) {}
                    }
                }
                if (quoteText != null && !quoteText.isEmpty()) {
                    header.quote_text = quoteText;
                    header.quote = true;
                    header.flags |= 1 << 6;
                    header.flags |= 1 << 9;
                    header.quote_offset = quote.optInt("offset", 0);
                    header.flags |= 1 << 10;
                    JSONArray quoteEntities =
                            quote.optJSONArray("entities");
                    if (quoteEntities != null) {
                        for (int i = 0; i < quoteEntities.length(); i++) {
                            TLRPC.MessageEntity parsed = parseEntity(
                                    quoteEntities.optJSONObject(i));
                            if (parsed != null && parsed.offset >= 0
                                    && parsed.length > 0
                                    && parsed.offset + parsed.length
                                            <= quoteText.length()) {
                                header.quote_entities.add(parsed);
                            }
                        }
                        if (!header.quote_entities.isEmpty()) {
                            header.flags |= 1 << 7;
                        }
                    }
                }
                int todoItem = quote.optInt("todo_item_id", 0);
                if (todoItem != 0) {
                    header.todo_item_id = todoItem;
                    header.flags |= 1 << 11;
                }
                String pollOption = cleanText(
                        quote.optString("poll_option", null));
                if (pollOption != null) {
                    try {
                        header.poll_option = android.util.Base64.decode(
                                pollOption, android.util.Base64.NO_WRAP);
                        header.flags |= 1 << 12;
                    } catch (Exception ignored) {}
                }
            }
            message.reply_to = header;
        }
        JSONObject forward = media == null ? null
                : media.optJSONObject("forward");
        if (forward != null) {
            message.fwd_from = forwardHeader(forward, peer);
            if (message.fwd_from != null) message.flags |= 1 << 2;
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
        completeMentionUrlEntities(message);
        if (media != null) {
            message.reply_markup = parseReplyMarkup(
                    media.optJSONObject("reply_markup"));
        }
        if (message.reply_markup != null) message.flags |= 1 << 6;
        if (message.from_id != null) message.flags |= 1 << 8;
        // from_rank is flags2 FLAG_12 on the wire; without the bit the
        // exact member label was dropped by the local DB round-trip.
        if (message.from_rank != null) message.flags2 |= 1 << 12;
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
        // Real pin state only (v54 history/search rows carry it):
        // FLAG_24 is the original pinned bit; never set it for rows
        // the server did not mark pinned.
        // Original per-message restriction flag (FLAG_26): every
        // original surface checks it beside isPeerNoForwards, and it is
        // the only signal in global search / downloads / shared media
        // for a peer whose UserFull was never loaded.
        message.noforwards = msg.optBoolean("_noforwards", false)
                || isNoForwardsChat(chatUuid);
        if (message.noforwards) message.flags |= 1 << 26;
        message.pinned = msg.optBoolean("is_pinned_msg", false)
                || msg.optBoolean("_pinned", false);
        if (message.pinned) message.flags |= 1 << 24;
        // Legacy empty row (rich body dropped by an older build, text
        // and media both empty): an empty original bubble measures
        // ~0 height, overlapping the date chip and the next bubble.
        // One invisible NBSP restores normal bubble geometry; the
        // row itself is untouched server-side.
        if ("text".equals(kind) && message.message.isEmpty()
                && message.media == null && message.rich_message == null
                && message.fwd_from == null) {
            message.message = "\u00A0";
        }
        return message;
    }

    /**
     * Original server parses plain @username and internal-domain
     * links into mention/url entities. Heal rows stored without
     * them (and any offset drift) at read time: every chat type,
     * captions and forwards funnel through toMessage. Existing
     * formatting is preserved; nothing is added inside code/pre/
     * text-url/email/phone/custom-emoji ranges.
     */
    private static void completeMentionUrlEntities(
            TLRPC.TL_message message) {
        try {
            String text = message.message == null ? "" : message.message;
            if (text.isEmpty()) return;
            java.util.regex.Matcher mentions = java.util.regex.Pattern
                    .compile("(?<![A-Za-z0-9_@])@[A-Za-z][A-Za-z0-9_]{2,31}")
                    .matcher(text);
            while (mentions.find()) {
                int offset = mentions.start();
                int length = mentions.end() - mentions.start();
                if (entityOverlaps(message.entities, offset, length, true)) {
                    continue;
                }
                TLRPC.TL_messageEntityMention entity =
                        new TLRPC.TL_messageEntityMention();
                entity.offset = offset;
                entity.length = length;
                message.entities.add(entity);
            }
            java.util.regex.Matcher urls = java.util.regex.Pattern
                    .compile("(?i)(?:https?://)?(?:www\\.)?"
                            + "flash\\.deltadev\\.me/"
                            + "[A-Za-z0-9_+./?&=%#-]+")
                    .matcher(text);
            while (urls.find()) {
                int offset = urls.start();
                int end = urls.end();
                while (end > offset && ".,;:!?)".indexOf(
                        text.charAt(end - 1)) >= 0) {
                    end--;
                }
                int length = end - offset;
                if (length <= 0 || entityOverlaps(
                        message.entities, offset, length, false)) {
                    continue;
                }
                TLRPC.TL_messageEntityUrl entity =
                        new TLRPC.TL_messageEntityUrl();
                entity.offset = offset;
                entity.length = length;
                message.entities.add(entity);
            }
            message.entities.sort((a, b) -> Integer.compare(
                    a.offset, b.offset));
        } catch (Exception ignored) {}
    }

    private static boolean entityOverlaps(
            java.util.List<TLRPC.MessageEntity> entities,
            int offset, int length, boolean mention) {
        for (TLRPC.MessageEntity entity : entities) {
            if (entity.offset >= offset + length
                    || entity.offset + entity.length <= offset) {
                continue;
            }
            if (entity instanceof TLRPC.TL_messageEntityCode
                    || entity instanceof TLRPC.TL_messageEntityPre
                    || entity instanceof TLRPC.TL_messageEntityTextUrl
                    || entity instanceof TLRPC.TL_messageEntityCustomEmoji) {
                return true;
            }
            if (mention && (entity instanceof TLRPC.TL_messageEntityMention
                    || entity instanceof TLRPC.TL_messageEntityMentionName
                    || entity instanceof TLRPC.TL_messageEntityUrl
                    || entity instanceof TLRPC.TL_messageEntityEmail
                    || entity instanceof TLRPC.TL_messageEntityPhone)) {
                return true;
            }
            if (!mention && entity instanceof TLRPC.TL_messageEntityUrl) {
                return true;
            }
        }
        return false;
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
            case "pre": {
                TLRPC.TL_messageEntityPre pre =
                        new TLRPC.TL_messageEntityPre();
                pre.language = entity.optString("language", "");
                result = pre;
                break;
            }
            case "blockquote": {
                TLRPC.TL_messageEntityBlockquote quote =
                        new TLRPC.TL_messageEntityBlockquote();
                quote.collapsed = entity.optBoolean("collapsed", false);
                result = quote;
                break;
            }
            case "bank_card":
                result = new TLRPC.TL_messageEntityBankCard(); break;
            case "ton_address":
                result = new TLRPC.TL_messageEntityTonAddress(); break;
            case "formatted_date": {
                TLRPC.TL_messageEntityFormattedDate date =
                        new TLRPC.TL_messageEntityFormattedDate();
                date.date = entity.optInt("date", 0);
                date.relative = entity.optBoolean("relative", false);
                date.short_time = entity.optBoolean("short_time", false);
                date.long_time = entity.optBoolean("long_time", false);
                date.short_date = entity.optBoolean("short_date", false);
                date.long_date = entity.optBoolean("long_date", false);
                date.day_of_week = entity.optBoolean("day_of_week", false);
                result = date;
                break;
            }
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
                else if (entity instanceof TLRPC.TL_messageEntityPre) {
                    row.put("type", "pre").put("language",
                            entity.language == null ? "" : entity.language);
                } else if (entity instanceof TLRPC.TL_messageEntityBlockquote) {
                    row.put("type", "blockquote")
                       .put("collapsed", entity.collapsed);
                } else if (entity instanceof TLRPC.TL_messageEntityBankCard) {
                    row.put("type", "bank_card");
                } else if (entity instanceof TLRPC.TL_messageEntityTonAddress) {
                    row.put("type", "ton_address");
                } else if (entity
                        instanceof TLRPC.TL_messageEntityFormattedDate) {
                    TLRPC.TL_messageEntityFormattedDate date =
                            (TLRPC.TL_messageEntityFormattedDate) entity;
                    row.put("type", "formatted_date")
                       .put("date", date.date)
                       .put("relative", date.relative)
                       .put("short_time", date.short_time)
                       .put("long_time", date.long_time)
                       .put("short_date", date.short_date)
                       .put("long_date", date.long_date)
                       .put("day_of_week", date.day_of_week);
                }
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
        poll.question = textWithEntities(media.optString("question", ""),
                media.optJSONArray("question_entities"));
        poll.public_voters = !media.optBoolean("is_anonymous", true);
        poll.multiple_choice = media.optBoolean("allows_multiple", false);
        poll.quiz = media.optBoolean("is_quiz", false);
        boolean closed = media.optBoolean("is_closed", false);
        long closesAt = media.optLong("closes_at_epoch", 0);
        if (!closed && closesAt > 0
                && closesAt <= System.currentTimeMillis() / 1000) {
            closed = true;
        }
        poll.closed = closed;
        poll.open_answers = media.optBoolean("open_answers", false);
        poll.revoting_disabled = media.optBoolean("revoting_disabled", false);
        poll.shuffle_answers = media.optBoolean("shuffle_answers", false);
        poll.hide_results_until_close =
                media.optBoolean("hide_results_until_close", false);
        poll.subscribers_only = media.optBoolean("subscribers_only", false);
        String sender = cleanText(msg.optString("sender_id", null));
        poll.creator = sender != null
                && sender.equals(client().getUserId());
        if (closesAt > 0) {
            poll.close_date = (int) closesAt;
            poll.flags |= 1 << 5;
        }
        JSONArray options = media.optJSONArray("options");
        JSONArray optionEntities = media.optJSONArray("option_entities");
        JSONArray answerMedia = media.optJSONArray("answer_media");
        JSONArray votes = media.optJSONArray("votes");
        JSONArray correct = media.optJSONArray("correct_options");
        TLRPC.TL_pollResults results = new TLRPC.TL_pollResults();
        int total = 0;
        if (options != null) {
            for (int i = 0; i < options.length(); i++) {
                TLRPC.TL_pollAnswer answer = new TLRPC.TL_pollAnswer();
                answer.text = textWithEntities(options.optString(i, ""),
                        optionEntities == null ? null
                                : optionEntities.optJSONArray(i));
                answer.option = new byte[]{(byte) i};
                JSONObject attached = answerMedia == null ? null
                        : answerMedia.optJSONObject(i);
                if (attached != null && attached.length() > 0) {
                    answer.media = mediaFromJson(attached);
                    if (answer.media != null) answer.flags |= 1;
                }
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
                boolean isCorrect = media.optInt("correct_option", -1) == i;
                if (correct != null) {
                    for (int j = 0; j < correct.length(); j++) {
                        if (correct.optInt(j, -1) == i) isCorrect = true;
                    }
                }
                if (poll.quiz && isCorrect) voters.correct = true;
                total += voters.voters;
                results.results.add(voters);
            }
        }
        results.total_voters = total;
        String solution = media.optString("explanation", "");
        results.solution = solution == null || "null".equals(solution)
                ? "" : solution;
        JSONArray solutionEntities = media.optJSONArray("explanation_entities");
        if (solutionEntities != null) {
            for (int i = 0; i < solutionEntities.length(); i++) {
                TLRPC.MessageEntity parsed =
                        parseEntity(solutionEntities.optJSONObject(i));
                if (parsed != null) results.solution_entities.add(parsed);
            }
        }
        JSONObject solutionMedia = media.optJSONObject("solution_media");
        if (solutionMedia != null && solutionMedia.length() > 0) {
            results.solution_media = mediaFromJson(solutionMedia);
        }
        // TL_pollResults optional fields serialize only with flag bits.
        if (!results.results.isEmpty()) results.flags |= 1 << 1;
        results.flags |= 1 << 2; // total_voters
        if (!results.solution.isEmpty()
                || !results.solution_entities.isEmpty()) {
            results.flags |= 1 << 4;
        }
        if (results.solution_media != null) results.flags |= 1 << 5;
        result.poll = poll;
        result.results = results;
        JSONObject descriptionMedia = media.optJSONObject("attached_media");
        if (descriptionMedia != null && descriptionMedia.length() > 0) {
            result.attached_media = mediaFromJson(descriptionMedia);
            if (result.attached_media != null) result.flags |= 1;
        }
        return result;
    }

    /** Checklist (TL_messageMediaToDo) from the stored media snapshot:
     *  title/items with entities, others_can_append/complete and the
     *  completion list (item id + completed_by + date). */
    static TLRPC.TL_messageMediaToDo todoMedia(JSONObject msg,
                                               JSONObject media) {
        TLRPC.TL_messageMediaToDo result = new TLRPC.TL_messageMediaToDo();
        TLRPC.TodoList todo = new TLRPC.TodoList();
        todo.others_can_append = media.optBoolean("others_can_append", false);
        todo.others_can_complete =
                media.optBoolean("others_can_complete", false);
        todo.title = textWithEntities(media.optString("title", ""),
                media.optJSONArray("title_entities"));
        JSONArray items = media.optJSONArray("items");
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                TLRPC.TodoItem task = new TLRPC.TodoItem();
                task.id = item.optInt("id", i + 1);
                task.title = textWithEntities(item.optString("title", ""),
                        item.optJSONArray("entities"));
                todo.list.add(task);
            }
        }
        result.todo = todo;
        JSONArray completions = media.optJSONArray("completions");
        if (completions != null && completions.length() > 0) {
            for (int i = 0; i < completions.length(); i++) {
                JSONObject done = completions.optJSONObject(i);
                if (done == null) continue;
                TLRPC.TL_todoCompletion completion =
                        new TLRPC.TL_todoCompletion();
                completion.id = done.optInt("id", 0);
                TLRPC.TL_peerUser by = new TLRPC.TL_peerUser();
                by.user_id = longId(done.optString("completed_by", ""));
                completion.completed_by = by;
                completion.date = done.optInt("date", 0);
                result.completions.add(completion);
            }
            if (!result.completions.isEmpty()) result.flags |= 1;
        }
        return result;
    }

    /** Plain / live / venue location in the exact original shapes. */
    static TLRPC.MessageMedia geoMedia(JSONObject msg, JSONObject media) {
        TLRPC.TL_geoPoint point = new TLRPC.TL_geoPoint();
        point.lat = media.optDouble("lat", 0);
        point._long = media.optDouble("long", media.optDouble("lng", 0));
        point.access_hash = messageIdOf(msg);
        point.accuracy_radius = media.optInt("accuracy_radius", 0);
        String title = cleanText(media.optString("title", null));
        if (title != null) {
            TLRPC.TL_messageMediaVenue venue =
                    new TLRPC.TL_messageMediaVenue();
            venue.geo = point;
            venue.title = title;
            venue.address = media.optString("address", "");
            venue.provider = media.optString("provider", "");
            venue.venue_id = media.optString("venue_id", "");
            venue.venue_type = media.optString("venue_type", "");
            return venue;
        }
        int period = media.optInt("period", 0);
        long started = media.optLong("live_started_at", 0);
        boolean live = media.optBoolean("live", false) && period > 0
                && (started == 0 || started + period
                        > System.currentTimeMillis() / 1000);
        if (live || media.optBoolean("live", false)) {
            TLRPC.TL_messageMediaGeoLive geoLive =
                    new TLRPC.TL_messageMediaGeoLive();
            geoLive.geo = point;
            geoLive.period = live ? period : 0;
            geoLive.heading = media.optInt("heading", 0);
            if (geoLive.heading != 0) geoLive.flags |= 1;
            geoLive.proximity_notification_radius =
                    media.optInt("proximity_notification_radius", 0);
            if (geoLive.proximity_notification_radius != 0) {
                geoLive.flags |= 2;
            }
            return geoLive;
        }
        TLRPC.TL_messageMediaGeo geo = new TLRPC.TL_messageMediaGeo();
        geo.geo = point;
        return geo;
    }

    static TLRPC.MessageMedia gameMedia(JSONObject media) {
        TLRPC.TL_messageMediaGame result = new TLRPC.TL_messageMediaGame();
        TLRPC.TL_game game = new TLRPC.TL_game();
        game.id = longId(media.optString("game_id",
                media.optString("short_name", "game")));
        game.access_hash = game.id;
        game.short_name = media.optString("short_name", "");
        game.title = media.optString("title", "");
        game.description = media.optString("description", "");
        JSONObject photo = media.optJSONObject("photo_media");
        if (photo != null && cleanText(photo.optString("path", null)) != null) {
            game.photo = FlashFiles.photo(photo);
        }
        if (game.photo == null) {
            game.photo = new TLRPC.TL_photoEmpty();
        }
        JSONObject animation = media.optJSONObject("animation_media");
        if (animation != null
                && cleanText(animation.optString("path", null)) != null) {
            game.document = FlashFiles.document(animation);
            if (game.document != null) game.flags |= 1;
        }
        result.game = game;
        return result;
    }

    static TLRPC.MessageMedia invoiceMedia(JSONObject media) {
        TLRPC.TL_messageMediaInvoice result =
                new TLRPC.TL_messageMediaInvoice();
        result.title = media.optString("title", "");
        result.description = media.optString("description", "");
        result.currency = media.optString("currency", "XTR");
        result.total_amount = media.optLong("total_amount", 0);
        result.start_param = media.optString("start_param", "");
        JSONObject photo = media.optJSONObject("photo_media");
        String photoUrl = photo == null ? null
                : cleanText(photo.optString("external_url", null));
        if (photoUrl != null) {
            TLRPC.TL_webDocument webPhoto = new TLRPC.TL_webDocument();
            webPhoto.url = photoUrl;
            webPhoto.access_hash = longId(photoUrl);
            webPhoto.mime_type = photo.optString("mime", "image/jpeg");
            webPhoto.attributes = new java.util.ArrayList<>();
            result.webPhoto = webPhoto;
            result.flags |= 1;
        }
        return result;
    }

    static TLRPC.MessageMedia webPageMedia(JSONObject webpage) {
        if (webpage == null) return null;
        String url = cleanText(webpage.optString("url", null));
        if (url == null) return null;
        TLRPC.TL_messageMediaWebPage result =
                new TLRPC.TL_messageMediaWebPage();
        TLRPC.TL_webPage page = new TLRPC.TL_webPage();
        page.id = longId(url);
        page.url = url;
        page.display_url = webpage.optString("display_url", url);
        page.hash = 0;
        page.type = cleanText(webpage.optString("type", null));
        if (page.type != null) page.flags |= 1;
        page.site_name = cleanText(webpage.optString("site_name", null));
        if (page.site_name != null) page.flags |= 2;
        page.title = cleanText(webpage.optString("title", null));
        if (page.title != null) page.flags |= 4;
        page.description = cleanText(webpage.optString("description", null));
        if (page.description != null) page.flags |= 8;
        JSONObject photo = webpage.optJSONObject("photo_media");
        if (photo != null && cleanText(photo.optString("path", null)) != null) {
            page.photo = FlashFiles.photo(photo);
            if (page.photo != null) page.flags |= 16;
        }
        result.webpage = page;
        return result;
    }

    /** Stored media snapshot (poll attached/answer/solution media) back
     *  to the original MessageMedia shape. */
    static TLRPC.MessageMedia mediaFromJson(JSONObject media) {
        if (media == null) return null;
        String kind = cleanText(media.optString("kind", null));
        if ("location".equals(kind)) {
            JSONObject fake = new JSONObject();
            try { fake.put("id", ""); } catch (Exception ignored) {}
            return geoMedia(fake, media);
        }
        if ("webpage".equals(kind)) {
            return webPageMedia(media);
        }
        if (cleanText(media.optString("path", null)) != null) {
            TLRPC.MessageMedia result =
                    FlashFiles.messageMedia(media, kind == null ? "file" : kind);
            if (result != null && media.optBoolean("spoiler", false)) {
                result.spoiler = true;
            }
            return result;
        }
        String external = cleanText(media.optString("external_url", null));
        if (external != null) {
            JSONObject copy;
            try {
                copy = new JSONObject(media.toString());
                copy.put("bucket", "external").put("path", external);
            } catch (Exception e) {
                return null;
            }
            return FlashFiles.messageMedia(copy,
                    kind == null ? "gif" : kind);
        }
        return null;
    }

    static TLRPC.TL_messageFwdHeader forwardHeader(JSONObject forward,
                                                   TLRPC.Peer peer) {
        try {
            TLRPC.TL_messageFwdHeader header =
                    new TLRPC.TL_messageFwdHeader();
            String fromUser = cleanText(forward.optString("from_user", null));
            String fromChat = cleanText(forward.optString("from_chat", null));
            String fromName = cleanText(forward.optString("from_name", null));
            if (fromChat != null) {
                header.from_id = peerFor(
                        cleanText(forward.optString("from_chat_type", null)),
                        fromChat, null);
                header.flags |= 1;
            } else if (fromUser != null) {
                TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
                from.user_id = longId(fromUser);
                header.from_id = from;
                header.flags |= 1;
            } else if (fromName != null) {
                header.from_name = fromName;
                header.flags |= 1 << 5;
            } else {
                return null;
            }
            header.date = forward.optInt("date", 0);
            int channelPost = forward.optInt("channel_post", 0);
            if (channelPost != 0) {
                header.channel_post = channelPost;
                header.flags |= 1 << 2;
            }
            String postAuthor = cleanText(
                    forward.optString("post_author", null));
            if (postAuthor != null) {
                header.post_author = postAuthor;
                header.flags |= 1 << 3;
            }
            String savedPeer = cleanText(
                    forward.optString("saved_from_chat", null));
            int savedMsg = forward.optInt("saved_from_msg_id", 0);
            if (savedPeer != null && savedMsg != 0) {
                header.saved_from_peer = peerFor(
                        cleanText(forward.optString(
                                "saved_from_chat_type", null)),
                        savedPeer, null);
                header.saved_from_msg_id = savedMsg;
                header.flags |= 1 << 4;
            }
            return header;
        } catch (Exception e) {
            return null;
        }
    }

    /** messages.uploadMedia answer for every input type, including
     *  path-less poll/checklist/dice/location/contact/story/game. */
    static TLRPC.MessageMedia uploadedMedia(JSONObject media, String kind) {
        if (media == null) return null;
        JSONObject fake = new JSONObject();
        try { fake.put("id", ""); } catch (Exception ignored) {}
        if ("poll".equals(kind)) return pollMedia(fake, media);
        if ("todo".equals(kind)) return todoMedia(fake, media);
        if ("dice".equals(kind)) {
            TLRPC.TL_messageMediaDice dice =
                    new TLRPC.TL_messageMediaDice();
            dice.emoticon = media.optString("emoticon", "\uD83C\uDFB2");
            dice.value = media.optInt("value", 1);
            return dice;
        }
        if ("location".equals(kind)) return geoMedia(fake, media);
        if ("game".equals(kind)) return gameMedia(media);
        if ("invoice".equals(kind)) return invoiceMedia(media);
        if ("webpage".equals(kind)) {
            return webPageMedia(media.optJSONObject("webpage"));
        }
        TLRPC.MessageMedia result = mediaFromJson(media);
        if (result != null) return result;
        return FlashFiles.messageMedia(media, kind);
    }

    static TLRPC.TL_textWithEntities textWithEntities(String text) {
        return textWithEntities(text, null);
    }

    static TLRPC.TL_textWithEntities textWithEntities(String text,
                                                      JSONArray entities) {
        TLRPC.TL_textWithEntities result = new TLRPC.TL_textWithEntities();
        result.text = text == null ? "" : text;
        if (entities != null) {
            for (int i = 0; i < entities.length(); i++) {
                TLRPC.MessageEntity parsed =
                        parseEntity(entities.optJSONObject(i));
                if (parsed != null && parsed.offset >= 0
                        && parsed.length > 0
                        && parsed.offset + parsed.length
                                <= result.text.length()) {
                    result.entities.add(parsed);
                }
            }
        }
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

    private static final boolean[] dialogsLoadInFlight = new boolean[4];
    private static final boolean[] dialogsLoadPending = new boolean[4];
    private static final int[] dialogsLoadRetries = new int[4];
    private static final long[] lastUnsentCheckAt = new long[4];
    private static final long[] dialogsDebounceUntil = new long[4];
    private static final boolean[] dialogsDebounceArmed = new boolean[4];

    static void loadDialogs(TLRPC.TL_messages_getDialogs req, RequestDelegate cb) {
        if (cb == null && bootstrapLoaded[currentAccount()]
                && System.currentTimeMillis() < dialogsDebounceUntil[currentAccount()]) {
            // Debounce (speed round 2): nearly every realtime table
            // change used to fire a full get_dialogs_full (800
            // calls, 53.9 ms mean server-side, plus payload +
            // merge). The realtime update itself already painted;
            // the dialogs resync is secondary, so bursts collapse
            // into one trailing reload within 700 ms. Cold start /
            // bootstrap (bootstrapLoaded[currentAccount()] false) is never delayed,
            // and user-driven getDialogs (cb != null) neither.
            synchronized (FlashBridge.class) {
                if (dialogsDebounceArmed[currentAccount()]) return;
                dialogsDebounceArmed[currentAccount()] = true;
            }
            FlashGuard.delayed("dialogs-debounce", 700, () -> {
                dialogsDebounceArmed[currentAccount()] = false;
                loadDialogs(null);
            });
            return;
        }
        if (cb == null) {
            dialogsDebounceUntil[currentAccount()] = System.currentTimeMillis() + 700;
            // Internal resyncs (cold start, realtime, getState, create/
            // join/leave) used to fire concurrent get_dialogs_full RPCs
            // whose processLoadedDialogs merges raced each other on
            // reopen. Coalesce: one in flight, at most one queued rerun.
            synchronized (FlashBridge.class) {
                if (dialogsLoadInFlight[currentAccount()]) {
                    dialogsLoadPending[currentAccount()] = true;
                    return;
                }
                dialogsLoadInFlight[currentAccount()] = true;
            }
            // Watchdog: a callback that never lands must not block
            // every future resync for the life of the process.
            FlashGuard.delayed("dialogs-load-watchdog", 8_000, () -> {
                if (dialogsLoadInFlight[currentAccount()]) finishDialogsLoad();
            });
        }
        // Cold start: ONE flash_bootstrap call (dialogs + me/settings/
        // folders/flags/limits/freeze/balance + gifts home) instead of
        // the sequential startup chain; the cached chat list paints
        // first and this refreshes it in background. Later resyncs use
        // the lighter get_dialogs_full / seq-delta path.
        final boolean useBootstrap = !bootstrapLoaded[currentAccount()] && cb == null
                && client().isLoggedIn();
        if (useBootstrap) bootstrapLoaded[currentAccount()] = true;
        JSONObject rpcArgs = new JSONObject();
        if (useBootstrap) {
            try { rpcArgs.put("p_include_gifts", true); }
            catch (Exception ignored) {}
        }
        client().rpc(useBootstrap ? "flash_bootstrap" : "get_dialogs_full",
                rpcArgs,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        processDialogsRows(rows, req, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        onDialogsLoadError(cb);
                    }
                });
    }

    private static void onDialogsLoadError(RequestDelegate cb) {
        if (cb == null) {
            // Cached list stays on screen. Keep retrying with
            // capped backoff for as long as a session exists: the
            // old stop-after-3 left an empty/quarantined cache on
            // the skeleton forever when the first cold-start
            // attempts raced a dead/refreshing session or a
            // network blip. A definitively dead session stops
            // here; LaunchActivity routes to the original login.
            finishDialogsLoad();
            if (hasSession() && !sessionDead()) {
                dialogsLoadRetries[currentAccount()]++;
                long delay = Math.min(30_000L,
                        2_000L * dialogsLoadRetries[currentAccount()]);
                FlashGuard.delayed("dialogs-retry", delay,
                        () -> loadDialogs(null));
            }
        }
        err(cb, 500, "FLASH_ERROR");
    }

    /**
     * Dialogs payload processing shared by get_dialogs_full and the
     * one-call flash_bootstrap startup (v51-v53): identical merge
     * into the original processLoadedDialogs, so cached-first render
     * is replaced in place when the single bootstrap answer lands.
     */
    static void processDialogsRows(JSONArray rows,
            TLRPC.TL_messages_getDialogs req, RequestDelegate cb) {
                        if (cb == null) {
                            dialogsLoadRetries[currentAccount()] = 0;
                            finishDialogsLoad();
                            // Server dialogs landed: this start is
                            // healthy even if the user backgrounds
                            // before the 8 s stable timer, so heal
                            // evidence must not count it incomplete.
                            FlashStartupHeal.markStable();
                            // Session is provably alive again (cold
                            // start / after re-login): resend the
                            // original unsent queue instead of
                            // leaving clock/red messages stranded.
                            // Server dedups on p_client_msg_id, so
                            // a message that did land never doubles.
                            flushUnsentMessages();
                        }
                        try {
                            JSONArray dialogs = rows;
                            JSONObject boot = rows.length() == 1
                                    ? rows.optJSONObject(0) : null;
                            if (boot != null && boot.has("dialogs")) {
                                bootstrapCaches[currentAccount()] = boot;
                                JSONObject gifts = boot.optJSONObject("gifts");
                                if (gifts != null) {
                                    giftsHomeCaches[currentAccount()] = gifts;
                                    // Warm gift artwork files too, not
                                    // just the JSON: profile grid /
                                    // catalog paint real artwork on
                                    // first open (2026-12-22 blank
                                    // gift cards).
                                    FlashEconomy.prefetchGiftArtwork(
                                            gifts.optJSONArray("catalog"),
                                            gifts.optJSONArray("owned"));
                                }
                                dialogs = boot.optJSONArray("dialogs");
                                if (dialogs == null) dialogs = new JSONArray();
                            } else if (rows.length() == 1 && rows.opt(0) instanceof JSONArray) {
                                dialogs = rows.optJSONArray(0);
                            } else if (rows.length() == 1 && rows.opt(0) instanceof String) {
                                dialogs = FlashSupabaseClient.stripNulls(
                                        new JSONArray((String) rows.opt(0)));
                            }
                            TLRPC.TL_messages_dialogs res = new TLRPC.TL_messages_dialogs();
                            String me = client().getUserId();
                            Map<Long, TLRPC.User> users = new HashMap<>();
                            ArrayList<String> botIds = new ArrayList<>();
                            Map<String, String> botCommunity =
                                    new HashMap<>();
                            Set<Long> seenCommunityChats = new HashSet<>();
                            Set<Long> seenDialogIds = new HashSet<>();
                            ArrayList<String> syncTopChats =
                                    new ArrayList<>();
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
                                // Recipient read marker (v43 members carry
                                // last_read_seq): the highest seq another
                                // member has read. This, never my own top
                                // message, is what two ticks mean.
                                long otherReadSeq = 0;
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
                                                if (member.has("forum_tabs")) {
                                                    chat.put("_my_forum_tabs",
                                                            member.optBoolean(
                                                                    "forum_tabs",
                                                                    false));
                                                    chat.put(
                                                            "_my_forum_sidebar",
                                                            member.optBoolean(
                                                                    "forum_sidebar",
                                                                    false));
                                                    chat.put(
                                                            "_my_view_forum_as_messages",
                                                            member.optBoolean(
                                                                    "view_forum_as_messages",
                                                                    false));
                                                }
                                            } catch (Exception ignored) {}
                                        } else if (memberId != null) {
                                            other = memberId;
                                            long memberReadSeq = member
                                                    .optLong("last_read_seq", 0);
                                            if (memberReadSeq > otherReadSeq) {
                                                otherReadSeq = memberReadSeq;
                                            }
                                            String memberReadId = cleanText(
                                                    member.optString(
                                                            "last_read_message_id",
                                                            null));
                                            if (memberReadId != null
                                                    && memberReadSeq > 0
                                                    && memberReadSeq
                                                            <= Integer.MAX_VALUE) {
                                                queueIdWrite("m" + memberReadId,
                                                        (int) memberReadSeq);
                                                queueIdWrite("i" + memberReadSeq,
                                                        memberReadId);
                                            }
                                        }
                                    }
                                }
                                if (membersComplete && chatUuid != null) {
                                    memberChatsLoaded[currentAccount()].add(chatUuid);
                                }
                                JSONObject linkedCommunity = entry
                                        .optJSONObject("linked_community");
                                if (linkedCommunity != null) {
                                    TLRPC.Chat communityChat = toChat(
                                            linkedCommunity,
                                            linkedCommunity.optInt(
                                                    "_participants_count",
                                                    0));
                                    if (seenCommunityChats.add(
                                            communityChat.id)) {
                                        res.chats.add(communityChat);
                                    }
                                }
                                String botId = cleanText(
                                        chat.optString("bot_id", null));
                                String botLinked = cleanText(entry.optString(
                                        "bot_linked_community_id", null));
                                if (botId != null && botLinked != null) {
                                    botCommunity.put(botId, botLinked);
                                }
                                if ("direct".equals(type) && botId != null) {
                                    other = botId;
                                    if (!botIds.contains(botId)) botIds.add(botId);
                                }
                                TLRPC.Peer peer = peerFor(type, chat.optString("id"),
                                        other == null && "direct".equals(type) ? me : other);
                                cachePeer(chat.optString("id"), type, peer);
                                if ("direct".equals(type) && me != null
                                        && other != null
                                        && chatUuid != null) {
                                    directChatCache.put(
                                            me + ":" + other, chatUuid);
                                }
                                // A community is not a chat dialog
                                // upstream: TL_dialogCommunity is what
                                // the collapsed grouping, sheet entry
                                // and Show-as-one-chat toggle key on.
                                TLRPC.Dialog dialog;
                                if ("community".equals(type)) {
                                    TLRPC.TL_dialogCommunity communityDialog =
                                            new TLRPC.TL_dialogCommunity();
                                    communityDialog.community_id =
                                            longId(chatUuid);
                                    dialog = communityDialog;
                                } else {
                                    dialog = new TLRPC.TL_dialog();
                                }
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
                                dialog.unread_mentions_count = (int) entry
                                        .optLong("unread_mentions_count", 0);
                                dialog.unread_reactions_count = (int) entry
                                        .optLong("unread_reactions_count", 0);
                                dialog.unread_poll_votes_count = (int) entry
                                        .optLong("unread_poll_votes_count", 0);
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
                                    queueIdWrite("m" + lastReadId,
                                            (int) lastReadSeq);
                                    queueIdWrite("i" + lastReadSeq,
                                            lastReadId);
                                    dialog.read_inbox_max_id =
                                            (int) lastReadSeq;
                                } else if (lastReadId != null) {
                                    dialog.read_inbox_max_id = intId(lastReadId);
                                }
                                // Server marker is authoritative: a
                                // cached marker must never raise it
                                // (one false marker poisoned ticks for
                                // the whole session via Math.max).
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
                                // read_outbox_max_id: v43 server aggregate
                                // (other members' last-read seq; bot chats
                                // derive it from the bot's reply), else
                                // the members' markers above, else the
                                // last realtime/history marker seen for
                                // this chat. NEVER my own top message:
                                // that faked two ticks in the chat list
                                // and, via the monotonic local maps, in
                                // the open chat too, with the recipient
                                // last seen long ago.
                                long serverOutboxSeq = entry.optLong(
                                        "read_outbox_seq", 0);
                                long outboxSeq = Math.max(serverOutboxSeq,
                                        otherReadSeq);
                                // No cached-outbox Math.max: heal
                                // false two-tick state on every sync.
                                if (outboxSeq > 0
                                        && outboxSeq <= Integer.MAX_VALUE) {
                                    dialog.read_outbox_max_id =
                                            (int) outboxSeq;
                                }
                                JSONObject last = entry.optJSONObject("last_message");
                                String lastScheduled = last == null ? null
                                        : cleanText(last.optString(
                                                "scheduled_at", null));
                                if (lastScheduled != null
                                        && epochSeconds(lastScheduled)
                                                > System.currentTimeMillis()
                                                        / 1000) {
                                    // Future scheduled row must not be
                                    // the dialog preview/top for anyone
                                    // (v43 get_dialogs_full filters it
                                    // server-side too).
                                    last = null;
                                }
                                if (last != null) {
                                    TLRPC.Message top = toMessage(last, peer);
                                    dialog.top_message = top.id;
                                    dialog.last_message_date = top.date;
                                    boolean selfChat = "direct".equals(type)
                                            && botId == null && other == null;
                                    if (selfChat) {
                                        // Saved Messages: I am the reader.
                                        dialog.read_outbox_max_id = top.id;
                                    } else if (botId != null && !top.out
                                            && cleanText(last.optString(
                                                    "sender_bot_id", null))
                                                    != null) {
                                        // Bot replied after my message:
                                        // it read up to that reply.
                                        dialog.read_outbox_max_id = Math.max(
                                                dialog.read_outbox_max_id,
                                                top.id - 1);
                                    }
                                    if (top.out) {
                                        // Sending implies I have read up to
                                        // my own message (inbox only).
                                        dialog.read_inbox_max_id =
                                                Math.max(dialog.read_inbox_max_id,
                                                        top.id);
                                    }
                                    top.unread = top.out
                                            ? top.id > dialog.read_outbox_max_id
                                            : top.id > dialog.read_inbox_max_id;
                                    // Cursor at/past the top message =
                                    // nothing unread, whatever a stale
                                    // counter says (false badge after
                                    // reading + replying).
                                    if (dialog.read_inbox_max_id >= top.id) {
                                        dialog.unread_count = 0;
                                        dialog.unread_mentions_count = 0;
                                        dialog.unread_reactions_count = 0;
                                        dialog.unread_poll_votes_count = 0;
                                    }
                                    long pinnedMsg = entry.optLong(
                                            "pinned_msg_id", 0);
                                    if (chatUuid != null) {
                                        if (pinnedMsg > 0
                                                && pinnedMsg
                                                        <= Integer.MAX_VALUE) {
                                            pinnedMsgByChat[currentAccount()].put(chatUuid,
                                                    (int) pinnedMsg);
                                        } else if (entry.has("pinned_msg_id")) {
                                            pinnedMsgByChat[currentAccount()].remove(chatUuid);
                                        }
                                        Integer prevTop =
                                                topSeqByChat[currentAccount()].put(chatUuid,
                                                        top.id);
                                        if (syncTopChats.size() < 12) {
                                            syncTopChats.add(chatUuid);
                                        }
                                        // Top moved past what realtime
                                        // delivered: missed INSERT(s)
                                        // while disconnected. Fetch just
                                        // the seq delta for this chat so
                                        // the open chat/list merge them
                                        // instead of showing them only
                                        // after re-entry.
                                        String topUuid = cleanText(
                                                last.optString("id", null));
                                        if (prevTop != null
                                                && top.id > prevTop
                                                && topUuid != null
                                                && !seenMessageIds[currentAccount()].contains(
                                                        topUuid)) {
                                            deltaSyncChat(chatUuid, peer,
                                                    prevTop, top.id);
                                        }
                                    }
                                    if (chatUuid != null) {
                                        outboxSeqByChat[currentAccount()].put(chatUuid,
                                                dialog.read_outbox_max_id);
                                        inboxSeqByChat[currentAccount()].put(chatUuid,
                                                dialog.read_inbox_max_id);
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
                                            "community".equals(type) ? null
                                            : serviceCreateMessage(chat, type,
                                                    peer);
                                    if (service != null) {
                                        dialog.top_message = service.id;
                                        dialog.last_message_date =
                                                service.date;
                                        dialog.read_inbox_max_id =
                                                Math.max(
                                                        dialog.read_inbox_max_id,
                                                        service.id);
                                        service.unread = false;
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
                                if (peer instanceof TLRPC.TL_peerChannel
                                        && !"community".equals(type)) {
                                    // DialogObject.isChannel() is flags&1
                                    // (pts present); without it channel
                                    // dialogs were sorted/typed as basic
                                    // chats and channel difference never ran.
                                    dialog.flags |= 1;
                                    dialog.pts = Math.max(1, dialog.top_message);
                                    noteChannelPts(-dialog.id, dialog.pts);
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
                                for (TLRPC.User bot : bots) {
                                    String botUuid = uuidForLong(bot.id);
                                    String linked = botUuid == null ? null
                                            : botCommunity.get(botUuid);
                                    if (linked != null) {
                                        bot.linked_community_id =
                                                longId(linked);
                                        bot.flags2 |= 1 << 21;
                                    }
                                }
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
                                    if (req.offset_id > 0
                                            && req.offset_date > 0) {
                                        res.dialogs.removeIf(
                                                d -> d.last_message_date
                                                        > req.offset_date
                                                || (d.last_message_date
                                                        == req.offset_date
                                                    && d.top_message
                                                        >= req.offset_id));
                                    }
                                    // res.count = dialogs matching this
                                    // request BEFORE the page limit, so
                                    // the loader can tell a complete
                                    // page (count <= returned) from a
                                    // truncated one even when the page
                                    // is exactly req.limit long. Setting
                                    // it to the truncated size made an
                                    // exact-limit complete page look
                                    // like more pages exist (skeleton).
                                    res.count = res.dialogs.size();
                                    if (req.limit > 0
                                            && res.dialogs.size() > req.limit) {
                                        res.dialogs.subList(req.limit,
                                                res.dialogs.size()).clear();
                                    }
                                }
                                // Heal false local read state: the
                                // original dialogs_read_*_max maps only
                                // move forward, so a marker faked by an
                                // older build (or a regressed server
                                // marker) would keep showing two ticks
                                // forever. The server dialog values just
                                // built are the truth; overwrite the maps
                                // before the original loader max()es them.
                                healDialogReadMarkers(res);
                                prefetchSyncCaches(syncTopChats);
                                FlashCommunities.refresh(false);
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
                                                    currentAccount())
                                                    .setDialogsLoadOffset(
                                                            0, -1, 0, 0, 0, 0, 0);
                                            MessagesController controller =
                                                    MessagesController.getInstance(
                                                            currentAccount());
                                            controller.processLoadedDialogs(
                                                    res, null, null, 0, 0,
                                                    res.dialogs.size() + 1,
                                                    0, false, false, false);
                                            reconcileDialogsOwner(
                                                    controller, res);
                                            // Complete list, all folders:
                                            // archive has no next page
                                            // either (its skeleton row
                                            // otherwise never cleared
                                            // when 0 or >=20 archived).
                                            controller.putDialogsEndReached(1);
                                            NotificationCenter.getInstance(
                                                    currentAccount())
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

    /**
     * Multi-account heal: this slot's cached chat list must belong
     * to THIS slot's account. Single-session builds let a new login
     * inherit the previous account's dialogs in the same slot. On a
     * full server sync whose owner differs from the recorded owner
     * of the cached list, drop local dialogs the server does not
     * list for this account (secret chats excluded: they sync
     * separately). Messages stay on the server and in the right
     * account's own slot; nothing is deleted server-side.
     */
    private static void reconcileDialogsOwner(
            MessagesController controller,
            TLRPC.TL_messages_dialogs res) {
        try {
            String me = client().getUserId();
            if (me == null || res == null) return;
            String key = "dialogs_owner_" + currentAccount();
            String recorded = idMapString(key);
            if (me.equals(recorded)) return;
            java.util.HashSet<Long> serverIds = new java.util.HashSet<>();
            for (TLRPC.Dialog dialog : res.dialogs) {
                if (dialog != null) serverIds.add(dialog.id);
            }
            java.util.ArrayList<Long> stale = new java.util.ArrayList<>();
            for (int i = 0; i < controller.dialogs_dict.size(); i++) {
                long did = controller.dialogs_dict.keyAt(i);
                if (did == 0 || serverIds.contains(did)) continue;
                if (org.telegram.messenger.DialogObject
                        .isEncryptedDialog(did)) continue;
                if (did == org.telegram.messenger.DialogObject
                        .makeFolderDialogId(1)) continue;
                stale.add(did);
            }
            for (long did : stale) {
                controller.deleteDialog(did, 0);
            }
            if (!stale.isEmpty()) {
                FileLog.d("FlashBridge reconciled " + stale.size()
                        + " foreign dialogs out of account "
                        + currentAccount());
            }
            idMap().edit().putString(key, me).apply();
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
        }
    }

    private static void finishDialogsLoad() {
        boolean rerun;
        synchronized (FlashBridge.class) {
            dialogsLoadInFlight[currentAccount()] = false;
            rerun = dialogsLoadPending[currentAccount()];
            dialogsLoadPending[currentAccount()] = false;
        }
        if (rerun) loadDialogs(null);
    }

    /** Resolve an InputPeer to a Supabase chat UUID (creating direct chat). */
    interface ChatResolver {
        void onChat(String chatUuid, TLRPC.Peer peer);
        void onError();
        // Send paths override this to surface the real failure
        // (401 -> AUTH_KEY_UNREGISTERED, 429 -> FLOOD_WAIT) instead of
        // every resolve failure reading as PEER_ID_INVALID. Other
        // callers keep the old onError() behaviour unchanged.
        default void onError(int code, String msg) { onError(); }
    }

    // Send-path observability: HTTP code + truncated server body for
    // every resolve/send failure branch (previously only the generic
    // FLASH_ERROR branch logged, so the likeliest failures -- 401 and
    // PEER_ID_INVALID -- left no trace). Bodies are server error text,
    // never tokens; truncated to 300 chars.
    static void logSendError(String where, int code, String msg) {
        String m = msg == null ? "" : msg;
        if (m.length() > 300) m = m.substring(0, 300);
        FileLog.e("FlashBridge " + where + " failed http=" + code + " " + m);
    }

    static void errResolve(RequestDelegate cb, int code, String msg) {
        String m = msg == null ? "" : msg;
        if (code == 401 || m.contains("not authenticated")) {
            err(cb, 401, "AUTH_KEY_UNREGISTERED");
        } else if (code == 429) {
            err(cb, 420, "FLOOD_WAIT_60");
        } else {
            err(cb, 400, "PEER_ID_INVALID");
        }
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
                logSendError("resolveChat self (no session user)", 401,
                        "not authenticated");
                resolver.onError(401, "not authenticated");
                return;
            }
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = longId(me);
            String selfCached = directChatCache.get(me + ":" + me);
            if (selfCached != null) {
                cachePeer(selfCached, "direct", peer);
                resolver.onChat(selfCached, peer);
                return;
            }
            try {
                client().rpc("create_direct_chat", new JSONObject().put("p_other", me),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                String chatUuid = rows.length() > 0
                                        ? String.valueOf(rows.opt(0)).replace("\"", "") : null;
                                if (chatUuid == null || chatUuid.isEmpty()
                                        || "null".equals(chatUuid)) {
                                    logSendError("resolveChat self empty",
                                            500, "empty chat uuid");
                                    resolver.onError();
                                } else {
                                    longId(chatUuid);
                                    directChatCache.put(me + ":" + me,
                                            chatUuid);
                                    cachePeer(chatUuid, "direct", peer);
                                    resolver.onChat(chatUuid, peer);
                                }
                            }
                            @Override public void onError(int code, String msg) {
                                logSendError("resolveChat create_direct_chat"
                                        + " (self)", code, msg);
                                resolver.onError(code, msg);
                            }
                        });
            } catch (Exception e) {
                logSendError("resolveChat create_direct_chat (self)", -1,
                        String.valueOf(e.getMessage()));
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
                logSendError("resolveChat user (no uuid mapping)", 400,
                        "PEER_ID_INVALID user_id=" + input.user_id);
                resolver.onError();
                return;
            }
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = input.user_id;
            String directKey = me == null ? null : me + ":" + other;
            String directCached = directKey == null ? null
                    : directChatCache.get(directKey);
            if (directCached != null) {
                cachePeer(directCached, "direct", peer);
                resolver.onChat(directCached, peer);
                return;
            }
            String botUsername = botUsernameForLong(input.user_id);
            if (botUsername != null && !botUsername.isEmpty()) {
                openBotChat(botUsername, peer, directKey, resolver);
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
                                    logSendError("resolveChat direct empty",
                                            500, "empty chat uuid");
                                    resolver.onError();
                                } else {
                                    longId(chatUuid);
                                    if (directKey != null) {
                                        directChatCache.put(directKey,
                                                chatUuid);
                                    }
                                    cachePeer(chatUuid, "direct", peer);
                                    resolver.onChat(chatUuid, peer);
                                }
                            }
                            @Override public void onError(int code, String msg) {
                                logSendError("resolveChat create_direct_chat",
                                        code, msg);
                                if (code == 401 || code == 429
                                        || code == -1) {
                                    // Auth/rate/transport failure is not
                                    // "this peer is a bot": surface it
                                    // (retries already ran in the client)
                                    // instead of masking it behind the
                                    // bots lookup + PEER_ID_INVALID.
                                    resolver.onError(code, msg);
                                    return;
                                }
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
                                                if (name.isEmpty()) {
                                                    resolver.onError(code, msg);
                                                } else {
                                                    rememberBot(other, name);
                                                    openBotChat(name, peer,
                                                            directKey, resolver);
                                                }
                                            }
                                            @Override public void onError(int c, String m) {
                                                logSendError("resolveChat"
                                                        + " select bots", c, m);
                                                resolver.onError(c, m);
                                            }
                                        });
                            }
                        });
            } catch (Exception e) {
                logSendError("resolveChat create_direct_chat", -1,
                        String.valueOf(e.getMessage()));
                resolver.onError();
            }
        } else if (input.chat_id != 0) {
            String chatUuid = uuidForLong(input.chat_id);
            TLRPC.TL_peerChat peer = new TLRPC.TL_peerChat();
            peer.chat_id = input.chat_id;
            if (chatUuid == null) {
                logSendError("resolveChat group (no uuid mapping)", 400,
                        "PEER_ID_INVALID chat_id=" + input.chat_id);
                resolver.onError();
            } else resolveGroupPeer(chatUuid, peer, "group", resolver);
        } else if (input.channel_id != 0) {
            String chatUuid = uuidForLong(input.channel_id);
            TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
            peer.channel_id = input.channel_id;
            if (chatUuid == null) {
                logSendError("resolveChat channel (no uuid mapping)", 400,
                        "PEER_ID_INVALID channel_id=" + input.channel_id);
                resolver.onError();
            } else resolveGroupPeer(chatUuid, peer, "channel", resolver);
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
        String cached = chatTypeCache[currentAccount()].get(chatUuid);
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
                            signaturesByChat[currentAccount()].put(chatUuid,
                                    chat.optBoolean("signatures", false));
                        }
                        cachePeer(chatUuid,
                                type == null ? fallbackType : type, peer);
                        resolver.onChat(chatUuid, peer);
                    }
                    @Override public void onError(int code, String msg) {
                        logSendError("resolveGroupPeer select chats", code,
                                msg);
                        cachePeer(chatUuid, fallbackType, peer);
                        resolver.onChat(chatUuid, peer);
                    }
                });
    }

    private static void openBotChat(String botUsername, TLRPC.TL_peerUser peer,
                                    String directKey, ChatResolver resolver) {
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
                                logSendError("resolveChat bot empty", 500,
                                        "empty chat uuid");
                                resolver.onError();
                            } else {
                                longId(chatUuid);
                                if (directKey != null) {
                                    directChatCache.put(directKey, chatUuid);
                                }
                                cachePeer(chatUuid, "direct", peer);
                                resolver.onChat(chatUuid, peer);
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            logSendError("resolveChat bot_open_chat", code,
                                    msg);
                            resolver.onError(code, msg);
                        }
                    });
        } catch (Exception e) {
            logSendError("resolveChat bot_open_chat", -1,
                    String.valueOf(e.getMessage()));
            resolver.onError();
        }
    }

    /**
     * Original peerSettings phone flags from the server
     * (flash_peer_phone_settings): add_contact, share_contact and
     * need_contacts_exception. need_contacts_exception is what
     * makes the original ContactAddActivity show the "Share My
     * Phone Number" checkbox (dialog_bar_exception); share_contact
     * is the original chat top bar "Share my phone number" for a
     * saved contact who still cannot see my number. Both were
     * wrong/absent, so neither surface could ever appear.
     * Callback always runs (defaults on error: block only), with
     * the raw server object or null.
     */
    static void applyPeerPhoneSettings(TLRPC.TL_peerSettings settings,
            String otherId,
            java.util.function.Consumer<JSONObject> done) {
        if (settings != null) settings.block_contact = true;
        if (otherId == null || otherId.equals(client().getUserId())) {
            if (done != null) done.accept(null);
            return;
        }
        try {
            client().rpc("flash_peer_phone_settings",
                    new JSONObject().put("p_other", otherId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rpcObject(rows);
                            if (settings != null && row != null) {
                                boolean isContact = row.optBoolean(
                                        "is_contact", false);
                                settings.add_contact = row.optBoolean(
                                        "add_contact", !isContact);
                                settings.share_contact = row.optBoolean(
                                        "share_contact", false);
                                settings.need_contacts_exception =
                                        row.optBoolean(
                                        "need_contacts_exception", false);
                                settings.report_spam = !isContact;
                                settings.block_contact = true;
                            }
                            if (done != null) done.accept(row);
                        }
                        @Override public void onError(int code,
                                                      String msg) {
                            if (done != null) done.accept(null);
                        }
                    });
        } catch (Exception e) {
            if (done != null) done.accept(null);
        }
    }

    static void loadHistory(TLRPC.InputPeer input, int limit,
                            RequestDelegate cb) {
        loadHistory(input, limit, 0, 0, 0, 0, cb);
    }

    static void loadHistory(TLRPC.InputPeer input, int limit, int offsetId,
                            RequestDelegate cb) {
        loadHistory(input, limit, offsetId, 0, 0, 0, cb);
    }

    /**
     * History entry. Ordinary open / page-older is ONE
     * flash_chat_history request (messages + reactions + attachments +
     * receipts + pins + polls + members + profiles + markers + count,
     * v51 perf + v54 sync fields). The original screen paints
     * instantly from the local cache (prefetch keeps that cache
     * complete); this request is the server sync that merges
     * anything newer/edited/deleted into that paint, so it is
     * always a real fetch -- serving the in-memory prefetch page
     * here made the "sync" a no-op and edits/deletes/new rows
     * missed by realtime only appeared after re-entry. Jump windows (add_offset / min_id / max_id, used for
     * first-unread, pinned and search jumps) go through
     * flash_history_page, which counts the window in messages exactly
     * like the original server; ignoring add_offset returned only the
     * older half and messages vanished until re-entry.
     */
    static void loadHistory(TLRPC.InputPeer input, int limit, int offsetId,
                            int addOffset, int minId, int maxId,
                            RequestDelegate cb) {
        // Never-talked direct chat opens instantly (Naruto
        // 2026-12-25: no stuck loading on a new chat). When there
        // is no local dialog with messages and no cached direct
        // chat, answer the original empty history at once -- no
        // create_direct_chat + history round trips in front of the
        // first paint, and no empty server dialog minted just for
        // opening. A background state check (no-create) merges a
        // real history if one exists server-side (other device /
        // they wrote first before dialogs synced); first send
        // still creates the chat through resolveChat as before.
        if (offsetId == 0 && addOffset == 0 && minId == 0 && maxId == 0
                && input != null && input.user_id != 0
                && !(input instanceof TLRPC.TL_inputPeerSelf)) {
            String me = client().getUserId();
            String other = uuidForLong(input.user_id);
            TLRPC.User cached = cachedUser(input.user_id);
            String directKey = me == null || other == null ? null
                    : me + ":" + other;
            boolean knownChat = directKey != null
                    && directChatCache.containsKey(directKey);
            TLRPC.Dialog dialog = null;
            try {
                dialog = MessagesController.getInstance(
                        currentAccount()).dialogs_dict.get(input.user_id);
            } catch (Throwable ignored) {}
            boolean hasLocalHistory = dialog != null
                    && dialog.top_message > 0;
            if (other != null && !other.equals(me) && cached != null
                    && !cached.bot && !knownChat && !hasLocalHistory
                    && botUsernameForLong(input.user_id) == null) {
                TLRPC.TL_messages_messages empty =
                        new TLRPC.TL_messages_messages();
                empty.count = 0;
                empty.users.add(cached);
                TLRPC.User selfUser = me == null ? null
                        : cachedUser(longId(me));
                if (selfUser != null && selfUser.id != cached.id) {
                    empty.users.add(selfUser);
                }
                ok(cb, empty);
                backgroundDirectState(other, input.user_id, limit);
                return;
            }
        }
        resolveChat(input, new ChatResolver() {
            @Override public void onChat(String chatUuid,
                                         TLRPC.Peer peer) {
                if (addOffset == 0 && minId == 0 && maxId == 0) {
                    singleRequestHistory(chatUuid, peer, limit, offsetId,
                            cb);
                } else {
                    windowHistory(chatUuid, peer, limit, offsetId,
                            addOffset, minId, maxId, cb);
                }
            }
            @Override public void onError() {
                err(cb, 400, "PEER_ID_INVALID");
            }
        });
    }

    /** Background half of the instant new-chat open: ask the
     *  server (without creating anything) whether a direct chat
     *  with real messages exists; if so fetch its first page and
     *  merge it into the open chat as original new-message
     *  updates (dedup by message id in processUpdates). Empty or
     *  absent: nothing to do, the empty paint was correct. */
    private static void backgroundDirectState(String other, long peerLong,
                                              int limit) {
        try {
            client().rpc("flash_direct_chat_state",
                    new JSONObject().put("p_other", other),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject state = rpcObject(rows);
                            String chatUuid = state == null ? null
                                    : cleanText(state.optString(
                                            "chat_id", null));
                            long count = state == null ? 0
                                    : state.optLong("count", 0);
                            if (chatUuid == null || count <= 0) return;
                            String me = client().getUserId();
                            if (me != null) {
                                directChatCache.put(me + ":" + other,
                                        chatUuid);
                            }
                            TLRPC.TL_peerUser peer =
                                    new TLRPC.TL_peerUser();
                            peer.user_id = peerLong;
                            cachePeer(chatUuid, "direct", peer);
                            fetchHistoryPage(chatUuid, peer,
                                    limit <= 0 ? 50 : limit, 0,
                                    (response, error) -> {
                                if (!(response
                                        instanceof TLRPC.messages_Messages)) {
                                    return;
                                }
                                TLRPC.messages_Messages res =
                                        (TLRPC.messages_Messages) response;
                                if (res.messages.isEmpty()) return;
                                TLRPC.TL_updates updates =
                                        new TLRPC.TL_updates();
                                // Oldest first so the original
                                // loader appends in order.
                                for (int i = res.messages.size() - 1;
                                        i >= 0; i--) {
                                    TL_update.TL_updateNewMessage u =
                                            new TL_update
                                                    .TL_updateNewMessage();
                                    u.message = res.messages.get(i);
                                    updates.updates.add(u);
                                }
                                updates.users.addAll(res.users);
                                updates.chats.addAll(res.chats);
                                pushUpdates(updates);
                            });
                        }
                        @Override public void onError(int code,
                                                      String msg) {}
                    });
        } catch (Exception ignored) {}
    }

    private static JSONObject rpcObject(JSONArray rows) {
        if (rows == null || rows.length() == 0) return null;
        JSONObject obj = rows.optJSONObject(0);
        if (obj != null) return obj;
        String text = rows.optString(0, null);
        if (text == null || text.isEmpty()) return null;
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            return null;
        }
    }

    private static void singleRequestHistory(String chatUuid,
                                             TLRPC.Peer peer, int limit,
                                             int offsetId,
                                             RequestDelegate cb) {
        if (offsetId == 0) {
            // Ride an in-flight prefetch of this exact page instead
            // of queueing a duplicate RPC behind the prefetch wave.
            java.util.List<java.util.function.Consumer<JSONObject>>
                    waiters = historyFetchWaiters[currentAccount()]
                            .get(chatUuid);
            if (waiters != null) {
                java.util.concurrent.atomic.AtomicBoolean fired =
                        new java.util.concurrent.atomic.AtomicBoolean();
                java.util.function.Consumer<JSONObject> waiter =
                        result -> {
                            if (!fired.compareAndSet(false, true)) {
                                return;
                            }
                            JSONArray msgs = result == null ? null
                                    : result.optJSONArray("messages");
                            if (msgs != null
                                    && !(msgs.length() == 0
                                            && result.optLong(
                                                    "count", 0) > 0)) {
                                buildEmbeddedHistory(chatUuid, peer,
                                        result, cb);
                            } else {
                                fetchHistoryPage(chatUuid, peer, limit,
                                        offsetId, cb);
                            }
                        };
                synchronized (waiters) {
                    // Re-check under lock: prefetch may have drained
                    // between the get above and here.
                    if (historyFetchWaiters[currentAccount()]
                            .get(chatUuid) == waiters) {
                        waiters.add(waiter);
                        // Watchdog: a hung prefetch must not hang the
                        // open chat; fetch fresh after 12 s.
                        FlashGuard.delayed(
                                "history-waiter-" + chatUuid, 3_000,
                                () -> waiter.accept(null));
                        return;
                    }
                }
            }
        }
        fetchHistoryPage(chatUuid, peer, limit, offsetId, cb);
    }

    /** One real flash_chat_history fetch (open sync / page older).
     *  The cached paint is already on screen; this answer merges by
     *  message id in the original loader, so no duplicates, no
     *  reordering and no scroll jump. On failure the last good
     *  prefetched page answers instead of a truncated chat. */
    private static void fetchHistoryPage(String chatUuid,
                                         TLRPC.Peer peer, int limit,
                                         int offsetId,
                                         RequestDelegate cb) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_chat", chatUuid)
                    .put("p_limit", limit);
            if (offsetId > 0) args.put("p_before_seq", offsetId);
            client().rpc("flash_chat_history", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    JSONObject result = rpcObject(rows);
                    JSONArray pageMsgs = result == null ? null
                            : result.optJSONArray("messages");
                    if (result == null || pageMsgs == null
                            || (pageMsgs.length() == 0
                                && result.optLong("count", 0) > 0
                                && offsetId == 0)) {
                        // Never paint a blank chat from an empty page
                        // that claims a non-empty history.
                        windowHistory(chatUuid, peer, limit, offsetId,
                                0, 0, 0, cb);
                        return;
                    }
                    if (offsetId == 0) {
                        historyPrefetch[currentAccount()].put(chatUuid, result);
                        historyPrefetchAt[currentAccount()].put(chatUuid,
                                System.currentTimeMillis());
                    }
                    buildEmbeddedHistory(chatUuid, peer, result, cb);
                }
                @Override public void onError(int code, String msg) {
                    if (offsetId == 0 && buildCachedHistory(chatUuid, peer, cb)) {
                        return;
                    }
                    windowHistory(chatUuid, peer, limit, offsetId,
                            0, 0, 0, cb);
                }
            });
        } catch (Exception e) {
            if (offsetId == 0 && buildCachedHistory(chatUuid, peer, cb)) {
                return;
            }
            windowHistory(chatUuid, peer, limit, offsetId, 0, 0, 0, cb);
        }
    }

    /** Serve the last good history page when the server request fails
     *  (dead session/offline) instead of painting a truncated chat. */
    private static boolean buildCachedHistory(String chatUuid,
                                              TLRPC.Peer peer,
                                              RequestDelegate cb) {
        JSONObject cached = historyPrefetch[currentAccount()].get(chatUuid);
        JSONArray msgs = cached == null ? null
                : cached.optJSONArray("messages");
        if (msgs == null || msgs.length() == 0) return false;
        buildEmbeddedHistory(chatUuid, peer, cached, cb);
        return true;
    }

    private static void windowHistory(String chatUuid, TLRPC.Peer peer,
                                      int limit, int offsetId,
                                      int addOffset, int minId, int maxId,
                                      RequestDelegate cb) {
        try {
            client().rpc("flash_history_page", new JSONObject()
                    .put("p_chat", chatUuid)
                    .put("p_offset_seq", offsetId)
                    .put("p_add_offset", addOffset)
                    .put("p_limit", limit)
                    .put("p_min_seq", minId)
                    .put("p_max_seq", maxId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    JSONObject result = rpcObject(rows);
                    JSONArray messages = result == null ? null
                            : result.optJSONArray("messages");
                    if (messages == null) {
                        legacyHistory(chatUuid, peer, limit, offsetId, cb);
                        return;
                    }
                    ensureMembers(chatUuid, () ->
                            buildHistoryResult(chatUuid, peer, messages,
                                    null, cb,
                                    (int) result.optLong("count", 0),
                                    (int) result.optLong(
                                            "read_inbox_seq", -1),
                                    (int) result.optLong(
                                            "read_outbox_seq", -1)));
                }
                @Override public void onError(int code, String msg) {
                    legacyHistory(chatUuid, peer, limit, offsetId, cb);
                }
            });
        } catch (Exception e) {
            legacyHistory(chatUuid, peer, limit, offsetId, cb);
        }
    }

    private static void legacyHistory(String chatUuid, TLRPC.Peer peer,
                                      int limit, int offsetId,
                                      RequestDelegate cb) {
        loadHistoryPage(chatUuid, peer, limit,
                offsetId > 0 ? (long) offsetId : 0, null, null, cb);
    }

    /** Build the original history answer from one flash_chat_history
     *  payload: no follow-up requests for members/profiles/reactions/
     *  polls/receipts/markers. Bot senders (not in profiles) and a
     *  chat object the controller does not know yet are the only
     *  possible extra loads, fired in parallel. */
    private static void buildEmbeddedHistory(String chatUuid,
                                             TLRPC.Peer peer,
                                             JSONObject result,
                                             RequestDelegate cb) {
        JSONArray rows = result.optJSONArray("messages");
        ArrayList<JSONObject> sorted = sortMessageRows(
                rows == null ? new JSONArray() : rows);
        JSONArray members = result.optJSONArray("members");
        if (members != null) registerMembers(chatUuid, members);
        boolean channelPeer = peer instanceof TLRPC.TL_peerChannel;
        int total = (int) result.optLong("count", 0);
        // Rows filtered locally (tombstoned delete racing this page)
        // must not stay in count: count > messages made the original
        // screen treat the page as a slice with more history and
        // keep loading after a delete, incl. empty-after-delete.
        int filteredOut = (rows == null ? 0 : rows.length())
                - sorted.size();
        if (filteredOut > 0 && total > 0) {
            total = Math.max(sorted.size(), total - filteredOut);
        }
        TLRPC.messages_Messages res = channelPeer
                ? new TLRPC.TL_messages_channelMessages()
                : total > sorted.size()
                        ? new TLRPC.TL_messages_messagesSlice()
                        : new TLRPC.TL_messages_messages();
        String me = client().getUserId();
        JSONArray profiles = result.optJSONArray("profiles");
        if (profiles != null) {
            for (int i = 0; i < profiles.length(); i++) {
                JSONObject profile = profiles.optJSONObject(i);
                if (profile != null) {
                    res.users.add(toUser(profile, me != null
                            && me.equals(profile.optString("id"))));
                }
            }
        }
        Set<String> botSenderIds = new HashSet<>();
        Set<String> senderIds = new HashSet<>();
        for (JSONObject msg : sorted) {
            String sender = cleanText(msg.optString("sender_id", null));
            String bot = cleanText(msg.optString("sender_bot_id", null));
            if (sender != null) senderIds.add(sender);
            if (bot != null) {
                senderIds.add(bot);
                botSenderIds.add(bot);
            }
            res.messages.add(toMessage(msg, peer));
        }
        if (peer instanceof TLRPC.TL_peerUser) {
            String peerUuid = uuidForLong(peer.user_id);
            if (peerUuid != null) senderIds.add(peerUuid);
            if (me != null) senderIds.add(me);
        }
        ensureUsers(res.users, new ArrayList<>(senderIds));
        res.count = total > 0 ? total : res.messages.size();
        if (channelPeer) {
            res.pts = res.messages.isEmpty() ? 0 : res.messages.get(0).id;
            if (peer instanceof TLRPC.TL_peerChannel) {
                noteChannelPts(peer.channel_id, res.pts);
            }
        }
        if (!res.messages.isEmpty()) {
            Integer prevTop = topSeqByChat[currentAccount()].get(chatUuid);
            int top = res.messages.get(0).id;
            topSeqByChat[currentAccount()].put(chatUuid,
                    prevTop == null ? top : Math.max(prevTop, top));
        }
        long pinnedMsg = result.optLong("pinned_msg_id", 0);
        if (pinnedMsg > 0 && pinnedMsg <= Integer.MAX_VALUE) {
            pinnedMsgByChat[currentAccount()].put(chatUuid, (int) pinnedMsg);
        } else if (result.has("pinned_msg_id")) {
            pinnedMsgByChat[currentAccount()].remove(chatUuid);
        }
        JSONArray reactions = result.optJSONArray("reactions");
        attachReactionsRows(reactions == null ? new JSONArray() : reactions,
                res);
        attachPollsEmbedded(sorted, res, result.optJSONArray("polls"));
        Runnable finish = () -> applyHistoryReadState(chatUuid, peer,
                sorted, res,
                (int) result.optLong("read_inbox_seq", -1),
                (int) result.optLong("read_outbox_seq", -1),
                result.optJSONArray("receipts"),
                () -> ok(cb, res));
        // Parallel extras only when actually missing locally.
        java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger(0);
        Runnable join = () -> {
            if (pending.decrementAndGet() <= 0) finish.run();
        };
        boolean needChat = (peer instanceof TLRPC.TL_peerChat
                || peer instanceof TLRPC.TL_peerChannel)
                && MessagesController.getInstance(
                        currentAccount())
                        .getChat(Math.abs(dialogIdOfPeer(peer))) == null;
        if (needChat) pending.incrementAndGet();
        if (!botSenderIds.isEmpty()) pending.incrementAndGet();
        if (pending.get() == 0) {
            finish.run();
            return;
        }
        if (needChat) {
            ArrayList<String> chatIds = new ArrayList<>();
            chatIds.add(chatUuid);
            loadChats(chatIds, chats -> {
                res.chats.addAll(chats);
                join.run();
            });
        }
        if (!botSenderIds.isEmpty()) {
            loadProfiles(new ArrayList<>(botSenderIds), users -> {
                for (TLRPC.User user : users) {
                    boolean present = false;
                    for (TLRPC.User existing : res.users) {
                        if (existing.id == user.id) {
                            present = true;
                            break;
                        }
                    }
                    if (!present) res.users.add(user);
                }
                join.run();
            });
        }
    }

    /** Warm top-dialog history + gifts caches after dialogs/bootstrap.
     *  Batches of 4 every 800 ms: firing all 40 at once saturated
     *  the shared 12-thread network pool, and a chat opened in
     *  that window queued its history sync behind background
     *  prefetches -- last message alone, rest "after a while".
     *  The most recent chats still warm first. */
    private static void prefetchSyncCaches(ArrayList<String> topChats) {
        if (topChats != null) {
            for (int i = 0; i < topChats.size(); i += 2) {
                ArrayList<String> batch = new ArrayList<>(
                        topChats.subList(i,
                                Math.min(i + 2, topChats.size())));
                if (i == 0) {
                    for (String chatUuid : batch) {
                        prefetchHistory(chatUuid);
                    }
                } else {
                    FlashGuard.delayed("history-prefetch-" + i,
                            (i / 2) * 500L, () -> {
                                for (String chatUuid : batch) {
                                    prefetchHistory(chatUuid);
                                }
                            });
                }
            }
        }
        if (giftsHomeCache() == null && client().isLoggedIn()) {
            try {
                client().rpc("flash_gifts_home", new JSONObject(),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject gifts = rpcObject(rows);
                        if (gifts != null) {
                            giftsHomeCaches[currentAccount()] = gifts;
                            FlashEconomy.prefetchGiftArtwork(
                                    gifts.optJSONArray("catalog"),
                                    gifts.optJSONArray("owned"));
                        }
                    }
                    @Override public void onError(int code, String msg) {}
                });
            } catch (Exception ignored) {}
        }
    }

    private static void prefetchHistory(String chatUuid) {
        if (chatUuid == null || !client().isLoggedIn()) return;
        if (historyFetchWaiters[currentAccount()].containsKey(chatUuid)) {
            return;
        }
        Long at = historyPrefetchAt[currentAccount()].get(chatUuid);
        if (at != null && System.currentTimeMillis() - at < 10_000) return;
        java.util.List<java.util.function.Consumer<JSONObject>> waiters =
                java.util.Collections.synchronizedList(
                        new ArrayList<>());
        if (historyFetchWaiters[currentAccount()]
                .putIfAbsent(chatUuid, waiters) != null) {
            return;
        }
        historyPrefetchAt[currentAccount()].put(chatUuid, System.currentTimeMillis());
        try {
            client().rpc("flash_chat_history", new JSONObject()
                    .put("p_chat", chatUuid).put("p_limit", 50),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    JSONObject result = rpcObject(rows);
                    boolean usable = result != null
                            && result.has("messages");
                    if (usable) {
                        historyPrefetch[currentAccount()].put(chatUuid, result);
                        historyPrefetchAt[currentAccount()].put(chatUuid,
                                System.currentTimeMillis());
                        storePrefetchedHistory(chatUuid, result);
                    } else {
                        historyPrefetchAt[currentAccount()]
                                .remove(chatUuid);
                    }
                    drainHistoryWaiters(chatUuid, waiters,
                            usable ? result : null);
                }
                @Override public void onError(int code, String msg) {
                    // Retryable: do not let the throttle stamp of a
                    // failed attempt block the next dialogs/open sync
                    // for 10 s, and release open-chat waiters to
                    // fetch fresh themselves.
                    historyPrefetchAt[currentAccount()].remove(chatUuid);
                    drainHistoryWaiters(chatUuid, waiters, null);
                }
            });
        } catch (Exception ignored) {
            historyPrefetchAt[currentAccount()].remove(chatUuid);
            drainHistoryWaiters(chatUuid, waiters, null);
        }
    }

    private static void drainHistoryWaiters(String chatUuid,
            java.util.List<java.util.function.Consumer<JSONObject>>
                    waiters,
            JSONObject result) {
        historyFetchWaiters[currentAccount()].remove(chatUuid, waiters);
        java.util.List<java.util.function.Consumer<JSONObject>> copy;
        synchronized (waiters) {
            copy = new ArrayList<>(waiters);
            waiters.clear();
        }
        for (java.util.function.Consumer<JSONObject> waiter : copy) {
            try {
                waiter.accept(result);
            } catch (Throwable e) {
                if (e instanceof VirtualMachineError) {
                    throw (VirtualMachineError) e;
                }
                FileLog.e(e);
            }
        }
    }

    /** Write a prefetched history page into the original local cache
     *  (MessagesStorage), not only the in-memory prefetch map. Chat
     *  open paints from that cache first: with only the dialogs top
     *  message stored there, the last message appeared alone and the
     *  rest of the history arrived after the server round trip.
     *  Storing the full page makes the first paint complete for
     *  private/group/channel/community/saved/bot chats alike, across
     *  process death and re-entry; the server sync on open then only
     *  merges anything newer (dedup by message id in the original
     *  loader, so no duplicates or scroll jumps). */
    private static void storePrefetchedHistory(String chatUuid,
                                              JSONObject result) {
        try {
            TLRPC.Peer peer = peerCache[currentAccount()].get(chatUuid);
            if (peer == null) return;
            long dialogId = dialogIdOfPeer(peer);
            if (dialogId == 0) return;
            final int account = currentAccount();
            buildEmbeddedHistory(chatUuid, peer, result,
                    (response, error) -> {
                        if (!(response
                                instanceof TLRPC.messages_Messages)) {
                            return;
                        }
                        TLRPC.messages_Messages res =
                                (TLRPC.messages_Messages) response;
                        if (res.messages.isEmpty()) return;
                        MessagesController controller =
                                MessagesController.getInstance(account);
                        controller.putUsers(res.users, false);
                        controller.putChats(res.chats, false);
                        MessagesStorage.getInstance(account).putMessages(
                                res, dialogId, 2, 0, false, 0, 0);
                    });
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
        }
    }

    /**
     * Seq-delta resync after reconnect: fetch only messages newer than
     * the highest seq seen, merge through the same dedup/tombstone
     * path as realtime, and refresh my read markers. Full dialogs
     * refetch only when there is no seq baseline, the gap is large, or
     * a delta row belongs to a chat this device does not know yet.
     */
    private static void deltaResync() {
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastDeltaResyncAt[currentAccount()] < 5_000) {
            return;
        }
        lastDeltaResyncAt[currentAccount()] = nowMs;
        FlashSecret.syncSoon(true);
        long after = globalMaxSeq[currentAccount()].get();
        if (after <= 0 || !client().isLoggedIn()) {
            loadDialogs(null);
            return;
        }
        client().select("messages",
                "seq=gt." + after + "&deleted_at=is.null"
                        + "&order=seq.asc&limit=200&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray rows) {
                boolean needDialogs = rows.length() >= 200;
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null) continue;
                    String chatUuid = cleanText(
                            row.optString("chat_id", null));
                    if (chatUuid == null
                            || peerCache[currentAccount()].get(chatUuid) == null) {
                        // Advance the seq cursor even when skipping:
                        // otherwise every resync refetches this same
                        // window forever and newer rows behind it
                        // (BotFather reply in a known chat) never
                        // arrive. Dialogs + its top-delta deliver
                        // this chat's rows once the peer exists;
                        // seenMessageIds is NOT marked here.
                        registerMessageRow(row);
                        needDialogs = true;
                        continue;
                    }
                    handleRealtimeChange("messages", "INSERT", row, null);
                }
                if (rows.length() >= 200) {
                    // Full window: more missed rows may sit behind
                    // it. Continue from the advanced cursor instead
                    // of stopping at 200 (loss after a long offline
                    // stretch); the throttle is bypassed by clearing
                    // the stamp, the delayed call re-stamps it.
                    lastDeltaResyncAt[currentAccount()] = 0;
                    FlashGuard.delayed("delta-resync-more", 600,
                            FlashBridge::deltaResync);
                }
                refreshMyReadMarkers();
                // Deletes/edits/other-party read markers missed while
                // offline have no seq>after row: always refresh the
                // dialog list (coalesced/debounced) so previews,
                // unread and outbox ticks heal after reconnect.
                loadDialogs(null);
            }
            @Override public void onError(int code, String msg) {
                loadDialogs(null);
            }
        });
    }

    private static void refreshMyReadMarkers() {
        String me = client().getUserId();
        if (me == null) return;
        client().select("chat_members",
                "user_id=eq." + me
                        + "&select=chat_id,last_read_seq,"
                        + "last_read_message_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray rows) {
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null) continue;
                    String chatUuid = cleanText(
                            row.optString("chat_id", null));
                    long seq = row.optLong("last_read_seq", 0);
                    TLRPC.Peer peer = chatUuid == null ? null
                            : peerCache[currentAccount()].get(chatUuid);
                    if (peer != null && seq > 0
                            && seq <= Integer.MAX_VALUE) {
                        pushReadMarkers(chatUuid, peer, (int) seq, 0);
                    }
                }
            }
            @Override public void onError(int code, String msg) {}
        });
    }

    /** Fetch and merge just the missed seq range of one chat. */
    private static void deltaSyncChat(String chatUuid, TLRPC.Peer peer,
                                      int afterSeq, int topSeq) {
        client().select("messages",
                "chat_id=eq." + chatUuid + "&seq=gt." + afterSeq
                        + "&seq=lte." + topSeq + "&deleted_at=is.null"
                        + "&order=seq.asc&limit=100&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray rows) {
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row != null) {
                        handleRealtimeChange("messages", "INSERT",
                                row, null);
                    }
                }
            }
            @Override public void onError(int code, String msg) {}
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
                                    beforeSeq, beforeIso, excludeUuid, null,
                                    cb);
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
                                                limit, beforeSeq, beforeIso,
                                                excludeUuid, joined, cb);
                                    }
                                    @Override public void onError(
                                            int code, String msg) {
                                        loadHistoryPageFiltered(chatUuid, peer,
                                                limit, beforeSeq, beforeIso,
                                                excludeUuid, null, cb);
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        loadHistoryPageFiltered(chatUuid, peer, limit,
                                beforeSeq, beforeIso, excludeUuid, null, cb);
                    }
                });
    }

    private static void loadHistoryPageFiltered(String chatUuid,
                                                TLRPC.Peer peer, int limit,
                                                long beforeSeq,
                                                String beforeIso,
                                                String excludeUuid,
                                                String joinedIso,
                                                RequestDelegate cb) {
        FlashChatRepository repo = new FlashChatRepository(client());
        repo.loadHistory(chatUuid, beforeSeq, beforeIso, limit,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        // Prehistory hidden: a non-admin member only sees
                        // messages from when they joined (joinedIso was
                        // computed but never applied).
                        JSONArray visible = rows;
                        if (joinedIso != null) {
                            visible = new JSONArray();
                            long joinedAt = epochSeconds(joinedIso);
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row != null && epochSeconds(
                                        row.optString("created_at", null))
                                        >= joinedAt) {
                                    visible.put(row);
                                }
                            }
                        }
                        final JSONArray page = visible;
                        ensureMembers(chatUuid, () ->
                                buildHistoryResult(chatUuid, peer, page,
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
        buildHistoryResult(chatUuid, peer, rows, excludeUuid, cb,
                0, -1, -1);
    }

    private static void buildHistoryResult(String chatUuid, TLRPC.Peer peer,
                                           JSONArray rows,
                                           String excludeUuid,
                                           RequestDelegate cb,
                                           int totalCount, int inboxPreset,
                                           int outboxPreset) {
        ArrayList<JSONObject> sorted = sortMessageRows(rows);
        // Reply targets outside this page: register their seq ids so
        // reply headers point at the real message, not a hash fallback.
        Set<String> missingReplyIds = new HashSet<>();
        for (JSONObject msg : sorted) {
            String replyTo = cleanText(msg.optString("reply_to_id", null));
            if (replyTo != null && idMapInt("m" + replyTo, 0) == 0) {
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
                                    excludeUuid, cb, totalCount,
                                    inboxPreset, outboxPreset);
                        }
                        @Override public void onError(int code, String msg) {
                            finishHistoryResult(chatUuid, peer, sorted,
                                    excludeUuid, cb, totalCount,
                                    inboxPreset, outboxPreset);
                        }
                    });
            return;
        }
        finishHistoryResult(chatUuid, peer, sorted, excludeUuid, cb,
                totalCount, inboxPreset, outboxPreset);
    }

    private static void finishHistoryResult(String chatUuid, TLRPC.Peer peer,
                                            ArrayList<JSONObject> sorted,
                                            String excludeUuid,
                                            RequestDelegate cb,
                                            int totalCount, int inboxPreset,
                                            int outboxPreset) {
        // Channels/megagroups must answer TL_messages_channelMessages
        // (pts-bearing); a plain TL_messages_messages made the original
        // channel entry path skip dialog/pts setup. Non-channel pages
        // are a slice with the real total when more history exists.
        boolean channelPeer = peer instanceof TLRPC.TL_peerChannel;
        int pageSize = 0;
        for (JSONObject msg : sorted) {
            if (excludeUuid == null
                    || !excludeUuid.equals(msg.optString("id"))) pageSize++;
        }
        // Empty page (e.g. last message just deleted) must not claim
        // a slice total: original screen would load forever on a
        // history that no longer exists (2026-12-25 delete-stuck).
        int effectiveTotal = pageSize == 0 ? 0 : totalCount;
        TLRPC.messages_Messages res = channelPeer
                ? new TLRPC.TL_messages_channelMessages()
                : effectiveTotal > pageSize
                        ? new TLRPC.TL_messages_messagesSlice()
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
        if (peer instanceof TLRPC.TL_peerUser) {
            String peerUuid = uuidForLong(peer.user_id);
            if (peerUuid != null) senderIds.add(peerUuid);
            String me = client().getUserId();
            if (me != null) senderIds.add(me);
        }
        // Profiles and chat object in parallel, then reactions and
        // polls in parallel: no sequential round-trip chain.
        java.util.concurrent.atomic.AtomicInteger stage =
                new java.util.concurrent.atomic.AtomicInteger(2);
        Runnable build = () -> {
            for (JSONObject msg : sorted) {
                if (excludeUuid != null
                        && excludeUuid.equals(msg.optString("id"))) {
                    continue;
                }
                res.messages.add(toMessage(msg, peer));
            }
            res.count = res.messages.isEmpty() ? 0
                    : Math.max(effectiveTotal, res.messages.size());
            if (channelPeer) {
                res.pts = res.messages.isEmpty() ? 0
                        : res.messages.get(0).id;
                if (peer instanceof TLRPC.TL_peerChannel) {
                    noteChannelPts(peer.channel_id, res.pts);
                }
            }
            if (!res.messages.isEmpty()) {
                Integer prevTop = topSeqByChat[currentAccount()].get(chatUuid);
                int top = res.messages.get(0).id;
                topSeqByChat[currentAccount()].put(chatUuid,
                        prevTop == null ? top : Math.max(prevTop, top));
            }
            java.util.concurrent.atomic.AtomicInteger attachStage =
                    new java.util.concurrent.atomic.AtomicInteger(2);
            Runnable attachJoin = () -> {
                if (attachStage.decrementAndGet() <= 0) {
                    applyHistoryReadState(chatUuid, peer, sorted, res,
                            inboxPreset, outboxPreset, null,
                            () -> ok(cb, res));
                }
            };
            attachReactions(chatUuid, res, attachJoin);
            attachPolls(sorted, res, peer, attachJoin);
        };
        Runnable join = () -> {
            if (stage.decrementAndGet() <= 0) build.run();
        };
        loadProfiles(new ArrayList<>(senderIds), users -> {
            res.users.addAll(users);
            join.run();
        });
        if (peer instanceof TLRPC.TL_peerChat
                || peer instanceof TLRPC.TL_peerChannel) {
            ArrayList<String> chatIds = new ArrayList<>();
            chatIds.add(chatUuid);
            loadChats(chatIds, chats -> {
                res.chats.addAll(chats);
                join.run();
            });
        } else {
            join.run();
        }
    }

    interface UsersCallback {
        void onUsers(ArrayList<TLRPC.User> users);
    }

    /** Minimal non-null user for a missing/deleted/bot row. Original
     *  screens dereference user.photo/first_name; a peer with no user
     *  object at all is a crash class in private/bot/group entry. */
    static TLRPC.TL_user placeholderUser(String uuid) {
        // profile-identity: a missing/failed profile row must not
        // blank a user we already know (username/photo/badges) in
        // the original cache. Only a truly unknown peer gets the
        // empty placeholder.
        try {
            TLRPC.User cached = MessagesController.getInstance(
                    currentAccount()).getUser(longId(uuid));
            if (cached instanceof TLRPC.TL_user
                    && ((cached.first_name != null
                            && !cached.first_name.isEmpty())
                        || (cached.username != null
                            && !cached.username.isEmpty())
                        || cached.bot
                        || (cached.photo != null && !(cached.photo
                            instanceof TLRPC.TL_userProfilePhotoEmpty)))) {
                return (TLRPC.TL_user) cached;
            }
            if (uuid != null && uuid.equals(client().getUserId())) {
                JSONObject self = cachedSelfProfile();
                if (self != null) return toUser(self, true);
            }
        } catch (Exception ignored) {}
        TLRPC.TL_user user = new TLRPC.TL_user();
        user.id = longId(uuid);
        user.access_hash = user.id;
        user.first_name = "";
        user.last_name = "";
        user.photo = new TLRPC.TL_userProfilePhotoEmpty();
        user.status = new TLRPC.TL_userStatusOffline();
        user.min = true;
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
        loadPresence(ids);
        // Parallel wave (speed round 2): profiles, visible phones
        // and bot rows are independent reads; they used to chain
        // profiles -> phones -> bots (3 sequential RTTs on every
        // profile/chat/search/stories render). One wave now, and
        // phones/bots usually answer from their 60 s caches.
        // Settings/privacy (track J): scrubbed server read so a
        // second account never receives photo/bio/birthday/last-seen
        // the owner hid (v48 flash_profiles_for). Direct profiles
        // select bypassed every privacy setting.
        java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger(3);
        ArrayList<TLRPC.User> bots = new ArrayList<>();
        ArrayList<JSONObject> profileRows = new ArrayList<>();
        Runnable join = () -> {
            if (pending.decrementAndGet() > 0) return;
            // toUser reads phoneByUser, so build users only after
            // the phones wave landed too.
            String me = client().getUserId();
            synchronized (result) {
                for (JSONObject profile : profileRows) {
                    try {
                        result.add(toUser(profile, me != null
                                && me.equals(profile.optString("id"))));
                    } catch (Throwable e) {
                        // One unmappable row must not kill the whole
                        // join: callers (add-contact, contacts list,
                        // profile) wait on this callback to stop
                        // their loading state, and safeSuccess
                        // swallows the throw silently.
                        if (e instanceof VirtualMachineError) {
                            throw (VirtualMachineError) e;
                        }
                        FileLog.e("loadProfiles toUser", e);
                    }
                }
                for (TLRPC.User bot : bots) {
                    boolean present = false;
                    for (TLRPC.User u : result) {
                        if (u.id == bot.id) { present = true; break; }
                    }
                    if (!present) result.add(bot);
                }
                if (ensure) ensureUsers(result, ids);
            }
            callback.onUsers(result);
        };
        loadVisiblePhones(ids, join);
        loadBots(ids, loaded -> {
            synchronized (bots) { bots.addAll(loaded); }
            join.run();
        });
        JSONArray idArray = new JSONArray();
        for (String id : ids) idArray.put(id);
        try {
            client().rpc("flash_profiles_for",
                    new JSONObject().put("p_ids", idArray),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        synchronized (profileRows) {
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject profile = rows.optJSONObject(i);
                                if (profile != null) profileRows.add(profile);
                            }
                        }
                        join.run();
                    }
                    @Override public void onError(int code, String msg) {
                        join.run();
                    }
                });
        } catch (Exception e) {
            FileLog.e(e);
            join.run();
        }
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
                                    seenMessageIds[currentAccount()].add(msg.optString("id"));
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
                                err(cb, 403, freezeErrorText(msg,
                                        "CHAT_WRITE_FORBIDDEN"));
                            }
                        });
            }
            @Override public void onError() {
                err(cb, 400, "PEER_ID_INVALID");
            }
        });
    }

    // ---------- read receipts / views truth ----------

    private static void welcomeMessages(TLRPC.InputPeer peer,
                                        RequestDelegate cb) {
        resolveChat(peer, new ChatResolver() {
            @Override public void onChat(String chatUuid,
                                         TLRPC.Peer resolved) {
                try {
                    client().rpc("flash_welcome_get",
                            new JSONObject().put("p_chat", chatUuid),
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(
                                        JSONArray rows) {
                                    JSONObject row = rows.length() > 0
                                            ? rows.optJSONObject(0) : null;
                                    TL_ephemeral.TL_welcomeMessages res =
                                            new TL_ephemeral
                                                    .TL_welcomeMessages();
                                    String text = row == null ? null
                                            : cleanText(row.optString(
                                                    "welcome_message",
                                                    null));
                                    if (text != null) {
                                        TL_ephemeral.TL_ephemeralMessage m =
                                                new TL_ephemeral
                                                        .TL_ephemeralMessage();
                                        m.id = 1;
                                        m.welcome = true;
                                        m.out = true;
                                        m.flags |= (1 << 5) | 1 | (1 << 9);
                                        m.from_id = new TLRPC
                                                .TL_peerUser();
                                        m.from_id.user_id = longId(
                                                client().getUserId());
                                        m.peer_id = resolved;
                                        m.date = (int) (System
                                                .currentTimeMillis()
                                                / 1000);
                                        m.message = text;
                                        m.entities =
                                                new java.util.ArrayList<>();
                                        res.messages.add(m);
                                    }
                                    res.hash = text == null ? 0
                                            : text.hashCode();
                                    ok(cb, res);
                                }
                                @Override public void onError(int c,
                                                              String msg) {
                                    ok(cb, new TL_ephemeral
                                            .TL_welcomeMessages());
                                }
                            });
                } catch (Exception e) {
                    ok(cb, new TL_ephemeral.TL_welcomeMessages());
                }
            }
            @Override public void onError() {
                ok(cb, new TL_ephemeral.TL_welcomeMessages());
            }
        });
    }

    private static void welcomeSet(TLRPC.InputPeer peer, String text,
                                   RequestDelegate cb) {
        resolveChat(peer, new ChatResolver() {
            @Override public void onChat(String chatUuid,
                                         TLRPC.Peer resolved) {
                try {
                    client().rpc("flash_welcome_set",
                            new JSONObject().put("p_chat", chatUuid)
                                    .put("p_text", text == null
                                            ? "" : text),
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(
                                        JSONArray rows) {
                                    ok(cb, new TLRPC.TL_updates());
                                    loadDialogs(null);
                                }
                                @Override public void onError(int c,
                                                              String msg) {
                                    err(cb, 403,
                                            "CHAT_ADMIN_REQUIRED");
                                }
                            });
                } catch (Exception e) {
                    err(cb, 500, "FLASH_ERROR");
                }
            }
            @Override public void onError() {
                err(cb, 400, "PEER_ID_INVALID");
            }
        });
    }

    /** Original channel views request: the server counts each
     *  account once per message (message_views unique row), so
     *  reopening/scrolling/multi-account can never inflate it.
     *  Previously unhandled: views never incremented at all. */
    private static void messagesViews(
            TLRPC.TL_messages_getMessagesViews req, RequestDelegate cb) {
        try {
            JSONArray ids = new JSONArray();
            java.util.ArrayList<Integer> localIds =
                    new java.util.ArrayList<>();
            if (req.id != null) {
                for (Integer id : req.id) {
                    if (id == null) continue;
                    String uuid = uuidForInt(id);
                    if (uuid != null) {
                        ids.put(uuid);
                        localIds.add(id);
                    }
                }
            }
            TLRPC.TL_messages_messageViews res =
                    new TLRPC.TL_messages_messageViews();
            if (ids.length() == 0) {
                if (req.id != null) {
                    for (int i = 0; i < req.id.size(); i++) {
                        res.views.add(new TLRPC.TL_messageViews());
                    }
                }
                ok(cb, res);
                return;
            }
            JSONObject args = new JSONObject()
                    .put("p_ids", ids)
                    .put("p_increment", req.increment);
            client().rpc("flash_mark_views", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            java.util.HashMap<String, JSONObject> byId =
                                    new java.util.HashMap<>();
                            JSONArray list = rows;
                            if (rows != null && rows.length() == 1
                                    && rows.optJSONArray(0) != null) {
                                list = rows.optJSONArray(0);
                            }
                            if (list != null) {
                                for (int i = 0; i < list.length(); i++) {
                                    JSONObject row =
                                            list.optJSONObject(i);
                                    if (row != null) {
                                        byId.put(row.optString(
                                                "message_id", ""), row);
                                    }
                                }
                            }
                            if (req.id != null) {
                                for (Integer id : req.id) {
                                    TLRPC.TL_messageViews view =
                                            new TLRPC.TL_messageViews();
                                    String uuid = id == null ? null
                                            : uuidForInt(id);
                                    JSONObject row = uuid == null ? null
                                            : byId.get(uuid);
                                    if (row != null) {
                                        view.flags |= 1 | 2;
                                        view.views = (int) row.optLong(
                                                "views_count", 0);
                                        view.forwards = (int) row.optLong(
                                                "forwards_count", 0);
                                    }
                                    res.views.add(view);
                                }
                            }
                            ok(cb, res);
                        }
                        @Override public void onError(int code,
                                                      String msg) {
                            // Keep last shown counts: empty views
                            // entries leave the UI untouched.
                            if (req.id != null) {
                                for (int i = 0; i < req.id.size(); i++) {
                                    res.views.add(
                                            new TLRPC.TL_messageViews());
                                }
                            }
                            ok(cb, res);
                        }
                    });
        } catch (Exception e) {
            err(cb, 500, "FLASH_ERROR");
        }
    }

    /** Overwrite the original monotonic read-marker maps with the server
     *  dialog values (heals false two-tick state from older builds). */
    static void healDialogReadMarkers(TLRPC.TL_messages_dialogs res) {
        if (res == null) return;
        try {
            MessagesController controller = MessagesController.getInstance(
                    currentAccount());
            for (TLRPC.Dialog dialog : res.dialogs) {
                if (dialog.id == 0) continue;
                controller.dialogs_read_outbox_max.put(dialog.id,
                        dialog.read_outbox_max_id);
                controller.dialogs_read_inbox_max.put(dialog.id,
                        dialog.read_inbox_max_id);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static long dialogIdOfPeer(TLRPC.Peer peer) {
        if (peer == null) return 0;
        if (peer instanceof TLRPC.TL_peerUser) return peer.user_id;
        if (peer instanceof TLRPC.TL_peerChannel) return -peer.channel_id;
        return -peer.chat_id;
    }

    /** Push original read-marker updates so an OPEN chat repaints ticks
     *  live (realtime receipt / history sync), without a dialogs reload. */
    static void pushReadMarkers(String chatUuid, TLRPC.Peer peer,
                                int inboxMax, int outboxMax) {
        if (peer == null) return;
        if (chatUuid != null) {
            if (outboxMax > 0) {
                Integer prev = outboxSeqByChat[currentAccount()].get(chatUuid);
                outboxSeqByChat[currentAccount()].put(chatUuid, prev == null ? outboxMax
                        : Math.max(prev, outboxMax));
            }
            if (inboxMax > 0) {
                Integer prev = inboxSeqByChat[currentAccount()].get(chatUuid);
                inboxSeqByChat[currentAccount()].put(chatUuid, prev == null ? inboxMax
                        : Math.max(prev, inboxMax));
            }
        }
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        if (outboxMax > 0) {
            if (peer instanceof TLRPC.TL_peerChannel) {
                TL_update.TL_updateReadChannelOutbox update =
                        new TL_update.TL_updateReadChannelOutbox();
                update.channel_id = peer.channel_id;
                update.max_id = outboxMax;
                updates.updates.add(update);
            } else {
                TL_update.TL_updateReadHistoryOutbox update =
                        new TL_update.TL_updateReadHistoryOutbox();
                update.peer = peer;
                update.max_id = outboxMax;
                updates.updates.add(update);
            }
        }
        if (inboxMax > 0) {
            if (peer instanceof TLRPC.TL_peerChannel) {
                TL_update.TL_updateReadChannelInbox update =
                        new TL_update.TL_updateReadChannelInbox();
                update.channel_id = peer.channel_id;
                update.max_id = inboxMax;
                updates.updates.add(update);
            } else {
                TL_update.TL_updateReadHistoryInbox update =
                        new TL_update.TL_updateReadHistoryInbox();
                update.peer = peer;
                update.max_id = inboxMax;
                updates.updates.add(update);
            }
        }
        if (!updates.updates.isEmpty()) pushUpdates(updates);
    }

    interface ReadMarkersCallback {
        void onMarkers(int inboxMax, int outboxMax, boolean selfChat);
    }

    /** Real markers for one chat from chat_members: my last-read seq
     *  (inbox) and the highest last-read seq of OTHER members (outbox;
     *  direct = the recipient, group = at least one reader, matching
     *  original tick semantics; who read it is getMessageReadParticipants).
     *  Bot chats have no second member: a bot reply after my message is
     *  the bot's read receipt, derived by the caller from the page. */
    static void loadReadMarkers(String chatUuid, ReadMarkersCallback callback) {
        String me = client().getUserId();
        client().select("chat_members",
                "chat_id=eq." + chatUuid
                        + "&select=user_id,last_read_message_id,last_read_at,last_read_seq",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ArrayList<String> readIds = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            String readId = row == null ? null : cleanText(
                                    row.optString("last_read_message_id",
                                            null));
                            if (readId != null
                                    && idMap().getInt("m" + readId, 0) == 0
                                    && !readIds.contains(readId)) {
                                readIds.add(readId);
                            }
                        }
                        Runnable compute = () -> {
                            int inbox = 0;
                            int outbox = 0;
                            // One visible member row is NOT proof of
                            // Saved Messages (other row may be hidden /
                            // bot chat): that faked outbox=top. Caller
                            // re-checks peer==me before using selfChat.
                            boolean selfChat = rows.length() == 1;
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row == null) continue;
                                String userId = cleanText(
                                        row.optString("user_id", null));
                                String readId = cleanText(row.optString(
                                        "last_read_message_id", null));
                                int seq = (int) Math.max(
                                        row.optLong("last_read_seq", 0),
                                        readId == null ? 0
                                                : idMap().getInt(
                                                        "m" + readId, 0));
                                if (userId != null && userId.equals(me)) {
                                    inbox = Math.max(inbox, seq);
                                } else {
                                    selfChat = false;
                                    outbox = Math.max(outbox, seq);
                                }
                            }
                            // Server rows only; cached markers do
                            // not raise them (poison healing).
                            callback.onMarkers(inbox, outbox, selfChat);
                        };
                        if (readIds.isEmpty()) {
                            compute.run();
                            return;
                        }
                        client().select("messages",
                                "id=in.(" + String.join(",", readIds)
                                        + ")&select=id,seq",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(
                                            JSONArray found) {
                                        for (int i = 0; i < found.length();
                                                i++) {
                                            registerMessageRow(
                                                    found.optJSONObject(i));
                                        }
                                        compute.run();
                                    }
                                    @Override public void onError(int c,
                                            String m) {
                                        compute.run();
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        Integer cachedOut = outboxSeqByChat[currentAccount()].get(chatUuid);
                        Integer cachedIn = inboxSeqByChat[currentAccount()].get(chatUuid);
                        callback.onMarkers(
                                cachedIn == null ? 0 : cachedIn,
                                cachedOut == null ? 0 : cachedOut, false);
                    }
                });
    }

    /** Stamp history messages with truthful unread / played flags from
     *  the server markers (and receipts for voice/video-note content). */
    private static void applyHistoryReadState(String chatUuid,
            TLRPC.Peer peer, ArrayList<JSONObject> sorted,
            TLRPC.messages_Messages res, Runnable done) {
        applyHistoryReadState(chatUuid, peer, sorted, res, -1, -1, null,
                done);
    }

    private static void applyHistoryReadState(String chatUuid,
            TLRPC.Peer peer, ArrayList<JSONObject> sorted,
            TLRPC.messages_Messages res, int inboxPreset,
            int outboxPreset, JSONArray embeddedReceipts,
            Runnable done) {
        ReadMarkersCallback stamp = (inboxMax, outboxMax, selfChat) -> {
            String type = chatTypeOf(chatUuid);
            boolean broadcast = "channel".equals(type);
            int outbox = outboxMax;
            // Bot reply after my message = bot read it (no second member
            // row exists for bots, BotFather included).
            int latestBotSeq = 0;
            for (JSONObject row : sorted) {
                if (row != null && cleanText(
                        row.optString("sender_bot_id", null)) != null) {
                    latestBotSeq = Math.max(latestBotSeq,
                            (int) row.optLong("seq", 0));
                }
            }
            if (latestBotSeq > 1 && peer instanceof TLRPC.TL_peerUser) {
                // Direct bot chat only: in a group a bot reply is not
                // a human member's read receipt.
                outbox = Math.max(outbox, latestBotSeq - 1);
            }
            int topId = 0;
            for (TLRPC.Message message : res.messages) {
                topId = Math.max(topId, message.id);
            }
            if (selfChat && peer instanceof TLRPC.TL_peerUser
                    && client().getUserId() != null
                    && client().getUserId().equals(
                            uuidForLong(peer.user_id))) {
                outbox = Math.max(outbox, topId);
            }
            final int finalOutbox = outbox;
            for (TLRPC.Message message : res.messages) {
                if (broadcast && message.out) {
                    // Own channel post: counters are views/forwards,
                    // not read ticks.
                    message.unread = false;
                } else if (message.out) {
                    message.unread = message.id > finalOutbox;
                } else {
                    message.unread = message.id > inboxMax;
                }
            }
            if (chatUuid != null) {
                outboxSeqByChat[currentAccount()].put(chatUuid, finalOutbox);
                inboxSeqByChat[currentAccount()].put(chatUuid, inboxMax);
            }
            long dialogId = dialogIdOfPeer(peer);
            if (dialogId != 0) {
                try {
                    MessagesController controller =
                            MessagesController.getInstance(
                                    currentAccount());
                    controller.dialogs_read_outbox_max.put(dialogId,
                            finalOutbox);
                    controller.dialogs_read_inbox_max.put(dialogId,
                            inboxMax);
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
            if (embeddedReceipts != null) {
                applyEmbeddedContentReadState(embeddedReceipts, res);
                done.run();
            } else {
                applyContentReadState(chatUuid, sorted, res, done);
            }
        };
        if (inboxPreset >= 0 && outboxPreset >= 0) {
            // Markers arrived with the history payload (one request);
            // self-chat is re-checked against the peer inside stamp.
            stamp.onMarkers(inboxPreset, outboxPreset, true);
        } else {
            loadReadMarkers(chatUuid, stamp);
        }
    }

    private static void applyEmbeddedContentReadState(
            JSONArray receipts, TLRPC.messages_Messages res) {
        String me = client().getUserId();
        Set<String> playedByMe = new HashSet<>();
        Set<String> playedByOther = new HashSet<>();
        for (int i = 0; i < receipts.length(); i++) {
            JSONObject row = receipts.optJSONObject(i);
            if (row == null || cleanText(
                    row.optString("content_read_at", null)) == null) {
                continue;
            }
            String messageId = cleanText(row.optString("message_id", null));
            if (messageId == null) continue;
            if (me != null && me.equals(row.optString("user_id"))) {
                playedByMe.add(messageId);
            } else {
                playedByOther.add(messageId);
            }
        }
        for (TLRPC.Message message : res.messages) {
            if (!message.media_unread) continue;
            String uuid = uuidForInt(message.id);
            if (uuid == null) continue;
            if (message.out ? playedByOther.contains(uuid)
                    : playedByMe.contains(uuid)) {
                message.media_unread = false;
            }
        }
    }

    /** Played state for voice/video notes from message_receipts
     *  (content_read_at, v43). Pre-v43 the column is absent: the select
     *  errors and content stays unread rather than claiming played. */
    private static void applyContentReadState(String chatUuid,
            ArrayList<JSONObject> sorted, TLRPC.messages_Messages res,
            Runnable done) {
        boolean anyContent = false;
        for (TLRPC.Message message : res.messages) {
            if (message.media_unread) { anyContent = true; break; }
        }
        if (!anyContent) {
            done.run();
            return;
        }
        String me = client().getUserId();
        client().select("message_receipts",
                "chat_id=eq." + chatUuid
                        + "&select=message_id,user_id,content_read_at",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        Set<String> playedByMe = new HashSet<>();
                        Set<String> playedByOther = new HashSet<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null || cleanText(row.optString(
                                    "content_read_at", null)) == null) {
                                continue;
                            }
                            String messageId = cleanText(
                                    row.optString("message_id", null));
                            if (messageId == null) continue;
                            if (me != null && me.equals(
                                    row.optString("user_id"))) {
                                playedByMe.add(messageId);
                            } else {
                                playedByOther.add(messageId);
                            }
                        }
                        for (TLRPC.Message message : res.messages) {
                            if (!message.media_unread) continue;
                            String uuid = uuidForInt(message.id);
                            if (uuid == null) continue;
                            if (message.out
                                    ? playedByOther.contains(uuid)
                                    : playedByMe.contains(uuid)) {
                                message.media_unread = false;
                            }
                        }
                        done.run();
                    }
                    @Override public void onError(int code, String msg) {
                        done.run();
                    }
                });
    }

    /** Long-press header in a private chat (original MessagePrivateSeenView):
     *  when the recipient read this message. Was unhandled, so the header
     *  showed "Unknown error" plus the generic error banner. */
    static void outboxReadDate(TLRPC.InputPeer input, int msgId,
                               RequestDelegate cb) {
        String messageUuid = uuidForInt(msgId);
        resolveChat(input, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                if (messageUuid == null) {
                    err(cb, 400, "MSG_ID_INVALID");
                    return;
                }
                messageReaders(chatUuid, messageUuid, (readers, restricted) -> {
                    if (restricted) {
                        // Original surface: "Read time unknown" header,
                        // no banner (MessagePrivateSeenView handles it).
                        err(cb, 403, "USER_PRIVACY_RESTRICTED");
                        return;
                    }
                    long earliest = 0;
                    for (JSONObject reader : readers) {
                        long at = epochSeconds(
                                reader.optString("read_at", null));
                        if (at > 0 && (earliest == 0 || at < earliest)) {
                            earliest = at;
                        }
                    }
                    if (earliest == 0) {
                        // Not read yet: the header is only offered for
                        // read messages; answer the privacy shape the
                        // original view renders as unknown, not a banner.
                        err(cb, 403, "USER_PRIVACY_RESTRICTED");
                        return;
                    }
                    TLRPC.TL_outboxReadDate res =
                            new TLRPC.TL_outboxReadDate();
                    res.date = (int) earliest;
                    ok(cb, res);
                });
            }
            @Override public void onError() {
                err(cb, 400, "PEER_ID_INVALID");
            }
        });
    }

    /** Long-press header in a group (original ReactedHeaderView /
     *  MessageSeenView): who read this message and when. Was unhandled,
     *  so the header never loaded. */
    static void messageReadParticipants(TLRPC.InputPeer input, int msgId,
                                        RequestDelegate cb) {
        String messageUuid = uuidForInt(msgId);
        resolveChat(input, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                if (messageUuid == null) {
                    ok(cb, new org.telegram.tgnet.Vector<>(
                            TLRPC.TL_readParticipantDate::TLdeserialize));
                    return;
                }
                messageReaders(chatUuid, messageUuid, (readers, restricted) -> {
                    org.telegram.tgnet.Vector<TLRPC.TL_readParticipantDate>
                            res = new org.telegram.tgnet.Vector<>(
                                    TLRPC.TL_readParticipantDate::TLdeserialize);
                    if (!restricted) {
                        for (JSONObject reader : readers) {
                            String userId = cleanText(
                                    reader.optString("user_id", null));
                            if (userId == null) continue;
                            TLRPC.TL_readParticipantDate entry =
                                    new TLRPC.TL_readParticipantDate();
                            entry.user_id = longId(userId);
                            entry.date = (int) epochSeconds(
                                    reader.optString("read_at", null));
                            res.objects.add(entry);
                        }
                    }
                    ok(cb, res);
                });
            }
            @Override public void onError() {
                ok(cb, new org.telegram.tgnet.Vector<>(
                        TLRPC.TL_readParticipantDate::TLdeserialize));
            }
        });
    }

    interface ReadersCallback {
        void onReaders(ArrayList<JSONObject> readers, boolean restricted);
    }

    /** Readers of one message. Prefers the v43 RPC (server enforces
     *  hide-read-marks / last-seen privacy and the original 7-day group
     *  read-by window); falls back to member markers + receipts while
     *  the server predates v43. */
    private static void messageReaders(String chatUuid, String messageUuid,
                                       ReadersCallback callback) {
        try {
            client().rpc("flash_message_readers", new JSONObject()
                    .put("p_chat", chatUuid).put("p_message", messageUuid),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject result = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (result == null && rows.length() > 0
                                    && rows.opt(0) instanceof String) {
                                try {
                                    result = new JSONObject(
                                            (String) rows.opt(0));
                                } catch (Exception ignored) {}
                            }
                            if (result == null) {
                                messageReadersFallback(chatUuid, messageUuid,
                                        callback);
                                return;
                            }
                            ArrayList<JSONObject> readers =
                                    new ArrayList<>();
                            JSONArray list = result.optJSONArray("readers");
                            if (list != null) {
                                for (int i = 0; i < list.length(); i++) {
                                    JSONObject reader =
                                            list.optJSONObject(i);
                                    if (reader != null) readers.add(reader);
                                }
                            }
                            callback.onReaders(readers, result.optBoolean(
                                    "privacy_restricted", false));
                        }
                        @Override public void onError(int code, String msg) {
                            messageReadersFallback(chatUuid, messageUuid,
                                    callback);
                        }
                    });
        } catch (Exception e) {
            messageReadersFallback(chatUuid, messageUuid, callback);
        }
    }

    private static void messageReadersFallback(String chatUuid,
            String messageUuid, ReadersCallback callback) {
        String me = client().getUserId();
        client().select("messages",
                "id=eq." + messageUuid + "&select=id,seq,created_at",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject message = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        long seq = message == null ? 0
                                : message.optLong("seq", 0);
                        if (seq <= 0) {
                            callback.onReaders(new ArrayList<>(), false);
                            return;
                        }
                        client().select("chat_members",
                                "chat_id=eq." + chatUuid
                                        + "&select=user_id,last_read_message_id,last_read_at,last_read_seq",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(
                                            JSONArray members) {
                                        ArrayList<String> readIds =
                                                new ArrayList<>();
                                        for (int i = 0; i < members.length();
                                                i++) {
                                            JSONObject member =
                                                    members.optJSONObject(i);
                                            String readId = member == null
                                                    ? null : cleanText(member
                                                            .optString(
                                                                    "last_read_message_id",
                                                                    null));
                                            if (readId != null && idMap()
                                                    .getInt("m" + readId, 0)
                                                    == 0
                                                    && !readIds.contains(
                                                            readId)) {
                                                readIds.add(readId);
                                            }
                                        }
                                        Runnable compute = () -> {
                                            ArrayList<JSONObject> readers =
                                                    new ArrayList<>();
                                            for (int i = 0;
                                                    i < members.length();
                                                    i++) {
                                                JSONObject member = members
                                                        .optJSONObject(i);
                                                if (member == null) continue;
                                                String userId = cleanText(
                                                        member.optString(
                                                                "user_id",
                                                                null));
                                                if (userId == null
                                                        || userId.equals(me)) {
                                                    continue;
                                                }
                                                String readId = cleanText(
                                                        member.optString(
                                                                "last_read_message_id",
                                                                null));
                                                int readSeq = readId == null
                                                        ? 0 : idMap().getInt(
                                                                "m" + readId,
                                                                0);
                                                if (readSeq >= seq) {
                                                    try {
                                                        readers.add(new JSONObject()
                                                                .put("user_id",
                                                                        userId)
                                                                .put("read_at",
                                                                        member.optString(
                                                                                "last_read_at",
                                                                                "")));
                                                    } catch (Exception ignored) {}
                                                }
                                            }
                                            // Exact receipt times win over
                                            // the member marker time.
                                            applyReceiptTimes(messageUuid,
                                                    readers, callback);
                                        };
                                        if (readIds.isEmpty()) {
                                            compute.run();
                                            return;
                                        }
                                        client().select("messages",
                                                "id=in.(" + String.join(",",
                                                        readIds)
                                                        + ")&select=id,seq",
                                                new FlashSupabaseClient.Callback<JSONArray>() {
                                                    @Override public void onSuccess(
                                                            JSONArray found) {
                                                        for (int i = 0; i
                                                                < found.length();
                                                                i++) {
                                                            registerMessageRow(
                                                                    found.optJSONObject(i));
                                                        }
                                                        compute.run();
                                                    }
                                                    @Override public void onError(
                                                            int c, String m) {
                                                        compute.run();
                                                    }
                                                });
                                    }
                                    @Override public void onError(int c,
                                            String m) {
                                        callback.onReaders(
                                                new ArrayList<>(), false);
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onReaders(new ArrayList<>(), false);
                    }
                });
    }

    private static void applyReceiptTimes(String messageUuid,
            ArrayList<JSONObject> readers, ReadersCallback callback) {
        if (readers.isEmpty()) {
            callback.onReaders(readers, false);
            return;
        }
        client().select("message_receipts",
                "message_id=eq." + messageUuid
                        + "&select=user_id,read_at",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            String userId = row.optString("user_id", "");
                            String readAt = cleanText(
                                    row.optString("read_at", null));
                            if (readAt == null) continue;
                            for (JSONObject reader : readers) {
                                if (userId.equals(
                                        reader.optString("user_id"))) {
                                    try {
                                        reader.put("read_at", readAt);
                                    } catch (Exception ignored) {}
                                }
                            }
                        }
                        callback.onReaders(readers, false);
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onReaders(readers, false);
                    }
                });
    }

    /** Voice/video-note played (original readMessageContents): record
     *  content_read_at on my receipt so the sender's played tick is
     *  truthful. Was unhandled; the played state never reached the
     *  sender. Answer is always the original affectedMessages shape. */
    static void readMessageContents(ArrayList<Integer> ids,
                                    RequestDelegate cb) {
        TLRPC.TL_messages_affectedMessages res =
                new TLRPC.TL_messages_affectedMessages();
        res.pts = 1;
        res.pts_count = 0;
        if (ids == null || ids.isEmpty()) {
            ok(cb, res);
            return;
        }
        ArrayList<String> uuids = new ArrayList<>();
        for (Integer id : ids) {
            String uuid = id == null ? null : uuidForInt(id);
            if (uuid != null) uuids.add(uuid);
        }
        if (uuids.isEmpty()) {
            ok(cb, res);
            return;
        }
        client().select("messages",
                "id=in.(" + String.join(",", uuids)
                        + ")&select=id,chat_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        String me = client().getUserId();
                        String now = Instant.now().toString();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null || me == null) continue;
                            try {
                                client().upsert("message_receipts",
                                        "message_id,user_id",
                                        new JSONObject()
                                                .put("message_id",
                                                        row.optString("id"))
                                                .put("chat_id",
                                                        row.optString(
                                                                "chat_id"))
                                                .put("user_id", me)
                                                .put("content_read_at", now),
                                        new FlashSupabaseClient.Callback<JSONArray>() {
                                            @Override public void onSuccess(
                                                    JSONArray r) {}
                                            @Override public void onError(
                                                    int c, String m) {}
                                        });
                            } catch (Exception ignored) {}
                        }
                        ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        ok(cb, res);
                    }
                });
    }

    /** Group header online count (original getOnlines, short-polled by
     *  MessagesController): members currently present on our server. */
    static void chatOnlines(TLRPC.InputPeer input, RequestDelegate cb) {
        resolveChat(input, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                client().select("chat_members",
                        "chat_id=eq." + chatUuid + "&select=user_id",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                ArrayList<String> ids = new ArrayList<>();
                                for (int i = 0; i < rows.length(); i++) {
                                    JSONObject row = rows.optJSONObject(i);
                                    String id = row == null ? null
                                            : cleanText(row.optString(
                                                    "user_id", null));
                                    if (id != null) ids.add(id);
                                }
                                if (ids.isEmpty()) {
                                    ok(cb, new TLRPC.TL_chatOnlines());
                                    return;
                                }
                                client().select("user_presence",
                                        "user_id=in.("
                                                + String.join(",", ids)
                                                + ")&is_online=eq.true"
                                                + "&updated_at=gt."
                                                + java.time.Instant.now()
                                                        .minusSeconds(150)
                                                        .toString()
                                                + "&select=user_id",
                                        new FlashSupabaseClient.Callback<JSONArray>() {
                                            @Override public void onSuccess(
                                                    JSONArray online) {
                                                TLRPC.TL_chatOnlines res =
                                                        new TLRPC.TL_chatOnlines();
                                                res.onlines = online.length();
                                                ok(cb, res);
                                            }
                                            @Override public void onError(
                                                    int c, String m) {
                                                ok(cb, new TLRPC.TL_chatOnlines());
                                            }
                                        });
                            }
                            @Override public void onError(int code,
                                    String msg) {
                                ok(cb, new TLRPC.TL_chatOnlines());
                            }
                        });
            }
            @Override public void onError() {
                ok(cb, new TLRPC.TL_chatOnlines());
            }
        });
    }

    /** Poll refresh (original getPollResults, short-polled while a poll
     *  is on screen): current results as updateMessagePoll. Was
     *  unhandled, so votes never refreshed live. */
    static void pollResults(TLRPC.InputPeer input, int msgId,
                            RequestDelegate cb) {
        String messageUuid = uuidForInt(msgId);
        resolveChat(input, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                if (messageUuid == null) {
                    ok(cb, new TLRPC.TL_updates());
                    return;
                }
                client().select("messages",
                        "id=eq." + messageUuid + "&select=*",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject row = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                if (row == null) {
                                    ok(cb, new TLRPC.TL_updates());
                                    return;
                                }
                                TLRPC.TL_messages_messages holder =
                                        new TLRPC.TL_messages_messages();
                                holder.messages.add(toMessage(row, peer));
                                ArrayList<JSONObject> sorted =
                                        new ArrayList<>();
                                sorted.add(row);
                                attachPolls(sorted, holder, peer, () -> {
                                    TLRPC.TL_updates updates =
                                            new TLRPC.TL_updates();
                                    TLRPC.Message message =
                                            holder.messages.get(0);
                                    if (message.media instanceof
                                            TLRPC.TL_messageMediaPoll) {
                                        TLRPC.TL_messageMediaPoll media =
                                                (TLRPC.TL_messageMediaPoll)
                                                        message.media;
                                        TL_update.TL_updateMessagePoll update =
                                                new TL_update.TL_updateMessagePoll();
                                        update.poll_id = media.poll.id;
                                        update.poll = media.poll;
                                        update.results = media.results;
                                        update.peer = peer;
                                        update.msg_id = msgId;
                                        updates.updates.add(update);
                                    }
                                    ok(cb, updates);
                                });
                            }
                            @Override public void onError(int code,
                                    String msg) {
                                ok(cb, new TLRPC.TL_updates());
                            }
                        });
            }
            @Override public void onError() {
                ok(cb, new TLRPC.TL_updates());
            }
        });
    }

    /** Pin/unpin one message; answer carries the original pinned
     *  update so the open chat bar/list repaint from the response,
     *  not only from a later realtime echo. */
    private static void applyPin(String chatUuid, TLRPC.Peer peer,
                                 int msgSeq, String messageUuid,
                                 boolean unpin, RequestDelegate cb) {
        FlashSupabaseClient.Callback<JSONArray> done =
                new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray rows) {
                if (unpin) {
                    Integer current = pinnedMsgByChat[currentAccount()].get(chatUuid);
                    if (current != null && current == msgSeq) {
                        pinnedMsgByChat[currentAccount()].remove(chatUuid);
                    }
                } else {
                    pinnedMsgByChat[currentAccount()].put(chatUuid, msgSeq);
                }
                TLRPC.TL_updates updates = new TLRPC.TL_updates();
                if (peer instanceof TLRPC.TL_peerChannel) {
                    TL_update.TL_updatePinnedChannelMessages update =
                            new TL_update.TL_updatePinnedChannelMessages();
                    update.pinned = !unpin;
                    update.channel_id = peer.channel_id;
                    update.messages.add(msgSeq);
                    update.pts = msgSeq;
                    update.pts_count = 1;
                    updates.updates.add(update);
                } else {
                    TL_update.TL_updatePinnedMessages update =
                            new TL_update.TL_updatePinnedMessages();
                    update.pinned = !unpin;
                    update.flags |= unpin ? 0 : 1;
                    update.peer = peer;
                    update.messages.add(msgSeq);
                    update.pts = msgSeq;
                    update.pts_count = 1;
                    updates.updates.add(update);
                }
                ok(cb, updates);
            }
            @Override public void onError(int code, String msg) {
                err(cb, 403, "PIN_FORBIDDEN");
            }
        };
        try {
            if (unpin) {
                client().delete("pinned_messages",
                        "chat_id=eq." + chatUuid
                                + "&message_id=eq." + messageUuid, done);
            } else {
                // Re-pinning hit the (chat,message) PK and surfaced
                // PIN_FORBIDDEN; upsert is the original idempotent pin.
                client().upsert("pinned_messages", "chat_id,message_id",
                        new JSONObject()
                                .put("chat_id", chatUuid)
                                .put("message_id", messageUuid)
                                .put("pinned_by", client().getUserId()),
                        done);
            }
        } catch (Exception e) { err(cb, 500, "FLASH_ERROR"); }
    }

    /** Original unpin-all in chat settings/menu. */
    static void unpinAllMessages(TLRPC.InputPeer input, RequestDelegate cb) {
        resolveChat(input, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                client().delete("pinned_messages",
                        "chat_id=eq." + chatUuid,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                pinnedMsgByChat[currentAccount()].remove(chatUuid);
                                ok(cb, new TLRPC.TL_messages_affectedHistory());
                                loadDialogs(null);
                            }
                            @Override public void onError(int code,
                                    String msg) {
                                err(cb, 403, "PIN_FORBIDDEN");
                            }
                        });
            }
            @Override public void onError() {
                err(cb, 400, "PEER_ID_INVALID");
            }
        });
    }

    /** Long-press reactions header/list (original getMessageReactionsList):
     *  real reactors from message_reactions. Was answered empty, so the
     *  header count/list never matched the bubble. */
    static void messageReactionsList(TLRPC.InputPeer input, int msgId,
            TLRPC.Reaction filter, int limit, RequestDelegate cb) {
        String messageUuid = uuidForInt(msgId);
        TLRPC.TL_messages_messageReactionsList res =
                new TLRPC.TL_messages_messageReactionsList();
        if (messageUuid == null) {
            ok(cb, res);
            return;
        }
        resolveChat(input, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                client().select("message_reactions",
                        "message_id=eq." + messageUuid
                                + "&select=user_id,emoji,is_big,created_at"
                                + "&order=created_at.asc",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                ArrayList<String> userIds =
                                        new ArrayList<>();
                                int cap = limit > 0 ? limit : 100;
                                for (int i = 0; i < rows.length(); i++) {
                                    JSONObject row = rows.optJSONObject(i);
                                    if (row == null) continue;
                                    String emoji = cleanText(
                                            row.optString("emoji", null));
                                    if (emoji == null) continue;
                                    TLRPC.Reaction reaction =
                                            reactionFromStored(emoji);
                                    if (reaction == null) continue;
                                    if (filter != null && !storedKeyOf(filter)
                                            .equals(storedReactionKey(emoji))) {
                                        continue;
                                    }
                                    res.count++;
                                    if (res.reactions.size() >= cap) {
                                        continue;
                                    }
                                    String userId = cleanText(
                                            row.optString("user_id", null));
                                    if (userId == null) continue;
                                    if (!userIds.contains(userId)) {
                                        userIds.add(userId);
                                    }
                                    TLRPC.TL_messagePeerReaction entry =
                                            new TLRPC.TL_messagePeerReaction();
                                    TLRPC.TL_peerUser from =
                                            new TLRPC.TL_peerUser();
                                    from.user_id = longId(userId);
                                    entry.peer_id = from;
                                    entry.reaction = reaction;
                                    entry.big = row.optBoolean("is_big",
                                            false);
                                    entry.date = (int) epochSeconds(
                                            row.optString("created_at",
                                                    null));
                                    res.reactions.add(entry);
                                }
                                loadProfiles(userIds, users -> {
                                    res.users.addAll(users);
                                    ok(cb, res);
                                });
                            }
                            @Override public void onError(int code,
                                    String msg) {
                                ok(cb, res);
                            }
                        });
            }
            @Override public void onError() {
                ok(cb, res);
            }
        });
    }

    /** Original getMessagesReactions refresh for visible messages. */
    static void messagesReactions(TLRPC.InputPeer input,
            ArrayList<Integer> ids, RequestDelegate cb) {
        resolveChat(input, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                TLRPC.TL_updates updates = new TLRPC.TL_updates();
                if (ids == null || ids.isEmpty()) {
                    ok(cb, updates);
                    return;
                }
                final int[] remaining = {ids.size()};
                for (Integer id : ids) {
                    String messageUuid = id == null ? null : uuidForInt(id);
                    if (messageUuid == null) {
                        if (--remaining[0] == 0) ok(cb, updates);
                        continue;
                    }
                    loadReactions(chatUuid, messageUuid, reactions -> {
                        TL_update.TL_updateMessageReactions update =
                                new TL_update.TL_updateMessageReactions();
                        update.peer = peer;
                        update.msg_id = id;
                        update.reactions = reactions;
                        synchronized (updates) {
                            updates.updates.add(update);
                        }
                        if (--remaining[0] == 0) ok(cb, updates);
                    });
                }
            }
            @Override public void onError() {
                ok(cb, new TLRPC.TL_updates());
            }
        });
    }

    static void readHistory(TLRPC.InputPeer input, int maxId, RequestDelegate cb) {
        resolveChat(input, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                if (maxId <= 0) {
                    ok(cb, new TLRPC.TL_messages_affectedHistory());
                    return;
                }
                Integer prev = inboxSeqByChat[currentAccount()].get(chatUuid);
                int marker = prev == null ? maxId : Math.max(prev, maxId);
                inboxSeqByChat[currentAccount()].put(chatUuid, marker);
                // Clear the badge/preview now, in the original update
                // shape; the server cursor below is monotonic and
                // confirms it. Waiting for a dialogs refetch was the
                // false-unread-after-reading bug.
                pushReadMarkers(chatUuid, peer, marker, 0);
                try { FlashPush.clearChatNotification(chatUuid); }
                catch (Throwable ignored) {}
                // max_id IS a server seq: mark by seq so an unmapped
                // uuid on this device can never silently skip the
                // server mark (v54 mark_read_seq).
                try {
                    client().rpc("mark_read_seq", new JSONObject()
                            .put("p_chat", chatUuid)
                            .put("p_seq", maxId),
                            new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            ok(cb, new TLRPC.TL_messages_affectedHistory());
                        }
                        @Override public void onError(int code, String msg) {
                            String uuid = uuidForInt(maxId);
                            if (uuid != null) {
                                markReadOnServer(chatUuid, uuid, cb);
                            } else {
                                FileLog.e("mark_read_seq failed: " + msg);
                                ok(cb, new TLRPC
                                        .TL_messages_affectedHistory());
                            }
                        }
                    });
                } catch (Exception e) {
                    ok(cb, new TLRPC.TL_messages_affectedHistory());
                }
            }
            @Override public void onError() {
                ok(cb, new TLRPC.TL_messages_affectedHistory());
            }
        });
    }

    private static void markReadOnServer(String chatUuid, String messageUuid,
                                         RequestDelegate cb) {
        FlashChatRepository repo = new FlashChatRepository(client());
        repo.markRead(chatUuid, messageUuid,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ok(cb, new TLRPC.TL_messages_affectedHistory());
                    }
                    @Override public void onError(int code, String msg) {
                        // Read marking is best-effort background sync;
                        // the original screen must not banner for it.
                        FileLog.e("FlashBridge mark_read failed: " + msg);
                        ok(cb, new TLRPC.TL_messages_affectedHistory());
                    }
                });
    }

    // ---------- search / users / create ----------

    static void search(String query, RequestDelegate cb) {
        FlashCommunities.refresh(false);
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
                            FlashCommunities.search(q, seenChatIds, res, cb);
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
                                            seenChatIds.add(
                                                    chat.optString("id"));
                                            res.chats.add(toChat(chat, 0));
                                            res.my_results.add(peerFor(
                                                    chat.optString("type", "group"),
                                                    chat.optString("id"), null));
                                        }
                                        FlashCommunities.search(q,
                                                seenChatIds, res, cb);
                                    }
                                    @Override public void onError(int code, String msg) {
                                        FlashCommunities.search(q,
                                                seenChatIds, res, cb);
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashCommunities.search(q, seenChatIds, res, cb);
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
                        if (selfProfile() != null) {
                            res.updates.users.add(toUser(selfProfile(), true));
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
                    if (selfProfile() != null) res.users.add(toUser(selfProfile(), true));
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
                            err(cb, 403, freezeErrorText(msg,
                                    "CHAT_CREATE_FORBIDDEN"));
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

    /** Stored reaction value -> original TL reaction. Custom pack
     *  reactions are stored "custom:<document_id>" and were read back
     *  as a literal emoticon, so they rendered blank in bubbles. */
    static TLRPC.Reaction reactionFromStored(String stored) {
        if ("paid".equals(stored)) {
            return new TLRPC.TL_reactionPaid();
        }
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

    static String storedKeyOf(TLRPC.Reaction reaction) {
        if (reaction instanceof TLRPC.TL_reactionPaid) {
            return "paid";
        }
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
                "message_id=eq." + messageUuid
                        + "&select=emoji,user_id,stars_amount",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLRPC.TL_messageReactions res = new TLRPC.TL_messageReactions();
                        res.can_see_list = true;
                        res.flags |= 1 << 2;
                        Map<String, TLRPC.TL_reactionCount> byEmoji = new HashMap<>();
                        int[] chosenOrder = {0};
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
                            count.count += "paid".equals(emoji)
                                    ? (int) Math.max(1,
                                            row.optLong("stars_amount", 1))
                                    : 1;
                            if (me != null && me.equals(row.optString("user_id"))) {
                                count.chosen = true;
                                count.flags |= 1; // chosen_order
                                count.chosen_order = chosenOrder[0]++;
                            }
                        }
                        callback.onReactions(res);
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onReactions(new TLRPC.TL_messageReactions());
                    }
                });
    }

    private static void deleteMessages(ArrayList<Integer> ids,
                                       boolean revoke,
                                       RequestDelegate cb) {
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
        // Tombstone locally first: any history page or realtime edit
        // racing this delete is dropped by isDeletedRow/sortMessageRows.
        deletedMessageIds[currentAccount()].addAll(uuids);
        historyPrefetch[currentAccount()].clear();
        historyPrefetchAt[currentAccount()].clear();
        try {
            JSONArray array = new JSONArray();
            for (String uuid : uuids) array.put(uuid);
            client().rpc("flash_delete_messages", new JSONObject()
                    .put("p_ids", array).put("p_revoke", revoke),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        res.pts_count = uuids.size();
                        if (ids != null && !ids.isEmpty()) {
                            res.pts = ids.get(ids.size() - 1);
                        }
                        ok(cb, res);
                        loadDialogs(null);
                    }
                    @Override public void onError(int code, String msg) {
                        if (rpcMissing(code, msg)) {
                            // Pre-v50 server fallback: old soft delete
                            // (delete-for-everyone only; kept so an old
                            // server still deletes own/admin messages).
                            legacyDeleteMessages(uuids, res, cb);
                            return;
                        }
                        // Offline/transient: queue durably and answer
                        // success like the original optimistic delete;
                        // the queue replays on reconnect/startup, and
                        // the local tombstone hides it meanwhile.
                        queuePendingDelete(uuids, revoke);
                        res.pts_count = uuids.size();
                        ok(cb, res);
                    }
                });
        } catch (Exception e) { err(cb, 500, "FLASH_ERROR"); }
    }

    private static void legacyDeleteMessages(ArrayList<String> uuids,
            TLRPC.TL_messages_affectedMessages res, RequestDelegate cb) {
        StringBuilder in = new StringBuilder("id=in.(");
        for (int i = 0; i < uuids.size(); i++) {
            if (i > 0) in.append(",");
            in.append(uuids.get(i));
        }
        in.append(")");
        try {
            client().update("messages", in.toString(),
                    new JSONObject().put("deleted_at",
                            Instant.now().toString()),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        res.pts_count = rows.length();
                        ok(cb, res);
                        loadDialogs(null);
                    }
                    @Override public void onError(int code, String msg) {
                        err(cb, 403, "MESSAGE_DELETE_FORBIDDEN");
                    }
                });
        } catch (Exception e) { err(cb, 500, "FLASH_ERROR"); }
    }

    // Durable offline delete queue (uuid|revoke lines in idMap
    // prefs), PER account slot: a delete queued by account A must
    // never replay as account B. The legacy single key is drained
    // only by slot 0, where the single-session builds kept it.
    private static String pendingDeletesKey() {
        return "pending_deletes_v1_" + currentAccount();
    }

    private static void queuePendingDelete(ArrayList<String> uuids,
                                           boolean revoke) {
        try {
            SharedPreferences prefs = idMap();
            String key = pendingDeletesKey();
            String pending = prefs.getString(key, "");
            StringBuilder next = new StringBuilder(pending);
            for (String uuid : uuids) {
                next.append(uuid).append(revoke ? "|1\n" : "|0\n");
            }
            prefs.edit().putString(key, next.toString()).apply();
        } catch (Exception e) { FileLog.e(e); }
    }

    static void replayPendingDeletes() {
        try {
            SharedPreferences prefs = idMap();
            String key = pendingDeletesKey();
            String pending = prefs.getString(key, "");
            if (currentAccount() == 0) {
                String legacy = prefs.getString("pending_deletes_v1", "");
                if (legacy != null && !legacy.isEmpty()) {
                    pending = (pending == null ? "" : pending) + legacy;
                    prefs.edit().remove("pending_deletes_v1").apply();
                }
            }
            if (pending == null || pending.isEmpty()) return;
            prefs.edit().remove(key).apply();
            ArrayList<String> revokeIds = new ArrayList<>();
            ArrayList<String> mineIds = new ArrayList<>();
            for (String line : pending.split("\n")) {
                String[] parts = line.split("\\|");
                if (parts.length != 2) continue;
                deletedMessageIds[currentAccount()].add(parts[0]);
                ("1".equals(parts[1]) ? revokeIds : mineIds).add(parts[0]);
            }
            replayPendingDeleteBatch(revokeIds, true);
            replayPendingDeleteBatch(mineIds, false);
        } catch (Exception e) { FileLog.e(e); }
    }

    private static void replayPendingDeleteBatch(ArrayList<String> uuids,
                                                 boolean revoke) {
        if (uuids.isEmpty()) return;
        try {
            JSONArray array = new JSONArray();
            for (String uuid : uuids) array.put(uuid);
            client().rpc("flash_delete_messages", new JSONObject()
                    .put("p_ids", array).put("p_revoke", revoke),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        loadDialogs(null);
                    }
                    @Override public void onError(int code, String msg) {
                        queuePendingDelete(uuids, revoke);
                    }
                });
        } catch (Exception e) { queuePendingDelete(uuids, revoke); }
    }

    /** Attach aggregated reactions to history messages (original bubbles). */
    static void attachReactions(String chatUuid,
                                        TLRPC.messages_Messages res,
                                        Runnable done) {
        // Scope to this page's messages: loading every reaction in the
        // chat on every history page was a growing sequential cost.
        ArrayList<String> ids = new ArrayList<>();
        for (TLRPC.Message message : res.messages) {
            String uuid = uuidForInt(message.id);
            if (uuid != null) ids.add(uuid);
        }
        if (ids.isEmpty()) {
            done.run();
            return;
        }
        client().select("message_reactions",
                "message_id=in.(" + String.join(",", ids) + ")"
                        + "&select=message_id,emoji,user_id,stars_amount",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        attachReactionsRows(rows, res);
                        done.run();
                    }
                    @Override public void onError(int code, String msg) {
                        done.run();
                    }
                });
    }

    /** Reactions already embedded in the history payload. */
    static void attachReactionsRows(JSONArray rows,
                                    TLRPC.messages_Messages res) {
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
                reactions.can_see_list = true;
                reactions.flags |= 1 << 2;
                byMessage.put(msgId, reactions);
            }
            TLRPC.TL_reactionCount found = null;
            for (TLRPC.ReactionCount rc : reactions.results) {
                if (rc instanceof TLRPC.TL_reactionCount
                        && emoji.equals(storedKeyOf(rc.reaction))) {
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
            found.count += "paid".equals(emoji)
                    ? (int) Math.max(1, row.optLong("stars_amount", 1))
                    : 1;
            if (me != null && me.equals(row.optString("user_id"))) {
                found.chosen = true;
                found.flags |= 1; // chosen_order present
                found.chosen_order = reactions.results.indexOf(found);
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
    }

    /** Polls + votes already embedded in the history payload. */
    static void attachPollsEmbedded(ArrayList<JSONObject> rows,
                                    TLRPC.messages_Messages res,
                                    JSONArray polls) {
        if (polls == null || polls.length() == 0) return;
        Map<Integer, JSONObject> byIntId = new HashMap<>();
        for (JSONObject row : rows) {
            if (row != null) byIntId.put(messageIdOf(row), row);
        }
        Map<String, JSONObject> pollByMessage = new HashMap<>();
        JSONArray votes = new JSONArray();
        for (int i = 0; i < polls.length(); i++) {
            JSONObject poll = polls.optJSONObject(i);
            if (poll == null) continue;
            pollByMessage.put(poll.optString("message_id"), poll);
            JSONArray pollVotes = poll.optJSONArray("votes");
            if (pollVotes != null) {
                for (int j = 0; j < pollVotes.length(); j++) {
                    JSONObject vote = pollVotes.optJSONObject(j);
                    if (vote != null) votes.put(vote);
                }
            }
        }
        applyPollVotes(res, byIntId, pollByMessage, votes);
    }

    // ---------- shared helpers for FlashStories / FlashExtra ----------

    static void loadVisiblePhones(ArrayList<String> ids, Runnable done) {
        if (ids == null || ids.isEmpty()) { done.run(); return; }
        // Fresh (60 s) visibility answers are reused; a privacy
        // tightening still lands within a minute or on the next
        // profile open after TTL, and realtime profile changes
        // re-read profiles live.
        ArrayList<String> stale = new ArrayList<>();
        long nowMs = System.currentTimeMillis();
        for (String id : ids) {
            Long at = id == null ? null : phoneFetchedAt[currentAccount()].get(id);
            if (at == null || nowMs - at > 60_000L) stale.add(id);
        }
        if (stale.isEmpty()) { done.run(); return; }
        ids = stale;
        final ArrayList<String> requested = ids;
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
                                    phoneByUser[currentAccount()].put(row.optString("user_id"),
                                            row.optString("phone", ""));
                                }
                            }
                            for (String id : requested) {
                                phoneFetchedAt[currentAccount()].put(id,
                                        System.currentTimeMillis());
                                if (!visible.contains(id)
                                        && !id.equals(client().getUserId())) {
                                    phoneByUser[currentAccount()].remove(id);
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
                // A failed/partial read must not blank a chat we
                // already know (this placeholder, persisted by the
                // original cache, is the nameless-group glitch).
                TLRPC.Chat cached = cachedChat(longId);
                if (cached != null && cached.title != null
                        && !cached.title.isEmpty()) {
                    result.add(cached);
                    healChatIdentity(id);
                    continue;
                }
                String knownType = chatTypeCache[currentAccount()].get(id);
                TLRPC.Chat chat;
                if ("channel".equals(knownType)
                        || "megagroup".equals(knownType)
                        || "forum".equals(knownType)
                        || "monoforum".equals(knownType)) {
                    TLRPC.TL_channel channel = new TLRPC.TL_channel();
                    channel.broadcast = "channel".equals(knownType)
                            || "monoforum".equals(knownType);
                    channel.megagroup = !"channel".equals(knownType)
                            && !"monoforum".equals(knownType);
                    channel.forum = "forum".equals(knownType);
                    chat = channel;
                } else if ("community".equals(knownType)) {
                    chat = new TLRPC.TL_community();
                } else {
                    chat = new TLRPC.TL_chat();
                }
                chat.id = longId;
                chat.access_hash = longId;
                chat.title = cached != null && cached.title != null
                        ? cached.title : "";
                chat.photo = cached != null && cached.photo != null
                        ? cached.photo
                        : new TLRPC.TL_chatPhotoEmpty();
                chat.participants_count = cached == null ? 0
                        : cached.participants_count;
                chat.username = cached == null ? null : cached.username;
                chat.admin_rights = adminRights(false);
                chat.banned_rights = bannedRights(false);
                chat.default_banned_rights = bannedRights(false);
                chat.flags |= 1 << 14;
                chat.flags |= 1 << 18;
                if (chat instanceof TLRPC.TL_channel) {
                    chat.flags |= 1 << 13;
                    chat.flags |= 1 << 17;
                }
                // min: original putChat merges instead of replacing
                // known identity with this empty shell.
                chat.min = true;
                result.add(chat);
                healChatIdentity(id);
            }
        }
    }

    static void loadChats(ArrayList<String> ids, ChatsCallback callback) {
        ArrayList<TLRPC.Chat> result = new ArrayList<>();
        if (ids == null || ids.isEmpty()) { callback.onChats(result); return; }
        // Authoritative identity (real type/title/photo/count/role)
        // first; the plain chats select below is the pre-v58 /
        // not-visible fallback and never downgrades a known chat
        // (preserveCachedChatIdentity + ensureChats cached-first).
        loadChatsIdentity(ids, identity -> {
            if (!identity.isEmpty()) {
                ensureChats(identity, ids);
                callback.onChats(identity);
                return;
            }
            loadChatsLegacy(ids, callback);
        });
    }

    private static void loadChatsLegacy(ArrayList<String> ids,
            ChatsCallback callback) {
        ArrayList<TLRPC.Chat> result = new ArrayList<>();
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

    interface AvatarFileCallback {
        void onAvatar(String bucket, String path);
    }

    /**
     * Peer-photo downloads carry no file_reference (FileLoadOperation
     * builds TL_inputPeerPhotoFileLocation from peer + photo_id only),
     * so the storage bucket/path must be resolved server-side here.
     * Bots have no profiles row: BotFather's photo lives in
     * bots.photo_url / bots.photo_media, and resolving only
     * profiles.avatar_url answered FILE_REFERENCE_EXPIRED for every
     * bot, leaving the letter avatar in list/profile/search even
     * though botUser() had built a real photo object.
     */
    static void resolvePeerAvatar(TLRPC.InputPeer input,
                                  AvatarFileCallback callback) {
        peerIds(input, (authorId, chatId, peer) -> {
            String cacheKey = chatId != null ? "chat:" + chatId
                    : authorId != null ? "user:" + authorId : null;
            if (cacheKey != null) {
                String cached = avatarPathCache[currentAccount()].get(cacheKey);
                Long at = avatarPathCacheAt[currentAccount()].get(cacheKey);
                if (cached != null && at != null
                        && System.currentTimeMillis() - at < 300_000L) {
                    int sep = cached.indexOf('\n');
                    if (sep > 0) {
                        callback.onAvatar(cached.substring(0, sep),
                                cached.substring(sep + 1));
                    } else {
                        callback.onAvatar(null, null);
                    }
                    return;
                }
            }
            java.util.function.BiConsumer<String, String> answer =
                    (bucket, path) -> {
                        if (cacheKey != null) {
                            avatarPathCache[currentAccount()].put(cacheKey,
                                    bucket == null || path == null
                                            ? "" : bucket + "\n" + path);
                            avatarPathCacheAt[currentAccount()].put(cacheKey,
                                    System.currentTimeMillis());
                        }
                        callback.onAvatar(bucket, path);
                    };
            if (chatId != null) {
                client().select("chats", "id=eq." + chatId + "&select=avatar_url",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject row = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                String path = row == null ? null
                                        : FlashFiles.avatarPath(
                                                row.optString("avatar_url", null));
                                answer.accept(path == null ? null : "avatars",
                                        path);
                            }
                            @Override public void onError(int code, String msg) {
                                answer.accept(null, null);
                            }
                        });
            } else if (authorId != null) {
                client().select("profiles", "id=eq." + authorId + "&select=avatar_url",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject row = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                String path = row == null ? null
                                        : FlashFiles.avatarPath(
                                                row.optString("avatar_url", null));
                                if (path != null) {
                                    answer.accept("avatars", path);
                                } else {
                                    resolveBotAvatar(authorId, answer);
                                }
                            }
                            @Override public void onError(int code, String msg) {
                                resolveBotAvatar(authorId, answer);
                            }
                        });
            } else {
                answer.accept(null, null);
            }
        });
    }

    /** Bot peer photo, mirroring botUser(): photo_media (its own
     *  bucket, usually media) wins over photo_url (avatars bucket). */
    private static void resolveBotAvatar(
            String botId,
            java.util.function.BiConsumer<String, String> answer) {
        client().select("bots",
                "id=eq." + botId + "&select=photo_url,photo_media",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject bot = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (bot == null) {
                            answer.accept(null, null);
                            return;
                        }
                        JSONObject media = bot.optJSONObject("photo_media");
                        if (media != null
                                && !media.optString("path", "").isEmpty()) {
                            answer.accept(
                                    media.optString("bucket", "media"),
                                    media.optString("path", ""));
                            return;
                        }
                        String path = FlashFiles.avatarPath(
                                bot.optString("photo_url", null));
                        answer.accept(path == null ? null : "avatars", path);
                    }
                    @Override public void onError(int code, String msg) {
                        answer.accept(null, null);
                    }
                });
    }

    interface MediaCallback { void onMedia(JSONObject media, String kind); }

    static JSONObject todoJson(TLRPC.TodoList todo) throws Exception {
        JSONObject media = new JSONObject().put("kind", "todo");
        if (todo == null) return media;
        media.put("title", todo.title == null ? "" : todo.title.text)
             .put("others_can_append", todo.others_can_append)
             .put("others_can_complete", todo.others_can_complete);
        if (todo.title != null && todo.title.entities != null
                && !todo.title.entities.isEmpty()) {
            media.put("title_entities", entitiesJson(todo.title.entities));
        }
        JSONArray items = new JSONArray();
        if (todo.list != null) {
            for (TLRPC.TodoItem item : todo.list) {
                JSONObject row = new JSONObject()
                        .put("id", item.id)
                        .put("title", item.title == null
                                ? "" : item.title.text);
                if (item.title != null && item.title.entities != null
                        && !item.title.entities.isEmpty()) {
                    row.put("entities", entitiesJson(item.title.entities));
                }
                items.put(row);
            }
        }
        media.put("items", items);
        return media;
    }

    private static int diceMax(String emoticon) {
        if (emoticon == null) return 6;
        // Original ranges: dice/darts/bowling 1-6, basketball/football
        // 1-5, slot machine 1-64.
        if (emoticon.contains("\uD83C\uDFB0")) return 64;
        if (emoticon.contains("\uD83C\uDFC0")
                || emoticon.contains("\u26BD")) return 5;
        return 6;
    }

    interface WebPageCallback { void onWebPage(JSONObject webpage); }

    private static final java.util.concurrent.ExecutorService WEB_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(2);

    /** Link preview from the page's own OpenGraph/title tags, fetched
     *  on-device (our server has no preview crawler yet). Only
     *  http/https, size-capped; failure yields a bare URL preview so
     *  the send itself never blocks on a dead link. */
    /** Path for flash.deltadev.me (and legacy t.me/telegram.me
     *  internal links) or null for external URLs. */
    static String internalLinkPath(String url) {
        if (url == null) return null;
        String u = url.trim();
        for (String host : new String[]{"https://flash.deltadev.me/",
                "http://flash.deltadev.me/", "flash.deltadev.me/",
                "https://www.flash.deltadev.me/",
                "http://www.flash.deltadev.me/",
                "www.flash.deltadev.me/",
                "https://t.me/", "http://t.me/", "t.me/",
                "https://telegram.me/", "http://telegram.me/",
                "telegram.me/"}) {
            if (u.toLowerCase(java.util.Locale.ROOT).startsWith(host)) {
                String path = u.substring(host.length());
                int q = path.indexOf('?');
                if (q >= 0) path = path.substring(0, q);
                int f = path.indexOf('#');
                if (f >= 0) path = path.substring(0, f);
                return path.isEmpty() ? null : path;
            }
        }
        return null;
    }

    private static JSONObject linkCardWebPage(String url, JSONObject card) {
        try {
            JSONObject webpage = new JSONObject()
                    .put("url", url)
                    .put("display_url", url.replace("https://", ""))
                    .put("site_name", "Flash X");
            String kind = card.optString("kind", "");
            webpage.put("type", "chat".equals(kind)
                    ? ("channel".equals(card.optString("type"))
                        ? "telegram_channel" : "telegram_group")
                    : "user".equals(kind) ? "telegram_user"
                    : "post".equals(kind) ? "telegram_post" : "website");
            String title = cleanText(card.optString("title", null));
            if (title != null) webpage.put("title", title);
            String desc = cleanText(card.optString("description", null));
            if (desc != null) webpage.put("description", desc);
            String avatar = cleanText(card.optString("avatar_url", null));
            if (avatar != null) {
                webpage.put("photo_media", avatar.startsWith("http")
                        ? new JSONObject().put("bucket", "external")
                                .put("path", avatar).put("kind", "photo")
                        : FlashFiles.mediaJson("avatars",
                                FlashFiles.avatarPath(avatar), "image/jpeg",
                                640, 640, 0, 0, "avatar.jpg", "photo"));
            }
            return webpage;
        } catch (Exception e) {
            return null;
        }
    }

    static void fetchWebPage(String url, WebPageCallback callback) {
        if (url != null && internalLinkPath(url) != null
                && !url.startsWith("http://")
                && !url.startsWith("https://")) {
            url = "https://" + url.trim();
        }
        if (url == null || !(url.startsWith("http://")
                || url.startsWith("https://"))) {
            callback.onWebPage(null);
            return;
        }
        final String finalUrl = url;
        // Our own links: rich card from the server (avatar/title/
        // description/media) instead of crawling flash.deltadev.me
        // and returning a bare URL with no preview.
        String internalPath = internalLinkPath(url);
        if (internalPath != null) {
            try {
                client().rpc("flash_link_preview",
                        new JSONObject().put("p_path", internalPath),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject card = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                callback.onWebPage(card == null ? null
                                        : linkCardWebPage(finalUrl, card));
                            }
                            @Override public void onError(int c, String m) {
                                callback.onWebPage(null);
                            }
                        });
            } catch (Exception e) {
                callback.onWebPage(null);
            }
            return;
        }
        final int webAccount = currentAccount();
        WEB_POOL.execute(() -> FlashSupabaseClient.withAccount(
                webAccount, () -> {
            JSONObject webpage = null;
            try {
                byte[] bytes = client().rawBytes("GET", finalUrl, null, null,
                        false, "bytes=0-262143");
                String html = new String(bytes,
                        java.nio.charset.StandardCharsets.UTF_8);
                webpage = new JSONObject().put("url", finalUrl)
                        .put("display_url", finalUrl);
                String title = metaContent(html, "og:title");
                if (title == null) title = tagContent(html, "title");
                if (title != null) webpage.put("title", title);
                String description = metaContent(html, "og:description");
                if (description == null) {
                    description = metaContent(html, "description");
                }
                if (description != null) {
                    webpage.put("description", description);
                }
                String site = metaContent(html, "og:site_name");
                if (site != null) webpage.put("site_name", site);
                String type = metaContent(html, "og:type");
                if (type != null) webpage.put("type", type);
                String image = metaContent(html, "og:image");
                if (image != null) {
                    if (image.startsWith("//")) image = "https:" + image;
                    else if (image.startsWith("/")) {
                        java.net.URL base = new java.net.URL(finalUrl);
                        image = base.getProtocol() + "://" + base.getHost()
                                + image;
                    }
                    webpage.put("photo_media", new JSONObject()
                            .put("bucket", "external").put("path", image)
                            .put("kind", "photo"));
                }
            } catch (Exception e) {
                webpage = null;
            }
            callback.onWebPage(webpage);
        }));
    }

    private static String metaContent(String html, String key) {
        if (html == null) return null;
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(
                "<meta[^>]+(?:property|name)\\s*=\\s*[\"']"
                        + java.util.regex.Pattern.quote(key)
                        + "[\"'][^>]*>",
                java.util.regex.Pattern.CASE_INSENSITIVE).matcher(html);
        if (!matcher.find()) return null;
        java.util.regex.Matcher content = java.util.regex.Pattern.compile(
                "content\\s*=\\s*[\"']([^\"']*)[\"']",
                java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(matcher.group());
        return content.find() ? decodeHtml(content.group(1)) : null;
    }

    private static String tagContent(String html, String tag) {
        if (html == null) return null;
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(
                "<" + tag + "[^>]*>(.*?)</" + tag + ">",
                java.util.regex.Pattern.CASE_INSENSITIVE
                        | java.util.regex.Pattern.DOTALL).matcher(html);
        return matcher.find() ? decodeHtml(matcher.group(1).trim()) : null;
    }

    private static String decodeHtml(String value) {
        if (value == null) return null;
        String decoded = value.replace("&amp;", "&")
                .replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&lt;", "<").replace("&gt;", ">")
                .replaceAll("\\s+", " ").trim();
        return decoded.isEmpty() ? null : decoded;
    }

    static String firstUrl(String text, ArrayList<TLRPC.MessageEntity> entities) {
        if (text == null) return null;
        if (entities != null) {
            for (TLRPC.MessageEntity entity : entities) {
                if (entity instanceof TLRPC.TL_messageEntityTextUrl
                        && ((TLRPC.TL_messageEntityTextUrl) entity).url
                                != null) {
                    return ((TLRPC.TL_messageEntityTextUrl) entity).url;
                }
                if (entity instanceof TLRPC.TL_messageEntityUrl
                        && entity.offset >= 0
                        && entity.offset + entity.length <= text.length()) {
                    return text.substring(entity.offset,
                            entity.offset + entity.length);
                }
            }
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(
                "https?://[^\\s]+|(?i)(?:www\\.)?"
                        + "flash\\.deltadev\\.me/[^\\s]+").matcher(text);
        if (!matcher.find()) return null;
        String found = matcher.group().replaceAll("[.,;:!?)]+$", "");
        return found.startsWith("http") ? found : "https://" + found;
    }

    public interface BeforeAfterCallback {
        void onAfter(JSONObject afterPhoto);
    }

    /** Upload the second (after) photo of a Before/After pair:
     *  decode, honour EXIF orientation, cap at 2560px, JPEG. The
     *  before photo goes through the original upload path; this
     *  mirrors its result shape (mediaJson) for media.after_photo. */
    public static void uploadBeforeAfterAfter(String localPath,
            String chatUuid, BeforeAfterCallback callback) {
        final int uploadAccount = currentAccount();
        new Thread(() -> FlashSupabaseClient.withAccount(
                uploadAccount, () -> {
            try {
                android.graphics.BitmapFactory.Options bounds =
                        new android.graphics.BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeFile(localPath, bounds);
                int sample = 1;
                while (Math.max(bounds.outWidth, bounds.outHeight)
                        / (sample * 2) >= 2560) {
                    sample *= 2;
                }
                android.graphics.BitmapFactory.Options opts =
                        new android.graphics.BitmapFactory.Options();
                opts.inSampleSize = sample;
                android.graphics.Bitmap bitmap = android.graphics
                        .BitmapFactory.decodeFile(localPath, opts);
                if (bitmap == null) { callback.onAfter(null); return; }
                int orientation = org.telegram.messenger.AndroidUtilities
                        .getImageOrientation(localPath).first;
                if (orientation != 0) {
                    android.graphics.Matrix matrix =
                            new android.graphics.Matrix();
                    matrix.postRotate(orientation);
                    bitmap = android.graphics.Bitmap.createBitmap(bitmap,
                            0, 0, bitmap.getWidth(), bitmap.getHeight(),
                            matrix, true);
                }
                java.io.ByteArrayOutputStream out =
                        new java.io.ByteArrayOutputStream();
                bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,
                        90, out);
                byte[] bytes = out.toByteArray();
                String prefix = chatUuid + "/" + client().getUserId();
                String path = FlashFiles.newPath(prefix,
                        "after.jpg", "image/jpeg");
                int w = bitmap.getWidth(), h = bitmap.getHeight();
                FlashFiles.upload("media", path, bytes, "image/jpeg",
                        () -> callback.onAfter(FlashFiles.mediaJson(
                                "media", path, "image/jpeg", w, h, 0,
                                bytes.length, "after.jpg", "photo")),
                        () -> callback.onAfter(null));
            } catch (Throwable e) {
                if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
                FileLog.e(e);
                callback.onAfter(null);
            }
        })).start();
    }

    static void uploadInputMedia(TLRPC.InputMedia input, String bucket, String prefix,
                                 MediaCallback callback) {
        // Spoiler / self-destruct TTL ride on every InputMedia; the old
        // path dropped both, so spoiler media arrived unspoiled and
        // TTL media never expired on the other account.
        uploadInputMediaInner(input, bucket, prefix, (media, kind) -> {
            if (media != null && input != null) {
                try {
                    if (input.spoiler) media.put("spoiler", true);
                    if (input.ttl_seconds > 0) {
                        media.put("ttl_seconds", input.ttl_seconds);
                    }
                    if (!media.has("kind")) media.put("kind", kind);
                } catch (Exception ignored) {}
            }
            callback.onMedia(media, kind);
        });
    }

    private static void uploadInputMediaInner(TLRPC.InputMedia input,
                                              String bucket, String prefix,
                                              MediaCallback callback) {
        if (input == null) { callback.onMedia(null, "text"); return; }
        if (input instanceof TLRPC.TL_inputMediaTodo) {
            // Checklist: was completely unhandled, so every checklist
            // send fell through to MEDIA_INVALID ("won't send").
            TLRPC.TL_inputMediaTodo todoInput =
                    (TLRPC.TL_inputMediaTodo) input;
            try {
                JSONObject media = todoJson(todoInput.todo);
                callback.onMedia(media, "todo");
            } catch (Exception e) {
                callback.onMedia(null, "todo");
            }
            return;
        }
        if (input instanceof TLRPC.TL_inputMediaDice) {
            String emoticon = ((TLRPC.TL_inputMediaDice) input).emoticon;
            if (emoticon == null || emoticon.isEmpty()) {
                emoticon = "\uD83C\uDFB2";
            }
            int max = diceMax(emoticon);
            int value = 1 + new java.util.Random().nextInt(max);
            try {
                JSONObject media = new JSONObject()
                        .put("kind", "dice")
                        .put("emoticon", emoticon)
                        .put("value", value);
                callback.onMedia(media, "dice");
            } catch (Exception e) {
                callback.onMedia(null, "dice");
            }
            return;
        }
        if (input instanceof TLRPC.TL_inputMediaStory) {
            TLRPC.TL_inputMediaStory storyInput =
                    (TLRPC.TL_inputMediaStory) input;
            peerIds(storyInput.peer, (authorId, chatId, peer) -> {
                try {
                    JSONObject media = new JSONObject()
                            .put("kind", "story")
                            .put("story_seq", storyInput.id);
                    String storyUuid = uuidForInt(storyInput.id);
                    if (storyUuid != null) media.put("story_id", storyUuid);
                    if (chatId != null) {
                        media.put("peer_id", chatId)
                             .put("peer_type",
                                     peer instanceof TLRPC.TL_peerChannel
                                             ? "channel" : "group");
                    } else if (authorId != null) {
                        media.put("peer_id", authorId)
                             .put("peer_type", "direct")
                             .put("peer_user", authorId);
                    }
                    callback.onMedia(media, "story");
                } catch (Exception e) {
                    callback.onMedia(null, "story");
                }
            });
            return;
        }
        if (input instanceof TLRPC.TL_inputMediaWebPage) {
            String url = ((TLRPC.TL_inputMediaWebPage) input).url;
            if (url == null || url.isEmpty()) {
                callback.onMedia(null, "webpage");
                return;
            }
            fetchWebPage(url, webpage -> {
                try {
                    JSONObject media = new JSONObject()
                            .put("kind", "webpage")
                            .put("webpage", webpage == null
                                    ? new JSONObject().put("url", url)
                                    : webpage);
                    callback.onMedia(media, "webpage");
                } catch (Exception e) {
                    callback.onMedia(null, "webpage");
                }
            });
            return;
        }
        if (input instanceof TLRPC.TL_inputMediaPhotoExternal) {
            String url = ((TLRPC.TL_inputMediaPhotoExternal) input).url;
            if (url == null || url.isEmpty()) {
                callback.onMedia(null, "photo");
                return;
            }
            try {
                JSONObject media = FlashFiles.mediaJson("external", url,
                        "image/jpeg", 0, 0, 0, 0, "", "photo");
                media.put("external_url", url);
                callback.onMedia(media, "photo");
            } catch (Exception e) {
                callback.onMedia(null, "photo");
            }
            return;
        }
        if (input instanceof TLRPC.TL_inputMediaPaidMedia) {
            TLRPC.TL_inputMediaPaidMedia paid =
                    (TLRPC.TL_inputMediaPaidMedia) input;
            if (paid.extended_media == null
                    || paid.extended_media.isEmpty()) {
                callback.onMedia(null, "paid_media");
                return;
            }
            // Single-item paid media (the composer shape): store the
            // inner media with its Stars price; multi-item albums go
            // through sendMultiMedia items individually.
            uploadInputMedia(paid.extended_media.get(0), bucket, prefix,
                    (media, kind) -> {
                        if (media != null) {
                            try {
                                media.put("paid_stars", paid.stars_amount);
                            } catch (Exception ignored) {}
                        }
                        callback.onMedia(media, kind);
                    });
            return;
        }
        if (input instanceof TLRPC.TL_inputMediaGame) {
            TLRPC.TL_inputMediaGame gameInput =
                    (TLRPC.TL_inputMediaGame) input;
            String shortName = "";
            String botUuid = null;
            if (gameInput.id instanceof TLRPC.TL_inputGameShortName) {
                TLRPC.TL_inputGameShortName byName =
                        (TLRPC.TL_inputGameShortName) gameInput.id;
                shortName = byName.short_name == null ? "" : byName.short_name;
                if (byName.bot_id != null) {
                    botUuid = uuidForLong(byName.bot_id.user_id);
                }
            } else if (gameInput.id != null) {
                botUuid = uuidForLong(gameInput.id.id);
            }
            final String name = shortName;
            String query = "select=*&limit=1"
                    + (botUuid == null ? "" : "&bot_id=eq." + botUuid)
                    + (name.isEmpty() ? ""
                            : "&short_name=eq." + FlashExtra.encode(name));
            client().select("bot_games", query,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject game = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            try {
                                JSONObject media = new JSONObject()
                                        .put("kind", "game")
                                        .put("short_name", name)
                                        .put("title", game == null ? name
                                                : game.optString("title", name))
                                        .put("description", game == null ? ""
                                                : game.optString(
                                                        "description", ""));
                                if (game != null) {
                                    media.put("game_id",
                                            game.optString("id", ""));
                                    if (game.optJSONObject("photo_media")
                                            != null) {
                                        media.put("photo_media",
                                                game.optJSONObject(
                                                        "photo_media"));
                                    }
                                    if (game.optJSONObject("animation_media")
                                            != null) {
                                        media.put("animation_media",
                                                game.optJSONObject(
                                                        "animation_media"));
                                    }
                                }
                                callback.onMedia(media, "game");
                            } catch (Exception e) {
                                callback.onMedia(null, "game");
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            callback.onMedia(null, "game");
                        }
                    });
            return;
        }
        if (input instanceof TLRPC.TL_inputMediaInvoice) {
            TLRPC.TL_inputMediaInvoice invoice =
                    (TLRPC.TL_inputMediaInvoice) input;
            try {
                long total = 0;
                String currency = "XTR";
                if (invoice.invoice != null) {
                    currency = invoice.invoice.currency == null
                            ? currency : invoice.invoice.currency;
                    if (invoice.invoice.prices != null) {
                        for (TLRPC.TL_labeledPrice price
                                : invoice.invoice.prices) {
                            total += price.amount;
                        }
                    }
                }
                JSONObject media = new JSONObject()
                        .put("kind", "invoice")
                        .put("title", invoice.title == null
                                ? "" : invoice.title)
                        .put("description", invoice.description == null
                                ? "" : invoice.description)
                        .put("currency", currency)
                        .put("total_amount", total)
                        .put("start_param", invoice.start_param == null
                                ? "" : invoice.start_param);
                if (invoice.photo != null && invoice.photo.url != null
                        && !invoice.photo.url.isEmpty()) {
                    media.put("photo_media", new JSONObject()
                            .put("external_url", invoice.photo.url)
                            .put("mime", invoice.photo.mime_type == null
                                    ? "image/jpeg"
                                    : invoice.photo.mime_type));
                }
                callback.onMedia(media, "invoice");
            } catch (Exception e) {
                callback.onMedia(null, "invoice");
            }
            return;
        }
        if (input instanceof TLRPC.TL_inputMediaPoll) {
            TLRPC.TL_inputMediaPoll pollInput = (TLRPC.TL_inputMediaPoll) input;
            try {
                JSONObject media = new JSONObject().put("kind", "poll");
                if (pollInput.poll != null) {
                    media.put("question", pollInput.poll.question == null ? ""
                            : pollInput.poll.question.text);
                    if (pollInput.poll.question != null
                            && pollInput.poll.question.entities != null
                            && !pollInput.poll.question.entities.isEmpty()) {
                        media.put("question_entities", entitiesJson(
                                pollInput.poll.question.entities));
                    }
                    JSONArray options = new JSONArray();
                    JSONArray optionEntities = new JSONArray();
                    boolean anyOptionEntities = false;
                    for (TLRPC.PollAnswer answer : pollInput.poll.answers) {
                        options.put(answer.text == null ? "" : answer.text.text);
                        if (answer.text != null
                                && answer.text.entities != null
                                && !answer.text.entities.isEmpty()) {
                            optionEntities.put(
                                    entitiesJson(answer.text.entities));
                            anyOptionEntities = true;
                        } else {
                            optionEntities.put(new JSONArray());
                        }
                    }
                    media.put("options", options)
                         .put("is_anonymous", !pollInput.poll.public_voters)
                         .put("allows_multiple", pollInput.poll.multiple_choice)
                         .put("is_quiz", pollInput.poll.quiz)
                         .put("open_answers", pollInput.poll.open_answers)
                         .put("revoting_disabled",
                                 pollInput.poll.revoting_disabled)
                         .put("shuffle_answers",
                                 pollInput.poll.shuffle_answers)
                         .put("hide_results_until_close",
                                 pollInput.poll.hide_results_until_close)
                         .put("subscribers_only",
                                 pollInput.poll.subscribers_only)
                         .put("is_closed", pollInput.poll.closed);
                    if (anyOptionEntities) {
                        media.put("option_entities", optionEntities);
                    }
                    if (pollInput.correct_answers != null
                            && !pollInput.correct_answers.isEmpty()) {
                        JSONArray correct = new JSONArray();
                        for (Integer answer : pollInput.correct_answers) {
                            if (answer != null) correct.put(answer.intValue());
                        }
                        media.put("correct_options", correct);
                        media.put("correct_option",
                                pollInput.correct_answers.get(0));
                    }
                    if (pollInput.solution != null
                            && !pollInput.solution.isEmpty()) {
                        media.put("explanation", pollInput.solution);
                    }
                    if (pollInput.solution_entities != null
                            && !pollInput.solution_entities.isEmpty()) {
                        media.put("explanation_entities",
                                entitiesJson(pollInput.solution_entities));
                    }
                    if (pollInput.poll.close_period > 0) {
                        media.put("close_period", pollInput.poll.close_period);
                    }
                    if (pollInput.poll.close_date > 0) {
                        media.put("close_date", pollInput.poll.close_date);
                    }
                }
                // Attached description / per-answer / solution media:
                // upload each through the same pipeline and store the
                // snapshots, or polls with media silently lost it.
                ArrayList<TLRPC.InputMedia> attached =
                        new ArrayList<>();
                ArrayList<String> attachedKeys = new ArrayList<>();
                if (pollInput.attached_media != null) {
                    attached.add(pollInput.attached_media);
                    attachedKeys.add("attached_media");
                }
                if (pollInput.solution_media != null) {
                    attached.add(pollInput.solution_media);
                    attachedKeys.add("solution_media");
                }
                JSONArray answerMedia = new JSONArray();
                boolean anyAnswerMedia = false;
                if (pollInput.poll != null) {
                    for (int i = 0; i < pollInput.poll.answers.size(); i++) {
                        TLRPC.PollAnswer answer =
                                pollInput.poll.answers.get(i);
                        if (answer.input_media != null) {
                            attached.add(answer.input_media);
                            attachedKeys.add("answer:" + i);
                            anyAnswerMedia = true;
                        }
                        answerMedia.put(new JSONObject());
                    }
                }
                if (attached.isEmpty()) {
                    callback.onMedia(media, "poll");
                    return;
                }
                final int[] remaining = {attached.size()};
                final boolean hasAnswerMedia = anyAnswerMedia;
                for (int i = 0; i < attached.size(); i++) {
                    final String key = attachedKeys.get(i);
                    uploadInputMedia(attached.get(i), bucket, prefix,
                            (attachedJson, attachedKind) -> {
                                try {
                                    if (attachedJson != null) {
                                        if (key.startsWith("answer:")) {
                                            int index = Integer.parseInt(
                                                    key.substring(7));
                                            answerMedia.put(index,
                                                    attachedJson);
                                        } else {
                                            media.put(key, attachedJson);
                                        }
                                    }
                                } catch (Exception ignored) {}
                                if (--remaining[0] == 0) {
                                    try {
                                        if (hasAnswerMedia) {
                                            media.put("answer_media",
                                                    answerMedia);
                                        }
                                    } catch (Exception ignored) {}
                                    callback.onMedia(media, "poll");
                                }
                            });
                }
            } catch (Exception e) {
                callback.onMedia(null, "poll");
            }
            return;
        }
        if (input instanceof TLRPC.TL_inputMediaGeoPoint
                || input instanceof TLRPC.TL_inputMediaGeoLive
                || input instanceof TLRPC.TL_inputMediaVenue) {
            // Plain location is TL_inputMediaGeoPoint; only GeoLive /
            // Venue were handled, so an ordinary location send fell
            // through to MEDIA_INVALID.
            try {
                JSONObject media = new JSONObject().put("kind", "location");
                if (input.geo_point != null) {
                    media.put("lat", input.geo_point.lat)
                         .put("long", input.geo_point._long);
                    if (input.geo_point.accuracy_radius > 0) {
                        media.put("accuracy_radius",
                                input.geo_point.accuracy_radius);
                    }
                }
                if (input instanceof TLRPC.TL_inputMediaVenue) {
                    media.put("title", input.title == null ? "" : input.title)
                         .put("address",
                                 input.address == null ? "" : input.address)
                         .put("provider",
                                 input.provider == null ? "" : input.provider)
                         .put("venue_id",
                                 input.venue_id == null ? "" : input.venue_id)
                         .put("venue_type", input.venue_type == null
                                 ? "" : input.venue_type);
                }
                if (input instanceof TLRPC.TL_inputMediaGeoLive) {
                    media.put("live", !input.stopped && input.period > 0)
                         .put("period", input.period)
                         .put("heading", input.heading)
                         .put("proximity_notification_radius",
                                 input.proximity_notification_radius)
                         .put("live_started_at",
                                 System.currentTimeMillis() / 1000);
                }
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
                    boolean mp4 = url.toLowerCase().contains(".mp4");
                    JSONObject media = FlashFiles.mediaJson("external", url,
                            mp4 ? "video/mp4" : "image/gif",
                            320, 240, 0, 0, "", "gif");
                    media.put("external_url", url);
                    media.put("animated", true);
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
            final String refKind = kind;
            if (itemUuid != null) {
                client().select("sticker_items",
                        "id=eq." + itemUuid + "&select=*",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject item = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                if (item == null
                                        || item.optString("path", "").isEmpty()) {
                                    referenceFallback(ref, refKind, callback);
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
                                    // Pack identity + premium/mask
                                    // travel with the message so the
                                    // receiver can open/add the pack
                                    // and animated typing holds in
                                    // secret chats too.
                                    media.put("stickerset_id",
                                            longId(item.optString(
                                                    "pack_id", "")));
                                    media.put("stickerset_item_id",
                                            item.optString("id", ""));
                                    media.put("free", item.optBoolean(
                                            "is_free", true));
                                    media.put("text_color",
                                            item.optBoolean(
                                                    "text_color", false));
                                    media.put("mask", item.optBoolean(
                                            "is_mask", false));
                                } catch (Exception ignored) {}
                                // Short name needs the pack row; the
                                // id above already opens the pack,
                                // so this is best-effort enrichment
                                // only when already cached by path
                                // lookup below is skipped to keep
                                // send latency original-like.
                                callback.onMedia(media, itemKind);
                            }
                            @Override public void onError(int code, String msg) {
                                referenceFallback(ref, refKind, callback);
                            }
                        });
                return;
            }
            referenceFallback(ref, kind, callback);
            return;
        }
        byte[] bytes = FlashFiles.assemble(file);
        if (bytes == null) { callback.onMedia(null, "file"); return; }
        // Strip parameters ("audio/ogg; codecs=opus"): the raw value
        // was stored as the document mime and sent as the Storage
        // content-type, which the original voice cell does not match.
        String rawMime = FlashFiles.mime(file.name, input.mime_type);
        String mime = rawMime == null ? "application/octet-stream"
                : rawMime.split(";")[0].trim().toLowerCase();
        String kind = kindFor(input, mime, file.name);
        int width = 0, height = 0;
        long durationMs = 0;
        String waveform = null;
        String title = null;
        String performer = null;
        String stickerEmoji = null;
        boolean stickerMask = false;
        String stickerSetShortName = null;
        long stickerSetId = 0;
        if (input.attributes != null) {
            for (TLRPC.DocumentAttribute attribute : input.attributes) {
                if (attribute.w > 0) width = attribute.w;
                if (attribute.h > 0) height = attribute.h;
                if (attribute.duration > 0) {
                    durationMs = (long) (attribute.duration * 1000);
                }
                if (attribute instanceof TLRPC.TL_documentAttributeSticker) {
                    kind = "sticker";
                    stickerEmoji = attribute.alt;
                    stickerMask = attribute.mask;
                    if (attribute.stickerset instanceof
                            TLRPC.TL_inputStickerSetShortName) {
                        stickerSetShortName = ((TLRPC
                                .TL_inputStickerSetShortName)
                                attribute.stickerset).short_name;
                    } else if (attribute.stickerset instanceof
                            TLRPC.TL_inputStickerSetID) {
                        stickerSetId = ((TLRPC.TL_inputStickerSetID)
                                attribute.stickerset).id;
                    }
                }
                if (attribute instanceof TLRPC.TL_documentAttributeCustomEmoji) {
                    kind = "custom_emoji";
                    stickerEmoji = attribute.alt;
                    if (attribute.stickerset instanceof
                            TLRPC.TL_inputStickerSetShortName) {
                        stickerSetShortName = ((TLRPC
                                .TL_inputStickerSetShortName)
                                attribute.stickerset).short_name;
                    } else if (attribute.stickerset instanceof
                            TLRPC.TL_inputStickerSetID) {
                        stickerSetId = ((TLRPC.TL_inputStickerSetID)
                                attribute.stickerset).id;
                    }
                }
                if (attribute instanceof
                        TLRPC.TL_documentAttributeAnimated
                        && !"sticker".equals(kind)
                        && !"custom_emoji".equals(kind)) {
                    // Animated attribute is the GIF marker for
                    // mp4/webm GIFs (kindFor alone typed them video).
                    kind = "gif";
                }
                if (attribute instanceof
                        TLRPC.TL_documentAttributeAudio) {
                    kind = attribute.voice ? "voice" : "audio";
                } else if (attribute.voice) kind = "voice";
                if (attribute.round_message) kind = "video_note";
                // Waveform/title/performer were dropped here, so the
                // receiver's voice bubble had no waveform/progress
                // shape even when the upload itself succeeded.
                if (attribute.waveform != null
                        && attribute.waveform.length > 0) {
                    waveform = android.util.Base64.encodeToString(
                            attribute.waveform,
                            android.util.Base64.NO_WRAP);
                }
                if (attribute.title != null
                        && !attribute.title.isEmpty()) {
                    title = attribute.title;
                }
                if (attribute.performer != null
                        && !attribute.performer.isEmpty()) {
                    performer = attribute.performer;
                }
            }
        }
        if ("voice".equals(kind) && !mime.startsWith("audio/")) {
            mime = "audio/ogg";
        }
        final int finalWidth = width;
        final int finalHeight = height;
        final long finalDuration = durationMs;
        final String finalKind = kind;
        final String finalMime = mime;
        final String finalWaveform = waveform;
        final String finalTitle = title;
        final String finalPerformer = performer;
        final String finalEmoji = stickerEmoji;
        final boolean finalMask = stickerMask;
        final String finalSetShortName = stickerSetShortName;
        final long finalSetId = stickerSetId;
        String path = FlashFiles.newPath(prefix, file.name, mime);
        FlashFiles.upload(bucket, path, bytes, mime, () -> {
            FlashFiles.forget(file);
            JSONObject media = FlashFiles.mediaJson(bucket, path,
                    finalMime, finalWidth, finalHeight, finalDuration,
                    bytes.length, file.name, finalKind);
            try {
                if (finalWaveform != null) {
                    media.put("waveform", finalWaveform);
                }
                if (finalTitle != null) media.put("title", finalTitle);
                if (finalPerformer != null) {
                    media.put("performer", finalPerformer);
                }
                if (finalEmoji != null && !finalEmoji.isEmpty()) {
                    media.put("emoji", finalEmoji);
                }
                if (finalMask) media.put("mask", true);
                if (finalSetShortName != null
                        && !finalSetShortName.isEmpty()) {
                    media.put("stickerset_short_name",
                            finalSetShortName);
                }
                if (finalSetId != 0) {
                    media.put("stickerset_id", finalSetId);
                }
                if ("gif".equals(finalKind)) {
                    media.put("animated", true);
                }
            } catch (Exception ignored) {}
            uploadThumb(input, bucket, prefix, media,
                    () -> callback.onMedia(media, finalKind));
        }, () -> callback.onMedia(null, finalKind));
    }

    /** Upload the InputMedia thumbnail (video/video-note cover) as its
     *  own object and record it on the media json. Best-effort: a
     *  missing/failed thumb never fails the send itself. */
    private static void uploadThumb(TLRPC.InputMedia input, String bucket,
                                    String prefix, JSONObject media,
                                    Runnable done) {
        try {
            TLRPC.InputFile thumb = input == null ? null : input.thumb;
            byte[] thumbBytes = thumb == null
                    ? null : FlashFiles.assemble(thumb);
            if (thumbBytes == null || thumbBytes.length == 0) {
                done.run();
                return;
            }
            String thumbMime = FlashFiles.mime(thumb.name, "image/jpeg")
                    .split(";")[0].trim().toLowerCase();
            if (!thumbMime.startsWith("image/")) thumbMime = "image/jpeg";
            String thumbPath = FlashFiles.newPath(prefix, thumb.name,
                    thumbMime);
            final String finalThumbMime = thumbMime;
            FlashFiles.upload(bucket, thumbPath, thumbBytes, thumbMime,
                    () -> {
                        FlashFiles.forget(thumb);
                        try {
                            media.put("thumb_bucket", bucket)
                                 .put("thumb_path", thumbPath)
                                 .put("thumb_mime", finalThumbMime)
                                 .put("thumb_size_bytes",
                                         thumbBytes.length)
                                 .put("thumb_width",
                                         media.optInt("width", 320))
                                 .put("thumb_height",
                                         media.optInt("height", 320));
                        } catch (Exception ignored) {}
                        done.run();
                    }, done);
        } catch (Exception e) {
            done.run();
        }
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
            else if (mime.equals("video/webm")
                    && ref[7] != null && ref[7].toLowerCase()
                            .contains("sticker")) resolved = "sticker";
            else if (mime.startsWith("video/")) resolved = "video";
            else if (mime.startsWith("audio/")) resolved = "audio";
            else if (mime.startsWith("image/")) resolved = "photo";
        }
        final String resolvedKind = resolved;
        // Re-send by reference (saved voice/sticker/GIF, forward-as-copy):
        // the reference alone cannot tell a WebP sticker from a photo or
        // a voice note from music, and carries no waveform. Recover the
        // stored media json of the original message by path; fall back
        // to the reference shape when no row matches.
        if ("media".equals(ref[0]) && ref[1] != null && !ref[1].isEmpty()) {
            client().select("messages",
                    "media->>path=eq." + FlashExtra.encode(ref[1])
                            + "&deleted_at=is.null&select=media,kind&limit=1",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            JSONObject stored = row == null ? null
                                    : row.optJSONObject("media");
                            if (stored != null
                                    && ref[1].equals(stored.optString(
                                            "path", ""))) {
                                String storedKind = FlashFiles
                                        .effectiveKind(stored,
                                                cleanText(row.optString(
                                                        "kind", null)));
                                try { stored.put("kind", storedKind); }
                                catch (Exception ignored) {}
                                callback.onMedia(stored,
                                        storedKind == null ? resolvedKind
                                                : storedKind);
                                return;
                            }
                            callback.onMedia(FlashFiles.mediaJson(ref[0],
                                    ref[1], ref[2], parseInt(ref[4]),
                                    parseInt(ref[5]), parseLong(ref[6]),
                                    parseLong(ref[3]), ref[7],
                                    resolvedKind), resolvedKind);
                        }
                        @Override public void onError(int code, String msg) {
                            callback.onMedia(FlashFiles.mediaJson(ref[0],
                                    ref[1], ref[2], parseInt(ref[4]),
                                    parseInt(ref[5]), parseLong(ref[6]),
                                    parseLong(ref[3]), ref[7],
                                    resolvedKind), resolvedKind);
                        }
                    });
            return;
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

    private static String kindFor(TLRPC.InputMedia input, String mime,
                                  String name) {
        if (input instanceof TLRPC.TL_inputMediaUploadedPhoto
                || input instanceof TLRPC.TL_inputMediaPhoto) return "photo";
        if (mime == null || "application/octet-stream".equals(mime)) {
            // Pickers hand some mp3/m4a files over as octet-stream;
            // the extension is the truth the original cell uses.
            String ext = FlashFiles.extension(name, null);
            if (".mp3".equals(ext) || ".m4a".equals(ext)
                    || ".aac".equals(ext) || ".flac".equals(ext)
                    || ".wav".equals(ext) || ".ogg".equals(ext)
                    || ".opus".equals(ext)) return "audio";
            if (".mp4".equals(ext) || ".mkv".equals(ext)
                    || ".webm".equals(ext)) return "video";
            return "file";
        }
        if (mime.contains("tgsticker") || mime.contains("tgsdice")) {
            return "sticker";
        }
        if (mime.startsWith("image/gif")) return "gif";
        if (mime.startsWith("image/")) return "photo";
        if (mime.startsWith("video/")) return "video";
        if (mime.startsWith("audio/")) return "audio";
        return "file";
    }

    /** Deliver messages newer than afterSeq in one chat (bot/business
     *  auto-replies inserted by server triggers during send). Same
     *  dedup + update shape as realtime INSERT, so whichever arrives
     *  first wins and the other is dropped. */
    static void fetchNewerMessages(String chatUuid, TLRPC.Peer peer,
                                   int afterSeq) {
        fetchNewerMessages(chatUuid, peer, afterSeq, 0);
    }

    private static void fetchNewerMessages(String chatUuid,
            TLRPC.Peer peer, int afterSeq, int attempt) {
        if (chatUuid == null || peer == null || afterSeq <= 0) return;
        client().select("messages",
                "chat_id=eq." + chatUuid + "&seq=gt." + afterSeq
                        + "&deleted_at=is.null&order=seq.asc&limit=20"
                        + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        if (rows.length() == 0 && attempt < 3) {
                            // Bot reply may land a beat after the
                            // send response, or realtime may be down:
                            // keep checking briefly so it paints in
                            // the open chat without exit/re-enter
                            // (BotFather, 2026-12-24). Id dedup makes
                            // the realtime copy harmless.
                            long delay = attempt == 0 ? 800
                                    : attempt == 1 ? 2000 : 4000;
                            FlashGuard.delayed(
                                    "bot-reply-" + chatUuid + "-" + afterSeq,
                                    delay,
                                    () -> fetchNewerMessages(chatUuid, peer,
                                            afterSeq, attempt + 1));
                            return;
                        }
                        String type = chatTypeOf(chatUuid);
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            registerMessageRow(row);
                            if (seenMessageIds[currentAccount()]
                                    .contains(row.optString("id"))) {
                                continue;
                            }
                            // Build BEFORE consuming dedup: a throw
                            // in toMessage after the seen mark lost
                            // the reply for the session (realtime
                            // copy dropped as duplicate).
                            TLRPC.Message message = toMessage(row, peer);
                            if (!seenMessageIds[currentAccount()].add(row.optString("id"))) {
                                continue;
                            }
                            message.unread = true;
                            TLRPC.TL_updates updates =
                                    new TLRPC.TL_updates();
                            if ("channel".equals(type)) {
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
                            // No reply-inference read marker (see
                            // realtime path): bot replies are derived
                            // server-side in get_dialogs_full only.
                            String sender = cleanText(
                                    row.optString("sender_id", null));
                            if (sender == null) {
                                pushUpdates(updates);
                            } else {
                                ArrayList<String> ids = new ArrayList<>();
                                ids.add(sender);
                                loadProfiles(ids, users -> {
                                    updates.users.addAll(users);
                                    pushUpdates(updates);
                                });
                            }
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        // A failed immediacy fetch must not silently
                        // fall back to a possibly dead socket: retry
                        // on the same schedule as the empty case.
                        FileLog.e("FlashBridge fetchNewer failed: " + msg);
                        if (attempt < 3) {
                            long delay = attempt == 0 ? 800
                                    : attempt == 1 ? 2000 : 4000;
                            FlashGuard.delayed(
                                    "bot-reply-" + chatUuid + "-" + afterSeq,
                                    delay,
                                    () -> fetchNewerMessages(chatUuid, peer,
                                            afterSeq, attempt + 1));
                        }
                    }
                });
    }


    /**
     * Inline-button (BotFather menu) result delivery: the callback RPC
     * edits the tapped menu message or inserts the next prompt, and
     * previously only the realtime socket repainted the open chat --
     * a dead/expired join meant the tap looked ignored until
     * exit/re-enter. Fetch the exact result row the RPC returned and
     * merge it through the same edit/insert path as realtime; edit
     * repaints are idempotent and insert dedup is by message id, so
     * the realtime copy arriving too is harmless. Order is the
     * server seq, never arrival order.
     */
    static void deliverBotCallbackMessage(String chatUuid,
            TLRPC.Peer peer, String tappedUuid, String resultUuid,
            int tappedSeq) {
        if (chatUuid == null || peer == null) return;
        cachePeer(chatUuid,
                chatTypeOf(chatUuid) == null ? "direct"
                        : chatTypeOf(chatUuid), peer);
        if (resultUuid == null) {
            // No result id (older server / refused tap): anything
            // newer than the tapped message still paints now.
            if (tappedSeq > 0) {
                fetchNewerMessages(chatUuid, peer, tappedSeq);
            }
            return;
        }
        loadMessageRow(resultUuid, row -> {
            if (row == null) {
                if (tappedSeq > 0) {
                    fetchNewerMessages(chatUuid, peer, tappedSeq);
                }
                return;
            }
            if (resultUuid.equals(tappedUuid)) {
                handleRealtimeChange("messages", "UPDATE", row, null);
            } else {
                handleRealtimeChange("messages", "INSERT", row, null);
                // A confirm action can also insert follow-up rows
                // after the result; sweep the window after it.
                long seq = row.optLong("seq", 0);
                if (seq > 0 && seq <= Integer.MAX_VALUE) {
                    fetchNewerMessages(chatUuid, peer, (int) seq);
                }
            }
        });
    }

    // ---------- rich message / rich quote serialization ----------
    // Original TL payloads ride base64 in messages.media jsonb
    // (media.rich / media.quote.rich): no schema change, forward
    // copies media verbatim, edit replaces it, history/realtime/
    // search all funnel through toMessage. Flat text is stored
    // alongside for dialog preview, search and quote fallback.

    static String tlToBase64(TLObject object) {
        if (object == null) return null;
        SerializedData data = null;
        try {
            data = new SerializedData(object.getObjectSize());
            object.serializeToStream(data);
            return android.util.Base64.encodeToString(
                    data.toByteArray(), android.util.Base64.NO_WRAP);
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        } finally {
            if (data != null) data.cleanup();
        }
    }

    private static SerializedData base64ToTl(String encoded) {
        if (encoded == null || encoded.isEmpty()) return null;
        try {
            byte[] bytes = android.util.Base64.decode(
                    encoded, android.util.Base64.NO_WRAP);
            // Sanity cap: a rich payload is blocks + references, never
            // megabytes of inline media.
            if (bytes.length == 0 || bytes.length > 2_000_000) return null;
            return new SerializedData(bytes);
        } catch (Exception e) {
            return null;
        }
    }

    /** Flat text of a rich body (table cells, headings, checklist
     *  items in document order), for preview/search/quote. */
    static String richFlatText(TL_iv.TL_inputRichMessage input) {
        if (input == null) return "";
        TL_iv.RichMessage rich = new TL_iv.RichMessage();
        rich.rtl = input.rtl;
        rich.blocks = input.blocks;
        return richFlatText(rich);
    }

    static String richFlatText(TL_iv.RichMessage rich) {
        if (rich == null) return "";
        try {
            String flat = org.telegram.messenger.RichQuote.flatText(
                    org.telegram.messenger.RichQuote.collectNodes(rich),
                    null);
            return flat == null ? "" : flat;
        } catch (Exception e) {
            return "";
        }
    }

    static JSONObject richJson(TL_iv.TL_inputRichMessage input) {
        if (input == null) return null;
        String encoded = tlToBase64(input);
        if (encoded == null) return null;
        try {
            return new JSONObject()
                    .put("v", 1)
                    .put("tl", encoded)
                    .put("flat", richFlatText(input));
        } catch (Exception e) {
            return null;
        }
    }

    static TL_iv.RichMessage richFromJson(JSONObject rich) {
        if (rich == null) return null;
        SerializedData data = base64ToTl(rich.optString("tl", null));
        if (data == null) return null;
        try {
            int constructor = data.readInt32(false);
            if (constructor == TL_iv.RichMessage.constructor) {
                return TL_iv.RichMessage.TLdeserialize(
                        data, constructor, false);
            }
            TL_iv.TL_inputRichMessage input =
                    TL_iv.TL_inputRichMessage.TLdeserialize(
                            data, constructor, false);
            if (input == null) return null;
            TL_iv.RichMessage result = new TL_iv.RichMessage();
            result.rtl = input.rtl;
            result.blocks = input.blocks == null
                    ? new ArrayList<>() : input.blocks;
            // Input photo/document references become the photo/
            // document objects the original rich layout looks up by
            // id in blocks (pageBlockPhoto.photo_id etc.).
            if (input.photos != null) {
                for (TLRPC.InputPhoto photo : input.photos) {
                    if (photo == null) continue;
                    TLRPC.TL_photo converted = new TLRPC.TL_photo();
                    converted.id = photo.id;
                    converted.access_hash = photo.access_hash;
                    converted.file_reference = photo.file_reference;
                    converted.date = (int) (System.currentTimeMillis()
                            / 1000);
                    result.photos.add(converted);
                }
            }
            if (input.documents != null) {
                for (TLRPC.InputDocument document : input.documents) {
                    if (document == null) continue;
                    TLRPC.TL_document converted =
                            new TLRPC.TL_document();
                    converted.id = document.id;
                    converted.access_hash = document.access_hash;
                    converted.file_reference = document.file_reference;
                    converted.mime_type = "";
                    converted.file_name = "";
                    result.documents.add(converted);
                }
            }
            return result;
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        } finally {
            data.cleanup();
        }
    }

    private static JSONArray quoteRichJson(
            ArrayList<TL_iv.RichText> fragments) {
        if (fragments == null || fragments.isEmpty()) return null;
        JSONArray result = new JSONArray();
        for (TL_iv.RichText fragment : fragments) {
            String encoded = tlToBase64(fragment);
            if (encoded != null) result.put(encoded);
        }
        return result.length() == 0 ? null : result;
    }

    private static ArrayList<TL_iv.RichText> quoteRichFromJson(
            JSONObject quote) {
        JSONArray encoded = quote == null ? null
                : quote.optJSONArray("rich");
        if (encoded == null || encoded.length() == 0) return null;
        ArrayList<TL_iv.RichText> result = new ArrayList<>();
        for (int i = 0; i < encoded.length(); i++) {
            SerializedData data = base64ToTl(encoded.optString(i, null));
            if (data == null) continue;
            try {
                TL_iv.RichText fragment = TL_iv.RichText.TLdeserialize(
                        data, data.readInt32(false), false);
                if (fragment != null) result.add(fragment);
            } catch (Exception ignored) {
            } finally {
                data.cleanup();
            }
        }
        return result.isEmpty() ? null : result;
    }

    private static TLRPC.Peer peerForDialogId(long dialogId) {
        if (dialogId > 0) {
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = dialogId;
            return peer;
        }
        if (dialogId < 0) {
            try {
                TLRPC.Chat chat = MessagesController.getInstance(
                        currentAccount()).getChat(-dialogId);
                if (chat != null && (chat.megagroup || chat.broadcast
                        || chat.forum)) {
                    TLRPC.TL_peerChannel peer =
                            new TLRPC.TL_peerChannel();
                    peer.channel_id = -dialogId;
                    return peer;
                }
            } catch (Exception ignored) {}
            TLRPC.TL_peerChat peer = new TLRPC.TL_peerChat();
            peer.chat_id = -dialogId;
            return peer;
        }
        return null;
    }

    private static long dialogIdOfInputPeer(TLRPC.InputPeer input) {
        if (input instanceof TLRPC.TL_inputPeerUser) {
            return ((TLRPC.TL_inputPeerUser) input).user_id;
        }
        if (input instanceof TLRPC.TL_inputPeerChat) {
            return -((TLRPC.TL_inputPeerChat) input).chat_id;
        }
        if (input instanceof TLRPC.TL_inputPeerChannel) {
            return -((TLRPC.TL_inputPeerChannel) input).channel_id;
        }
        if (input instanceof TLRPC.TL_inputPeerSelf) {
            try {
                return UserConfig.getInstance(currentAccount())
                        .getClientUserId();
            } catch (Exception ignored) {}
        }
        return 0;
    }

    static void sendMessageFull(TLRPC.InputPeer input, String text,
                                TLRPC.InputReplyTo replyTo,
                                ArrayList<TLRPC.MessageEntity> entities,
                                boolean silent, int scheduleDate,
                                RequestDelegate cb) {
        sendMessageFull(input, text, replyTo, entities, silent,
                scheduleDate, 0, 0, false, false, cb);
    }

    static void sendMessageFull(TLRPC.InputPeer input, String text,
                                TLRPC.InputReplyTo replyTo,
                                ArrayList<TLRPC.MessageEntity> entities,
                                boolean silent, int scheduleDate,
                                long randomId, long effect,
                                RequestDelegate cb) {
        sendMessageFull(input, text, replyTo, entities, silent,
                scheduleDate, randomId, effect, false, false, cb);
    }

    static void sendMessageFull(TLRPC.InputPeer input, String text,
                                TLRPC.InputReplyTo replyTo,
                                ArrayList<TLRPC.MessageEntity> entities,
                                boolean silent, int scheduleDate,
                                long randomId, long effect,
                                boolean noWebpage, boolean invertMedia,
                                RequestDelegate cb) {
        sendMessageFull(input, text, replyTo, entities, silent,
                scheduleDate, randomId, effect, noWebpage, invertMedia,
                null, cb);
    }

    static void sendMessageFull(TLRPC.InputPeer input, String text,
                                TLRPC.InputReplyTo replyTo,
                                ArrayList<TLRPC.MessageEntity> entities,
                                boolean silent, int scheduleDate,
                                long randomId, long effect,
                                boolean noWebpage, boolean invertMedia,
                                TL_iv.TL_inputRichMessage richMessage,
                                RequestDelegate cb) {
        resolveChat(input, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                JSONObject media = new JSONObject();
                String bodyText = text;
                try {
                    if (invertMedia) media.put("invert_media", true);
                    if (richMessage != null) {
                        // Rich body (table etc.): req.message is ""
                        // and the whole payload is rich_message, which
                        // was dropped here -- the server row was empty
                        // text, the recipient/history bubble collapsed,
                        // and quoting it had nothing to quote.
                        JSONObject rich = richJson(richMessage);
                        if (rich != null) {
                            media.put("kind", "rich");
                            media.put("rich", rich);
                            bodyText = rich.optString("flat", "");
                        } else {
                            media.put("kind", "text");
                        }
                    } else {
                        media.put("kind", "text");
                    }
                } catch (Exception ignored) {}
                final String sendText = bodyText;
                String url = richMessage != null || noWebpage ? null
                        : firstUrl(text, entities);
                if (url == null) {
                    sendToChat(chatUuid, peer, sendText, "text", media,
                            replyTo, entities, silent, scheduleDate, null,
                            randomId, effect, cb);
                    return;
                }
                // Link preview is stored with the message so every
                // account renders the original webpage bubble; a dead
                // link still sends as plain text.
                // Link preview races a 2.5 s budget: a slow/dead site
                // used to hold the pending bubble on the clock for up
                // to the 120 s raw read timeout. Preview is stored
                // with the message when it lands in time; otherwise
                // the message sends as plain text with the link.
                java.util.concurrent.atomic.AtomicBoolean previewDone =
                        new java.util.concurrent.atomic.AtomicBoolean(false);
                Runnable sendWithPreview = () -> {
                    if (!previewDone.compareAndSet(false, true)) return;
                    sendToChat(chatUuid, peer, sendText, "text", media,
                            replyTo, entities, silent, scheduleDate, null,
                            randomId, effect, cb);
                };
                FlashGuard.delayed("link-preview-budget", 2500,
                        sendWithPreview);
                fetchWebPage(url, webpage -> {
                    if (webpage != null && !previewDone.get()) {
                        try { media.put("webpage", webpage); }
                        catch (Exception ignored) {}
                    }
                    sendWithPreview.run();
                });
            }
            @Override public void onError() { err(cb, 400, "PEER_ID_INVALID"); }
            @Override public void onError(int code, String msg) {
                errResolve(cb, code, msg);
            }
        });
    }

    static void sendToChat(String chatUuid, TLRPC.Peer peer, String text, String kind,
                           JSONObject media, TLRPC.InputReplyTo replyTo,
                           ArrayList<TLRPC.MessageEntity> entities, boolean silent,
                           int scheduleDate, String groupedId, RequestDelegate cb) {
        sendToChat(chatUuid, peer, text, kind, media, replyTo, entities,
                silent, scheduleDate, groupedId, 0, 0, cb);
    }

    // Per-chat send FIFO: server seq is assigned at insert, so two
    // sends racing (first retrying on a network blip, second landing
    // first) arrived out of order. Serialize sends per chat like the
    // original queue; different chats still send in parallel. The
    // queue releases on the ack callback (success or error), with a
    // watchdog so a lost callback can never wedge the chat forever.
    private static final Map<String, java.util.ArrayDeque<Runnable>>
            sendQueues = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Set<String> sendActive =
            java.util.Collections.newSetFromMap(
                    new java.util.concurrent.ConcurrentHashMap<>());

    private static void drainSendQueue(String queueKey) {
        Runnable next;
        synchronized (sendQueues) {
            java.util.ArrayDeque<Runnable> queue =
                    sendQueues.get(queueKey);
            next = queue == null ? null : queue.poll();
            if (next == null) sendActive.remove(queueKey);
        }
        if (next != null) next.run();
    }

    static void sendToChat(String chatUuid, TLRPC.Peer peer, String text, String kind,
                           JSONObject media, TLRPC.InputReplyTo replyTo,
                           ArrayList<TLRPC.MessageEntity> entities, boolean silent,
                           int scheduleDate, String groupedId, long randomId,
                           long effect, RequestDelegate cb) {
        if (chatUuid == null) {
            sendToChatInner(chatUuid, peer, text, kind, media, replyTo,
                    entities, silent, scheduleDate, groupedId, randomId,
                    effect, cb);
            return;
        }
        // Per account+chat: A and B in the same group each send as
        // themselves. The queued task also re-binds its account when
        // drained, because drain runs on the previous sender's
        // callback thread (bound to that sender's account) -- an
        // unbound queued send went out AS the other account.
        final int sendAccount = currentAccount();
        final String queueKey = sendAccount + ":" + chatUuid;
        Runnable task = () -> FlashSupabaseClient.withAccount(
                sendAccount, () -> {
            java.util.concurrent.atomic.AtomicBoolean released =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            java.util.concurrent.atomic.AtomicBoolean delivered =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            long sendStartedAt = System.currentTimeMillis();
            Runnable release = () -> {
                if (released.compareAndSet(false, true)) {
                    drainSendQueue(queueKey);
                }
            };
            FileLog.d("FlashBridge send start account=" + sendAccount
                    + " kind=" + kind);
            // Watchdog ANSWERS the callback (once) and releases the
            // queue: releasing alone left the pending bubble in
            // "sending" for an hour when the ack was lost. 90 s sits
            // above the 75 s send_message total deadline plus the
            // reply-resolve/attach steps; the original unsent queue
            // / user retry re-sends with the same random_id, which
            // the server dedups.
            FlashGuard.delayed("send-queue-watchdog-" + chatUuid,
                    90_000, () -> {
                        if (delivered.compareAndSet(false, true)) {
                            FileLog.e("FlashBridge send watchdog"
                                    + " account=" + sendAccount
                                    + " kind=" + kind + " afterMs="
                                    + (System.currentTimeMillis()
                                    - sendStartedAt));
                            try {
                                err(cb, 408, "FLASH_SEND_TIMEOUT");
                            } finally {
                                release.run();
                            }
                        } else {
                            release.run();
                        }
                    });
            RequestDelegate wrapped = (res, error) -> {
                if (!delivered.compareAndSet(false, true)) {
                    FileLog.e("FlashBridge send late callback dropped"
                            + " account=" + sendAccount + " kind=" + kind);
                    release.run();
                    return;
                }
                FileLog.d("FlashBridge send ack account=" + sendAccount
                        + " kind=" + kind + " error="
                        + (error == null ? "none" : error.text)
                        + " ms=" + (System.currentTimeMillis()
                        - sendStartedAt));
                try {
                    if (cb != null) cb.run(res, error);
                } finally {
                    release.run();
                }
            };
            sendToChatInner(chatUuid, peer, text, kind, media, replyTo,
                    entities, silent, scheduleDate, groupedId, randomId,
                    effect, wrapped);
        });
        synchronized (sendQueues) {
            if (sendActive.contains(queueKey)) {
                sendQueues.computeIfAbsent(queueKey,
                        k -> new java.util.ArrayDeque<>()).add(task);
                return;
            }
            sendActive.add(queueKey);
        }
        task.run();
    }

    private static void sendToChatInner(String chatUuid, TLRPC.Peer peer, String text, String kind,
                           JSONObject media, TLRPC.InputReplyTo replyTo,
                           ArrayList<TLRPC.MessageEntity> entities, boolean silent,
                           int scheduleDate, String groupedId, long randomId,
                           long effect, RequestDelegate cb) {
        // Unmapped reply/topic seq (history not loaded on this
        // device, quote from search/notification): resolve seq ->
        // uuid from the server instead of silently sending without
        // the reply (pending bubble showed the quote, ack lost it).
        int unresolvedSeq = 0;
        if (replyTo != null
                && !(replyTo instanceof TLRPC.TL_inputReplyToStory)
                && replyTo.story_id == 0) {
            if (replyTo.reply_to_msg_id != 0
                    && uuidForInt(replyTo.reply_to_msg_id) == null) {
                unresolvedSeq = replyTo.reply_to_msg_id;
            } else if (replyTo.top_msg_id != 0
                    && uuidForInt(replyTo.top_msg_id) == null) {
                unresolvedSeq = replyTo.top_msg_id;
            }
        }
        if (unresolvedSeq != 0) {
            final int seqToResolve = unresolvedSeq;
            client().select("messages",
                    "seq=eq." + seqToResolve + "&select=id,seq,chat_id",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    JSONObject row = rows.length() > 0
                            ? rows.optJSONObject(0) : null;
                    if (row == null) {
                        err(cb, 400, "REPLY_MESSAGE_ID_INVALID");
                        return;
                    }
                    registerMessageRow(row);
                    sendToChatInner(chatUuid, peer, text, kind, media,
                            replyTo, entities, silent, scheduleDate,
                            groupedId, randomId, effect, cb);
                }
                @Override public void onError(int code, String msg) {
                    logSendError("sendToChat reply resolve", code, msg);
                    err(cb, 500, "FLASH_ERROR");
                }
            });
            return;
        }
        sendToChatAttempt(chatUuid, peer, text, kind, media, replyTo,
                entities, silent, scheduleDate, groupedId, randomId,
                effect, true, cb);
    }

    /** DB kind values allowed before v43; newer kinds retry mapped
     *  (real kind stays in media.kind, which toMessage prefers). */
    private static String legacyKind(String kind) {
        if (kind == null) return "text";
        switch (kind) {
            case "todo": return "poll";
            case "dice": return "text";
            case "custom_emoji": return "sticker";
            case "game": return "text";
            case "invoice": return "text";
            case "story": return "text";
            case "webpage": return "text";
            case "paid_media": return "photo";
            default: return kind;
        }
    }

    private static void sendToChatAttempt(String chatUuid, TLRPC.Peer peer,
                                          String text, String kind,
                                          JSONObject media,
                                          TLRPC.InputReplyTo replyTo,
                                          ArrayList<TLRPC.MessageEntity> entities,
                                          boolean silent, int scheduleDate,
                                          String groupedId, long randomId,
                                          long effect, boolean extended,
                                          RequestDelegate cb) {
        try {
            JSONObject mediaJson = media == null ? new JSONObject()
                    : new JSONObject(media.toString());
            if (effect != 0) {
                // Message effect (original sendMessage/sendMedia field)
                // was dropped, so the effect never reached other accounts.
                mediaJson.put("effect", effect);
            }
            if (!mediaJson.has("kind")) mediaJson.put("kind", kind);
            // Canonical typing before the row exists: DB kind,
            // media.kind, permission guard (send_stickers /
            // send_gifs), dialog preview, search filter and media
            // tab all read the same truth from the first insert,
            // so realtime on the second account is already right.
            if (cleanText(mediaJson.optString("path", null)) != null) {
                kind = FlashFiles.effectiveKind(mediaJson, kind);
                mediaJson.put("kind", kind);
            }
            if (FlashFiles.isStickerKind(kind)) {
                text = "";
                groupedId = null;
            }
            if ("gif".equals(kind)) {
                groupedId = null;
                mediaJson.put("animated", true);
            }
            // Effectively-final copies for the send callback below
            // (kind/text/groupedId are canonicalized above).
            final String sendText = text;
            final String sendKind = kind;
            final String sendGroupedId = groupedId;
            if (replyTo != null && (replyTo.quote_text != null
                    && !replyTo.quote_text.isEmpty()
                    || replyTo.quote_rich != null
                    && !replyTo.quote_rich.isEmpty()
                    || replyTo.todo_item_id != 0
                    || replyTo.poll_option != null)) {
                // Rich quote (reply to a table/rich message): the
                // original InputReplyTo carries quote_rich fragments
                // and NO quote_text, so the old quote_text-only gate
                // dropped the quote entirely. Checklist/poll quotes
                // likewise have no quote_text and lost their item.
                JSONObject quote = new JSONObject()
                        .put("offset", replyTo.quote_offset);
                String quoteText = replyTo.quote_text;
                JSONArray quoteRich = quoteRichJson(replyTo.quote_rich);
                if (quoteRich != null) {
                    quote.put("rich", quoteRich);
                    if (quoteText == null || quoteText.isEmpty()) {
                        try {
                            quoteText = org.telegram.messenger.RichQuote
                                    .flatText(replyTo.quote_rich, null);
                        } catch (Exception ignored) {}
                    }
                }
                if (quoteText != null && !quoteText.isEmpty()) {
                    quote.put("text", quoteText);
                }
                if (replyTo.quote_entities != null
                        && !replyTo.quote_entities.isEmpty()) {
                    quote.put("entities",
                            entitiesJson(replyTo.quote_entities));
                }
                if (replyTo.todo_item_id != 0) {
                    quote.put("todo_item_id", replyTo.todo_item_id);
                }
                if (replyTo.poll_option != null) {
                    quote.put("poll_option", android.util.Base64
                            .encodeToString(replyTo.poll_option,
                                    android.util.Base64.NO_WRAP));
                }
                if (replyTo.reply_to_msg_id != 0) {
                    quote.put("reply_msg_id", replyTo.reply_to_msg_id);
                }
                long quotePeerDialog =
                        dialogIdOfInputPeer(replyTo.reply_to_peer_id);
                if (quotePeerDialog != 0) {
                    quote.put("reply_peer_dialog", quotePeerDialog);
                }
                mediaJson.put("quote", quote);
            }
            final JSONObject sentMedia = mediaJson;
            // Send-when-online sentinel 0x7FFFFFFE is not a date:
            // deliver now instead of holding until January 2038.
            final boolean scheduled = scheduleDate != 0x7FFFFFFE
                    && scheduleDate > System.currentTimeMillis() / 1000;
            JSONObject args = new JSONObject()
                    .put("p_chat", chatUuid)
                    .put("p_text", text == null ? "" : text)
                    .put("p_kind", extended ? kind : legacyKind(kind))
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
            boolean beforeAfter = sentMedia.optJSONObject("after_photo") != null
                    && cleanText(sentMedia.optJSONObject("after_photo")
                            .optString("path", null)) != null;
            if (beforeAfter) {
                sentMedia.put("before_after", true);
                args.put("p_before_after", true);
            } else if (groupedId != null) {
                args.put("p_grouped_id", groupedId);
            }
            int ttl = mediaJson.optInt("ttl_seconds", 0);
            if (ttl > 0) args.put("p_ttl_seconds", ttl);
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
            if (extended) {
                // v43 send_message: entities/scheduled/forward land in
                // the same insert (no follow-up UPDATE racing realtime,
                // scheduled rows never leak to recipients early).
                // Always send the v43-only params (nulls included) so
                // PostgREST can never match a legacy overload instead;
                // pre-v43 this 404s and the legacy retry below runs.
                args.put("p_entities", entities == null
                        ? new JSONArray() : entitiesJson(entities));
                args.put("p_scheduled_at", scheduled
                        ? Instant.ofEpochSecond(scheduleDate).toString()
                        : JSONObject.NULL);
                JSONObject forward = mediaJson.optJSONObject("forward");
                String fromMessage = forward == null ? null : cleanText(
                        forward.optString("from_message", null));
                String fromChat = forward == null ? null : cleanText(
                        forward.optString("from_chat", null));
                args.put("p_forward_from_message", fromMessage == null
                        ? JSONObject.NULL : fromMessage);
                args.put("p_forward_from_chat", fromChat == null
                        ? JSONObject.NULL : fromChat);
                // Explicit p_before_after: with two send_message
                // overloads differing only by this defaulted param,
                // PostgREST named calls were ambiguous and every
                // send went red (2026-12-25 "@xxx" bot chat). The
                // server dropped the old overload; sending it keeps
                // the call unambiguous forever.
                args.put("p_before_after",
                        mediaJson.optBoolean("before_after", false));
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
                            if (!extended && scheduled
                                    && cleanText(msg.optString(
                                            "scheduled_at", null)) == null) {
                                // Pre-v43 server: stamp scheduled_at
                                // right after insert (sender update).
                                try {
                                    client().update("messages",
                                            "id=eq." + msg.optString("id"),
                                            new JSONObject().put(
                                                    "scheduled_at",
                                                    Instant.ofEpochSecond(
                                                            scheduleDate)
                                                            .toString()),
                                            new FlashSupabaseClient
                                                    .Callback<JSONArray>() {
                                                @Override public void onSuccess(JSONArray r) {}
                                                @Override public void onError(int c, String m) {}
                                            });
                                    msg.put("scheduled_at",
                                            Instant.ofEpochSecond(scheduleDate)
                                                    .toString());
                                } catch (Exception ignored) {}
                            }
                            // BotFather replies are inserted by the
                            // server trigger on messages (v42); the old
                            // client-side botfather_handle RPC after send
                            // was the no-reply root cause and is gone.
                            // Entities/poll row are attached after insert.
                            // Killed-app push for other members (server derives
                            // title/body; silent/scheduled messages skip push).
                            if (!silent && !scheduled) {
                                try { FlashPush.requestMessagePush(msg.optString("id")); }
                                catch (Exception ignored) {}
                            }
                            seenMessageIds[currentAccount()].add(msg.optString("id"));
                            registerMessageRow(msg);
                            // A cached-first history page from before
                            // this send must never repaint over it on
                            // re-entry (messages disappeared, then
                            // reappeared after the next refresh).
                            historyPrefetch[currentAccount()].remove(chatUuid);
                            historyPrefetchAt[currentAccount()].remove(chatUuid);
                            // Bot/auto-reply rows are inserted by server
                            // triggers inside the send transaction, so
                            // they already exist now. Fetch anything
                            // newer in this chat immediately instead of
                            // depending solely on the realtime socket
                            // (a dead/expired join made BotFather replies
                            // appear only after leaving and re-entering).
                            // Dedup is by message id, shared with realtime.
                            fetchNewerMessages(chatUuid, peer,
                                    (int) msg.optLong("seq", 0));
                            // Ack as soon as the row exists: members
                            // load in background (own bubble needs no
                            // member label) and entities were stored
                            // in the same insert. Gating the ack on
                            // those extra round trips kept the clock
                            // spinning after the server had the message.
                            ensureMembers(chatUuid, () -> {});
                            attachEntitiesAndPoll(msg, null, sendKind, sentMedia, () -> {
                                TLRPC.TL_updates updates = new TLRPC.TL_updates();
                                TLRPC.Message message = toMessage(msg, peer);
                                // Sent to server = one tick. Two ticks
                                // only when the recipient's marker passes
                                // it (realtime/history/dialogs). Self chat
                                // and own channel post are the exceptions.
                                String sentType = chatTypeOf(chatUuid);
                                boolean selfChat = peer instanceof
                                        TLRPC.TL_peerUser
                                        && client().getUserId() != null
                                        && client().getUserId().equals(
                                                uuidForLong(peer.user_id));
                                message.unread = !selfChat
                                        && !"channel".equals(sentType);
                                Integer inPrev = inboxSeqByChat[currentAccount()].get(chatUuid);
                                inboxSeqByChat[currentAccount()].put(chatUuid, inPrev == null
                                        ? message.id
                                        : Math.max(inPrev, message.id));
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
                                if (scheduled) {
                                    TL_update.TL_updateNewScheduledMessage update =
                                            new TL_update.TL_updateNewScheduledMessage();
                                    update.message = message;
                                    updates.updates.add(update);
                                } else if (peer instanceof TLRPC.TL_peerChannel) {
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
                                if (selfProfile() != null) {
                                    updates.users.add(toUser(selfProfile(), true));
                                }
                                // First message to a contact/bot/group/
                                // channel: the response must carry the
                                // peer object itself or the original
                                // send path creates a dialog whose user/
                                // chat it has never seen.
                                boolean peerKnown = false;
                                try {
                                    MessagesController controller =
                                            MessagesController.getInstance(
                                                    currentAccount());
                                    peerKnown = peer instanceof
                                            TLRPC.TL_peerUser
                                            ? controller.getUser(
                                                    peer.user_id) != null
                                            : controller.getChat(
                                                    peer instanceof
                                                            TLRPC.TL_peerChannel
                                                            ? peer.channel_id
                                                            : peer.chat_id)
                                                    != null;
                                } catch (Exception ignored) {}
                                if (peerKnown) {
                                    // Ack immediately: waiting on profile/
                                    // chat selects kept the bubble in
                                    // sending state and delayed the bot
                                    // reply behind it.
                                    ok(cb, updates);
                                } else if (peer instanceof TLRPC.TL_peerUser) {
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
                            });
                        }
                        @Override public void onError(int code, String msg) {
                            String m = msg == null ? "" : msg;
                            // Every branch logs now, not only generic:
                            // a red send error must say why in FileLog.
                            logSendError("send_message", code, m);
                            if (extended && (code == 404
                                    || m.contains("PGRST202")
                                    || m.contains("messages_kind_check")
                                    || m.contains("does not exist")
                                    || m.contains("schema cache"))) {
                                // Pre-v43 server (unknown RPC args) or
                                // pre-v43 kind check: retry once with
                                // the legacy argument/kind shape. Same
                                // client_msg_id, so no duplicate row.
                                // ONLY for shape errors: retrying a
                                // real refusal (closed topic, slowmode,
                                // restricted) in legacy shape dropped
                                // entities/scheduled/forward params
                                // and still failed generic.
                                sendToChatAttempt(chatUuid, peer, sendText, sendKind,
                                        media, replyTo, entities, silent,
                                        scheduleDate, sendGroupedId, randomId,
                                        effect, false, cb);
                                return;
                            }
                            // Specific original error for every server
                            // refusal the guards raise, so the pending
                            // bubble's retry/banner says why; generic
                            // only for network/unknown failures.
                            if (m.contains("account_frozen")
                                    || m.contains("chat_frozen")
                                    || m.contains("bot_frozen")
                                    || m.contains("economy_frozen")) {
                                err(cb, 403, freezeErrorText(m,
                                        "CHAT_WRITE_FORBIDDEN"));
                            } else if (m.contains("SLOWMODE_WAIT")) {
                                java.util.regex.Matcher wait =
                                        java.util.regex.Pattern.compile(
                                                "SLOWMODE_WAIT_(\\d+)")
                                                .matcher(m);
                                err(cb, 420, wait.find()
                                        ? "SLOWMODE_WAIT_" + wait.group(1)
                                        : "SLOWMODE_WAIT_60");
                            } else if (m.contains("TOPIC_CLOSED")) {
                                err(cb, 403, "TOPIC_CLOSED");
                            } else if (m.contains(
                                    "CHAT_SEND_MEDIA_FORBIDDEN")) {
                                err(cb, 403, "CHAT_SEND_MEDIA_FORBIDDEN");
                            } else if (m.contains(
                                    "CHAT_SEND_STICKERS_FORBIDDEN")) {
                                err(cb, 403,
                                        "CHAT_SEND_STICKERS_FORBIDDEN");
                            } else if (m.contains(
                                    "CHAT_SEND_GIFS_FORBIDDEN")) {
                                err(cb, 403, "CHAT_SEND_GIFS_FORBIDDEN");
                            } else if (m.contains(
                                    "CHAT_SEND_POLLS_FORBIDDEN")) {
                                err(cb, 403, "CHAT_SEND_POLLS_FORBIDDEN");
                            } else if (m.contains(
                                    "CHAT_FORWARDS_RESTRICTED")) {
                                err(cb, 403, "CHAT_FORWARDS_RESTRICTED");
                            } else if (m.contains("USER_BANNED_IN_CHANNEL")) {
                                err(cb, 403, "USER_BANNED_IN_CHANNEL");
                            } else if (m.contains("user_restricted")) {
                                err(cb, 403, "USER_RESTRICTED");
                            } else if (m.contains("caption_too_long")) {
                                err(cb, 400, "MEDIA_CAPTION_TOO_LONG");
                            } else if (m.contains("story_not_visible")) {
                                err(cb, 400, "STORY_ID_INVALID");
                            } else if (m.contains("chat_closed")) {
                                err(cb, 403, "CHAT_WRITE_FORBIDDEN");
                            } else if (m.contains("not authenticated")
                                    || code == 401) {
                                err(cb, 401, "AUTH_KEY_UNREGISTERED");
                            } else if (m.contains("not a member")
                                    || m.contains("only channel admins")
                                    || m.contains("channel admins only")
                                    || m.contains("CHAT_WRITE_FORBIDDEN")
                                    || m.contains("CHAT_ADMIN_REQUIRED")
                                    || m.contains("banned")) {
                                err(cb, 403, "CHAT_WRITE_FORBIDDEN");
                            } else if (m.contains("chat not found")) {
                                // Stale cached direct chat: drop it so
                                // the user's retry re-resolves fresh.
                                directChatCache.values().removeAll(
                                        java.util.Collections.singleton(
                                                chatUuid));
                                err(cb, 400, "PEER_ID_INVALID");
                            } else if (code == 429) {
                                // Rate limited after client retries:
                                // original FLOOD_WAIT surface, not a
                                // generic error.
                                err(cb, 420, "FLOOD_WAIT_60");
                            } else {
                                err(cb, 500, "FLASH_ERROR");
                            }
                        }
                    });
        } catch (Exception e) {
            logSendError("send_message build", -1,
                    String.valueOf(e.getMessage()));
            err(cb, 500, "FLASH_ERROR");
        }
    }

    // ---------- send-matrix interactions (poll / checklist / edit /
    // scheduled / webpage) ----------

    private interface RowCallback { void onRow(JSONObject row); }

    private static void loadMessageRow(String messageUuid, RowCallback cb) {
        if (messageUuid == null) { cb.onRow(null); return; }
        client().select("messages", "id=eq." + messageUuid + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        cb.onRow(rows.length() > 0
                                ? rows.optJSONObject(0) : null);
                    }
                    @Override public void onError(int code, String msg) {
                        cb.onRow(null);
                    }
                });
    }

    private static boolean rpcMissing(int code, String msg) {
        return code == 404 || (msg != null && msg.contains("PGRST202"));
    }

    /** TL_updates carrying one edited message (poll/todo/edit results
     *  must repaint the open bubble, not just answer empty updates). */
    private static void editUpdates(JSONObject row, TLRPC.Peer peer,
                                    RequestDelegate cb) {
        if (row == null) { ok(cb, new TLRPC.TL_updates()); return; }
        ArrayList<JSONObject> rows = new ArrayList<>();
        rows.add(row);
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        TLRPC.Message message = toMessage(row, peer);
        String type = chatTypeOf(row.optString("chat_id", ""));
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
        updates.date = message.date;
        TLRPC.TL_messages_messages holder = new TLRPC.TL_messages_messages();
        holder.messages.add(message);
        attachPolls(rows, holder, peer, () -> ok(cb, updates));
    }

    private static void sendVote(TLRPC.TL_messages_sendVote req,
                                 RequestDelegate cb) {
        String messageUuid = uuidForInt(req.msg_id);
        if (messageUuid == null) {
            err(cb, 400, "POLL_INVALID");
            return;
        }
        // Full desired option set: empty = retract, several = multiple
        // choice. The old handler inserted only the first option, so
        // retract/change/multiple votes all failed or stacked.
        ArrayList<Integer> options = new ArrayList<>();
        if (req.options != null) {
            for (byte[] option : req.options) {
                if (option != null && option.length > 0) {
                    options.add(option[0] & 0xff);
                }
            }
        }
        resolveChat(req.peer, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                try {
                    JSONArray optionJson = new JSONArray();
                    for (Integer option : options) optionJson.put(option);
                    client().rpc("cast_poll_vote", new JSONObject()
                                    .put("p_message", messageUuid)
                                    .put("p_options", optionJson),
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    loadMessageRow(messageUuid,
                                            row -> editUpdates(row, peer, cb));
                                }
                                @Override public void onError(int code, String msg) {
                                    if (rpcMissing(code, msg)) {
                                        sendVoteFallback(messageUuid, options,
                                                peer, cb);
                                    } else {
                                        err(cb, 403, "POLL_VOTE_FORBIDDEN");
                                    }
                                }
                            });
                } catch (Exception e) {
                    err(cb, 500, "FLASH_ERROR");
                }
            }
            @Override public void onError() { err(cb, 400, "PEER_ID_INVALID"); }
        });
    }

    /** Pre-v43 vote: replace own votes under existing RLS, enforcing
     *  closed/revoting/multiple rules client-side from the poll row. */
    private static void sendVoteFallback(String messageUuid,
                                         ArrayList<Integer> options,
                                         TLRPC.Peer peer,
                                         RequestDelegate cb) {
        String me = client().getUserId();
        client().select("polls", "message_id=eq." + messageUuid + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject poll = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (poll == null) { err(cb, 400, "POLL_INVALID"); return; }
                        String closesAt = cleanText(
                                poll.optString("closes_at", null));
                        if (poll.optBoolean("is_closed", false)
                                || (closesAt != null && epochSeconds(closesAt)
                                        <= System.currentTimeMillis() / 1000)) {
                            err(cb, 403, "POLL_CLOSED");
                            return;
                        }
                        if (!poll.optBoolean("allows_multiple", false)
                                && options.size() > 1) {
                            err(cb, 400, "POLL_OPTION_INVALID");
                            return;
                        }
                        String pollId = poll.optString("id");
                        client().select("poll_votes",
                                "poll_id=eq." + pollId + "&user_id=eq." + me
                                        + "&select=option_index",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray mine) {
                                        loadMessageRow(messageUuid, row -> {
                                            JSONObject media = row == null
                                                    ? null : row.optJSONObject("media");
                                            boolean revotingDisabled = media != null
                                                    && media.optBoolean(
                                                            "revoting_disabled",
                                                            false);
                                            if (revotingDisabled
                                                    && mine.length() > 0) {
                                                err(cb, 403,
                                                        "POLL_VOTE_FORBIDDEN");
                                                return;
                                            }
                                            client().delete("poll_votes",
                                                    "poll_id=eq." + pollId
                                                            + "&user_id=eq." + me,
                                                    new FlashSupabaseClient.Callback<JSONArray>() {
                                                        @Override public void onSuccess(JSONArray r) {
                                                            insertVotes(pollId,
                                                                    options, 0,
                                                                    messageUuid,
                                                                    peer, cb);
                                                        }
                                                        @Override public void onError(int c, String m) {
                                                            err(cb, 403,
                                                                    "POLL_VOTE_FORBIDDEN");
                                                        }
                                                    });
                                        });
                                    }
                                    @Override public void onError(int code, String msg) {
                                        err(cb, 500, "FLASH_ERROR");
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void insertVotes(String pollId, ArrayList<Integer> options,
                                    int index, String messageUuid,
                                    TLRPC.Peer peer, RequestDelegate cb) {
        if (index >= options.size()) {
            loadMessageRow(messageUuid, row -> editUpdates(row, peer, cb));
            return;
        }
        try {
            client().insert("poll_votes", new JSONObject()
                            .put("poll_id", pollId)
                            .put("user_id", client().getUserId())
                            .put("option_index", options.get(index)),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            insertVotes(pollId, options, index + 1,
                                    messageUuid, peer, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            err(cb, 403, "POLL_VOTE_FORBIDDEN");
                        }
                    });
        } catch (Exception e) {
            err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void toggleTodo(TLRPC.TL_messages_toggleTodoCompleted req,
                                   RequestDelegate cb) {
        String messageUuid = uuidForInt(req.msg_id);
        if (messageUuid == null) { err(cb, 400, "MESSAGE_ID_INVALID"); return; }
        resolveChat(req.peer, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                ArrayList<int[]> steps = new ArrayList<>();
                if (req.completed != null) {
                    for (Integer id : req.completed) {
                        if (id != null) steps.add(new int[]{id, 1});
                    }
                }
                if (req.incompleted != null) {
                    for (Integer id : req.incompleted) {
                        if (id != null) steps.add(new int[]{id, 0});
                    }
                }
                toggleTodoStep(messageUuid, steps, 0, peer, cb);
            }
            @Override public void onError() { err(cb, 400, "PEER_ID_INVALID"); }
        });
    }

    private static void toggleTodoStep(String messageUuid,
                                       ArrayList<int[]> steps, int index,
                                       TLRPC.Peer peer,
                                       RequestDelegate cb) {
        if (index >= steps.size()) {
            loadMessageRow(messageUuid, row -> editUpdates(row, peer, cb));
            return;
        }
        int itemId = steps.get(index)[0];
        boolean completed = steps.get(index)[1] == 1;
        try {
            client().rpc("toggle_todo", new JSONObject()
                            .put("p_message", messageUuid)
                            .put("p_item", itemId)
                            .put("p_completed", completed),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            toggleTodoStep(messageUuid, steps, index + 1,
                                    peer, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            if (rpcMissing(code, msg)) {
                                toggleTodoFallback(messageUuid, itemId,
                                        completed, () -> toggleTodoStep(
                                                messageUuid, steps, index + 1,
                                                peer, cb), cb);
                            } else {
                                err(cb, 403, "TODO_FORBIDDEN");
                            }
                        }
                    });
        } catch (Exception e) {
            err(cb, 500, "FLASH_ERROR");
        }
    }

    /** Pre-v43 checklist toggle via media snapshot update. Works for
     *  the sender (messages UPDATE RLS); other members need the v43
     *  RPC, which is the real permission gate. */
    private static void toggleTodoFallback(String messageUuid, int itemId,
                                           boolean completed, Runnable done,
                                           RequestDelegate cb) {
        loadMessageRow(messageUuid, row -> {
            if (row == null) { err(cb, 400, "MESSAGE_ID_INVALID"); return; }
            JSONObject media = row.optJSONObject("media");
            if (media == null) { err(cb, 400, "TODO_INVALID"); return; }
            String me = client().getUserId();
            boolean mine = me != null
                    && me.equals(row.optString("sender_id", ""));
            if (!mine && !media.optBoolean("others_can_complete", false)) {
                err(cb, 403, "TODO_FORBIDDEN");
                return;
            }
            try {
                JSONArray completions = media.optJSONArray("completions");
                JSONArray next = new JSONArray();
                if (completions != null) {
                    for (int i = 0; i < completions.length(); i++) {
                        JSONObject doneRow = completions.optJSONObject(i);
                        if (doneRow != null
                                && doneRow.optInt("id", 0) != itemId) {
                            next.put(doneRow);
                        }
                    }
                }
                if (completed) {
                    next.put(new JSONObject()
                            .put("id", itemId)
                            .put("completed_by", me)
                            .put("date", (int) (System.currentTimeMillis()
                                    / 1000)));
                }
                media.put("completions", next);
                client().update("messages", "id=eq." + messageUuid,
                        new JSONObject().put("media", media),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                if (rows.length() == 0) {
                                    err(cb, 403, "TODO_FORBIDDEN");
                                } else {
                                    done.run();
                                }
                            }
                            @Override public void onError(int code, String msg) {
                                err(cb, 403, "TODO_FORBIDDEN");
                            }
                        });
            } catch (Exception e) {
                err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static void appendTodo(TLRPC.TL_messages_appendTodoList req,
                                   RequestDelegate cb) {
        String messageUuid = uuidForInt(req.msg_id);
        if (messageUuid == null) { err(cb, 400, "MESSAGE_ID_INVALID"); return; }
        resolveChat(req.peer, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                try {
                    JSONArray items = new JSONArray();
                    if (req.list != null) {
                        for (TLRPC.TodoItem item : req.list) {
                            JSONObject row = new JSONObject()
                                    .put("id", item.id)
                                    .put("title", item.title == null
                                            ? "" : item.title.text);
                            if (item.title != null
                                    && item.title.entities != null
                                    && !item.title.entities.isEmpty()) {
                                row.put("entities",
                                        entitiesJson(item.title.entities));
                            }
                            items.put(row);
                        }
                    }
                    client().rpc("append_todo", new JSONObject()
                                    .put("p_message", messageUuid)
                                    .put("p_items", items),
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    loadMessageRow(messageUuid,
                                            row -> editUpdates(row, peer, cb));
                                }
                                @Override public void onError(int code, String msg) {
                                    if (rpcMissing(code, msg)) {
                                        appendTodoFallback(messageUuid, items,
                                                peer, cb);
                                    } else {
                                        err(cb, 403, "TODO_FORBIDDEN");
                                    }
                                }
                            });
                } catch (Exception e) {
                    err(cb, 500, "FLASH_ERROR");
                }
            }
            @Override public void onError() { err(cb, 400, "PEER_ID_INVALID"); }
        });
    }

    private static void appendTodoFallback(String messageUuid,
                                           JSONArray newItems,
                                           TLRPC.Peer peer,
                                           RequestDelegate cb) {
        loadMessageRow(messageUuid, row -> {
            if (row == null) { err(cb, 400, "MESSAGE_ID_INVALID"); return; }
            JSONObject media = row.optJSONObject("media");
            if (media == null) { err(cb, 400, "TODO_INVALID"); return; }
            String me = client().getUserId();
            boolean mine = me != null
                    && me.equals(row.optString("sender_id", ""));
            if (!mine && !media.optBoolean("others_can_append", false)) {
                err(cb, 403, "TODO_FORBIDDEN");
                return;
            }
            try {
                JSONArray items = media.optJSONArray("items");
                if (items == null) items = new JSONArray();
                int maxId = 0;
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item != null) {
                        maxId = Math.max(maxId, item.optInt("id", 0));
                    }
                }
                for (int i = 0; i < newItems.length(); i++) {
                    JSONObject item = newItems.optJSONObject(i);
                    if (item == null) continue;
                    if (item.optInt("id", 0) <= maxId) {
                        item.put("id", ++maxId);
                    } else {
                        maxId = item.optInt("id", 0);
                    }
                    items.put(item);
                }
                media.put("items", items);
                client().update("messages", "id=eq." + messageUuid,
                        new JSONObject().put("media", media),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                if (rows.length() == 0) {
                                    err(cb, 403, "TODO_FORBIDDEN");
                                } else {
                                    loadMessageRow(messageUuid,
                                            fresh -> editUpdates(fresh, peer, cb));
                                }
                            }
                            @Override public void onError(int code, String msg) {
                                err(cb, 403, "TODO_FORBIDDEN");
                            }
                        });
            } catch (Exception e) {
                err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static void addPollAnswer(TLRPC.TL_messages_addPollAnswer req,
                                      RequestDelegate cb) {
        String messageUuid = uuidForInt(req.msg_id);
        String text = req.answer == null || req.answer.text == null
                ? "" : req.answer.text.text;
        if (messageUuid == null || text == null || text.trim().isEmpty()) {
            err(cb, 400, "POLL_OPTION_INVALID");
            return;
        }
        resolveChat(req.peer, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                java.util.function.Consumer<JSONObject> add = answerMedia -> {
                    try {
                        JSONObject params = new JSONObject()
                                .put("p_message", messageUuid)
                                .put("p_text", text.trim());
                        if (answerMedia != null) {
                            params.put("p_media", answerMedia);
                        }
                        client().rpc("add_poll_answer", params,
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray rows) {
                                        loadMessageRow(messageUuid,
                                                row -> editUpdates(row, peer, cb));
                                    }
                                    @Override public void onError(int code, String msg) {
                                        err(cb, 403, "POLL_OPTION_INVALID");
                                    }
                                });
                    } catch (Exception e) {
                        err(cb, 500, "FLASH_ERROR");
                    }
                };
                if (req.answer != null && req.answer.input_media != null) {
                    uploadInputMedia(req.answer.input_media, "media",
                            chatUuid + "/" + client().getUserId(),
                            (mediaJson, kind) -> add.accept(mediaJson));
                } else {
                    add.accept(null);
                }
            }
            @Override public void onError() { err(cb, 400, "PEER_ID_INVALID"); }
        });
    }

    private static void deletePollAnswer(
            TLRPC.TL_messages_deletePollAnswer req, RequestDelegate cb) {
        String messageUuid = uuidForInt(req.msg_id);
        int option = req.option != null && req.option.length > 0
                ? req.option[0] & 0xff : -1;
        if (messageUuid == null || option < 0) {
            err(cb, 400, "POLL_OPTION_INVALID");
            return;
        }
        resolveChat(req.peer, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                try {
                    client().rpc("delete_poll_answer", new JSONObject()
                                    .put("p_message", messageUuid)
                                    .put("p_option", option),
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    loadMessageRow(messageUuid,
                                            row -> editUpdates(row, peer, cb));
                                }
                                @Override public void onError(int code, String msg) {
                                    err(cb, 403, "POLL_OPTION_INVALID");
                                }
                            });
                } catch (Exception e) {
                    err(cb, 500, "FLASH_ERROR");
                }
            }
            @Override public void onError() { err(cb, 400, "PEER_ID_INVALID"); }
        });
    }

    private static void pollResults(TLRPC.TL_messages_getPollResults req,
                                    RequestDelegate cb) {
        String messageUuid = uuidForInt(req.msg_id);
        if (messageUuid == null) { ok(cb, new TLRPC.TL_updates()); return; }
        resolveChat(req.peer, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                loadMessageRow(messageUuid, row -> {
                    if (row == null) { ok(cb, new TLRPC.TL_updates()); return; }
                    ArrayList<JSONObject> rows = new ArrayList<>();
                    rows.add(row);
                    TLRPC.TL_messages_messages holder =
                            new TLRPC.TL_messages_messages();
                    TLRPC.Message message = toMessage(row, peer);
                    holder.messages.add(message);
                    attachPolls(rows, holder, peer, () -> {
                        TLRPC.TL_updates updates = new TLRPC.TL_updates();
                        if (message.media
                                instanceof TLRPC.TL_messageMediaPoll) {
                            TLRPC.TL_messageMediaPoll media =
                                    (TLRPC.TL_messageMediaPoll) message.media;
                            TL_update.TL_updateMessagePoll update =
                                    new TL_update.TL_updateMessagePoll();
                            update.poll_id = media.poll.id;
                            update.poll = media.poll;
                            update.results = media.results;
                            update.peer = peer;
                            update.msg_id = message.id;
                            update.flags |= 1;
                            update.flags |= 1 << 1;
                            updates.updates.add(update);
                        }
                        updates.date = message.date;
                        ok(cb, updates);
                    });
                });
            }
            @Override public void onError() { ok(cb, new TLRPC.TL_updates()); }
        });
    }

    private static void pollVotes(TLRPC.TL_messages_getPollVotes req,
                                  RequestDelegate cb) {
        String messageUuid = uuidForInt(req.id);
        TLRPC.TL_messages_votesList result =
                new TLRPC.TL_messages_votesList();
        if (messageUuid == null) { ok(cb, result); return; }
        int option = req.option != null && req.option.length > 0
                ? req.option[0] & 0xff : -1;
        client().select("polls", "message_id=eq." + messageUuid + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject poll = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (poll == null
                                || poll.optBoolean("is_anonymous", true)) {
                            ok(cb, result);
                            return;
                        }
                        String query = "poll_id=eq." + poll.optString("id")
                                + (option >= 0
                                        ? "&option_index=eq." + option : "")
                                + "&select=*&order=created_at.asc&limit="
                                + (req.limit > 0
                                        ? Math.min(req.limit, 100) : 50);
                        client().select("poll_votes", query,
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray votes) {
                                        ArrayList<String> userIds =
                                                new ArrayList<>();
                                        for (int i = 0; i < votes.length(); i++) {
                                            JSONObject vote =
                                                    votes.optJSONObject(i);
                                            if (vote == null) continue;
                                            TLRPC.TL_messagePeerVote peerVote =
                                                    new TLRPC.TL_messagePeerVote();
                                            TLRPC.TL_peerUser voter =
                                                    new TLRPC.TL_peerUser();
                                            voter.user_id = longId(
                                                    vote.optString("user_id", ""));
                                            peerVote.peer = voter;
                                            peerVote.option = new byte[]{
                                                    (byte) vote.optInt(
                                                            "option_index", 0)};
                                            peerVote.date = (int) epochSeconds(
                                                    vote.optString(
                                                            "created_at", null));
                                            result.votes.add(peerVote);
                                            userIds.add(vote.optString(
                                                    "user_id", ""));
                                        }
                                        result.count = result.votes.size();
                                        loadProfiles(userIds, users -> {
                                            result.users.addAll(users);
                                            ok(cb, result);
                                        });
                                    }
                                    @Override public void onError(int code, String msg) {
                                        ok(cb, result);
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        ok(cb, result);
                    }
                });
    }

    private static void scheduledHistory(TLObject object,
                                         RequestDelegate cb) {
        TLRPC.InputPeer peer;
        ArrayList<Integer> onlyIds = null;
        if (object instanceof TLRPC.TL_messages_getScheduledHistory) {
            peer = ((TLRPC.TL_messages_getScheduledHistory) object).peer;
        } else {
            TLRPC.TL_messages_getScheduledMessages req =
                    (TLRPC.TL_messages_getScheduledMessages) object;
            peer = req.peer;
            onlyIds = req.id;
        }
        final ArrayList<Integer> wanted = onlyIds;
        resolveChat(peer, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peerTl) {
                String now = Instant.now().toString();
                client().select("messages",
                        "chat_id=eq." + chatUuid
                                + "&sender_id=eq." + client().getUserId()
                                + "&scheduled_at=gt." + now
                                + "&deleted_at=is.null"
                                + "&order=scheduled_at.asc&select=*",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                // Chronological by scheduled_at (query
                                // order), not newest-first history order.
                                ArrayList<JSONObject> sorted =
                                        new ArrayList<>();
                                for (int i = 0; i < rows.length(); i++) {
                                    JSONObject row = rows.optJSONObject(i);
                                    if (row != null) sorted.add(row);
                                }
                                TLRPC.TL_messages_messages res =
                                        new TLRPC.TL_messages_messages();
                                for (JSONObject row : sorted) {
                                    TLRPC.Message message =
                                            toMessage(row, peerTl);
                                    if (wanted != null && !wanted.isEmpty()
                                            && !wanted.contains(message.id)) {
                                        continue;
                                    }
                                    res.messages.add(message);
                                }
                                res.count = res.messages.size();
                                attachPolls(sorted, res, peerTl,
                                        () -> ok(cb, res));
                            }
                            @Override public void onError(int code, String msg) {
                                ok(cb, new TLRPC.TL_messages_messages());
                            }
                        });
            }
            @Override public void onError() {
                ok(cb, new TLRPC.TL_messages_messages());
            }
        });
    }

    private static void sendScheduledNow(
            TLRPC.TL_messages_sendScheduledMessages req,
            RequestDelegate cb) {
        resolveChat(req.peer, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                ArrayList<String> ids = new ArrayList<>();
                if (req.id != null) {
                    for (Integer id : req.id) {
                        String uuid = uuidForInt(id);
                        if (uuid != null) ids.add(uuid);
                    }
                }
                if (ids.isEmpty()) { ok(cb, new TLRPC.TL_updates()); return; }
                try {
                    client().update("messages",
                            "id=in.(" + String.join(",", ids) + ")"
                                    + "&sender_id=eq." + client().getUserId(),
                            new JSONObject().put("scheduled_at",
                                    JSONObject.NULL),
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    TLRPC.TL_updates updates =
                                            new TLRPC.TL_updates();
                                    for (int i = 0; i < rows.length(); i++) {
                                        JSONObject row = rows.optJSONObject(i);
                                        if (row == null) continue;
                                        TLRPC.Message message =
                                                toMessage(row, peer);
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
                                        if (!row.optBoolean("silent", false)) {
                                            try {
                                                FlashPush.requestMessagePush(
                                                        row.optString("id"));
                                            } catch (Exception ignored) {}
                                        }
                                    }
                                    ok(cb, updates);
                                }
                                @Override public void onError(int code, String msg) {
                                    err(cb, 403, "SCHEDULED_FORBIDDEN");
                                }
                            });
                } catch (Exception e) {
                    err(cb, 500, "FLASH_ERROR");
                }
            }
            @Override public void onError() { err(cb, 400, "PEER_ID_INVALID"); }
        });
    }

    private static void deleteScheduled(
            TLRPC.TL_messages_deleteScheduledMessages req,
            RequestDelegate cb) {
        ArrayList<String> ids = new ArrayList<>();
        if (req.id != null) {
            for (Integer id : req.id) {
                String uuid = uuidForInt(id);
                if (uuid != null) ids.add(uuid);
            }
        }
        if (ids.isEmpty()) {
            ok(cb, new TLRPC.TL_messages_affectedHistory());
            return;
        }
        try {
            client().update("messages",
                    "id=in.(" + String.join(",", ids) + ")"
                            + "&sender_id=eq." + client().getUserId()
                            + "&scheduled_at=not.is.null",
                    new JSONObject().put("deleted_at", Instant.now().toString()),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            ok(cb, new TLRPC.TL_messages_affectedHistory());
                        }
                        @Override public void onError(int code, String msg) {
                            err(cb, 403, "SCHEDULED_FORBIDDEN");
                        }
                    });
        } catch (Exception e) {
            err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void webPagePreview(TL_account.getWebPagePreview req,
                                       RequestDelegate cb) {
        String url = firstUrl(req.message, req.entities);
        TL_account.webPagePreview result = new TL_account.webPagePreview();
        if (url == null) {
            result.media = new TLRPC.TL_messageMediaEmpty();
            ok(cb, result);
            return;
        }
        fetchWebPage(url, webpage -> {
            TLRPC.MessageMedia media = webpage == null ? null
                    : webPageMedia(webpage);
            result.media = media == null
                    ? new TLRPC.TL_messageMediaEmpty() : media;
            ok(cb, result);
        });
    }

    /** Full edit: text/caption + entities, media replace, poll
     *  close/edit, checklist edit, live-location update/stop,
     *  invert/no-webpage, scheduled-date change. The old handler
     *  wrote req.message (null on stop-poll) over the caption and
     *  dropped everything else. */
    private static void editMessage(TLRPC.TL_messages_editMessage req,
                                    RequestDelegate cb) {
        String messageUuid = uuidForInt(req.id);
        if (messageUuid == null) {
            err(cb, 400, "MESSAGE_ID_INVALID");
            return;
        }
        resolveChat(req.peer, new ChatResolver() {
            @Override public void onChat(String chatUuid, TLRPC.Peer peer) {
                loadMessageRow(messageUuid, row -> {
                    if (row == null) {
                        err(cb, 400, "MESSAGE_ID_INVALID");
                        return;
                    }
                    if (req.media == null) {
                        applyEditWithMedia(req, row, peer, null, null, cb);
                        return;
                    }
                    // media/<chat>/<uid>/<file>: prefix was chat only,
                    // so every media-replace edit was RLS-denied.
                    uploadInputMedia(req.media, "media",
                            chatUuid + "/" + client().getUserId(),
                            (mediaJson, kind) -> {
                                if (mediaJson == null) {
                                    err(cb, 400, "MEDIA_INVALID");
                                    return;
                                }
                                applyEditWithMedia(req, row, peer, mediaJson,
                                        kind, cb);
                            });
                });
            }
            @Override public void onError() { err(cb, 400, "PEER_ID_INVALID"); }
        });
    }

    private static void applyEditWithMedia(TLRPC.TL_messages_editMessage req,
                                           JSONObject row, TLRPC.Peer peer,
                                           JSONObject newMedia, String newKind,
                                           RequestDelegate cb) {
        String messageUuid = row.optString("id");
        // Original: stickers/custom-emoji are not editable (no
        // caption, no media replace); GIF captions/media are.
        // Mistyped-as-file stickers used to accept caption edits
        // and come back as ordinary captioned documents.
        JSONObject rowMedia = row.optJSONObject("media");
        String rowKind = rowMedia == null
                ? row.optString("kind", "")
                : FlashFiles.effectiveKind(rowMedia,
                        row.optString("kind", ""));
        boolean wantsTextEdit = req.message != null
                && !req.message.equals(row.optString("text", ""));
        if (FlashFiles.isStickerKind(rowKind)
                && (newMedia != null || wantsTextEdit)) {
            err(cb, 400, "MESSAGE_EDIT_FORBIDDEN");
            return;
        }
        try {
            JSONObject patch = new JSONObject();
            boolean hasMessage = (req.flags & (1 << 11)) != 0
                    || req.message != null;
            if (hasMessage && req.message != null) {
                patch.put("text", req.message);
            }
            if (req.entities != null && !req.entities.isEmpty()) {
                patch.put("entities", entitiesJson(req.entities));
            } else if (hasMessage) {
                patch.put("entities", new JSONArray());
            }
            JSONObject media = row.optJSONObject("media");
            if (media == null) media = new JSONObject();
            media = new JSONObject(media.toString());
            boolean mediaChanged = false;
            if (req.rich_message != null) {
                // Rich edit (table cell, checklist toggle): replace
                // the stored TL payload + flat text, keep quote/
                // forward/effect. Was dropped, so the edit reverted
                // on re-entry / never reached the other account.
                JSONObject rich = richJson(req.rich_message);
                if (rich != null) {
                    media.put("kind", "rich");
                    media.put("rich", rich);
                    patch.put("text", rich.optString("flat", ""));
                    patch.put("entities", new JSONArray());
                    mediaChanged = true;
                }
            }
            if (newMedia != null) {
                if ("poll".equals(newKind)) {
                    for (String key : new String[]{"question",
                            "question_entities", "options",
                            "option_entities", "is_anonymous",
                            "allows_multiple", "is_quiz", "open_answers",
                            "revoting_disabled", "shuffle_answers",
                            "hide_results_until_close", "subscribers_only",
                            "is_closed", "correct_option",
                            "correct_options", "explanation",
                            "explanation_entities"}) {
                        if (newMedia.has(key)) media.put(key, newMedia.get(key));
                    }
                    mediaChanged = true;
                    syncPollRow(row, media);
                } else if ("todo".equals(newKind)) {
                    JSONArray completions =
                            media.optJSONArray("completions");
                    media = newMedia;
                    if (completions != null) {
                        java.util.Set<Integer> itemIds =
                                new java.util.HashSet<>();
                        JSONArray items = media.optJSONArray("items");
                        if (items != null) {
                            for (int i = 0; i < items.length(); i++) {
                                JSONObject item = items.optJSONObject(i);
                                if (item != null) {
                                    itemIds.add(item.optInt("id"));
                                }
                            }
                        }
                        JSONArray kept = new JSONArray();
                        for (int i = 0; i < completions.length(); i++) {
                            JSONObject done = completions.optJSONObject(i);
                            if (done != null
                                    && itemIds.contains(done.optInt("id"))) {
                                kept.put(done);
                            }
                        }
                        media.put("completions", kept);
                    }
                    mediaChanged = true;
                } else if ("location".equals(newKind)) {
                    media = newMedia;
                    mediaChanged = true;
                } else {
                    JSONObject merged = newMedia;
                    for (String key : new String[]{"quote", "forward", "rich",
                            "effect", "webpage", "invert_media",
                            "after_photo", "before_after"}) {
                        if (media.has(key) && !merged.has(key)) {
                            merged.put(key, media.get(key));
                        }
                    }
                    media = merged;
                    // Real kind stays in media.kind; DB kind uses the
                    // pre-v43-safe mapping (custom_emoji etc.).
                    patch.put("kind", legacyKind(newKind));
                    mediaChanged = true;
                }
            }
            if (req.invert_media) {
                media.put("invert_media", true);
                mediaChanged = true;
            }
            if (req.no_webpage && media.has("webpage")) {
                media.remove("webpage");
                mediaChanged = true;
            }
            if (mediaChanged) patch.put("media", media);
            if (req.schedule_date == 0x7FFFFFFE) {
                // Send-when-online sentinel: never a 2038 date.
                patch.put("scheduled_at", JSONObject.NULL);
            } else if (req.schedule_date > 0) {
                patch.put("scheduled_at",
                        Instant.ofEpochSecond(req.schedule_date).toString());
            }
            patch.put("edited_at", Instant.now().toString());
            client().update("messages", "id=eq." + messageUuid, patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject fresh = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (fresh == null) {
                                err(cb, 403, "MESSAGE_EDIT_FORBIDDEN");
                                return;
                            }
                            editUpdates(fresh, peer, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            err(cb, 403, "MESSAGE_EDIT_FORBIDDEN");
                        }
                    });
        } catch (Exception e) {
            err(cb, 500, "FLASH_ERROR");
        }
    }

    /** Keep the polls row in step with a poll edit/stop. */
    private static void syncPollRow(JSONObject row, JSONObject media) {
        try {
            JSONObject patch = new JSONObject()
                    .put("question", media.optString("question", ""))
                    .put("options", media.optJSONArray("options") == null
                            ? new JSONArray()
                            : media.optJSONArray("options"))
                    .put("is_anonymous",
                            media.optBoolean("is_anonymous", true))
                    .put("allows_multiple",
                            media.optBoolean("allows_multiple", false))
                    .put("is_quiz", media.optBoolean("is_quiz", false))
                    .put("is_closed",
                            media.optBoolean("is_closed", false));
            if (media.has("correct_option")) {
                patch.put("correct_option", media.optInt("correct_option"));
            }
            if (!media.optString("explanation", "").isEmpty()) {
                patch.put("explanation", media.optString("explanation"));
            }
            client().update("polls",
                    "message_id=eq." + row.optString("id"), patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {}
                        @Override public void onError(int code, String msg) {
                            if (media.optBoolean("is_closed", false)) {
                                try {
                                    client().rpc("close_poll",
                                            new JSONObject().put("p_message",
                                                    row.optString("id")),
                                            new FlashSupabaseClient
                                                    .Callback<JSONArray>() {
                                                @Override public void onSuccess(JSONArray r) {}
                                                @Override public void onError(int c, String m) {}
                                            });
                                } catch (Exception ignored) {}
                            }
                        }
                    });
        } catch (Exception ignored) {}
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
                            @Override public void onError(int code, String m) {
                                // Send retry: polls row already exists
                                // (unique message_id). Reuse it instead
                                // of leaving the poll unvotable.
                                client().select("polls",
                                        "message_id=eq." + messageId
                                                + "&select=id",
                                        new FlashSupabaseClient
                                                .Callback<JSONArray>() {
                                            @Override public void onSuccess(JSONArray rows) {
                                                done.run();
                                            }
                                            @Override public void onError(int c, String mm) {
                                                done.run();
                                            }
                                        });
                            }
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
            JSONObject rowMedia = row == null ? null
                    : row.optJSONObject("media");
            String rowKind = rowMedia == null ? null
                    : cleanText(rowMedia.optString("kind", null));
            if (row != null && ("poll".equals(rowKind)
                    || (rowKind == null
                            && "poll".equals(row.optString("kind"))))) {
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
                // Polls row is authoritative for question/options/
                // closed; media snapshot keeps entities, attached
                // media, open/revoting/shuffle flags and authors.
                media.put("poll_id", poll.optString("id"))
                     .put("is_anonymous", poll.optBoolean("is_anonymous", true))
                     .put("allows_multiple", poll.optBoolean("allows_multiple", false))
                     .put("is_quiz", poll.optBoolean("is_quiz", false))
                     .put("is_closed", poll.optBoolean("is_closed", false));
                if (!poll.optString("question", "").isEmpty()) {
                    media.put("question", poll.optString("question", ""));
                }
                JSONArray pollOptions = poll.optJSONArray("options");
                if (pollOptions != null && pollOptions.length() > 0) {
                    media.put("options", pollOptions);
                }
                if (!poll.isNull("correct_option")) {
                    media.put("correct_option", poll.optInt("correct_option", -1));
                }
                if (!poll.optString("explanation", "").isEmpty()) {
                    media.put("explanation",
                            poll.optString("explanation", ""));
                }
                String closesAt = cleanText(
                        poll.optString("closes_at", null));
                if (closesAt != null) {
                    media.put("closes_at_epoch", epochSeconds(closesAt));
                }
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


    private static final String[] pollingSessionId = {"", "", "", ""};

    /** While the original Enter code screen is showing, poll our server;
     *  when @FlashMessengerVerifyBot verification lands, fill the code into
     *  that same original screen (didReceiveSmsCode is its own auto-fill
     *  path) so it completes sign-in by itself. No invented screen. */
    private static void pollBotVerification(String sessionId, String code, int attempt) {
        if (attempt == 0) {
            if (sessionId.equals(pollingSessionId[currentAccount()])) return;
            pollingSessionId[currentAccount()] = sessionId;
        }
        if (!sessionId.equals(pollingSessionId[currentAccount()])
                || attempt > 150) return;
        try {
            client().rpcAnon("check_phone_verification",
                    new JSONObject().put("p_session", sessionId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject r = rows.length() > 0 ? rows.optJSONObject(0) : null;
                            String status = r == null ? "" : r.optString("status", "");
                            if ("verified".equals(status)) {
                                pollingSessionId[currentAccount()] = "";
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
                                pollingSessionId[currentAccount()] = "";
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








