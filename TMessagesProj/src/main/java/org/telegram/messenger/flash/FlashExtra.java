package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_feed;
import org.telegram.tgnet.tl.TL_bots;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Original-screen handlers behind Profile/Account/Settings/News/Help.
 * No new UI: every branch answers an original TL request from our server.
 */
final class FlashExtra {

    private FlashExtra() {}

    static boolean handle(int account, TLObject request, RequestDelegate cb) {
        // Reports first: every original report entry point must file a
        // real server report (FlashReports), never a fake success from
        // a later handler (reportReaction used to be swallowed).
        if (FlashReports.handle(request, cb)) return true;
        // Business/Settings audit handlers first (hours/location/intro/
        // greet/away/links/chatbots/quick replies + settings paths that
        // used to fall through to FLASH_UNSUPPORTED / Unknown).
        if (FlashBusiness.handle(request, cb)) return true;
        // Themes/colors/icons first: FlashThemes owns chat/app themes,
        // wallpapers, peer colors, emoji-status/reply/avatar icons and
        // sticker/custom-emoji pack documents (see FlashThemes doc).
        // It must precede FlashChats, whose older sticker/emoji
        // branches returned empty documents and the wrong TL type.
        if (FlashThemes.handle(request, cb)) return true;
        if (FlashChats.handle(account, request, cb)) return true;
        if (FlashEconomy.handle(account, request, cb)) return true;

        if (request instanceof TLRPC.TL_users_getFullUser) {
            getFullUser((TLRPC.TL_users_getFullUser) request, cb);
            return true;
        }
        if (request instanceof TL_account.updateProfile) {
            updateProfile((TL_account.updateProfile) request, cb);
            return true;
        }
        if (request instanceof TL_account.checkUsername) {
            checkUsername(((TL_account.checkUsername) request).username, cb);
            return true;
        }
        if (request instanceof TL_account.updateUsername) {
            updateUsername(((TL_account.updateUsername) request).username, cb);
            return true;
        }
        if (request instanceof TL_account.updateBirthday) {
            updateBirthday((TL_account.updateBirthday) request, cb);
            return true;
        }
        if (request instanceof TL_account.updatePersonalChannel) {
            updatePersonalChannel((TL_account.updatePersonalChannel) request, cb);
            return true;
        }
        if (request instanceof TL_account.updateEmojiStatus) {
            updateEmojiStatus((TL_account.updateEmojiStatus) request, cb);
            return true;
        }
        if (request instanceof TL_account.updateColor) {
            updateColor((TL_account.updateColor) request, cb);
            return true;
        }
        if (request instanceof TL_bots.setBotInfo) {
            setBotInfo((TL_bots.setBotInfo) request, cb);
            return true;
        }
        if (request instanceof TL_bots.toggleUsername) {
            // Single active username per bot on our server; the system
            // bot's username can never be deactivated (original screen
            // would otherwise strand @botfather with no public link).
            TL_bots.toggleUsername req = (TL_bots.toggleUsername) request;
            String botId = req.bot == null ? null
                    : FlashBridge.uuidForLong(req.bot.user_id);
            if (botId == null) {
                FlashBridge.err(cb, 400, "USERNAME_INVALID");
                return true;
            }
            FlashBridge.selectBots("id=eq." + botId,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject bot = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (bot == null || (!req.active
                                    && FlashBridge.isSystemBot(bot))) {
                                FlashBridge.err(cb, 400, "USERNAME_INVALID");
                            } else {
                                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            }
                        }
                        @Override public void onError(int c, String m) {
                            FlashBridge.err(cb, 400, "USERNAME_INVALID");
                        }
                    });
            return true;
        }
        if (request instanceof TL_bots.reorderUsernames) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TLRPC.TL_photos_uploadProfilePhoto) {
            uploadProfilePhoto((TLRPC.TL_photos_uploadProfilePhoto) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_photos_updateProfilePhoto) {
            updateProfilePhoto((TLRPC.TL_photos_updateProfilePhoto) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_photos_deletePhotos) {
            deletePhotos((TLRPC.TL_photos_deletePhotos) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_photos_getUserPhotos) {
            getUserPhotos((TLRPC.TL_photos_getUserPhotos) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_contacts_resolveUsername) {
            resolveUsername(((TLRPC.TL_contacts_resolveUsername) request).username, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_contacts_resolvePhone) {
            resolvePhone(((TLRPC.TL_contacts_resolvePhone) request).phone, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_contacts_exportContactToken) {
            exportContactToken(cb);
            return true;
        }
        if (request instanceof TLRPC.TL_contacts_importContactToken) {
            importContactToken(((TLRPC.TL_contacts_importContactToken) request).token, cb);
            return true;
        }
        if (request instanceof TL_account.updateStatus) {
            boolean offline = ((TL_account.updateStatus) request).offline;
            FlashBridge.setPresence(!offline);
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TL_account.getPrivacy) {
            getPrivacy((TL_account.getPrivacy) request, cb);
            return true;
        }
        if (request instanceof TL_account.setPrivacy) {
            setPrivacy((TL_account.setPrivacy) request, cb);
            return true;
        }
        if (request instanceof TL_account.getGlobalPrivacySettings) {
            getSettings("privacy", json -> {
                TLRPC.TL_globalPrivacySettings res = new TLRPC.TL_globalPrivacySettings();
                res.archive_and_mute_new_noncontact_peers =
                        json.optBoolean("archive_and_mute", false);
                res.keep_archived_unmuted = json.optBoolean("keep_archived_unmuted", false);
                res.keep_archived_folders = json.optBoolean("keep_archived_folders", false);
                res.hide_read_marks = json.optBoolean("hide_read_marks", false);
                res.new_noncontact_peers_require_premium =
                        json.optBoolean("require_premium", false);
                res.display_gifts_button = json.optBoolean("display_gifts_button", true);
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TL_account.setGlobalPrivacySettings) {
            TLRPC.GlobalPrivacySettings settings =
                    ((TL_account.setGlobalPrivacySettings) request).settings;
            try {
                JSONObject json = new JSONObject()
                        .put("archive_and_mute",
                                settings.archive_and_mute_new_noncontact_peers)
                        .put("keep_archived_unmuted", settings.keep_archived_unmuted)
                        .put("keep_archived_folders", settings.keep_archived_folders)
                        .put("hide_read_marks", settings.hide_read_marks)
                        .put("require_premium",
                                settings.new_noncontact_peers_require_premium)
                        .put("display_gifts_button", settings.display_gifts_button);
                saveSettings("privacy", json, () -> {
                    TLRPC.TL_globalPrivacySettings res =
                            new TLRPC.TL_globalPrivacySettings();
                    res.archive_and_mute_new_noncontact_peers =
                            settings.archive_and_mute_new_noncontact_peers;
                    res.keep_archived_unmuted = settings.keep_archived_unmuted;
                    res.keep_archived_folders = settings.keep_archived_folders;
                    res.hide_read_marks = settings.hide_read_marks;
                    res.new_noncontact_peers_require_premium =
                            settings.new_noncontact_peers_require_premium;
                    res.display_gifts_button = settings.display_gifts_button;
                    FlashBridge.ok(cb, res);
                }, cb);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TL_account.getContentSettings) {
            getSettings("settings", json -> {
                TL_account.contentSettings res = new TL_account.contentSettings();
                res.sensitive_enabled = json.optBoolean("sensitive_enabled", false);
                res.sensitive_can_change = true;
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TL_account.setContentSettings) {
            boolean enabled = ((TL_account.setContentSettings) request).sensitive_enabled;
            try {
                saveSettings("settings",
                        new JSONObject().put("sensitive_enabled", enabled),
                        () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TL_account.getAutoDownloadSettings) {
            getSettings("settings", json -> {
                TL_account.autoDownloadSettings res = new TL_account.autoDownloadSettings();
                res.low = autoDownload(json.optJSONObject("auto_low"));
                res.medium = autoDownload(json.optJSONObject("auto_medium"));
                res.high = autoDownload(json.optJSONObject("auto_high"));
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TL_account.saveAutoDownloadSettings) {
            TL_account.saveAutoDownloadSettings req =
                    (TL_account.saveAutoDownloadSettings) request;
            getSettings("settings", json -> {
                try {
                    String key = req.low ? "auto_low" : req.high ? "auto_high" : "auto_medium";
                    json.put(key, autoDownloadJson(req.settings));
                    saveSettings("settings", json,
                            () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TL_account.getNotifySettings) {
            getNotifySettings((TL_account.getNotifySettings) request, cb);
            return true;
        }
        if (request instanceof TL_account.updateNotifySettings) {
            updateNotifySettings((TL_account.updateNotifySettings) request, cb);
            return true;
        }
        if (request instanceof TL_account.resetNotifySettings) {
            try {
                saveSettingsReplace("notify", new JSONObject(),
                        () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TL_account.getContactSignUpNotification) {
            getSettings("notify", json -> FlashBridge.ok(cb,
                    json.optBoolean("contact_signup_silent", false)
                            ? new TLRPC.TL_boolTrue() : new TLRPC.TL_boolFalse()));
            return true;
        }
        if (request instanceof TL_account.setContactSignUpNotification) {
            boolean silent = ((TL_account.setContactSignUpNotification) request).silent;
            getSettings("notify", json -> {
                try {
                    json.put("contact_signup_silent", silent);
                    saveSettings("notify", json,
                            () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TL_account.getReactionsNotifySettings) {
            // Was hardcoded show_previews=true and set was a fake
            // success: the original Notifications screen reverted on
            // reopen / second device. Persist in user_settings.notify.
            getSettings("notify", json -> FlashBridge.ok(cb,
                    reactionsNotifySettings(json)));
            return true;
        }
        if (request instanceof TL_account.setReactionsNotifySettings) {
            TL_account.TL_reactionsNotifySettings settings =
                    ((TL_account.setReactionsNotifySettings) request).settings;
            getSettings("notify", json -> {
                try {
                    JSONObject value = new JSONObject()
                            .put("show_previews", settings == null
                                    || settings.show_previews)
                            .put("messages_from", reactionsFrom(
                                    settings == null ? null
                                            : settings.messages_notify_from))
                            .put("stories_from", reactionsFrom(
                                    settings == null ? null
                                            : settings.stories_notify_from))
                            .put("poll_votes_from", reactionsFrom(
                                    settings == null ? null
                                            : settings.poll_votes_notify_from));
                    json.put("reactions", value);
                    saveSettings("notify", json, () -> FlashBridge.ok(cb,
                            reactionsNotifySettings(json)), cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TL_account.getAccountTTL) {
            getSettings("settings", json -> {
                TLRPC.TL_accountDaysTTL res = new TLRPC.TL_accountDaysTTL();
                res.days = json.optInt("account_ttl_days", 548);
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TL_account.setAccountTTL) {
            int days = ((TL_account.setAccountTTL) request).ttl == null ? 548
                    : ((TL_account.setAccountTTL) request).ttl.days;
            getSettings("settings", json -> {
                try {
                    json.put("account_ttl_days", days);
                    saveSettings("settings", json,
                            () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TL_account.getAuthorizations) {
          // Real sessions from our server (original Devices screen):
          // every signed-in device, current marked, terminable below.
          getSettings("settings", settingsJson -> {
            TL_account.authorizations res = new TL_account.authorizations();
            res.authorization_ttl_days =
                    settingsJson.optInt("auth_ttl_days", 180);
            FlashBridge.client().rpc("list_my_sessions", new JSONObject(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            boolean hasCurrent = false;
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row == null) continue;
                                TLRPC.TL_authorization auth =
                                        new TLRPC.TL_authorization();
                                auth.current = row.optBoolean("current", false);
                                hasCurrent |= auth.current;
                                auth.official_app = true;
                                auth.unconfirmed =
                                        !row.optBoolean("confirmed", true);
                                auth.hash = row.optLong("hash", 0);
                                auth.device_model =
                                        row.optString("device_model", "");
                                auth.platform = row.optString("platform", "");
                                auth.system_version =
                                        row.optString("system_version", "");
                                auth.app_name =
                                        row.optString("app_name", "Flash X");
                                if ("Flash Messenger".equals(auth.app_name)
                                        || "Telegram".equals(auth.app_name)
                                        || "Flash".equals(auth.app_name)) {
                                    auth.app_name = "Flash X";
                                }
                                auth.app_version =
                                        row.optString("app_version", "");
                                auth.date_created =
                                        (int) row.optLong("date_created", 0);
                                auth.date_active =
                                        (int) row.optLong("date_active", 0);
                                // No IP/location is stored or shown; the
                                // device timezone is the honest region.
                                auth.ip = "";
                                auth.country = "";
                                auth.region = row.optString("timezone", "");
                                res.authorizations.add(auth);
                            }
                            if (!hasCurrent) {
                                // Registration may still be in flight on a
                                // fresh login: never show an empty Devices
                                // screen for the device in hand.
                                TLRPC.TL_authorization auth =
                                        new TLRPC.TL_authorization();
                                auth.current = true;
                                auth.official_app = true;
                                auth.hash = 0;
                                auth.device_model = android.os.Build.MODEL;
                                auth.platform = "Android";
                                auth.system_version =
                                        android.os.Build.VERSION.RELEASE;
                                auth.app_name = "Flash X";
                                auth.app_version = "";
                                auth.date_created =
                                        (int) (System.currentTimeMillis() / 1000);
                                auth.date_active = auth.date_created;
                                auth.ip = "";
                                auth.country = "";
                                auth.region = "";
                                res.authorizations.add(0, auth);
                            }
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int c, String m) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
          });
            return true;
        }
        if (request instanceof TL_account.resetAuthorization) {
            // Terminate ONE other device session on the server (auth
            // session + refresh tokens + its push tokens are deleted).
            long hash = ((TL_account.resetAuthorization) request).hash;
            try {
                FlashBridge.client().rpc("revoke_my_session",
                        new JSONObject().put("p_hash", hash),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            }
                            @Override public void onError(int c, String m) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TL_account.resetWebAuthorizations
                || request instanceof TL_account.resetWebAuthorization) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TL_account.getWebAuthorizations) {
            FlashBridge.ok(cb, new TL_account.webAuthorizations());
            return true;
        }
        if (request instanceof TL_account.getPassword) {
            // Linked account email persists server-side (profiles.
            // recovery_email, set only after code verification). The
            // original Settings screen shows it via login_email_pattern;
            // the server returns only a masked pattern, never the address
            // (recovery_email column itself stays revoked for clients).
            TL_account.TL_password res = new TL_account.TL_password();
            res.has_password = false;
            res.has_recovery = false;
            res.has_secure_values = false;
            res.hint = "";
            res.email_unconfirmed_pattern = "";
            res.login_email_pattern = "";
            try {
                FlashBridge.client().rpc("my_recovery_email_pattern",
                        new JSONObject(),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject row = FlashGuard.first(rows);
                                String pattern = row == null ? ""
                                        : FlashGuard.str(row, "pattern");
                                if (pattern.isEmpty() && rows != null
                                        && rows.length() > 0) {
                                    pattern = rows.optString(0, "");
                                }
                                res.login_email_pattern =
                                        pattern == null ? "" : pattern;
                                res.has_recovery =
                                        !res.login_email_pattern.isEmpty();
                                FlashBridge.ok(cb, res);
                            }
                            @Override public void onError(int code, String msg) {
                                // Settings must still open (no crash, no
                                // logout) if the pattern lookup fails.
                                org.telegram.messenger.FileLog.e(
                                        "getPassword email pattern http=" + code);
                                FlashBridge.ok(cb, res);
                            }
                        });
            } catch (Exception e) {
                org.telegram.messenger.FileLog.e(e);
                FlashBridge.ok(cb, res);
            }
            return true;
        }
        if (request instanceof TL_account.deleteAccount) {
            // Explicit original delete choice only (never logout /
            // delete-from-device, which stay local). Server soft-
            // deletes THIS signed-in account (identity, phone link,
            // contacts, push rows, sessions); other accounts on the
            // device are untouched. Without a live session ownership
            // cannot be proved, and the owner account is protected
            // server-side -- both answer honestly, never fake success.
            if (!FlashBridge.client().isLoggedIn()) {
                FlashBridge.err(cb, 403, "ACCOUNT_DELETE_FORBIDDEN");
                return true;
            }
            final int slot = FlashBridge.currentAccount();
            try {
                FlashBridge.client().rpc("flash_delete_my_account",
                        new JSONObject(),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        FlashSupabaseClient.withAccount(slot, () -> {
                            try {
                                FlashBridge.onLocalLogout(slot);
                            } catch (Throwable ignored) {}
                            FlashBridge.ok(cb,
                                    new TLRPC.TL_boolTrue());
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        if (msg != null
                                && msg.contains("owner_protected")) {
                            FlashBridge.err(cb, 403,
                                    "ACCOUNT_DELETE_FORBIDDEN");
                        } else {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    }
                });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        // ---- News (original TL_feed surfaces) ----
        if (request instanceof TL_feed.TL_feed_getForYou) {
            TL_feed.TL_feed_getForYou req = (TL_feed.TL_feed_getForYou) request;
            boolean search = req.query != null && !req.query.trim().isEmpty();
            newsFeed("for_you", req.query, req.limit, null, null,
                    req.refresh, null, null, 0, items -> {
                getSettings("feed", feedJson -> {
                    TL_feed.ForYouFeed res = new TL_feed.ForYouFeed();
                    fillNews(items, (messages, chats, users) -> {
                        // Interest-categories card (original feed item)
                        // until the user saved a selection; only alongside
                        // real posts so an empty feed still ends cleanly.
                        JSONArray selected =
                                feedJson.optJSONArray("interest_categories");
                        if (!search && !messages.isEmpty()
                                && (selected == null || selected.length() == 0)) {
                            res.items.add(
                                    new TL_feed.TL_feedItemInterestCategories());
                        }
                        // Album posts travel as one feed item group.
                        int i = 0;
                        while (i < messages.size()) {
                            TLRPC.Message message = messages.get(i);
                            if (message.grouped_id != 0) {
                                TL_feed.TL_feedItemMessageGroup group =
                                        new TL_feed.TL_feedItemMessageGroup();
                                long dialog = dialogIdOf(message);
                                while (i < messages.size()
                                        && messages.get(i).grouped_id
                                                == message.grouped_id
                                        && dialogIdOf(messages.get(i)) == dialog) {
                                    group.messages.add(messages.get(i));
                                    i++;
                                }
                                if (group.messages.size() == 1) {
                                    TL_feed.TL_feedItemMessage item =
                                            new TL_feed.TL_feedItemMessage();
                                    item.message = group.messages.get(0);
                                    res.items.add(item);
                                } else {
                                    res.items.add(group);
                                }
                            } else {
                                TL_feed.TL_feedItemMessage item =
                                        new TL_feed.TL_feedItemMessage();
                                item.message = message;
                                res.items.add(item);
                                i++;
                            }
                        }
                        res.chats.addAll(chats);
                        res.users.addAll(users);
                        res.flags |= 1;
                        res.recommendation_id =
                                System.currentTimeMillis() / 1000;
                        FlashBridge.ok(cb, res);
                    });
                });
            }, cb);
            return true;
        }
        if (request instanceof TL_feed.TL_feed_getFeed) {
            TL_feed.TL_feed_getFeed req = (TL_feed.TL_feed_getFeed) request;
            // Added sources save rides on this request (original
            // NewsSettings.saveSources): persist before answering, and
            // answer with the real saved settings, never defaults that
            // would overwrite the device's cache.
            getSettings("feed", feedJson -> {
                Runnable load = () -> {
                    Integer before = req.offset_position == null ? null
                            : req.offset_position.date;
                    String beforeId = req.offset_position == null ? null
                            : FlashBridge.uuidForInt(req.offset_position.id);
                    Boolean excludeArchive = req.settings == null ? null
                            : req.settings.exclude_archive;
                    JSONArray filterIds = null;
                    if (req.settings != null
                            && req.settings.filter_ids != null) {
                        filterIds = new JSONArray();
                        for (Integer id : req.settings.filter_ids) {
                            filterIds.put(id);
                        }
                    }
                    newsFeed("added", null,
                            req.limit > 0 ? req.limit : 50, before, beforeId,
                            false, excludeArchive, filterIds,
                            Math.max(0, req.add_offset), items -> {
                        fillNews(items, (messages, chats, users) -> {
                            TL_feed.TL_feedMessages res =
                                    new TL_feed.TL_feedMessages();
                            res.messages.addAll(messages);
                            res.chats.addAll(chats);
                            res.users.addAll(users);
                            res.settings = feedSettings(feedJson);
                            if (!messages.isEmpty()) {
                                res.max_position =
                                        position(messages.get(0));
                                res.min_position = position(
                                        messages.get(messages.size() - 1));
                            }
                            loadFeedReadPosition(req.filter_id, readPos -> {
                                if (readPos != null) {
                                    res.read_max_position = readPos;
                                } else if (res.max_position != null) {
                                    res.read_max_position = res.max_position;
                                }
                                FlashBridge.ok(cb, res);
                            });
                        });
                    }, cb);
                };
                if (req.settings == null) {
                    load.run();
                } else {
                    try {
                        feedJson.put("exclude_archive",
                                req.settings.exclude_archive);
                        if (req.settings.filter_ids != null) {
                            JSONArray ids = new JSONArray();
                            for (Integer id : req.settings.filter_ids) {
                                ids.put(id);
                            }
                            feedJson.put("filter_ids", ids);
                        }
                        saveSettings("feed", feedJson, load, cb);
                    } catch (Exception e) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                }
            });
            return true;
        }
        if (request instanceof TL_feed.TL_feed_readFeed) {
            TL_feed.TL_feed_readFeed req = (TL_feed.TL_feed_readFeed) request;
            saveFeedReadPosition(req, cb);
            return true;
        }
        if (request instanceof TL_feed.TL_feed_getSettings) {
            getSettings("feed", json -> FlashBridge.ok(cb, feedSettings(json)));
            return true;
        }
        if (request instanceof TL_feed.TL_feed_setSelectedTab) {
            boolean openAdded = ((TL_feed.TL_feed_setSelectedTab) request).open_added;
            getSettings("feed", json -> {
                try {
                    json.put("open_added", openAdded);
                    saveSettings("feed", json,
                            () -> FlashBridge.ok(cb, feedSettings(json)), cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TL_feed.TL_feed_setForYouSettings) {
            TL_feed.TL_feed_setForYouSettings req =
                    (TL_feed.TL_feed_setForYouSettings) request;
            getSettings("feed", json -> {
                try {
                    if (req.translate_to_lang != null) {
                        json.put("translate_to_lang", req.translate_to_lang);
                    } else {
                        // Original semantics: no target = translation off.
                        json.remove("translate_to_lang");
                    }
                    if (req.do_not_translate_langs != null) {
                        JSONArray skipped = new JSONArray();
                        for (String lang : req.do_not_translate_langs) {
                            skipped.put(lang);
                        }
                        json.put("do_not_translate_langs", skipped);
                    }
                    saveSettings("feed", json,
                            () -> FlashBridge.ok(cb, feedSettings(json)), cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TL_feed.TL_feed_getInterestCategories) {
            getSettings("feed", json -> {
                TL_feed.TL_interestCategories res = new TL_feed.TL_interestCategories();
                String[][] categories = {
                        {"1", "News", "📰"}, {"2", "Technology", "💻"},
                        {"3", "Sports", "⚽"}, {"4", "Entertainment", "🎬"},
                        {"5", "Music", "🎵"}, {"6", "Gaming", "🎮"},
                        {"7", "Science", "🔬"}, {"8", "Business", "💼"}};
                for (String[] category : categories) {
                    TL_feed.InterestCategory item = new TL_feed.InterestCategory();
                    item.id = Integer.parseInt(category[0]);
                    item.title = category[1];
                    item.emoji = category[2];
                    res.categories.add(item);
                }
                JSONArray selected = json.optJSONArray("interest_categories");
                if (selected != null) {
                    for (int i = 0; i < selected.length(); i++) {
                        res.selected.add(selected.optInt(i));
                    }
                }
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TL_feed.TL_feed_setInterestCategories) {
            TL_feed.TL_feed_setInterestCategories req =
                    (TL_feed.TL_feed_setInterestCategories) request;
            getSettings("feed", json -> {
                try {
                    JSONArray selected = new JSONArray();
                    for (Integer id : req.category_ids) selected.put(id);
                    json.put("interest_categories", selected);
                    saveSettings("feed", json,
                            () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TL_feed.TL_feed_likePost
                || request instanceof TL_feed.TL_feed_dislikePost) {
            boolean like = request instanceof TL_feed.TL_feed_likePost;
            TLRPC.InputPeer peer = like
                    ? ((TL_feed.TL_feed_likePost) request).peer
                    : ((TL_feed.TL_feed_dislikePost) request).peer;
            int msgId = like ? ((TL_feed.TL_feed_likePost) request).msg_id
                    : ((TL_feed.TL_feed_dislikePost) request).msg_id;
            FlashBridge.peerIds(peer, (authorId, chatId, peerTl) -> {
                String messageId = FlashBridge.uuidForInt(msgId);
                if (messageId == null || chatId == null) {
                    FlashBridge.err(cb, 400, "MSG_ID_INVALID");
                    return;
                }
                // The signal must name a real post of that channel, not
                // any message id the client happens to hold.
                FlashBridge.client().select("messages",
                        "id=eq." + messageId + "&chat_id=eq." + chatId
                                + "&select=id",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                if (rows.length() == 0) {
                                    FlashBridge.err(cb, 400, "MSG_ID_INVALID");
                                    return;
                                }
                                saveFeedReaction(messageId, like, cb);
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        });
            });
            return true;
        }
        if (request instanceof TL_feed.TL_feed_getSponsoredMessages) {
            TLRPC.TL_messages_sponsoredMessagesEmpty res =
                    new TLRPC.TL_messages_sponsoredMessagesEmpty();
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TL_feed.TL_feed_getHiddenChannels) {
            TL_feed.TL_feed_getHiddenChannels req =
                    (TL_feed.TL_feed_getHiddenChannels) request;
            FlashBridge.client().select("feed_hidden_channels",
                    "user_id=eq." + FlashBridge.client().getUserId()
                            + "&select=*&order=created_at.desc",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            ArrayList<JSONObject> hiddenRows = new ArrayList<>();
                            ArrayList<String> chatIds = new ArrayList<>();
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row == null) continue;
                                hiddenRows.add(row);
                                chatIds.add(row.optString("chat_id"));
                            }
                            FlashBridge.loadChats(chatIds, chats -> {
                                java.util.Map<Long, TLRPC.Chat> byId =
                                        new java.util.HashMap<>();
                                for (TLRPC.Chat chat : chats) {
                                    byId.put(chat.id, chat);
                                }
                                String query = req.query == null ? ""
                                        : req.query.trim().toLowerCase(
                                                java.util.Locale.ROOT);
                                ArrayList<JSONObject> matched =
                                        new ArrayList<>();
                                for (JSONObject row : hiddenRows) {
                                    TLRPC.Chat chat = byId.get(FlashBridge
                                            .longId(row.optString("chat_id")));
                                    if (chat == null) continue;
                                    if (!query.isEmpty()
                                            && !(chat.title != null && chat.title
                                                    .toLowerCase(java.util
                                                            .Locale.ROOT)
                                                    .contains(query))
                                            && !(chat.username != null
                                                    && chat.username
                                                            .toLowerCase(
                                                                    java.util
                                                                    .Locale
                                                                    .ROOT)
                                                            .contains(query))) {
                                        continue;
                                    }
                                    matched.add(row);
                                }
                                int offset = 0;
                                try {
                                    offset = Math.max(0, Integer.parseInt(
                                            req.offset == null
                                                    || req.offset.isEmpty()
                                                    ? "0" : req.offset));
                                } catch (Exception ignored) {}
                                int limit = req.limit > 0 ? req.limit
                                        : matched.size();
                                TL_feed.HiddenChannels res =
                                        new TL_feed.HiddenChannels();
                                res.count = matched.size();
                                int end = Math.min(matched.size(),
                                        offset + limit);
                                for (int i = offset; i < end; i++) {
                                    JSONObject row = matched.get(i);
                                    TL_feed.HiddenChannel item =
                                            new TL_feed.HiddenChannel();
                                    TLRPC.TL_peerChannel peer =
                                            new TLRPC.TL_peerChannel();
                                    peer.channel_id = FlashBridge.longId(
                                            row.optString("chat_id"));
                                    item.peer = peer;
                                    item.hidden_at = (int) FlashBridge
                                            .epochSeconds(row.optString(
                                                    "created_at", null));
                                    res.items.add(item);
                                    TLRPC.Chat chat = byId.get(peer.channel_id);
                                    if (chat != null
                                            && !res.chats.contains(chat)) {
                                        res.chats.add(chat);
                                    }
                                }
                                // Never null: writeString(null) corrupts
                                // the serialized response.
                                res.next_offset = end < matched.size()
                                        ? String.valueOf(end) : "";
                                FlashBridge.ok(cb, res);
                            });
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
            return true;
        }
        if (request instanceof TL_feed.TL_feed_setChannelHidden) {
            TL_feed.TL_feed_setChannelHidden req =
                    (TL_feed.TL_feed_setChannelHidden) request;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            if (chatId == null) {
                FlashBridge.err(cb, 400, "CHANNEL_INVALID");
                return true;
            }
            if (req.hidden) {
                try {
                    JSONObject row = new JSONObject()
                            .put("user_id", FlashBridge.client().getUserId())
                            .put("chat_id", chatId);
                    FlashBridge.client().upsert("feed_hidden_channels",
                            "user_id,chat_id", row,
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
                FlashBridge.client().delete("feed_hidden_channels",
                        "user_id=eq." + FlashBridge.client().getUserId()
                                + "&chat_id=eq." + chatId,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        });
            }
            return true;
        }
        if (request instanceof TLRPC.TL_channels_editChannelNews) {
            TLRPC.TL_channels_editChannelNews req =
                    (TLRPC.TL_channels_editChannelNews) request;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            if (chatId == null) {
                FlashBridge.err(cb, 400, "CHANNEL_INVALID");
                return true;
            }
            try {
                JSONObject args = new JSONObject()
                        .put("p_chat", chatId)
                        .put("p_in_news", req.news)
                        .put("p_leave", false);
                FlashBridge.client().rpc("set_channel_news", args,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                ArrayList<String> ids = new ArrayList<>();
                                ids.add(chatId);
                                FlashBridge.loadChats(ids, chats -> {
                                    TLRPC.TL_updates res =
                                            new TLRPC.TL_updates();
                                    for (TLRPC.Chat chat : chats) {
                                        chat.in_news = req.news;
                                        chat.left = false;
                                        res.chats.add(chat);
                                    }
                                    res.date = (int) (System
                                            .currentTimeMillis() / 1000);
                                    FlashBridge.ok(cb, res);
                                    FlashBridge.loadDialogs(null);
                                });
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.err(cb, 403, msg != null
                                        && msg.contains("channel_private")
                                        ? "CHANNEL_PRIVATE" : "FLASH_ERROR");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLRPC.TL_messages_reportFeedEvents
                || request instanceof TLRPC.TL_messages_reportReadMetrics) {
            // Feed view/dwell telemetry: accepted so the original
            // outbox does not retry for an hour, but not stored on our
            // server (no telemetry table by design). The signals that
            // change ranking -- like/dislike/hide -- are stored above.
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TL_feed.TL_feed_translatePosts) {
            FlashEconomy.translateFeed((TL_feed.TL_feed_translatePosts) request, cb);
            return true;
        }
        // ---- Help / config / updates ----
        if (request instanceof TLRPC.TL_help_getConfig) {
            TLRPC.TL_config res = new TLRPC.TL_config();
            res.date = (int) (System.currentTimeMillis() / 1000);
            res.expires = res.date + 3600;
            res.test_mode = false;
            res.this_dc = 1;
            res.dc_options = new ArrayList<>();
            res.dc_txt_domain_name = "";
            res.chat_size_max = 200000;
            res.megagroup_size_max = 200000;
            res.forwarded_count_max = 100;
            res.online_update_period_ms = 120000;
            res.offline_blur_timeout_ms = 5000;
            res.offline_idle_timeout_ms = 30000;
            res.online_cloud_timeout_ms = 300000;
            res.notify_cloud_delay_ms = 30000;
            res.notify_default_delay_ms = 1500;
            res.push_chat_period_ms = 60000;
            res.push_chat_limit = 2;
            res.edit_time_limit = 172800;
            res.revoke_time_limit = 172800;
            res.revoke_pm_time_limit = 172800;
            res.rating_e_decay = 2419200;
            res.stickers_recent_limit = 30;
            res.channels_read_media_period = 604800;
            res.tmp_sessions = 0;
            res.call_receive_timeout_ms = 20000;
            res.call_ring_timeout_ms = 90000;
            res.call_connect_timeout_ms = 30000;
            res.call_packet_timeout_ms = 10000;
            res.me_url_prefix = FlashBridge.profileLinkBase();
            res.autoupdate_url_prefix = FlashBridge.profileLinkBase();
            // Original GIF tab searches via the @gif inline bot;
            // null here disabled search/trending entirely. Our
            // server seeds that system bot and answers from the
            // gif_catalog table (FlashEconomy.gifCatalogResults).
            res.gif_search_username = "gif";
            res.venue_search_username = null;
            res.img_search_username = null;
            res.static_maps_provider = "telegram";
            res.caption_length_max = 1024;
            res.message_length_max = 4096;
            res.webfile_dc_id = 1;
            res.suggested_lang_code = null;
            res.lang_pack_version = 0;
            res.base_lang_pack_version = 0;
            res.reactions_default = new TLRPC.TL_reactionEmoji();
            ((TLRPC.TL_reactionEmoji) res.reactions_default).emoticon = "❤";
            res.autologin_token = "";
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_help_getAppConfig) {
            // Admin limits (app_limits) drive the original config:
            // free/Premium values the owner edits in Admin reach the
            // client instead of the hardcoded defaults below.
            FlashBridge.client().select("app_limits",
                    "select=key,free_value,premium_value",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    // Marketplace commission/bounds live in
                    // app_config.extra_features (Admin-owned); the
                    // original resale sheet reads them through the
                    // standard app-config keys below.
                    FlashBridge.client().select("app_config",
                            "key=eq.extra_features&select=value",
                            new FlashSupabaseClient
                                    .Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray cfg) {
                            JSONObject extra = cfg.length() > 0
                                    && cfg.optJSONObject(0) != null
                                    ? cfg.optJSONObject(0)
                                            .optJSONObject("value")
                                    : null;
                            TLRPC.TL_help_appConfig res =
                                    new TLRPC.TL_help_appConfig();
                            res.hash = 4;
                            res.config = appConfigJson(rows, extra);
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int c, String m) {
                            TLRPC.TL_help_appConfig res =
                                    new TLRPC.TL_help_appConfig();
                            res.hash = 4;
                            res.config = appConfigJson(rows, null);
                            FlashBridge.ok(cb, res);
                        }
                    });
                }
                @Override public void onError(int code, String msg) {
                    TLRPC.TL_help_appConfig res =
                            new TLRPC.TL_help_appConfig();
                    res.hash = 4;
                    res.config = appConfigJson(null, null);
                    FlashBridge.ok(cb, res);
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_help_getAppUpdate) {
            // Original update screen, driven by Admin min-version
            // config. Fetch app_config fresh first: on an existing
            // session the cached values were never loaded (only a
            // fresh login loaded them), so Admin updates never
            // arrived in Release.
            FlashBridge.loadAppConfig(() -> {
                int currentCode = 0;
                try {
                    currentCode = org.telegram.messenger.ApplicationLoader
                            .applicationContext.getPackageManager()
                            .getPackageInfo(org.telegram.messenger
                                    .ApplicationLoader.applicationContext
                                    .getPackageName(), 0).versionCode;
                } catch (Exception ignored) {}
                // Displayed versionCode is the base code (7422 for
                // 13.4.7); the raw APK code appends an ABI digit
                // (74229). Admin may store either scale, so both
                // sides normalize to the displayed scale. An update
                // is offered when the displayed code OR the version
                // name is newer: Admin set 74223 + 13.4.8 over a
                // 7422 / 13.4.7 install and code-only comparison
                // hid the sheet entirely (2026-12-25). After the
                // 13.4.8 / 7423 install neither side is newer, so
                // there is no update loop.
                int displayedCode = currentCode > 9999
                        ? currentCode / 10 : currentCode;
                int minCode = FlashBridge.minAppVersionCode;
                int minDisplayed = minCode > 9999 ? minCode / 10 : minCode;
                String currentName = "";
                try {
                    currentName = org.telegram.messenger.ApplicationLoader
                            .applicationContext.getPackageManager()
                            .getPackageInfo(org.telegram.messenger
                                    .ApplicationLoader.applicationContext
                                    .getPackageName(), 0).versionName;
                } catch (Exception ignored) {}
                if (currentName == null) currentName = "";
                boolean codeNewer = minDisplayed > 0
                        && displayedCode < minDisplayed;
                boolean nameNewer = FlashBridge.minVersionName != null
                        && !FlashBridge.minVersionName.isEmpty()
                        && compareVersionNames(currentName,
                                FlashBridge.minVersionName) < 0;
                String url = FlashBridge.updateUrl == null
                        ? "" : FlashBridge.updateUrl.trim();
                if ((codeNewer || nameNewer)
                        && url.startsWith("https://")) {
                    TLRPC.TL_help_appUpdate update =
                            new TLRPC.TL_help_appUpdate();
                    update.can_not_skip = FlashBridge.forceUpdate;
                    update.id = Math.max(minDisplayed, displayedCode + 1);
                    update.version = FlashBridge.minVersionName == null
                            || FlashBridge.minVersionName.isEmpty()
                            ? String.valueOf(minDisplayed)
                            : FlashBridge.minVersionName;
                    update.text = FlashBridge.forceUpdateMessage == null
                            || FlashBridge.forceUpdateMessage.isEmpty()
                            ? "A new version is available. Please update."
                            : FlashBridge.forceUpdateMessage;
                    update.url = url;
                    FlashBridge.ok(cb, update);
                } else {
                    FlashBridge.ok(cb, new TLRPC.TL_help_noAppUpdate());
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_help_getNearestDc) {
            TLRPC.TL_nearestDc res = new TLRPC.TL_nearestDc();
            res.country = nearestCountryIso();
            res.this_dc = 1;
            res.nearest_dc = 1;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_help_getCountriesList) {
            // Full original country data from assets/countries.txt.
            // Returning an empty list here made LoginActivity clear its
            // local countries/codes maps, so typing a calling code
            // (e.g. +20) could never auto-match a country.
            FlashBridge.ok(cb, countriesList());
            return true;
        }
        if (request instanceof TLRPC.TL_help_getSupport) {
            // Ask a volunteer opens the server-configured support
            // account (@xxx today, Admin-changeable realtime), never
            // the signed-in user. The account carries is_support, so
            // the original "support" status shows in the chat.
            FlashBridge.client().rpc("get_support_account",
                    new JSONObject(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (row == null) {
                                FlashBridge.err(cb, 404,
                                        "SUPPORT_NOT_CONFIGURED");
                                return;
                            }
                            TLRPC.TL_help_support res =
                                    new TLRPC.TL_help_support();
                            res.phone_number = "";
                            TLRPC.TL_user support =
                                    FlashBridge.toUser(row, false);
                            support.support = true;
                            res.user = support;
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code,
                                                      String msg) {
                            FlashBridge.errSilent(cb, "FLASH_ERROR");
                        }
                    });
            return true;
        }
        if (request instanceof TLRPC.TL_help_getTermsOfServiceUpdate) {
            FlashBridge.ok(cb, new TLRPC.TL_help_termsOfServiceUpdateEmpty());
            return true;
        }
        if (request instanceof TLRPC.TL_help_getPremiumPromo) {
            // Original Premium screen, prices from Admin payment
            // plans on our server. Prices always show; checkout and
            // activation are gated by the configured provider
            // (manual Admin confirmation or Kashier) in paymentForm.
            FlashEconomy.paymentPlans("premium", (configured, provider, plans) -> {
                TLRPC.TL_help_premiumPromo res = new TLRPC.TL_help_premiumPromo();
                res.status_text = "";
                res.status_entities = new ArrayList<>();
                res.video_sections = new ArrayList<>();
                res.videos = new ArrayList<>();
                res.period_options = new ArrayList<>();
                res.users = new ArrayList<>();
                res.currency = "EGP";
                res.monthly_amount = 0;
                {
                    for (int i = 0; i < plans.length(); i++) {
                        org.json.JSONObject plan = plans.optJSONObject(i);
                        if (plan == null) continue;
                        TLRPC.TL_premiumSubscriptionOption option =
                                new TLRPC.TL_premiumSubscriptionOption();
                        option.months = Math.max(1, Math.round(
                                plan.optInt("premium_days", 30) / 30f));
                        option.currency = plan.optString("currency", "EGP");
                        option.amount = plan.optLong("amount_minor", 0);
                        option.can_purchase_upgrade = true;
                        res.period_options.add(option);
                        if (option.months == 1) {
                            res.monthly_amount = option.amount;
                            res.currency = option.currency;
                        }
                    }
                }
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        // help.getPeerColors/getPeerProfileColors: FlashThemes serves
        // the real catalog. The old NotModified answer against an
        // empty client cache left name/profile colors blank.
        if (request instanceof TLRPC.TL_help_getInviteText) {
            TLRPC.TL_help_inviteText res = new TLRPC.TL_help_inviteText();
            res.message = FlashBridge.profileLinkBase();
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_help_getDeepLinkInfo) {
            FlashBridge.ok(cb, new TLRPC.TL_help_deepLinkInfoEmpty());
            return true;
        }
        if (request instanceof TLRPC.TL_help_saveAppLog
                || request instanceof TLRPC.TL_help_setBotUpdatesStatus) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TLRPC.TL_langpack_getLangPack
                || request instanceof TLRPC.TL_langpack_getStrings
                || request instanceof TLRPC.TL_langpack_getDifference
                || request instanceof TLRPC.TL_langpack_getLanguages) {
            // FlashBusiness answers langpack above; this is unreachable.
            FlashBridge.err(cb, 500, "FLASH_ERROR");
            return true;
        }
        return false;
    }

    // ---------- settings storage ----------

    interface JsonCallback { void onJson(JSONObject json); }

    // Whole-row settings cache (speed round 2): every getSettings
    // used to be a full user_settings select=* round trip, and a
    // settings/profile screen fires a dozen of them (themes,
    // notify, privacy, business, feed...) sequentially. One fetch
    // now serves every section for 30 s, coalesced in flight, and
    // flash_bootstrap seeds it at startup. Callers get a deep copy:
    // mutateSettings edits the object it receives, and that must
    // never pollute the cache before the save lands. Writes update
    // the cached section on success; realtime user_settings and
    // logout invalidate. getSettingsStrict (merge-before-save)
    // deliberately stays a fresh network read.
    private static final long SETTINGS_TTL_MS = 30_000L;
    // Per account slot: settings/privacy/folders of one account
    // must never answer another account's screen, and an in-flight
    // fetch for A must not coalesce B's waiters into A's row.
    private static final JSONObject[] settingsRowCache = new JSONObject[4];
    private static final long[] settingsRowCacheAt = new long[4];
    private static final String[] settingsRowOwner = new String[4];
    private static final boolean[] settingsInFlight = new boolean[4];
    @SuppressWarnings("unchecked")
    private static final java.util.List<java.util.AbstractMap.SimpleEntry<
            String, JsonCallback>>[] settingsWaiters =
            new java.util.List[]{
                    new java.util.ArrayList<>(), new java.util.ArrayList<>(),
                    new java.util.ArrayList<>(), new java.util.ArrayList<>()};

    private static int settingsAccount() {
        return FlashBridge.currentAccount();
    }

    static void seedSettingsCache(JSONObject row) {
        if (row == null) return;
        settingsRowCache[settingsAccount()] = row;
        settingsRowCacheAt[settingsAccount()] = System.currentTimeMillis();
        settingsRowOwner[settingsAccount()] = FlashBridge.client().getUserId();
    }

    static void invalidateSettingsCache() {
        settingsRowCache[settingsAccount()] = null;
        settingsRowCacheAt[settingsAccount()] = 0;
        settingsRowOwner[settingsAccount()] = null;
    }

    private static JSONObject settingsSectionCopy(JSONObject row,
                                                  String section) {
        JSONObject json = row == null ? null : row.optJSONObject(section);
        if (json == null) return new JSONObject();
        try { return new JSONObject(json.toString()); }
        catch (Exception e) { return new JSONObject(); }
    }

    private static void finishSettings(JSONObject row, boolean error) {
        java.util.List<java.util.AbstractMap.SimpleEntry<String, JsonCallback>>
                waiters;
        synchronized (FlashExtra.class) {
            if (!error) {
                settingsRowCache[settingsAccount()] = row;
                settingsRowCacheAt[settingsAccount()] = System.currentTimeMillis();
                settingsRowOwner[settingsAccount()] = FlashBridge.client().getUserId();
            }
            settingsInFlight[settingsAccount()] = false;
            waiters = new java.util.ArrayList<>(settingsWaiters[settingsAccount()]);
            settingsWaiters[settingsAccount()].clear();
        }
        for (java.util.AbstractMap.SimpleEntry<String, JsonCallback> waiter
                : waiters) {
            try {
                waiter.getValue().onJson(error ? new JSONObject()
                        : settingsSectionCopy(row, waiter.getKey()));
            } catch (Throwable ignored) {}
        }
    }

    static void getSettings(String section, JsonCallback callback) {
        String me = FlashBridge.client().getUserId();
        if (me == null) { callback.onJson(new JSONObject()); return; }
        JSONObject cached = settingsRowCache[settingsAccount()];
        if (cached != null && me.equals(settingsRowOwner[settingsAccount()])
                && System.currentTimeMillis() - settingsRowCacheAt[settingsAccount()]
                        < SETTINGS_TTL_MS) {
            callback.onJson(settingsSectionCopy(cached, section));
            return;
        }
        synchronized (FlashExtra.class) {
            if (settingsInFlight[settingsAccount()]) {
                settingsWaiters[settingsAccount()].add(new java.util.AbstractMap
                        .SimpleEntry<>(section, callback));
                return;
            }
            settingsInFlight[settingsAccount()] = true;
            settingsWaiters[settingsAccount()].add(new java.util.AbstractMap
                    .SimpleEntry<>(section, callback));
        }
        FlashBridge.client().select("user_settings", "user_id=eq." + me + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        finishSettings(row == null
                                ? new JSONObject() : row, false);
                    }
                    @Override public void onError(int code, String msg) {
                        finishSettings(null, true);
                    }
                });
    }

    /** Merge keys into the stored section: callers that build a fresh
     *  object for one feature (global privacy, content, sponsored...)
     *  used to wipe sibling keys (auto-download, account TTL, notify
     *  exceptions) in the same section. */
    static void saveSettings(String section, JSONObject json, Runnable done,
                             RequestDelegate cb) {
        // Strict read: getSettings() degrades a failed read to {} for
        // display, but merging into {} and replacing the section would
        // wipe every other saved key in it. A failed read fails the
        // save instead (original screen keeps its retry).
        getSettingsStrict(section, stored -> {
            try {
                java.util.Iterator<String> keys = json.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    stored.put(key, json.opt(key));
                }
            } catch (Exception ignored) {}
            saveSettingsReplace(section, stored, done, cb);
        }, cb);
    }

    /** True replace (reset-notify, private business json). */
    private static void getSettingsStrict(String section,
                                          JsonCallback callback,
                                          RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null) {
            FlashBridge.err(cb, 401, "AUTH_KEY_UNREGISTERED");
            return;
        }
        FlashBridge.client().select("user_settings",
                "user_id=eq." + me + "&select=" + section,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        JSONObject json = row == null ? null
                                : row.optJSONObject(section);
                        callback.onJson(json == null
                                ? new JSONObject() : json);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    static void saveSettingsReplace(String section, JSONObject json,
                                    Runnable done, RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null) { FlashBridge.err(cb, 401, "AUTH_KEY_UNREGISTERED"); return; }
        try {
            JSONObject row = new JSONObject().put("user_id", me).put(section, json);
            FlashBridge.client().upsert("user_settings", "user_id", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject cached = settingsRowCache[settingsAccount()];
                            if (cached != null && me.equals(settingsRowOwner[settingsAccount()])) {
                                try {
                                    cached.put(section, new JSONObject(
                                            json.toString()));
                                    settingsRowCacheAt[settingsAccount()] =
                                            System.currentTimeMillis();
                                } catch (Exception ignored) {}
                            }
                            done.run();
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static TLRPC.TL_autoDownloadSettings autoDownload(JSONObject json) {
        TLRPC.TL_autoDownloadSettings res = new TLRPC.TL_autoDownloadSettings();
        if (json != null) {
            res.disabled = json.optBoolean("disabled", false);
            res.video_preload_large = json.optBoolean("video_preload_large", false);
            res.audio_preload_next = json.optBoolean("audio_preload_next", true);
            res.phonecalls_less_data = json.optBoolean("phonecalls_less_data", false);
            res.photo_size_max = json.optInt("photo_size_max", 10485760);
            res.video_size_max = json.optLong("video_size_max", 104857600L);
            res.file_size_max = json.optLong("file_size_max", 104857600L);
            res.video_upload_maxbitrate = json.optInt("video_upload_maxbitrate", 0);
            res.small_queue_active_operations_max =
                    json.optInt("small_queue", 2);
            res.large_queue_active_operations_max =
                    json.optInt("large_queue", 2);
        } else {
            res.photo_size_max = 10485760;
            res.video_size_max = 104857600L;
            res.file_size_max = 104857600L;
            res.small_queue_active_operations_max = 2;
            res.large_queue_active_operations_max = 2;
        }
        return res;
    }

    private static JSONObject autoDownloadJson(TLRPC.TL_autoDownloadSettings settings)
            throws Exception {
        JSONObject json = new JSONObject();
        if (settings == null) return json;
        return json.put("disabled", settings.disabled)
                .put("video_preload_large", settings.video_preload_large)
                .put("audio_preload_next", settings.audio_preload_next)
                .put("phonecalls_less_data", settings.phonecalls_less_data)
                .put("photo_size_max", settings.photo_size_max)
                .put("video_size_max", settings.video_size_max)
                .put("file_size_max", settings.file_size_max)
                .put("video_upload_maxbitrate", settings.video_upload_maxbitrate)
                .put("small_queue", settings.small_queue_active_operations_max)
                .put("large_queue", settings.large_queue_active_operations_max);
    }

    // ---------- profile ----------


    private static void getFullUser(TLRPC.TL_users_getFullUser req, RequestDelegate cb) {
        String userId = req.id instanceof TLRPC.TL_inputUserSelf
                ? FlashBridge.client().getUserId()
                : FlashBridge.uuidForLong(req.id.user_id);
        if (userId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        // Parallel prefetch (speed round 2): profile open used to
        // chain profiles -> phones -> theme -> share-theme ->
        // business -> notify -> gift-count, up to 7 sequential
        // round trips before first paint. Phones and gift-count do
        // not depend on the profile row, so they fire NOW alongside
        // it; theme/notify/business read the settings cache; only
        // share-theme remains a chained read. The gate answers
        // exactly once when prefetch + main chain both land.
        final boolean selfPrefetch = userId.equals(
                FlashBridge.client().getUserId());
        final TLRPC.TL_userFull giftHolder = new TLRPC.TL_userFull();
        final Object[] fullHolder = new Object[2];
        final TLRPC.TL_peerSettings peerHolder =
                new TLRPC.TL_peerSettings();
        final java.util.concurrent.atomic.AtomicInteger gatePending =
                new java.util.concurrent.atomic.AtomicInteger(6);
        final Runnable gate = () -> {
            if (gatePending.decrementAndGet() > 0) return;
            TLRPC.TL_users_userFull res =
                    (TLRPC.TL_users_userFull) fullHolder[0];
            TLRPC.TL_userFull full = (TLRPC.TL_userFull) fullHolder[1];
            if (res == null || full == null) return;
            full.stargifts_count = giftHolder.stargifts_count;
            if (full.stargifts_count > 0) full.flags2 |= 1 << 8;
            // Star rating level badge (original StarRatingView next
            // to last-seen + LimitPreview sheet on tap). It was never
            // set, so no level showed on any profile (2026-12-22
            // screenshot: recipient with gifts, no badge). flags2.17
            // is stars_rating on the wire; without it the local DB
            // round-trip drops the badge on reopen.
            full.stars_rating = giftHolder.stars_rating;
            if (full.stars_rating != null) full.flags2 |= 1 << 17;
            // Profile song pill (new design) renders only from
            // userInfo.saved_music; flags2.21 on the wire.
            full.saved_music = giftHolder.saved_music;
            if (full.saved_music != null) full.flags2 |= 1 << 21;
            // Real peerSettings, not an empty object:
            // MessagesController.savePeerSettings(userFull.settings)
            // overwrites dialog_bar_* (incl. the exception flag
            // behind the original Share My Phone Number checkbox)
            // with whatever this carries.
            full.settings = peerHolder;
            FlashBridge.ok(cb, res);
        };
        ArrayList<String> prefetchIds = new ArrayList<>();
        prefetchIds.add(userId);
        FlashBridge.loadVisiblePhones(prefetchIds, gate);
        FlashBridge.applyPeerPhoneSettings(peerHolder,
                selfPrefetch ? null : userId, row -> gate.run());
        applyGiftCount(giftHolder, userId, selfPrefetch, gate);
        applyStarRating(giftHolder, userId, gate);
        applySavedMusic(giftHolder, userId, gate);
        // Scrubbed server read (v48): direct profiles select showed
        // photo/bio/birthday to every second account regardless of
        // the owner's privacy settings.
        try {
            FlashBridge.client().rpc("flash_profiles_for",
                    new JSONObject().put("p_ids",
                            new JSONArray().put(userId)),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject profile = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (profile == null) {
                            getFullBot(userId, cb);
                            return;
                        }
                        ArrayList<String> ids = new ArrayList<>();
                        ids.add(userId);
                        FlashBridge.loadVisiblePhones(ids, () -> {
                            boolean self = userId.equals(
                                    FlashBridge.client().getUserId());
                            TLRPC.TL_users_userFull res = new TLRPC.TL_users_userFull();
                            TLRPC.TL_userFull full = new TLRPC.TL_userFull();
                            full.id = FlashBridge.longId(userId);
                            // Frozen account (original appearance):
                            // the bio line is exactly the original
                            // frozen notice, whatever the stored
                            // bio says; it returns on unfreeze.
                            full.about = !self
                                    && profile.optBoolean("is_frozen", false)
                                    ? "\u2744 The account was frozen"
                                    : FlashBridge.scamAbout(
                                    profile.optBoolean("is_scam", false),
                                    profile.optBoolean("is_fake", false),
                                    profile.optString("bio", ""));
                            full.common_chats_count =
                                    profile.optInt("_common_chats", 0);
                            boolean callsAllowed = self
                                    || profile.optBoolean("_calls_allowed", true);
                            full.phone_calls_available = callsAllowed;
                            full.video_calls_available = callsAllowed;
                            full.stories_pinned_available = true;
                            full.display_gifts_button = profile
                                    .optBoolean("_display_gifts_button", true);
                            full.flags2 |= 1 << 16;
                            if (profile.optBoolean("is_official", false)) {
                                // Original profile banner row: icon +
                                // "verified as official by the
                                // representatives of Flash Team"
                                // (flags2.12 on TL_userFull).
                                full.bot_verification = FlashBridge
                                        .officialVerification("account");
                                full.flags2 |= 1 << 12;
                            }
                            // Disable Sharing (v55): original UserFull
                            // my/peer flags from the scrubbed profile
                            // read; every original surface (profile
                            // menu, FLAG_SECURE, copy/forward/save/
                            // quote) keys off these two booleans.
                            full.noforwards_my_enabled = profile
                                    .optBoolean("_noforwards_my_enabled", false);
                            full.noforwards_peer_enabled = profile
                                    .optBoolean("_noforwards_peer_enabled", false);
                            if (full.noforwards_my_enabled) {
                                full.flags2 |= 1 << 23;
                            }
                            if (full.noforwards_peer_enabled) {
                                full.flags2 |= 1 << 24;
                            }
                            full.notify_settings = new TLRPC.TL_peerNotifySettings();
                            // settings serializes unconditionally in
                            // TL_userFull; leaving it null NPE'd when
                            // entering private/bot profiles (storage).
                            full.settings = new TLRPC.TL_peerSettings();
                            String avatar = profile.optString("avatar_url", null);
                            if (avatar != null && !avatar.isEmpty()
                                    && !"null".equals(avatar)) {
                                full.profile_photo = FlashFiles.photo(
                                        FlashFiles.mediaJson("avatars",
                                                FlashFiles.avatarPath(avatar),
                                                "image/jpeg", 640, 640, 0, 0,
                                                "avatar.jpg", "photo"));
                                full.flags |= 1 << 2;
                            }
                            String fallbackAvatar = self
                                    ? profile.optString(
                                            "fallback_avatar_url", null)
                                    : null;
                            if (fallbackAvatar != null
                                    && !fallbackAvatar.isEmpty()
                                    && !"null".equals(fallbackAvatar)) {
                                full.fallback_photo = FlashFiles.photo(
                                        FlashFiles.mediaJson("avatars",
                                                FlashFiles.avatarPath(
                                                        fallbackAvatar),
                                                "image/jpeg", 640, 640, 0, 0,
                                                "avatar.jpg", "photo"));
                                full.flags |= 1 << 22;
                            }
                            if (!profile.isNull("birthday")) {
                                String birthday = profile.optString("birthday", "");
                                String[] parts = birthday.split("-");
                                if (parts.length == 3) {
                                    TL_account.TL_birthday value =
                                            new TL_account.TL_birthday();
                                    value.year = parseInt(parts[0]);
                                    value.month = parseInt(parts[1]);
                                    value.day = parseInt(parts[2]);
                                    full.birthday = value;
                                    full.flags2 |= 1 << 5;
                                }
                            }
                            String personalChannel =
                                    profile.optString("personal_channel_id", null);
                            if (personalChannel != null && !personalChannel.isEmpty()
                                    && !"null".equals(personalChannel)) {
                                full.personal_channel_id =
                                        FlashBridge.longId(personalChannel);
                                full.flags2 |= 1 << 6;
                            }
                            if (full.about != null && !full.about.isEmpty()) {
                                full.flags |= 1 << 1;
                            }
                            // flag 4 is phone_calls_available (boolean
                            // field), not notify settings: notify_settings
                            // and settings are unconditional fields.
                            // Surface the stored 1:1 / Saved Messages
                            // chat theme + wallpaper (viewer settings)
                            // so reloads reopen with the applied theme.
                            String themeKey = self ? "self"
                                    : "user_" + full.id;
                            FlashThemes.applyStoredUserTheme(full, themeKey,
                                    () -> FlashThemes
                                            .applyStoredUserShareTheme(full,
                                                    userId, () -> {
                                                // QR decoration theme:
                                                // the original QrShare
                                                // screen reads it from
                                                // full.share_theme
                                                res.full_user = full;
                                                res.users.add(FlashBridge
                                                        .toUser(profile,
                                                                self));
                                                FlashBusiness.applyToFullUser(
                                                        full, profile, self,
                                                        () -> {
                                                    // Real per-peer notify
                                                    // (mute etc.), was an
                                                    // empty object so the
                                                    // profile bell lied.
                                                    getSettings("notify",
                                                            notifyJson -> {
                                                        JSONObject value =
                                                            notifyJson.optJSONObject(
                                                                "user_" + full.id);
                                                        if (value != null) {
                                                            full.notify_settings.show_previews =
                                                                value.optBoolean("show_previews", true);
                                                            full.notify_settings.silent =
                                                                value.optBoolean("silent", false);
                                                            full.notify_settings.mute_until =
                                                                value.optInt("mute_until", 0);
                                                            full.notify_settings.stories_muted =
                                                                value.optBoolean("stories_muted", false);
                                                            full.notify_settings.stories_hide_sender =
                                                                value.optBoolean("stories_hide_sender", false);
                                                        }
                                                        fullHolder[0] = res;
                                                        fullHolder[1] = full;
                                                        gate.run();
                                                    });
                                                });
                                            }));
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

    /**
     * Gifts section gate (root cause, 2026-12-22): the original
     * ProfileActivity only creates the Gifts tab / grid when
     * userInfo.stargifts_count > 0, and getFullUser never set it,
     * so granted collectibles (server rows present, pinned) showed
     * no Gifts section at all -- Posts only. Count from the same
     * gift_ownership rows getSavedStarGifts serves: own profile
     * counts every owned gift (My Gifts shows hidden ones too, so
     * the section can never vanish while gifts exist); another
     * account counts displayed gifts only, matching RLS and the
     * original "gifts chosen to display" semantics. flags2.8 is
     * stargifts_count on the wire, without it the local DB
     * round-trip dropped the count and the tab vanished on reopen.
     * A failed count never blocks the profile itself.
     */
    /** First saved profile song, privacy-gated on the server. */
    private static void applySavedMusic(TLRPC.TL_userFull full,
            String userId, Runnable done) {
        try {
            FlashBridge.client().rpc("flash_saved_music",
                    new JSONObject().put("p_owner", userId)
                            .put("p_offset", 0).put("p_limit", 1),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            try {
                                JSONObject row = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                JSONObject media = row == null ? null
                                        : row.optJSONObject("media");
                                if (media != null) {
                                    full.saved_music =
                                            FlashFiles.document(media);
                                    if (full.saved_music != null) {
                                        full.flags2 |= 1 << 21;
                                    }
                                }
                            } catch (Exception ignored) {}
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

    private static void applyGiftCount(TLRPC.TL_userFull full,
            String userId, boolean self, Runnable done) {
        String filter = "owner_id=eq." + userId
                + "&status=eq.owned"
                + (self ? "" : "&is_displayed=eq.true")
                + "&select=id&limit=1000";
        FlashBridge.client().select("gift_ownership", filter,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        full.stargifts_count = rows.length();
                        if (full.stargifts_count > 0) {
                            full.flags2 |= 1 << 8;
                        }
                        done.run();
                    }
                    @Override public void onError(int code, String msg) {
                        done.run();
                    }
                });
    }

    /**
     * Star rating (level) for the profile header badge + rating
     * sheet, from the server ledger (v65 flash_star_rating: direct
     * gift spend 100%, resale/paid 20%, convert -85%, refund -10x,
     * Admin-editable thresholds). Spender-based like the original:
     * receiving a gift does not raise the recipient, buying one
     * raises the buyer -- both accounts in the 2026-12-22 report had
     * bought gifts, so both badges now show. A failed fetch never
     * blocks the profile.
     */
    private static void applyStarRating(TLRPC.TL_userFull full,
            String userId, Runnable done) {
        try {
            FlashBridge.client().rpc("flash_star_rating",
                    new JSONObject().put("p_user", userId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            full.stars_rating =
                                    FlashBridge.starRatingOf(row);
                            if (full.stars_rating != null) {
                                full.flags2 |= 1 << 17;
                            }
                            done.run();
                        }
                        @Override public void onError(int code,
                                                      String msg) {
                            done.run();
                        }
                    });
        } catch (Exception e) {
            done.run();
        }
    }

    /**
     * Original ChatEditActivity save for a bot (the pencil screen):
     * name flag 8, about flag 1, description flag 2. Previously no
     * handler existed, so saving fell through to FLASH_ERROR. The
     * server RPC is the gate: BotFather only for role=owner (never
     * appointed admins), a user bot only for its owner; verified /
     * official / active are never touched by this path.
     */
    private static void setBotInfo(TL_bots.setBotInfo req,
                                   RequestDelegate cb) {
        String botId = req.bot == null ? null
                : FlashBridge.uuidForLong(req.bot.user_id);
        if (botId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject().put("p_bot", botId);
            if ((req.flags & 8) != 0 && req.name != null) {
                if (req.name.trim().isEmpty()) {
                    FlashBridge.err(cb, 400, "FIRSTNAME_INVALID");
                    return;
                }
                args.put("p_name", req.name.trim());
            }
            if ((req.flags & 1) != 0 && req.about != null) {
                args.put("p_about", req.about);
            }
            if ((req.flags & 2) != 0 && req.description != null) {
                args.put("p_description", req.description);
            }
            editBotProfile(args, cb, true);
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    static void editBotProfile(JSONObject args, RequestDelegate cb,
                               boolean boolResult) {
        if (args != null && args.has("p_name")
                && args.optString("p_name", "").trim().isEmpty()) {
            FlashBridge.err(cb, 400, "FIRSTNAME_INVALID");
            return;
        }
        if (args != null && args.has("p_username")
                && args.optString("p_username", "").trim().isEmpty()) {
            FlashBridge.err(cb, 400, "USERNAME_INVALID");
            return;
        }
        FlashBridge.client().rpc("owner_edit_bot_profile", args,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject bot = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        FlashBridge.pushBotRow(bot);
                        if (boolResult) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        String m = msg == null ? "" : msg;
                        FlashBridge.err(cb, 403, m.contains("owner_only")
                                ? "BOT_EDIT_FORBIDDEN" : "FLASH_ERROR");
                    }
                });
    }

    /** Bot profile in the original profile screen (v24 bots table). */
    private static void getFullBot(String botId, RequestDelegate cb) {
        // Role first: botUser() decides the owner pencil from it.
        FlashBridge.ensureSelfProfile(() -> FlashBridge.selectBots(
                "id=eq." + botId + "&is_active=eq.true",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject bot = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (bot == null) {
                            FlashBridge.err(cb, 400, "USER_ID_INVALID");
                            return;
                        }
                        TLRPC.TL_users_userFull res = new TLRPC.TL_users_userFull();
                        TLRPC.TL_userFull full = new TLRPC.TL_userFull();
                        full.id = FlashBridge.longId(botId);
                        String about = bot.optString("about_text", "");
                        if (about.isEmpty() || "null".equals(about)) {
                            about = bot.optString("description", "");
                        }
                        full.about = FlashBridge.scamAbout(
                                bot.optBoolean("is_scam", false),
                                bot.optBoolean("is_fake", false),
                                "null".equals(about) ? "" : about);
                        if (!full.about.isEmpty()) full.flags |= 1 << 1;
                        full.common_chats_count = 0;
                        full.phone_calls_available = false;
                        full.video_calls_available = false;
                        if (bot.optBoolean("is_official", false)) {
                            full.bot_verification = FlashBridge
                                    .officialVerification("account");
                            full.flags2 |= 1 << 12;
                        }
                        full.notify_settings = new TLRPC.TL_peerNotifySettings();
                        full.settings = new TLRPC.TL_peerSettings();
                        TL_bots.TL_botInfo info = new TL_bots.TL_botInfo();
                        info.user_id = full.id;
                        info.flags |= 1;
                        String desc = bot.optString("description", "");
                        info.description = desc == null
                                || "null".equals(desc) ? "" : desc;
                        info.flags |= 2;
                        // Commands: jsonb when seeded, else parse the
                        // Admin-edited commands_text ("/cmd - text").
                        JSONArray commands = bot.optJSONArray("commands");
                        if (commands != null) {
                            for (int i = 0; i < commands.length(); i++) {
                                JSONObject c = commands.optJSONObject(i);
                                if (c == null) continue;
                                addBotCommand(info, c.optString("command", ""),
                                        c.optString("description", ""),
                                        c.optBoolean("ephemeral", false));
                            }
                        }
                        if (info.commands.isEmpty()) {
                            String text = bot.optString("commands_text", "");
                            if (text != null && !"null".equals(text)) {
                                for (String line : text.split("\\n")) {
                                    String t = line.trim();
                                    if (!t.startsWith("/")) continue;
                                    int dash = t.indexOf(" - ");
                                    String cmd = dash > 0
                                            ? t.substring(1, dash).trim()
                                            : t.substring(1).trim();
                                    String d = dash > 0
                                            ? t.substring(dash + 3).trim() : "";
                                    addBotCommand(info, cmd, d);
                                }
                            }
                        }
                        if (FlashBridge.isSystemBot(bot)) {
                            // Privacy menu item sends /privacy in the
                            // original chat; server replies with the
                            // Admin-edited privacy text. Without this
                            // command the sheet opened Telegram's
                            // external default policy page.
                            addBotCommand(info, "privacy",
                                    "Privacy policy");
                        }
                        if (!info.commands.isEmpty()) info.flags |= 4;
                        JSONObject menuButton = bot.optJSONObject("menu_button");
                        if (menuButton != null) {
                            String type = menuButton.optString("type", "default");
                            if ("commands".equals(type)) {
                                info.menu_button =
                                        new TL_bots.TL_botMenuButtonCommands();
                                info.flags |= 8;
                            } else if ("web_app".equals(type)
                                    && !menuButton.optString("url", "").isEmpty()) {
                                TL_bots.TL_botMenuButton button =
                                        new TL_bots.TL_botMenuButton();
                                button.text = menuButton.optString("text", "Menu");
                                button.url = menuButton.optString("url", "");
                                info.menu_button = button;
                                info.flags |= 8;
                            }
                        }
                        full.bot_info = info;
                        full.flags |= 1 << 3;
                        res.full_user = full;
                        res.users.add(FlashBridge.botUser(bot));
                        // Auto-Delete state for the original menu: the
                        // direct bot chat's ttl_period, if opened.
                        String me = FlashBridge.client().getUserId();
                        FlashBridge.client().select("chats",
                                "bot_id=eq." + botId
                                        + "&owner_id=eq." + me
                                        + "&select=ttl_period&limit=1",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray chats) {
                                        JSONObject chat = chats.length() > 0
                                                ? chats.optJSONObject(0) : null;
                                        int ttl = chat == null ? 0
                                                : chat.optInt("ttl_period", 0);
                                        if (ttl > 0) {
                                            full.ttl_period = ttl;
                                            full.flags |= 1 << 14;
                                        }
                                        FlashBridge.ok(cb, res);
                                    }
                                    @Override public void onError(int c, String m) {
                                        FlashBridge.ok(cb, res);
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 400, "USER_ID_INVALID");
                    }
                }));
    }

    private static void addBotCommand(TL_bots.TL_botInfo info, String command,
                                      String description) {
        addBotCommand(info, command, description, false);
    }

    private static void addBotCommand(TL_bots.TL_botInfo info, String command,
                                      String description, boolean ephemeral) {
        if (command == null || command.isEmpty()) return;
        for (TLRPC.BotCommand existing : info.commands) {
            if (command.equals(existing.command)) return;
        }
        TLRPC.TL_botCommand cmd = new TLRPC.TL_botCommand();
        cmd.command = command;
        cmd.description = description == null ? "" : description;
        cmd.ephemeral = ephemeral;
        cmd.flags = ephemeral ? 1 : 0;
        info.commands.add(cmd);
    }

    private static int parseInt(String value) {
        try { return Integer.parseInt(value); } catch (Exception e) { return 0; }
    }

    private static void updateProfile(TL_account.updateProfile req, RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null) { FlashBridge.err(cb, 401, "AUTH_KEY_UNREGISTERED"); return; }
        try {
            JSONObject patch = new JSONObject();
            String first = req.first_name == null ? "" : req.first_name.trim();
            String last = req.last_name == null ? "" : req.last_name.trim();
            // Blank first name from a poisoned edit screen must never
            // overwrite the set name (v58 server guard is second).
            if (first.isEmpty() && !last.isEmpty()) {
                FlashBridge.err(cb, 400, "FIRSTNAME_INVALID");
                return;
            }
            if (!first.isEmpty()) {
                patch.put("first_name", first)
                     .put("last_name", last)
                     .put("display_name", (first + " " + last).trim());
            }
            if (req.about != null) patch.put("bio", req.about);
            if (patch.length() == 0) {
                FlashBridge.ok(cb, new TLRPC.TL_userEmpty());
                return;
            }
            FlashBridge.client().update("profiles", "id=eq." + me, patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject profile = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (profile != null) FlashBridge.rememberViewerRole(profile);
                            FlashBridge.ok(cb, profile == null
                                    ? new TLRPC.TL_userEmpty()
                                    : FlashBridge.toUser(profile, true));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400, "FIRSTNAME_INVALID");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void checkUsername(String username, RequestDelegate cb) {
        String name = username == null ? "" : username.trim().toLowerCase();
        if (!name.matches("[a-z][a-z0-9_]{4,31}")) {
            FlashBridge.err(cb, 400, "USERNAME_INVALID");
            return;
        }
        String me = FlashBridge.client().getUserId();
        if (FlashBridge.selfProfile() != null
                && name.equals(FlashBridge.selfProfile().optString("username", ""))) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return;
        }
        // Additional usernames owned by me are mine, not "taken":
        // the Username screen checks each owned name and showed
        // "already taken" + a generic error for @naruto/@flash.
        if (FlashBridge.selfProfile() != null) {
            org.json.JSONArray owned = FlashBridge.selfProfile()
                    .optJSONArray("premium_usernames");
            if (owned != null) {
                for (int i = 0; i < owned.length(); i++) {
                    org.json.JSONObject row = owned.optJSONObject(i);
                    if (row != null && name.equals(
                            row.optString("username", ""))) {
                        FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        return;
                    }
                }
            }
        }
        FlashBridge.client().select("profiles",
                "username=eq." + encode(name) + "&select=id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        if (rows.length() > 0) {
                            FlashBridge.err(cb, 400, "USERNAME_OCCUPIED");
                            return;
                        }
                        FlashBridge.client().select("chats",
                                "username=eq." + encode(name) + "&select=id",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray chats) {
                                        if (chats.length() > 0) {
                                            FlashBridge.err(cb, 400, "USERNAME_OCCUPIED");
                                            return;
                                        }
                                        // Bots were not checked: @botfather
                                        // (and any bot name) looked free in
                                        // the original username screen.
                                        FlashBridge.client().select("bots",
                                                "username=eq." + encode(name)
                                                        + "&select=id",
                                                new FlashSupabaseClient.Callback<JSONArray>() {
                                                    @Override public void onSuccess(JSONArray bots) {
                                                        if (bots.length() > 0) {
                                                            FlashBridge.err(cb, 400, "USERNAME_OCCUPIED");
                                                        } else if ("botfather".equals(name)
                                                                && !FlashBridge.viewerIsOwner()) {
                                                            // Reserved forever for
                                                            // the system bot, even
                                                            // after an owner rename.
                                                            FlashBridge.err(cb, 400, "USERNAME_OCCUPIED");
                                                        } else {
                                                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                                                        }
                                                    }
                                                    @Override public void onError(int c, String m) {
                                                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                                                    }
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

    private static void updateUsername(String username, RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        String name = username == null ? "" : username.trim().toLowerCase();
        if (me == null) { FlashBridge.err(cb, 401, "AUTH_KEY_UNREGISTERED"); return; }
        if (!name.isEmpty() && !name.matches("[a-z][a-z0-9_]{4,31}")) {
            FlashBridge.err(cb, 400, "USERNAME_INVALID");
            return;
        }
        try {
            JSONObject patch = new JSONObject();
            patch.put("username", name.isEmpty() ? JSONObject.NULL : name);
            FlashBridge.client().update("profiles", "id=eq." + me, patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject profile = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (profile != null) FlashBridge.rememberViewerRole(profile);
                            FlashBridge.ok(cb, profile == null
                                    ? new TLRPC.TL_userEmpty()
                                    : FlashBridge.toUser(profile, true));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400, "USERNAME_OCCUPIED");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void updateBirthday(TL_account.updateBirthday req, RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        try {
            JSONObject patch = new JSONObject();
            if (req.birthday == null) {
                patch.put("birthday", JSONObject.NULL);
            } else {
                int year = req.birthday.year > 0 ? req.birthday.year : 2000;
                patch.put("birthday", String.format("%04d-%02d-%02d",
                        year, req.birthday.month, req.birthday.day));
            }
            FlashBridge.client().update("profiles", "id=eq." + me, patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400, "BIRTHDAY_INVALID");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void updatePersonalChannel(TL_account.updatePersonalChannel req,
                                              RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        String chatId = req.channel == null ? null
                : FlashBridge.uuidForLong(req.channel.channel_id);
        try {
            JSONObject patch = new JSONObject().put("personal_channel_id",
                    chatId == null ? JSONObject.NULL : chatId);
            FlashBridge.client().update("profiles", "id=eq." + me, patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void updateEmojiStatus(TL_account.updateEmojiStatus req,
                                          RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        long documentId = 0;
        if (req.emoji_status instanceof TLRPC.TL_emojiStatus) {
            documentId = ((TLRPC.TL_emojiStatus) req.emoji_status).document_id;
        }
        try {
            JSONObject patch = new JSONObject().put("emoji_status_document_id",
                    documentId == 0 ? JSONObject.NULL : documentId);
            FlashBridge.client().update("profiles", "id=eq." + me, patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400, "EMOJI_STATUS_INVALID");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void updateColor(TL_account.updateColor req, RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        int color = -1;
        if (req.color instanceof TLRPC.TL_peerColor) {
            color = ((TLRPC.TL_peerColor) req.color).color;
        }
        try {
            JSONObject patch = new JSONObject().put(
                    req.for_profile ? "profile_color_index" : "color_index",
                    color < 0 ? JSONObject.NULL : color);
            FlashBridge.client().update("profiles", "id=eq." + me, patch,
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
    }

    private static void uploadProfilePhoto(TLRPC.TL_photos_uploadProfilePhoto req,
                                           RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null || (req.file == null && req.video == null)) {
            FlashBridge.err(cb, 400, "PHOTO_INVALID");
            return;
        }
        // Animated profile photo (original): req.video carries the
        // profile video, req.file the still frame. The old handler
        // ignored req.video entirely, so a Premium profile video
        // either errored (video-only) or silently became static.
        if (req.video != null && req.bot == null && !req.fallback) {
            uploadProfileVideo(req, cb);
            return;
        }
        byte[] bytes = FlashFiles.assemble(req.file);
        if (bytes == null) {
            FlashBridge.err(cb, 400, "PHOTO_INVALID");
            return;
        }
        // Original bot edit screen sends req.bot (flag 32). It was
        // ignored, so changing BotFather's photo would have replaced
        // Naruto's own avatar. Bot photos go through the owner RPC.
        String botId = req.bot == null ? null
                : FlashBridge.uuidForLong(req.bot.user_id);
        String mime = FlashFiles.mime(req.file.name, "image/jpeg");
        // avatars RLS requires first folder = uploader uid; bot photos
        // under <botId>/ were denied like chat photos were.
        String path = FlashFiles.newPath(
                botId != null ? me + "/bot-" + botId : me,
                req.file.name, mime);
        FlashFiles.upload("avatars", path, bytes, mime, () -> {
            FlashFiles.forget(req.file);
            if (botId != null) {
                setBotPhoto(botId, path, bytes.length, cb);
            } else {
                // Original Public Photo: req.fallback writes the
                // separate fallback column, never the main photo.
                setAvatar(path, bytes.length, cb, req.fallback);
            }
        }, () -> FlashBridge.err(cb, 500, "FLASH_ERROR"));
    }

    private static void uploadProfileVideo(
            TLRPC.TL_photos_uploadProfilePhoto req, RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        byte[] videoBytes = FlashFiles.assemble(req.video);
        byte[] frameBytes = req.file == null ? null
                : FlashFiles.assemble(req.file);
        if (me == null || videoBytes == null) {
            FlashBridge.err(cb, 400, "PHOTO_INVALID");
            return;
        }
        String videoMime = FlashFiles.mime(req.video.name, "video/mp4");
        String videoPath = FlashFiles.newPath(me, req.video.name, videoMime);
        FlashFiles.upload("avatars", videoPath, videoBytes, videoMime, () -> {
            FlashFiles.forget(req.video);
            if (frameBytes != null) {
                String frameMime = FlashFiles.mime(req.file.name,
                        "image/jpeg");
                String framePath = FlashFiles.newPath(me, req.file.name,
                        frameMime);
                FlashFiles.upload("avatars", framePath, frameBytes,
                        frameMime, () -> {
                    FlashFiles.forget(req.file);
                    setAvatarVideo(framePath, frameBytes.length, videoPath,
                            videoBytes.length, req.video_start_ts, cb);
                }, () -> FlashBridge.err(cb, 500, "FLASH_ERROR"));
            } else {
                setAvatarVideo(null, 0, videoPath, videoBytes.length,
                        req.video_start_ts, cb);
            }
        }, () -> FlashBridge.err(cb, 500, "FLASH_ERROR"));
    }

    private static void setAvatarVideo(String framePath, long frameSize,
            String videoPath, long videoSize, double startTs,
            RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        try {
            JSONObject patch = new JSONObject()
                    .put("avatar_video_url", videoPath)
                    .put("avatar_video_start_ts", startTs);
            if (framePath != null) patch.put("avatar_url", framePath);
            FlashBridge.client().update("profiles", "id=eq." + me, patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            TLRPC.TL_photos_photo res =
                                    new TLRPC.TL_photos_photo();
                            try {
                                JSONObject media = FlashFiles.mediaJson(
                                        "avatars",
                                        framePath == null ? videoPath
                                                : framePath,
                                        "image/jpeg", 640, 640, 0,
                                        frameSize, "avatar.jpg", "photo");
                                media.put("video_path", videoPath);
                                media.put("video_size_bytes", videoSize);
                                media.put("video_start_ts", startTs);
                                res.photo = FlashFiles.photo(media);
                            } catch (Exception e) {
                                res.photo = new TLRPC.TL_photoEmpty();
                            }
                            FlashBridge.ok(cb, res);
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

    private static void setBotPhoto(String botId, String path, long size,
                                    RequestDelegate cb) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_bot", botId)
                    .put("p_photo_url", path == null ? "" : path);
            FlashBridge.client().rpc("owner_edit_bot_profile", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject bot = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            FlashBridge.pushBotRow(bot);
                            TLRPC.TL_photos_photo res =
                                    new TLRPC.TL_photos_photo();
                            res.photo = path == null
                                    ? new TLRPC.TL_photoEmpty()
                                    : FlashFiles.photo(FlashFiles.mediaJson(
                                            "avatars", path, "image/jpeg",
                                            640, 640, 0, size, "avatar.jpg",
                                            "photo"));
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403, "BOT_EDIT_FORBIDDEN");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void setAvatar(String path, long size, RequestDelegate cb) {
        setAvatar(path, size, cb, false);
    }

    private static void setAvatar(String path, long size,
                                  RequestDelegate cb, boolean fallback) {
        String me = FlashBridge.client().getUserId();
        try {
            FlashBridge.client().update("profiles", "id=eq." + me,
                    new JSONObject().put(fallback
                            ? "fallback_avatar_url" : "avatar_url", path),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject profile = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (profile != null) FlashBridge.rememberViewerRole(profile);
                            TLRPC.TL_photos_photo res = new TLRPC.TL_photos_photo();
                            res.photo = FlashFiles.photo(FlashFiles.mediaJson(
                                    "avatars", path, "image/jpeg", 640, 640, 0,
                                    size, "avatar.jpg", "photo"));
                            FlashBridge.ok(cb, res);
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

    private static void updateProfilePhoto(TLRPC.TL_photos_updateProfilePhoto req,
                                           RequestDelegate cb) {
        String botId = req.bot == null ? null
                : FlashBridge.uuidForLong(req.bot.user_id);
        boolean clear = req.id == null
                || req.id instanceof TLRPC.TL_inputPhotoEmpty;
        if (botId != null) {
            // Delete-photo from the original bot edit screen.
            if (clear) {
                setBotPhoto(botId, null, 0, cb);
                return;
            }
            String[] botRef = FlashFiles.parseReference(req.id.file_reference);
            if (botRef == null) {
                FlashBridge.err(cb, 400, "PHOTO_INVALID");
                return;
            }
            setBotPhoto(botId, botRef[1], parseLong(botRef[3]), cb);
            return;
        }
        String[] ref = req.id == null ? null
                : FlashFiles.parseReference(req.id.file_reference);
        if (ref == null) {
            if (clear) {
                clearAvatar(req.fallback, cb);
                return;
            }
            FlashBridge.err(cb, 400, "PHOTO_INVALID");
            return;
        }
        setAvatar(ref[1], parseLong(ref[3]), cb, req.fallback);
    }

    private static long parseLong(String value) {
        try { return Long.parseLong(value); } catch (Exception e) { return 0; }
    }

    private static void clearAvatar(boolean fallback,
                                    RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        try {
            JSONObject clearPatch = new JSONObject().put(fallback
                    ? "fallback_avatar_url" : "avatar_url",
                    JSONObject.NULL);
            if (!fallback) {
                try {
                    clearPatch.put("avatar_video_url", JSONObject.NULL);
                } catch (Exception ignored) {}
            }
            FlashBridge.client().update("profiles", "id=eq." + me,
                    clearPatch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            TLRPC.TL_photos_photo res =
                                    new TLRPC.TL_photos_photo();
                            res.photo = new TLRPC.TL_photoEmpty();
                            FlashBridge.ok(cb, res);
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

    private static void deletePhotos(TLRPC.TL_photos_deletePhotos req,
                                     RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        // Remove Public Photo sends the fallback photo id; deleting
        // it must not clear the main photo (and vice versa).
        java.util.HashSet<String> paths = new java.util.HashSet<>();
        if (req.id != null) {
            for (TLRPC.InputPhoto photo : req.id) {
                String[] ref = photo == null ? null
                        : FlashFiles.parseReference(photo.file_reference);
                if (ref != null && ref.length > 1) paths.add(ref[1]);
            }
        }
        FlashBridge.client().select("profiles",
                "id=eq." + me + "&select=avatar_url,fallback_avatar_url",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        try {
                            JSONObject patch = new JSONObject();
                            String main = row == null ? null
                                    : row.optString("avatar_url", null);
                            String fallback = row == null ? null
                                    : row.optString(
                                            "fallback_avatar_url", null);
                            if (paths.isEmpty()
                                    || (main != null
                                            && paths.contains(
                                                    FlashFiles.avatarPath(
                                                            main)))) {
                                patch.put("avatar_url", JSONObject.NULL);
                            }
                            if (fallback != null && paths.contains(
                                    FlashFiles.avatarPath(fallback))) {
                                patch.put("fallback_avatar_url",
                                        JSONObject.NULL);
                            }
                            if (patch.length() == 0) {
                                patch.put("avatar_url", JSONObject.NULL);
                            }
                            FlashBridge.client().update("profiles",
                                    "id=eq." + me, patch,
                                    new FlashSupabaseClient
                                            .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray r) {
                                            org.telegram.tgnet.Vector<
                                                    org.telegram.tgnet
                                                            .Vector.Long>
                                                    empty =
                                                    new org.telegram.tgnet
                                                            .Vector<>(
                                                            org.telegram.tgnet
                                                                    .Vector.Long
                                                                    ::TLDeserialize);
                                            FlashBridge.ok(cb, empty);
                                            FlashBridge.loadDialogs(null);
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
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
        if (true) return;
        try {
            FlashBridge.client().update("profiles", "id=eq." + me,
                    new JSONObject().put("avatar_url", JSONObject.NULL),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            org.telegram.tgnet.Vector<org.telegram.tgnet.Vector.Long> empty =
                                    new org.telegram.tgnet.Vector<>(
                                            org.telegram.tgnet.Vector.Long::TLDeserialize);
                            FlashBridge.ok(cb, empty);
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

    private static void getUserPhotos(TLRPC.TL_photos_getUserPhotos req,
                                      RequestDelegate cb) {
        String userId = req.user_id instanceof TLRPC.TL_inputUserSelf
                ? FlashBridge.client().getUserId()
                : FlashBridge.uuidForLong(req.user_id.user_id);
        if (userId == null) {
            FlashBridge.ok(cb, new TLRPC.TL_photos_photos());
            return;
        }
        // Scrubbed server read: direct profiles select leaked the
        // main photo past photo privacy; profiles_for substitutes
        // the public photo for viewers who may not see the main one.
        try {
            FlashBridge.client().rpc("flash_profiles_for",
                    new JSONObject().put("p_ids",
                            new JSONArray().put(userId)),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLRPC.TL_photos_photos res = new TLRPC.TL_photos_photos();
                        JSONObject row = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        String avatar = row == null ? null
                                : row.optString("avatar_url", null);
                        if (avatar != null && !avatar.isEmpty()
                                && !"null".equals(avatar)) {
                            JSONObject media = FlashFiles.mediaJson(
                                    "avatars", FlashFiles.avatarPath(avatar),
                                    "image/jpeg", 640, 640, 0, 0,
                                    "avatar.jpg", "photo");
                            // Server sends avatar_video_url only
                            // while the owner is Premium and photo
                            // privacy allows this viewer; otherwise
                            // the still frame alone (original).
                            String video = row.optString(
                                    "avatar_video_url", null);
                            if (video != null && !video.isEmpty()
                                    && !"null".equals(video)) {
                                try {
                                    media.put("video_path",
                                            FlashFiles.avatarPath(video));
                                    media.put("video_start_ts",
                                            row.optDouble(
                                            "avatar_video_start_ts", 0));
                                } catch (Exception ignored) {}
                            }
                            res.photos.add(FlashFiles.photo(media));
                        }
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TLRPC.TL_photos_photos());
                    }
                });
        } catch (Exception e) {
            FlashBridge.ok(cb, new TLRPC.TL_photos_photos());
        }
        if (true) return;
        FlashBridge.client().select("profiles",
                "id=eq." + userId + "&select=avatar_url",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLRPC.TL_photos_photos res = new TLRPC.TL_photos_photos();
                        JSONObject row = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        String avatar = row == null ? null
                                : row.optString("avatar_url", null);
                        if (avatar != null && !avatar.isEmpty()
                                && !"null".equals(avatar)) {
                            res.photos.add(FlashFiles.photo(FlashFiles.mediaJson(
                                    "avatars", FlashFiles.avatarPath(avatar),
                                    "image/jpeg", 640, 640, 0, 0,
                                    "avatar.jpg", "photo")));
                        }
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TLRPC.TL_photos_photos());
                    }
                });
    }

    // ---------- resolve / QR ----------

    private static void resolveUsername(String username, RequestDelegate cb) {
        String name = username == null ? "" : username.trim()
                .toLowerCase(java.util.Locale.ROOT);
        name = name.replaceFirst(
                "^(https?://)?(www\\.)?(flash\\.deltadev\\.me|t\\.me"
                        + "|telegram\\.me)/", "");
        name = name.split("[/?#]")[0].replace("@", "").trim();
        if (name.isEmpty()) {
            FlashBridge.err(cb, 400, "USERNAME_NOT_OCCUPIED");
            return;
        }
        final String cleanName = name;
        // Server resolve returns the complete entity payload
        // (primary + additional + 3-character owned usernames,
        // user/chat/bot). Build the peer directly from it; the
        // legacy chain is only a fallback and must check every
        // entity type before saying the username does not exist.
        try {
            FlashBridge.client().rpc("resolve_username",
                    new JSONObject().put("p_username", cleanName),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject r = null;
                            try {
                                Object v = rows.length() > 0
                                        ? rows.opt(0) : null;
                                if (v instanceof JSONObject) {
                                    r = (JSONObject) v;
                                } else if (v instanceof String) {
                                    r = new JSONObject((String) v);
                                }
                            } catch (Exception ignored) {}
                            String type = r == null ? null
                                    : r.optString("type", null);
                            String id = r == null ? null
                                    : r.optString("id", null);
                            if (type == null || id == null
                                    || id.isEmpty() || "null".equals(id)) {
                                resolveUsernameLegacy(cleanName, cb);
                                return;
                            }
                            if ("chat".equals(type)) {
                                JSONObject chat = r.optJSONObject("chat");
                                if (chat == null) {
                                    resolveChatById(id, cleanName, cb);
                                    return;
                                }
                                TLRPC.TL_contacts_resolvedPeer res =
                                        new TLRPC.TL_contacts_resolvedPeer();
                                res.peer = FlashBridge.peerFor(
                                        chat.optString("type", "group"),
                                        chat.optString("id"), null);
                                res.chats.add(FlashBridge.toChat(chat,
                                        chat.optInt(
                                                "_participants_count", 0)));
                                FlashBridge.ok(cb, res);
                                return;
                            }
                            if ("bot".equals(type)) {
                                JSONObject bot = r.optJSONObject("bot");
                                if (bot == null) {
                                    resolveBotById(id, cleanName, cb);
                                    return;
                                }
                                TLRPC.TL_contacts_resolvedPeer res =
                                        new TLRPC.TL_contacts_resolvedPeer();
                                TLRPC.TL_peerUser peer =
                                        new TLRPC.TL_peerUser();
                                peer.user_id = FlashBridge.longId(
                                        bot.optString("id"));
                                res.peer = peer;
                                res.users.add(FlashBridge.botUser(bot));
                                FlashBridge.ok(cb, res);
                                return;
                            }
                            JSONObject profile = r.optJSONObject("profile");
                            if (profile == null) {
                                resolveUserById(id, cleanName, cb);
                                return;
                            }
                            TLRPC.TL_contacts_resolvedPeer res =
                                    new TLRPC.TL_contacts_resolvedPeer();
                            TLRPC.TL_peerUser peer =
                                    new TLRPC.TL_peerUser();
                            peer.user_id = FlashBridge.longId(
                                    profile.optString("id"));
                            res.peer = peer;
                            res.users.add(FlashBridge.toUser(profile,
                                    profile.optString("id").equals(
                                            FlashBridge.client()
                                                    .getUserId())));
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            resolveUsernameLegacy(cleanName, cb);
                        }
                    });
            return;
        } catch (Exception e) {
            // fall through to the legacy chain
        }
        resolveUsernameLegacy(cleanName, cb);
    }

    private static void resolveUserById(String id, String name,
            RequestDelegate cb) {
        FlashBridge.client().select("profiles",
                "id=eq." + encode(id) + "&select="
                        + FlashBridge.PROFILE_SELECT,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject profile = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (profile == null) {
                            resolveUsernameLegacy(name, cb);
                            return;
                        }
                        TLRPC.TL_contacts_resolvedPeer res =
                                new TLRPC.TL_contacts_resolvedPeer();
                        TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
                        peer.user_id = FlashBridge.longId(
                                profile.optString("id"));
                        res.peer = peer;
                        res.users.add(FlashBridge.toUser(profile,
                                profile.optString("id").equals(
                                        FlashBridge.client().getUserId())));
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        resolveUsernameLegacy(name, cb);
                    }
                });
    }

    private static void resolveChatById(String id, String name,
            RequestDelegate cb) {
        FlashBridge.client().select("chats",
                "id=eq." + encode(id) + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (chat == null) {
                            resolveUsernameLegacy(name, cb);
                            return;
                        }
                        TLRPC.TL_contacts_resolvedPeer res =
                                new TLRPC.TL_contacts_resolvedPeer();
                        res.peer = FlashBridge.peerFor(
                                chat.optString("type", "group"),
                                chat.optString("id"), null);
                        res.chats.add(FlashBridge.toChat(chat, 0));
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        resolveUsernameLegacy(name, cb);
                    }
                });
    }

    private static void resolveBotById(String id, String name,
            RequestDelegate cb) {
        FlashBridge.selectBots("id=eq." + encode(id)
                        + "&is_active=eq.true",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject bot = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (bot == null) {
                            resolveUsernameLegacy(name, cb);
                            return;
                        }
                        TLRPC.TL_contacts_resolvedPeer res =
                                new TLRPC.TL_contacts_resolvedPeer();
                        TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
                        peer.user_id = FlashBridge.longId(
                                bot.optString("id"));
                        res.peer = peer;
                        res.users.add(FlashBridge.botUser(bot));
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        resolveUsernameLegacy(name, cb);
                    }
                });
    }

    private static void resolveUsernameLegacy(String name,
            RequestDelegate cb) {
        // Additional / 3-character owned usernames first: the old
        // chain only matched primary columns, so any RPC miss made
        // @flash/@official and chat additional names "not exist".
        FlashBridge.client().select("premium_usernames",
                "username=eq." + encode(name)
                        + "&status=eq.owned&is_active=eq.true"
                        + "&select=owner_id,owner_chat_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        String owner = row == null ? null
                                : FlashBridge.cleanText(
                                        row.optString("owner_id", null));
                        String ownerChat = row == null ? null
                                : FlashBridge.cleanText(row.optString(
                                        "owner_chat_id", null));
                        if (owner != null) {
                            resolveUserById(owner, name, cb);
                        } else if (ownerChat != null) {
                            resolveChatById(ownerChat, name, cb);
                        } else {
                            resolvePrimaryUsername(name, cb);
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        resolvePrimaryUsername(name, cb);
                    }
                });
    }

    private static void resolvePrimaryUsername(String name,
            RequestDelegate cb) {
        FlashBridge.client().select("profiles",
                "username=eq." + encode(name) + "&select="
                        + FlashBridge.PROFILE_SELECT,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject profile = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (profile != null) {
                            TLRPC.TL_contacts_resolvedPeer res =
                                    new TLRPC.TL_contacts_resolvedPeer();
                            TLRPC.TL_peerUser peer =
                                    new TLRPC.TL_peerUser();
                            peer.user_id = FlashBridge.longId(
                                    profile.optString("id"));
                            res.peer = peer;
                            res.users.add(FlashBridge.toUser(profile,
                                    profile.optString("id").equals(
                                            FlashBridge.client()
                                                    .getUserId())));
                            FlashBridge.ok(cb, res);
                            return;
                        }
                        resolveBotUsername(name, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        // A profile-select failure must never poison
                        // bot/channel resolution.
                        resolveBotUsername(name, cb);
                    }
                });
    }

    private static void resolveBotUsername(String name,
            RequestDelegate cb) {
        String botFilter = "botfather".equals(name)
                ? "or=(username.eq.botfather,is_system.eq.true)"
                        + "&is_active=eq.true&limit=1"
                : "username=eq." + encode(name) + "&is_active=eq.true";
        FlashBridge.selectBots(botFilter,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray bots) {
                        JSONObject bot = bots.length() > 0
                                ? bots.optJSONObject(0) : null;
                        if (bot != null) {
                            TLRPC.TL_contacts_resolvedPeer res =
                                    new TLRPC.TL_contacts_resolvedPeer();
                            TLRPC.TL_peerUser peer =
                                    new TLRPC.TL_peerUser();
                            peer.user_id = FlashBridge.longId(
                                    bot.optString("id"));
                            res.peer = peer;
                            res.users.add(FlashBridge.botUser(bot));
                            FlashBridge.ok(cb, res);
                            return;
                        }
                        resolveChatUsername(name, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        resolveChatUsername(name, cb);
                    }
                });
    }

    private static void resolveChatUsername(String name,
            RequestDelegate cb) {
        FlashBridge.client().select("chats",
                "username=eq." + encode(name)
                        + "&is_public=eq.true&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray chats) {
                        JSONObject chat = chats.length() > 0
                                ? chats.optJSONObject(0) : null;
                        if (chat == null) {
                            // No peer owns this name: it may still be
                            // a collectible username for sale / on
                            // auction / reserved. Surface that state
                            // (original collectible sheet) instead of
                            // a dead "not occupied" link/mention.
                            FlashBridge.fetchCollectibleUsernameInfo(
                                    name, info -> {
                                        if (info != null) {
                                            FlashBridge.err(cb, 400,
                                                    "COLLECTIBLE_USERNAME_AVAILABLE");
                                        } else {
                                            FlashBridge.err(cb, 400,
                                                    "USERNAME_NOT_OCCUPIED");
                                        }
                                    });
                            return;
                        }
                        TLRPC.TL_contacts_resolvedPeer res =
                                new TLRPC.TL_contacts_resolvedPeer();
                        String type = chat.optString("type", "group");
                        res.peer = FlashBridge.peerFor(type,
                                chat.optString("id"), null);
                        res.chats.add(FlashBridge.toChat(chat, 0));
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 400,
                                "USERNAME_NOT_OCCUPIED");
                    }
                });
    }

    private static void resolvePhone(String phone, RequestDelegate cb) {
        // Phone lookup respects phone privacy on the server.
        try {
            JSONObject args = new JSONObject().put("p_phone",
                    phone == null ? "" : phone.replaceAll("[^0-9+]", ""));
            FlashBridge.client().rpc("resolve_phone", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                          try {
                            JSONObject profile = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (profile == null) {
                                FlashBridge.err(cb, 400, "PHONE_NOT_OCCUPIED");
                                return;
                            }
                            TLRPC.TL_contacts_resolvedPeer res =
                                    new TLRPC.TL_contacts_resolvedPeer();
                            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
                            peer.user_id = FlashBridge.longId(profile.optString("id"));
                            res.peer = peer;
                            res.users.add(FlashBridge.toUser(profile, false));
                            FlashBridge.ok(cb, res);
                          } catch (Throwable e) {
                            // Never leave the New Contact phone check
                            // spinning: safeSuccess swallows throws.
                            if (e instanceof VirtualMachineError) {
                                throw (VirtualMachineError) e;
                            }
                            FileLog.e("resolvePhone mapping", e);
                            FlashBridge.err(cb, 400, "PHONE_NOT_OCCUPIED");
                          }
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400, "PHONE_NOT_OCCUPIED");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void exportContactToken(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null) { FlashBridge.err(cb, 401, "AUTH_KEY_UNREGISTERED"); return; }
        try {
            JSONObject args = new JSONObject();
            FlashBridge.client().rpc("export_contact_token", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            TLRPC.TL_exportedContactToken res =
                                    new TLRPC.TL_exportedContactToken();
                            res.url = row == null ? ""
                                    : FlashBridge.profileLinkBase() + "contact/"
                                            + row.optString("token", "");
                            res.expires = row == null ? 0
                                    : (int) FlashBridge.epochSeconds(
                                            row.optString("expires_at", null));
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void importContactToken(String token, RequestDelegate cb) {
        try {
            JSONObject args = new JSONObject().put("p_token",
                    token == null ? "" : token);
            FlashBridge.client().rpc("import_contact_token", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject profile = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (profile == null) {
                                FlashBridge.err(cb, 400, "TOKEN_INVALID");
                                return;
                            }
                            FlashBridge.ok(cb, FlashBridge.toUser(profile, false));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400, "TOKEN_INVALID");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static String reactionsFrom(
            TL_account.ReactionNotificationsFrom from) {
        return from instanceof TL_account.TL_reactionNotificationsFromContacts
                ? "contacts" : "all";
    }

    private static TL_account.ReactionNotificationsFrom reactionsFromValue(
            String value) {
        return "contacts".equals(value)
                ? new TL_account.TL_reactionNotificationsFromContacts()
                : new TL_account.TL_reactionNotificationsFromAll();
    }

    private static TL_account.TL_reactionsNotifySettings
            reactionsNotifySettings(JSONObject notifyJson) {
        JSONObject value = notifyJson == null ? null
                : notifyJson.optJSONObject("reactions");
        TL_account.TL_reactionsNotifySettings res =
                new TL_account.TL_reactionsNotifySettings();
        res.show_previews = value == null
                || value.optBoolean("show_previews", true);
        res.messages_notify_from = reactionsFromValue(
                value == null ? "all" : value.optString("messages_from", "all"));
        res.stories_notify_from = reactionsFromValue(
                value == null ? "all" : value.optString("stories_from", "all"));
        res.poll_votes_notify_from = reactionsFromValue(
                value == null ? "all"
                        : value.optString("poll_votes_from", "all"));
        res.flags |= 1 | 2 | 4;
        return res;
    }

    // ---------- privacy / notify ----------

    private static String privacyKey(TLRPC.InputPrivacyKey key) {
        if (key instanceof TLRPC.TL_inputPrivacyKeyPhoneNumber) return "phone";
        if (key instanceof TLRPC.TL_inputPrivacyKeyStatusTimestamp) return "last_seen";
        if (key instanceof TLRPC.TL_inputPrivacyKeyProfilePhoto) return "photo";
        if (key instanceof TLRPC.TL_inputPrivacyKeyForwards) return "forwards";
        if (key instanceof TLRPC.TL_inputPrivacyKeyChatInvite) return "invite";
        if (key instanceof TLRPC.TL_inputPrivacyKeyPhoneCall) return "calls";
        if (key instanceof TLRPC.TL_inputPrivacyKeyAbout) return "about";
        if (key instanceof TLRPC.TL_inputPrivacyKeyBirthday) return "birthday";
        if (key instanceof TLRPC.TL_inputPrivacyKeyVoiceMessages) return "voice_messages";
        if (key instanceof TLRPC.TL_inputPrivacyKeyPhoneP2P) return "phone_p2p";
        if (key instanceof TLRPC.TL_inputPrivacyKeyAddedByPhone) return "added_by_phone";
        if (key instanceof TLRPC.TL_inputPrivacyKeyNoPaidMessages) return "no_paid_messages";
        if (key instanceof TLRPC.TL_inputPrivacyKeySavedMusic) return "saved_music";
        if (key instanceof TLRPC.TL_inputPrivacyKeyStarGiftsAutoSave) return "gifts_autosave";
        return "other_" + key.getClass().getSimpleName();
    }

    private static String privacyDefault(String key) {
        // Must match flash_privacy_default (v48): the screen used to
        // show My Contacts for everything while the server gate
        // defaulted differently, so untouched settings lied.
        if ("phone".equals(key) || "birthday".equals(key)
                || "added_by_phone".equals(key)) return "contacts";
        return "everyone";
    }

    private static TL_account.privacyRules privacyRulesFor(
            String key, JSONObject json) {
        TL_account.privacyRules res = new TL_account.privacyRules();
        String value = json.optString(key, privacyDefault(key));
        res.rules.add(ruleFor(value));
        JSONObject exc = json.optJSONObject(key + "_exceptions");
        if (exc != null) {
            JSONArray allow = exc.optJSONArray("allow");
            if (allow != null && allow.length() > 0) {
                TLRPC.TL_privacyValueAllowUsers rule =
                        new TLRPC.TL_privacyValueAllowUsers();
                for (int i = 0; i < allow.length(); i++) {
                    rule.users.add(FlashBridge.longId(allow.optString(i)));
                }
                res.rules.add(rule);
            }
            JSONArray disallow = exc.optJSONArray("disallow");
            if (disallow != null && disallow.length() > 0) {
                TLRPC.TL_privacyValueDisallowUsers rule =
                        new TLRPC.TL_privacyValueDisallowUsers();
                for (int i = 0; i < disallow.length(); i++) {
                    rule.users.add(FlashBridge.longId(disallow.optString(i)));
                }
                res.rules.add(rule);
            }
            if (exc.optBoolean("close_friends", false)) {
                res.rules.add(new TLRPC.TL_privacyValueAllowCloseFriends());
            }
        }
        return res;
    }

    private static void getPrivacy(TL_account.getPrivacy req, RequestDelegate cb) {
        String key = privacyKey(req.key);
        getSettings("privacy", json ->
                FlashBridge.ok(cb, privacyRulesFor(key, json)));
    }

    private static TLRPC.PrivacyRule ruleFor(String value) {
        if ("everyone".equals(value)) return new TLRPC.TL_privacyValueAllowAll();
        if ("nobody".equals(value)) return new TLRPC.TL_privacyValueDisallowAll();
        return new TLRPC.TL_privacyValueAllowContacts();
    }

    private static void setPrivacy(TL_account.setPrivacy req, RequestDelegate cb) {
        String key = privacyKey(req.key);
        String value = privacyDefault(key);
        // Exceptions (allow/disallow specific people, close friends)
        // used to be dropped here: the original screen saved them,
        // reopening showed none, and v48's server gate never saw them.
        JSONArray allow = new JSONArray();
        JSONArray disallow = new JSONArray();
        boolean closeFriends = false;
        if (req.rules != null) {
            for (TLRPC.InputPrivacyRule rule : req.rules) {
                if (rule instanceof TLRPC.TL_inputPrivacyValueAllowAll) value = "everyone";
                else if (rule instanceof TLRPC.TL_inputPrivacyValueDisallowAll) value = "nobody";
                else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowContacts) value = "contacts";
                else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowCloseFriends) closeFriends = true;
                else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowUsers) {
                    for (TLRPC.InputUser user :
                            ((TLRPC.TL_inputPrivacyValueAllowUsers) rule).users) {
                        String uuid = FlashBridge.uuidForLong(user.user_id);
                        if (uuid != null) allow.put(uuid);
                    }
                } else if (rule instanceof TLRPC.TL_inputPrivacyValueDisallowUsers) {
                    for (TLRPC.InputUser user :
                            ((TLRPC.TL_inputPrivacyValueDisallowUsers) rule).users) {
                        String uuid = FlashBridge.uuidForLong(user.user_id);
                        if (uuid != null) disallow.put(uuid);
                    }
                }
            }
        }
        final String finalValue = value;
        final boolean finalCloseFriends = closeFriends;
        getSettings("privacy", json -> {
            try {
                json.put(key, finalValue);
                json.put(key + "_exceptions", new JSONObject()
                        .put("allow", allow)
                        .put("disallow", disallow)
                        .put("close_friends", finalCloseFriends));
                saveSettings("privacy", json, () -> {
                    if ("phone".equals(key)) {
                        try {
                            FlashBridge.client().rpc("set_phone_privacy",
                                    new JSONObject().put("p_privacy", finalValue),
                                    new FlashSupabaseClient.Callback<JSONArray>() {
                                        @Override public void onSuccess(JSONArray rows) {}
                                        @Override public void onError(int c, String m) {}
                                    });
                        } catch (Exception ignored) {}
                    }
                    FlashBridge.ok(cb, privacyRulesFor(key, json));
                }, cb);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static String notifyKey(TLRPC.InputNotifyPeer peer) {
        if (peer instanceof TLRPC.TL_inputNotifyForumTopic) {
            // Per-topic mute: this used to fall through to "all", so
            // muting one topic overwrote the global notify settings.
            TLRPC.TL_inputNotifyForumTopic topic =
                    (TLRPC.TL_inputNotifyForumTopic) peer;
            long chatId = topic.peer == null ? 0
                    : topic.peer.channel_id != 0 ? topic.peer.channel_id
                    : topic.peer.chat_id;
            return "topic_" + chatId + "_" + topic.top_msg_id;
        }
        if (peer instanceof TLRPC.TL_inputNotifyUsers) return "users";
        if (peer instanceof TLRPC.TL_inputNotifyChats) return "chats";
        if (peer instanceof TLRPC.TL_inputNotifyBroadcasts) return "channels";
        if (peer instanceof TLRPC.TL_inputNotifyPeer) {
            TLRPC.InputPeer input = ((TLRPC.TL_inputNotifyPeer) peer).peer;
            if (input instanceof TLRPC.TL_inputPeerUser) return "user_" + input.user_id;
            if (input instanceof TLRPC.TL_inputPeerChat) return "chat_" + input.chat_id;
            if (input instanceof TLRPC.TL_inputPeerChannel) {
                return "channel_" + input.channel_id;
            }
        }
        return "all";
    }

    private static void getNotifySettings(TL_account.getNotifySettings req,
                                          RequestDelegate cb) {
        String key = notifyKey(req.peer);
        getSettings("notify", json -> {
            JSONObject value = json.optJSONObject(key);
            TLRPC.TL_peerNotifySettings res = new TLRPC.TL_peerNotifySettings();
            res.show_previews = value == null || value.optBoolean("show_previews", true);
            res.silent = value != null && value.optBoolean("silent", false);
            res.mute_until = value == null ? 0 : value.optInt("mute_until", 0);
            res.stories_muted = value != null && value.optBoolean("stories_muted", false);
            res.stories_hide_sender =
                    value != null && value.optBoolean("stories_hide_sender", false);
            FlashBridge.ok(cb, res);
        });
    }

    private static void updateNotifySettings(TL_account.updateNotifySettings req,
                                             RequestDelegate cb) {
        String key = notifyKey(req.peer);
        getSettings("notify", json -> {
            try {
                JSONObject value = new JSONObject();
                if (req.settings != null) {
                    value.put("show_previews", req.settings.show_previews)
                         .put("silent", req.settings.silent)
                         .put("mute_until", req.settings.mute_until)
                         .put("stories_muted", req.settings.stories_muted)
                         .put("stories_hide_sender", req.settings.stories_hide_sender);
                }
                json.put(key, value);
                // Mirror topic notify to forum_topic_members (v45) so
                // the topic list badge and killed-app push honor the
                // mute, not only this device's settings copy.
                if (req.peer instanceof TLRPC.TL_inputNotifyForumTopic) {
                    TLRPC.TL_inputNotifyForumTopic topic =
                            (TLRPC.TL_inputNotifyForumTopic) req.peer;
                    FlashBridge.peerIds(topic.peer,
                            (authorId, chatId, peerTl) -> {
                        if (chatId == null) return;
                        try {
                            FlashBridge.client().rpc("flash_topic_notify",
                                    new JSONObject().put("p_chat", chatId)
                                            .put("p_topic_seq",
                                                    topic.top_msg_id)
                                            .put("p_settings", value),
                                    new FlashSupabaseClient
                                            .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray rows) {}
                                        @Override public void onError(
                                                int code, String msg) {}
                                    });
                        } catch (Exception ignored) {}
                    });
                }
                saveSettings("notify", json,
                        () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    // ---------- news ----------

    interface NewsCallback { void onItems(JSONArray items); }
    interface NewsFillCallback {
        void onFilled(ArrayList<TLRPC.Message> messages,
                      ArrayList<TLRPC.Chat> chats, ArrayList<TLRPC.User> users);
    }
    interface FeedPositionCallback {
        void onPosition(TL_feed.FeedPosition position);
    }

    private static long dialogIdOf(TLRPC.Message message) {
        if (message == null || message.peer_id == null) return 0;
        if (message.peer_id.channel_id != 0) {
            return -message.peer_id.channel_id;
        }
        if (message.peer_id.chat_id != 0) return -message.peer_id.chat_id;
        return message.peer_id.user_id;
    }

    // First-page news cache (speed round 2): reopening News
    // refetched get_news_feed every time (15 ms server, full RTT
    // + payload). First page per mode/filter serves from cache
    // for 60 s; explicit refresh, paging and search always hit
    // the server, and realtime feed posts still merge live.
    private static final java.util.concurrent.ConcurrentHashMap<String,
            Object[]> newsCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Logout/delete-from-device: drop only this slot's news pages. */
    static void clearAccountCaches(int account) {
        String prefix = account + "|";
        newsCache.keySet().removeIf(k -> k.startsWith(prefix));
    }

    private static void newsFeed(String mode, String query, int limit,
                                 Integer before, String beforeId,
                                 boolean refresh, Boolean excludeArchive,
                                 JSONArray filterIds, int addOffset,
                                 NewsCallback callback, RequestDelegate cb) {
        // Feed is viewer-scoped (subscriptions/hidden channels):
        // the cache key carries account+uid so B never paints A's
        // first page after a switch.
        final String newsKey = !refresh && addOffset == 0
                && (query == null || query.isEmpty())
                && (before == null || before <= 0)
                && (beforeId == null || beforeId.isEmpty())
                ? FlashBridge.currentAccount() + "|"
                        + FlashBridge.client().getUserId() + "|"
                        + mode + "|" + limit + "|" + excludeArchive + "|"
                        + (filterIds == null ? "" : filterIds.toString())
                : null;
        if (newsKey != null) {
            Object[] hit = newsCache.get(newsKey);
            if (hit != null && System.currentTimeMillis()
                    - (Long) hit[1] < 60_000L) {
                callback.onItems((JSONArray) hit[0]);
                return;
            }
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_mode", mode)
                    .put("p_limit", limit > 0 ? Math.min(limit, 100) : 50)
                    .put("p_refresh", refresh)
                    .put("p_add_offset", Math.max(0, addOffset));
            if (query != null && !query.isEmpty()) args.put("p_query", query);
            if (beforeId != null && !beforeId.isEmpty()) {
                args.put("p_before_id", beforeId);
            } else if (before != null && before > 0) {
                args.put("p_before", new java.text.SimpleDateFormat(
                        "yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
                        .format(new java.util.Date(before * 1000L)));
            }
            if (excludeArchive != null) {
                args.put("p_exclude_archive", excludeArchive);
            }
            if (filterIds != null) args.put("p_filter_ids", filterIds);
            FlashBridge.client().rpc("get_news_feed", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            // get_news_feed returns a jsonb array, so
                            // PostgREST answers with the items array
                            // itself. The previous code treated rows[0]
                            // as a nested array and therefore always
                            // delivered an empty feed ("No more
                            // headlines") even when posts existed.
                            JSONArray items = rows;
                            if (rows.length() == 1
                                    && rows.opt(0) instanceof JSONArray) {
                                items = rows.optJSONArray(0);
                            } else if (rows.length() == 1
                                    && rows.opt(0) instanceof String) {
                                try {
                                    items = FlashSupabaseClient.stripNulls(
                                            new JSONArray((String) rows.opt(0)));
                                } catch (Exception ignored) {
                                    items = new JSONArray();
                                }
                            }
                            JSONArray result = items == null
                                    ? new JSONArray() : items;
                            if (newsKey != null) {
                                newsCache.put(newsKey, new Object[]{
                                        result, System.currentTimeMillis()});
                            }
                            callback.onItems(result);
                        }
                        @Override public void onError(int code, String msg) {
                            // A failed load is an error in the original
                            // screen (retry), not an empty feed. Empty is
                            // only for truly no posts.
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void fillNews(JSONArray items, NewsFillCallback callback) {
        ArrayList<TLRPC.Message> messages = new ArrayList<>();
        ArrayList<TLRPC.Chat> chats = new ArrayList<>();
        ArrayList<TLRPC.User> users = new ArrayList<>();
        Set<String> seenChats = new HashSet<>();
        Set<String> seenUsers = new HashSet<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            JSONObject message = item.optJSONObject("message");
            JSONObject chat = item.optJSONObject("chat");
            JSONObject sender = item.optJSONObject("sender");
            if (chat != null && seenChats.add(chat.optString("id"))) {
                try {
                    chat.put("_in_news", item.optBoolean("in_news", false));
                    chat.put("_left", !item.optBoolean("is_member", false));
                } catch (Exception ignored) {}
                chats.add(FlashBridge.toChat(chat,
                        item.optInt("member_count", 0)));
                // Cache the peer so realtime posts and opening the
                // channel from News resolve without a dialog reload.
                FlashBridge.cachePeer(chat.optString("id"),
                        chat.optString("type", "channel"),
                        FlashBridge.peerFor(
                                chat.optString("type", "channel"),
                                chat.optString("id"), null));
            }
            if (sender != null && seenUsers.add(sender.optString("id"))) {
                users.add(FlashBridge.toUser(sender, false));
            }
            if (message != null && chat != null) {
                TLRPC.Peer peer = FlashBridge.peerFor(
                        chat.optString("type", "channel"),
                        chat.optString("id"), null);
                messages.add(FlashBridge.toMessage(message, peer));
            }
        }
        callback.onFilled(messages, chats, users);
    }

    private static TL_feed.FeedPosition position(TLRPC.Message message) {
        TL_feed.FeedPosition position = new TL_feed.FeedPosition();
        position.date = message.date;
        position.peer = message.peer_id;
        position.id = message.id;
        return position;
    }

    private static void saveFeedReaction(String messageId, boolean like,
                                         RequestDelegate cb) {
        try {
            JSONObject row = new JSONObject()
                    .put("user_id", FlashBridge.client().getUserId())
                    .put("message_id", messageId)
                    .put("liked", like);
            FlashBridge.client().upsert("feed_post_reactions",
                    "user_id,message_id", row,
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
    }

    private static void loadFeedReadPosition(int filterId,
                                             FeedPositionCallback callback) {
        String me = FlashBridge.client().getUserId();
        if (me == null) { callback.onPosition(null); return; }
        FlashBridge.client().select("feed_read_positions",
                "user_id=eq." + me + "&filter_id=eq." + filterId
                        + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        String chatId = row == null ? null
                                : row.optString("max_chat_id", null);
                        String messageId = row == null ? null
                                : row.optString("max_message_id", null);
                        if (row == null || chatId == null
                                || "null".equals(chatId)
                                || messageId == null
                                || "null".equals(messageId)) {
                            callback.onPosition(null);
                            return;
                        }
                        TL_feed.FeedPosition position =
                                new TL_feed.FeedPosition();
                        position.date = (int) FlashBridge.epochSeconds(
                                row.optString("max_date", null));
                        TLRPC.TL_peerChannel peer =
                                new TLRPC.TL_peerChannel();
                        peer.channel_id = FlashBridge.longId(chatId);
                        position.peer = peer;
                        position.id = FlashBridge.intId(messageId);
                        callback.onPosition(position);
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onPosition(null);
                    }
                });
    }

    private static void saveFeedReadPosition(
            TL_feed.TL_feed_readFeed req, RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        TL_feed.FeedPosition max = req.max_position;
        if (me == null || max == null || max.peer == null) {
            FlashBridge.ok(cb, new TLRPC.TL_updates());
            return;
        }
        String chatId = FlashBridge.uuidForLong(max.peer.channel_id);
        String messageId = FlashBridge.uuidForInt(max.id);
        try {
            JSONObject row = new JSONObject()
                    .put("user_id", me)
                    .put("filter_id", req.filter_id)
                    .put("max_date", new java.text.SimpleDateFormat(
                            "yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
                            .format(new java.util.Date(max.date * 1000L)));
            if (chatId != null) row.put("max_chat_id", chatId);
            if (messageId != null) row.put("max_message_id", messageId);
            FlashBridge.client().upsert("feed_read_positions",
                    "user_id,filter_id", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            TLRPC.TL_updates res = new TLRPC.TL_updates();
                            org.telegram.tgnet.tl.TL_update
                                    .TL_updateReadFeed update =
                                    new org.telegram.tgnet.tl.TL_update
                                            .TL_updateReadFeed();
                            update.filter_id = req.filter_id;
                            update.max_position = max;
                            res.updates.add(update);
                            res.date = (int) (System
                                    .currentTimeMillis() / 1000);
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static TL_feed.FeedSettings feedSettings(JSONObject json) {
        TL_feed.FeedSettings res = new TL_feed.FeedSettings();
        if (json == null) json = new JSONObject();
        res.exclude_archive = json.optBoolean("exclude_archive", false);
        res.open_added = json.optBoolean("open_added", false);
        res.filter_ids = new ArrayList<>();
        JSONArray filterIds = json.optJSONArray("filter_ids");
        if (filterIds != null) {
            for (int i = 0; i < filterIds.length(); i++) {
                res.filter_ids.add(filterIds.optInt(i));
            }
        }
        String translateTo = json.optString("translate_to_lang", "");
        // Null (not "") is the original "translation off" signal.
        res.for_you_translate_to_lang = translateTo == null
                || translateTo.isEmpty() || "null".equals(translateTo)
                ? null : translateTo;
        JSONArray skipped = json.optJSONArray("do_not_translate_langs");
        if (skipped != null) {
            res.for_you_do_not_translate_langs = new ArrayList<>();
            for (int i = 0; i < skipped.length(); i++) {
                res.for_you_do_not_translate_langs.add(skipped.optString(i));
            }
        } else {
            // Null keeps the device's saved list (original semantics).
            res.for_you_do_not_translate_langs = null;
        }
        return res;
    }

    private static double limitValue(JSONArray rows, String key,
            boolean premium, double fallback) {
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row != null && key.equals(row.optString("key"))) {
                    String field = premium
                            ? "premium_value" : "free_value";
                    if (!row.isNull(field)) {
                        return row.optDouble(field, fallback);
                    }
                    return fallback;
                }
            }
        }
        return fallback;
    }

    /** Dotted numeric version compare; non-numeric parts count 0. */
    private static int compareVersionNames(String a, String b) {
        String[] pa = (a == null ? "" : a).split("\\.");
        String[] pb = (b == null ? "" : b).split("\\.");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int va = 0, vb = 0;
            try { if (i < pa.length) va = Integer.parseInt(
                    pa[i].replaceAll("[^0-9]", "")); }
            catch (Exception ignored) {}
            try { if (i < pb.length) vb = Integer.parseInt(
                    pb[i].replaceAll("[^0-9]", "")); }
            catch (Exception ignored) {}
            if (va != vb) return va < vb ? -1 : 1;
        }
        return 0;
    }

    private static TLRPC.JSONValue appConfigJson(JSONArray limits,
            JSONObject extraFeatures) {
        TLRPC.TL_jsonObject res = new TLRPC.TL_jsonObject();
        // Star gifts run on our server (gifts_catalog + buy_gift_v2).
        // AppGlobalConfig defaults stargifts_blocked=true and GiftSheet
        // hides the whole gift catalog while it is true, so our server
        // must explicitly unblock it or no gift entry point shows gifts.
        addJsonBool(res, "stargifts_blocked", false);
        // Server-driven updates: check hourly on open (realtime
        // app_config changes force an immediate check), not the
        // upstream 24 h Play-store cadence.
        addJson(res, "inapp_update_check_delay", 3600);
        addJsonBool(res, "stars_gifts_enabled", true);
        addJsonBool(res, "enable_gifts_in_profile", true);
        addJson(res, "chat_read_mark_size_threshold", 100);
        addJson(res, "chat_read_mark_expire_period", 604800);
        addJson(res, "online_cloud_timeout_ms", 300000);
        addJson(res, "notify_cloud_delay_ms", 30000);
        addJson(res, "notify_default_delay_ms", 1500);
        addJson(res, "push_chat_period_ms", 60000);
        addJson(res, "push_chat_limit", 2);
        addJson(res, "edit_time_limit", 172800);
        addJson(res, "revoke_time_limit", 172800);
        addJson(res, "revoke_pm_time_limit", 172800);
        addJson(res, "caption_length_max_default", limitValue(limits, "caption_chars", false, 1024));
        addJson(res, "caption_length_max_premium", limitValue(limits, "caption_chars", true, 4096));
        addJson(res, "message_length_max", 4096);
        addJson(res, "story_caption_length_max_default", limitValue(limits, "story_caption_chars", false, 200));
        addJson(res, "story_caption_length_max_premium", limitValue(limits, "story_caption_chars", true, 2048));
        addJson(res, "about_length_limit_default", limitValue(limits, "bio_chars", false, 70));
        addJson(res, "about_length_limit_premium", limitValue(limits, "bio_chars", true, 140));
        addJson(res, "channels_limit_default", limitValue(limits, "join_groups_channels", false, 500));
        addJson(res, "channels_limit_premium", limitValue(limits, "join_groups_channels", true, 1000));
        addJson(res, "saved_gifs_limit_default", limitValue(limits, "saved_gifs", false, 200));
        addJson(res, "saved_gifs_limit_premium", limitValue(limits, "saved_gifs", true, 400));
        addJson(res, "stickers_faved_limit_default", limitValue(limits, "favorite_stickers", false, 5));
        addJson(res, "stickers_faved_limit_premium", limitValue(limits, "favorite_stickers", true, 10));
        addJson(res, "dialog_filters_limit_default", limitValue(limits, "folders", false, 10));
        addJson(res, "dialog_filters_limit_premium", limitValue(limits, "folders", true, 30));
        addJson(res, "dialog_filters_chats_limit_default", limitValue(limits, "chats_per_folder", false, 100));
        addJson(res, "dialog_filters_chats_limit_premium", limitValue(limits, "chats_per_folder", true, 200));
        addJson(res, "dialogs_pinned_limit_default", limitValue(limits, "pinned_main", false, 5));
        addJson(res, "dialogs_pinned_limit_premium", limitValue(limits, "pinned_main", true, 10));
        addJson(res, "dialogs_folder_pinned_limit_default", limitValue(limits, "pinned_in_folder", false, 100));
        addJson(res, "dialogs_folder_pinned_limit_premium", limitValue(limits, "pinned_in_folder", true, 200));
        addJson(res, "reactions_user_max_default", limitValue(limits, "reactions_per_message", false, 1));
        addJson(res, "reactions_user_max_premium", limitValue(limits, "reactions_per_message", true, 3));
        // Internal marketplace: seller keeps (1000 - bps/10) permille
        // in the original resale sheet; bounds match the server.
        // Fragment/TON resale keys stay absent = off, honestly.
        long commissionBps = extraFeatures == null ? 0
                : extraFeatures.optLong("marketplace_commission_bps", 0);
        addJson(res, "stars_stargift_resale_commission_permille",
                1000 - commissionBps / 10);
        addJson(res, "stars_stargift_resale_amount_min",
                extraFeatures == null ? 10
                        : extraFeatures.optLong(
                                "marketplace_min_price_stars", 10));
        addJson(res, "stars_stargift_resale_amount_max",
                extraFeatures == null ? 1000000
                        : extraFeatures.optLong(
                                "marketplace_max_price_stars", 1000000));
        // Channel Giveaways v1: Premium prizes, single channel.
        // Additional channels/countries rows stay hidden (max 0);
        // the server also rejects such payloads honestly.
        addJsonBool(res, "giveaway_gifts_purchase_available",
                extraFeatures != null && extraFeatures.optBoolean(
                        "giveaways_enabled", false));
        addJson(res, "giveaway_period_max",
                extraFeatures == null ? 30
                        : extraFeatures.optLong(
                                "giveaway_max_days_ahead", 30));
        addJson(res, "giveaway_add_peers_max", 0);
        addJson(res, "giveaway_countries_max", 0);
        addJson(res, "giveaway_boosts_per_premium", 4);
        addJson(res, "upload_max_fileparts_default", 4000);
        addJson(res, "upload_max_fileparts_premium", 8000);
        return res;
    }

    private static void addJsonBool(TLRPC.TL_jsonObject object, String key,
                                    boolean value) {
        TLRPC.TL_jsonObjectValue item = new TLRPC.TL_jsonObjectValue();
        item.key = key;
        TLRPC.TL_jsonBool bool = new TLRPC.TL_jsonBool();
        bool.value = value;
        item.value = bool;
        object.value.add(item);
    }

    private static void addJson(TLRPC.TL_jsonObject object, String key, double value) {
        TLRPC.TL_jsonObjectValue item = new TLRPC.TL_jsonObjectValue();
        item.key = key;
        TLRPC.TL_jsonNumber number = new TLRPC.TL_jsonNumber();
        number.value = value;
        item.value = number;
        object.value.add(item);
    }

    static String encode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (Exception e) {
            return value;
        }
    }

    private static TLRPC.TL_help_countriesList cachedCountriesList;

    private static synchronized TLRPC.TL_help_countriesList countriesList() {
        if (cachedCountriesList != null) {
            return cachedCountriesList;
        }
        TLRPC.TL_help_countriesList res = new TLRPC.TL_help_countriesList();
        LinkedHashMap<String, TLRPC.TL_help_country> byIso = new LinkedHashMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                org.telegram.messenger.ApplicationLoader.applicationContext
                        .getAssets().open("countries.txt")))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] args = line.split(";");
                if (args.length < 3 || args[0].isEmpty() || args[1].isEmpty()) {
                    continue;
                }
                TLRPC.TL_help_country country = byIso.get(args[1]);
                if (country == null) {
                    country = new TLRPC.TL_help_country();
                    country.iso2 = args[1];
                    country.default_name = args[2];
                    country.name = args[2];
                    byIso.put(args[1], country);
                }
                TLRPC.TL_help_countryCode countryCode = new TLRPC.TL_help_countryCode();
                countryCode.country_code = args[0];
                if (args.length > 3 && !args[3].isEmpty()) {
                    countryCode.patterns.add(args[3]);
                }
                country.country_codes.add(countryCode);
            }
        } catch (Exception ignored) {
        }
        res.countries.addAll(byIso.values());
        cachedCountriesList = res;
        return res;
    }

    private static String nearestCountryIso() {
        try {
            android.telephony.TelephonyManager telephonyManager =
                    (android.telephony.TelephonyManager) org.telegram.messenger.ApplicationLoader
                            .applicationContext.getSystemService(android.content.Context.TELEPHONY_SERVICE);
            if (telephonyManager != null) {
                String simCountry = telephonyManager.getSimCountryIso();
                if (simCountry != null && !simCountry.isEmpty()) {
                    return simCountry.toUpperCase(java.util.Locale.US);
                }
            }
        } catch (Exception ignored) {
        }
        String localeCountry = java.util.Locale.getDefault().getCountry();
        return localeCountry == null ? "" : localeCountry.toUpperCase(java.util.Locale.US);
    }
}















