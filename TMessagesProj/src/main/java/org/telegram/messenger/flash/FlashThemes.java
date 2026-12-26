package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.tgnet.tl.TL_stars;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

/**
 * Themes / colors / icons behind the ORIGINAL Telegram screens only.
 * No new UI: every branch answers an original TL request.
 *
 * Root causes fixed here (2026-12-21 screenshot: Saved Messages >
 * Select theme = blank tiles + FLASH_UNSUPPORTED, "no icons/themes"):
 *  - account.getChatThemes / messages.setChatTheme / setChatWallPaper,
 *    account.getThemes/getTheme/install/save/create/update/uploadTheme,
 *    account.getWallPapers/getWallPaper/getMultiWallPapers/upload/
 *    save/install/resetWallPaper(s), channels.updateColor and
 *    channels.updateEmojiStatus had NO handler, so they fell through
 *    to FLASH_UNSUPPORTED and the original tiles stayed blank.
 *  - help.getPeerColors/getPeerProfileColors answered
 *    peerColorsNotModified against an empty client cache, so the
 *    original name/profile color rows had no colors at all.
 *  - account.updateColor dropped background_emoji_id (reply/profile
 *    icon) and toUser/toChat never restored it.
 *  - getDefaultProfilePhotoEmojis/getDefaultGroupPhotoEmojis answered
 *    TL_emojiStatuses where the original code expects TL_emojiList;
 *    getDefaultBackgroundEmojis (reply icons), getRecentEmojiStatuses,
 *    getChannelDefaultEmojiStatuses, clearRecentEmojiStatuses and
 *    getChannelRestrictedStatusEmojis were unhandled/empty.
 *  - Sticker/custom-emoji packs: server rows are flat
 *    (bucket/path/mime_type/...), but the old handler read a
 *    non-existent item.media object, so every pack arrived with zero
 *    documents (blank emoji/status/reply icons), and it filtered
 *    kind='emoji' while the server kind is 'custom_emoji'.
 *    Document ids are now one consistent id (longId of the item row)
 *    across packs, emoji lists, status and reply icons, and
 *    getCustomEmojiDocuments also resolves the old stableId form.
 *
 * Catalogs (chat themes, wallpapers, peer colors) are server-owned
 * constants served in the original TL shapes, like Telegram's own
 * server catalogs: light+dark ThemeSettings with gradient
 * TL_wallPaperNoFile wallpapers, so previews render locally with no
 * document download that could come back blank. User choices persist
 * on Naruto's Supabase (user_settings.settings JSON, profiles/chats
 * color columns; background-emoji/chat-theme/wallpaper columns added
 * by the staged v28 migration, with graceful fallback to
 * user_settings until it is applied). Gift chat themes are NOT
 * touched here beyond answering an empty, completed list so the
 * original sheet stops erroring; gift logic stays with its owner.
 *
 * QR share theme (stage-fix-0425/qr): getShareThemeBackdrops /
 * setShareTheme / getShareTheme + share_theme on full user/chat,
 * the other half of the decoration sheet (colours/emoji/gift).
 */
final class FlashThemes {

    private FlashThemes() {}

    // Bump when a catalog changes; clients holding this hash get
    // NotModified, everyone else (incl. the broken empty caches) gets
    // the full list.
    private static final long CHAT_THEMES_HASH = 2026122201L;
    private static final long WALLPAPERS_HASH = 2026122301L;
    private static final int PEER_COLORS_HASH = 2026122103;
    private static final int PROFILE_COLORS_HASH = 2026122104;

    static boolean handle(TLObject request, RequestDelegate cb) {
        // ---- chat themes (Select theme sheet) ----
        if (request instanceof TL_account.getChatThemes) {
            long hash = ((TL_account.getChatThemes) request).hash;
            if (hash == CHAT_THEMES_HASH) {
                FlashBridge.ok(cb, new TL_account.TL_themesNotModified());
            } else {
                TL_account.TL_themes res = new TL_account.TL_themes();
                res.hash = CHAT_THEMES_HASH;
                res.themes.addAll(chatThemes(true));
                FlashBridge.ok(cb, res);
            }
            return true;
        }
        if (request instanceof TL_account.Tl_getUniqueGiftChatThemes) {
            // No gift themes from this handler (gifts owner): an empty,
            // completed page, never an error toast over the sheet.
            TL_account.Tl_chatThemes res = new TL_account.Tl_chatThemes();
            res.hash = 1;
            res.themes = new ArrayList<>();
            res.chats = new ArrayList<>();
            res.users = new ArrayList<>();
            FlashBridge.ok(cb, res);
            return true;
        }
        // ---- QR share theme (original QrShare decoration sheet) ----
        if (request instanceof TLRPC.TL_messages_getShareThemeBackdrops) {
            shareThemeBackdrops(
                    ((TLRPC.TL_messages_getShareThemeBackdrops) request).hash,
                    cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_setShareTheme) {
            setShareTheme((TLRPC.TL_messages_setShareTheme) request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getShareTheme) {
            getShareTheme(((TLRPC.TL_messages_getShareTheme) request).peer,
                    cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_setChatTheme) {
            TLRPC.TL_messages_setChatTheme req =
                    (TLRPC.TL_messages_setChatTheme) request;
            String emoticon = null;
            if (req.theme instanceof TLRPC.Tl_inputChatTheme) {
                emoticon = ((TLRPC.Tl_inputChatTheme) req.theme).emoticon;
            } else if (req.theme
                    instanceof TLRPC.Tl_inputChatThemeUniqueGift) {
                emoticon = "gift:" + ((TLRPC.Tl_inputChatThemeUniqueGift)
                        req.theme).slug;
            }
            setChatTheme(req.peer, emoticon, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_setChatWallPaper) {
            setChatWallPaper((TLRPC.TL_messages_setChatWallPaper) request, cb);
            return true;
        }
        // ---- app themes (Chat Settings > themes / accents) ----
        if (request instanceof TL_account.getThemes) {
            long hash = ((TL_account.getThemes) request).hash;
            getSettings(settings -> {
                JSONArray saved = settings.optJSONArray("app_themes");
                long current = CHAT_THEMES_HASH + (saved == null ? 0 : saved.toString().hashCode());
                if (hash == current) {
                    FlashBridge.ok(cb, new TL_account.TL_themesNotModified());
                    return;
                }
                TL_account.TL_themes res = new TL_account.TL_themes();
                res.hash = current;
                // isDefault themes feed the original emoji-theme preview
                // row in Chat Settings and the accent lists.
                for (TLRPC.TL_theme theme : chatThemes(false)) {
                    theme.isDefault = true;
                    theme.flags |= 1 << 1;
                    res.themes.add(theme);
                }
                if (saved != null) {
                    for (int i = 0; i < saved.length(); i++) {
                        JSONObject row = saved.optJSONObject(i);
                        if (row != null) res.themes.add(themeFromJson(row));
                    }
                }
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TL_account.getTheme) {
            TL_account.getTheme req = (TL_account.getTheme) request;
            findTheme(req.theme, theme -> {
                if (theme == null) FlashBridge.err(cb, 400, "THEME_INVALID");
                else FlashBridge.ok(cb, theme);
            });
            return true;
        }
        if (request instanceof TL_account.installTheme) {
            TL_account.installTheme req = (TL_account.installTheme) request;
            String slug = themeSlug(req.theme);
            mutateSettings(settings -> {
                try {
                    settings.put(req.dark ? "installed_theme_dark" : "installed_theme",
                            slug == null ? JSONObject.NULL : slug);
                } catch (Exception ignored) {}
            }, () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
            return true;
        }
        if (request instanceof TL_account.saveTheme) {
            TL_account.saveTheme req = (TL_account.saveTheme) request;
            String slug = themeSlug(req.theme);
            mutateSettings(settings -> {
                try {
                    JSONArray saved = settings.optJSONArray("saved_themes");
                    if (saved == null) saved = new JSONArray();
                    JSONArray next = new JSONArray();
                    for (int i = 0; i < saved.length(); i++) {
                        if (!saved.optString(i).equals(slug)) next.put(saved.optString(i));
                    }
                    if (!req.unsave && slug != null) next.put(slug);
                    settings.put("saved_themes", next);
                } catch (Exception ignored) {}
            }, () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
            return true;
        }
        if (request instanceof TL_account.uploadTheme) {
            uploadTheme((TL_account.uploadTheme) request, cb);
            return true;
        }
        if (request instanceof TL_account.createTheme) {
            TL_account.createTheme req = (TL_account.createTheme) request;
            saveCustomTheme(req.slug, req.title, req.document, req.settings, cb);
            return true;
        }
        if (request instanceof TL_account.updateTheme) {
            TL_account.updateTheme req = (TL_account.updateTheme) request;
            String slug = req.slug != null && !req.slug.isEmpty()
                    ? req.slug : themeSlug(req.theme);
            saveCustomTheme(slug, req.title, req.document, req.settings, cb);
            return true;
        }
        // ---- wallpapers (Chat Settings > Chat background) ----
        if (request instanceof TL_account.getWallPapers) {
            long hash = ((TL_account.getWallPapers) request).hash;
            getSettings(settings -> {
                JSONArray saved = settings.optJSONArray("saved_wallpapers");
                long current = WALLPAPERS_HASH + (saved == null ? 0 : saved.toString().hashCode());
                if (hash == current) {
                    FlashBridge.ok(cb, new TL_account.TL_wallPapersNotModified());
                    return;
                }
                TL_account.TL_wallPapers res = new TL_account.TL_wallPapers();
                res.hash = current;
                res.wallpapers.addAll(wallpaperCatalog());
                if (saved != null) {
                    for (int i = 0; i < saved.length(); i++) {
                        JSONObject row = saved.optJSONObject(i);
                        if (row != null) res.wallpapers.add(wallpaperFromJson(row));
                    }
                }
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TL_account.getWallPaper) {
            TLRPC.WallPaper wallpaper =
                    findWallpaper(((TL_account.getWallPaper) request).wallpaper);
            if (wallpaper == null) {
                getSettings(settings -> {
                    TLRPC.WallPaper saved = findSavedWallpaper(settings,
                            ((TL_account.getWallPaper) request).wallpaper);
                    if (saved == null) FlashBridge.err(cb, 400, "WALLPAPER_INVALID");
                    else FlashBridge.ok(cb, saved);
                });
            } else {
                FlashBridge.ok(cb, wallpaper);
            }
            return true;
        }
        if (request instanceof TL_account.getMultiWallPapers) {
            getSettings(settings -> {
                org.telegram.tgnet.Vector<TLRPC.WallPaper> res =
                        new org.telegram.tgnet.Vector<>(
                                TLRPC.WallPaper::TLdeserialize);
                for (TLRPC.InputWallPaper input :
                        ((TL_account.getMultiWallPapers) request).wallpapers) {
                    TLRPC.WallPaper wallpaper =
                            resolveWallpaper(input, settings);
                    if (wallpaper != null) res.objects.add(wallpaper);
                }
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TL_account.uploadWallPaper) {
            uploadWallPaper((TL_account.uploadWallPaper) request, cb);
            return true;
        }
        if (request instanceof TL_account.saveWallPaper) {
            TL_account.saveWallPaper req = (TL_account.saveWallPaper) request;
            mutateSettings(settings -> {
                try {
                    TLRPC.WallPaper wallpaper =
                            resolveWallpaper(req.wallpaper, settings, req.settings);
                    JSONArray saved = settings.optJSONArray("saved_wallpapers");
                    if (saved == null) saved = new JSONArray();
                    JSONArray next = new JSONArray();
                    String slug = wallpaper != null ? wallpaper.slug
                            : wallpaperSlug(req.wallpaper);
                    for (int i = 0; i < saved.length(); i++) {
                        JSONObject row = saved.optJSONObject(i);
                        if (row != null && !row.optString("slug").equals(slug)) next.put(row);
                    }
                    if (!req.unsave && wallpaper != null) {
                        next.put(wallpaperToJson(wallpaper, req.settings));
                    }
                    settings.put("saved_wallpapers", next);
                } catch (Exception ignored) {}
            }, () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
            return true;
        }
        if (request instanceof TL_account.installWallPaper) {
            TL_account.installWallPaper req = (TL_account.installWallPaper) request;
            mutateSettings(settings -> {
                try {
                    TLRPC.WallPaper wallpaper =
                            resolveWallpaper(req.wallpaper, settings);
                    String slug = wallpaper != null ? wallpaper.slug
                            : wallpaperSlug(req.wallpaper);
                    if (slug == null || slug.isEmpty()) {
                        settings.remove("installed_wallpaper");
                    } else {
                        settings.put("installed_wallpaper", slug);
                    }
                } catch (Exception ignored) {}
            }, () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
            return true;
        }
        if (request instanceof TL_account.resetWallPapers) {
            mutateSettings(settings -> {
                try {
                    settings.put("saved_wallpapers", new JSONArray());
                    settings.remove("installed_wallpaper");
                } catch (Exception ignored) {}
            }, () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
            return true;
        }
        // ---- name / profile colors + reply & profile icons ----
        if (request instanceof TLRPC.TL_help_getPeerColors) {
            int hash = ((TLRPC.TL_help_getPeerColors) request).hash;
            FlashBridge.ok(cb, hash == PEER_COLORS_HASH
                    ? new TLRPC.TL_help_peerColorsNotModified()
                    : peerColors(false));
            return true;
        }
        if (request instanceof TLRPC.TL_help_getPeerProfileColors) {
            int hash = ((TLRPC.TL_help_getPeerProfileColors) request).hash;
            FlashBridge.ok(cb, hash == PROFILE_COLORS_HASH
                    ? new TLRPC.TL_help_peerColorsNotModified()
                    : peerColors(true));
            return true;
        }
        if (request instanceof TL_account.updateColor) {
            TL_account.updateColor req = (TL_account.updateColor) request;
            updatePeerColor("profiles", FlashBridge.client().getUserId(),
                    req.for_profile, req.color, () ->
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_updateColor) {
            TLRPC.TL_channels_updateColor req =
                    (TLRPC.TL_channels_updateColor) request;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            TLRPC.TL_peerColor color = new TLRPC.TL_peerColor();
            if ((req.flags & 4) != 0) {
                color.color = req.color;
                color.flags |= 1;
            }
            if ((req.flags & 1) != 0) {
                color.background_emoji_id = req.background_emoji_id;
                color.flags |= 2;
            }
            updatePeerColor("chats", chatId, req.for_profile, color, () ->
                    chatUpdates(chatId, cb), cb);
            return true;
        }
        // ---- emoji status / reply / avatar-constructor icons ----
        if (request instanceof TL_account.updateEmojiStatus) {
            TL_account.updateEmojiStatus req =
                    (TL_account.updateEmojiStatus) request;
            updateEmojiStatus("profiles", FlashBridge.client().getUserId(),
                    req.emoji_status, () ->
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
            return true;
        }
        if (request instanceof TLRPC.TL_channels_updateEmojiStatus) {
            TLRPC.TL_channels_updateEmojiStatus req =
                    (TLRPC.TL_channels_updateEmojiStatus) request;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            updateEmojiStatus("chats", chatId, req.emoji_status, () ->
                    chatUpdates(chatId, cb), cb);
            return true;
        }
        if (request instanceof TL_account.getDefaultEmojiStatuses
                || request instanceof TL_account.getChannelDefaultEmojiStatuses) {
            long hash = request instanceof TL_account.getDefaultEmojiStatuses
                    ? ((TL_account.getDefaultEmojiStatuses) request).hash
                    : ((TL_account.getChannelDefaultEmojiStatuses) request).hash;
            emojiDocuments(ids -> {
                long current = idsHash(ids);
                if (hash == current && current != 0) {
                    FlashBridge.ok(cb, new TL_account.TL_emojiStatusesNotModified());
                    return;
                }
                TL_account.TL_emojiStatuses res = new TL_account.TL_emojiStatuses();
                res.hash = current;
                for (Long id : ids) res.statuses.add(emojiStatus(id));
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TL_account.getRecentEmojiStatuses) {
            long hash = ((TL_account.getRecentEmojiStatuses) request).hash;
            getSettings(settings -> {
                JSONArray recent = settings.optJSONArray("recent_emoji_statuses");
                TL_account.TL_emojiStatuses res = new TL_account.TL_emojiStatuses();
                if (recent != null) {
                    for (int i = 0; i < recent.length(); i++) {
                        long id = recent.optLong(i, 0);
                        if (id != 0) res.statuses.add(emojiStatus(id));
                    }
                }
                res.hash = idsHash(statusIds(res));
                if (hash == res.hash && res.hash != 0) {
                    FlashBridge.ok(cb, new TL_account.TL_emojiStatusesNotModified());
                } else {
                    FlashBridge.ok(cb, res);
                }
            });
            return true;
        }
        if (request instanceof TL_account.clearRecentEmojiStatuses) {
            mutateSettings(settings -> {
                try { settings.put("recent_emoji_statuses", new JSONArray()); }
                catch (Exception ignored) {}
            }, () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
            return true;
        }
        if (request instanceof TL_account.getDefaultBackgroundEmojis
                || request instanceof TL_account.getDefaultProfilePhotoEmojis
                || request instanceof TL_account.getDefaultGroupPhotoEmojis
                || request instanceof TL_account.getChannelRestrictedStatusEmojis) {
            long hash = request instanceof TL_account.getDefaultBackgroundEmojis
                    ? ((TL_account.getDefaultBackgroundEmojis) request).hash
                    : request instanceof TL_account.getDefaultProfilePhotoEmojis
                    ? ((TL_account.getDefaultProfilePhotoEmojis) request).hash
                    : request instanceof TL_account.getDefaultGroupPhotoEmojis
                    ? ((TL_account.getDefaultGroupPhotoEmojis) request).hash
                    : ((TL_account.getChannelRestrictedStatusEmojis) request).hash;
            emojiDocuments(ids -> {
                long current = idsHash(ids);
                if (hash == current && current != 0) {
                    FlashBridge.ok(cb, new TLRPC.TL_emojiListNotModified());
                    return;
                }
                TLRPC.TL_emojiList res = new TLRPC.TL_emojiList();
                res.hash = current;
                res.document_id.addAll(ids);
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getEmojiGroups
                || request instanceof TLRPC.TL_messages_getEmojiStatusGroups
                || request instanceof TLRPC.TL_messages_getEmojiProfilePhotoGroups
                || request instanceof TLRPC.TL_messages_getEmojiStickerGroups) {
            emojiGroups(cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_searchCustomEmoji) {
            String emoticon = ((TLRPC.TL_messages_searchCustomEmoji) request).emoticon;
            emojiItems(items -> {
                TLRPC.TL_emojiList res = new TLRPC.TL_emojiList();
                java.util.Set<String> wanted = new HashSet<>();
                if (emoticon != null) {
                    wanted.add(emoticon);
                    // Text search ("heart", "قلب") resolves through
                    // the same keyword catalog as getEmojiKeywords.
                    for (String[] row : EMOJI_KEYWORDS) {
                        if (row[0].equalsIgnoreCase(emoticon.trim())) {
                            for (int k = 1; k < row.length; k++) {
                                wanted.add(row[k]);
                            }
                        }
                    }
                }
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item != null
                            && wanted.contains(item.optString("emoji"))) {
                        res.document_id.add(FlashBridge.longId(item.optString("id")));
                    }
                }
                res.hash = idsHash(res.document_id);
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        // ---- sticker / custom-emoji packs (icon documents) ----
        if (request instanceof TLRPC.TL_messages_getAllStickers
                || request instanceof TLRPC.TL_messages_getEmojiStickers) {
            allStickers(request instanceof TLRPC.TL_messages_getEmojiStickers, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getStickerSet) {
            getStickerSet(((TLRPC.TL_messages_getStickerSet) request).stickerset, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getCustomEmojiDocuments) {
            customEmojiDocuments(
                    ((TLRPC.TL_messages_getCustomEmojiDocuments) request).document_id, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getFeaturedEmojiStickers
                || request instanceof TLRPC.TL_messages_getFeaturedStickers) {
            // Featured tab was an empty completed page in FlashChats;
            // serve our active packs (Flash Emoji first) with covers so
            // emoji/sticker pickers everywhere have real content.
            featuredStickers(
                    request instanceof TLRPC.TL_messages_getFeaturedEmojiStickers,
                    cb);
            return true;
        }
        // ---- profile-emoji: picker catalog / search / recent ----
        if (request instanceof TLRPC.TL_messages_getRecentStickers
                || request instanceof TLRPC.TL_messages_getFavedStickers
                || request instanceof TLRPC.TL_messages_getArchivedStickers) {
            recentStickers(request, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_searchStickers) {
            TLRPC.TL_messages_searchStickers req =
                    (TLRPC.TL_messages_searchStickers) request;
            searchStickers(req.q, req.emoticon, req.emojis, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_searchStickerSets
                || request instanceof TLRPC.TL_messages_searchEmojiStickerSets) {
            String q = request instanceof TLRPC.TL_messages_searchStickerSets
                    ? ((TLRPC.TL_messages_searchStickerSets) request).q
                    : ((TLRPC.TL_messages_searchEmojiStickerSets) request).q;
            searchStickerSets(q,
                    request instanceof TLRPC.TL_messages_searchEmojiStickerSets, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getStickers) {
            stickersByEmoticon(
                    ((TLRPC.TL_messages_getStickers) request).emoticon, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getMyStickers) {
            myStickers(cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_installStickerSet) {
            TLRPC.TL_messages_installStickerSet req =
                    (TLRPC.TL_messages_installStickerSet) request;
            setPackState(req.stickerset,
                    req.archived ? "archived" : "installed", -1,
                    () -> FlashBridge.ok(cb, new TLRPC
                            .TL_messages_stickerSetInstallResultSuccess()),
                    cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_uninstallStickerSet) {
            setPackState(((TLRPC.TL_messages_uninstallStickerSet)
                            request).stickerset, "removed", -1,
                    () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()),
                    cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getMaskStickers
                || request instanceof TLRPC.TL_messages_getAttachedStickers) {
            // No masks/attached packs on our server yet: a completed
            // empty page in the original shape, never FLASH_UNSUPPORTED.
            {
                TLRPC.TL_messages_allStickers res =
                        new TLRPC.TL_messages_allStickers();
                res.hash = "0";
                res.hash2 = 0;
                FlashBridge.ok(cb, res);
            }
            return true;
        }
        if (request instanceof TLRPC.TL_messages_faveSticker) {
            TLRPC.TL_messages_faveSticker req =
                    (TLRPC.TL_messages_faveSticker) request;
            rememberDocumentId("faved_stickers", req.id, req.unfave, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_saveRecentSticker) {
            TLRPC.TL_messages_saveRecentSticker req =
                    (TLRPC.TL_messages_saveRecentSticker) request;
            rememberDocumentId("recent_stickers", req.id, req.unsave, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_clearRecentStickers) {
            mutateSettings(settings -> {
                try { settings.put("recent_stickers", new JSONArray()); }
                catch (Exception ignored) {}
            }, () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_reorderStickerSets) {
            TLRPC.TL_messages_reorderStickerSets req =
                    (TLRPC.TL_messages_reorderStickerSets) request;
            reorderPacks(req.order, 0, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_toggleStickerSets) {
            TLRPC.TL_messages_toggleStickerSets req =
                    (TLRPC.TL_messages_toggleStickerSets) request;
            String state = req.uninstall ? "removed"
                    : req.archive ? "archived" : "installed";
            togglePacks(req.stickersets, state, 0, cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_readFeaturedStickers) {
            mutateSettings(settings -> {
                try {
                    settings.put("featured_stickers_read_at",
                            System.currentTimeMillis() / 1000);
                } catch (Exception ignored) {}
            }, () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getEmojiKeywords
                || request instanceof TLRPC.TL_messages_getEmojiKeywordsDifference
                || request instanceof TLRPC.TL_messages_getEmojiKeywordsLanguages) {
            emojiKeywords(request, cb);
            return true;
        }
        // ---- profile-emoji: GIFs ----
        if (request instanceof TLRPC.TL_messages_getSavedGifs) {
            savedGifs(cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_saveGif) {
            TLRPC.TL_messages_saveGif req =
                    (TLRPC.TL_messages_saveGif) request;
            rememberDocumentId("saved_gifs", req.id, req.unsave, cb);
            return true;
        }
        // ---- profile-emoji: reactions ----
        if (request instanceof TLRPC.TL_messages_getAvailableReactions) {
            availableReactions(cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getRecentReactions
                || request instanceof TLRPC.TL_messages_getTopReactions
                || request instanceof TLRPC.TL_messages_getDefaultTagReactions) {
            recentReactions(cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_clearRecentReactions) {
            mutateSettings(settings -> {
                try { settings.put("recent_reactions", new JSONArray()); }
                catch (Exception ignored) {}
            }, () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_setDefaultReaction) {
            TLRPC.Reaction reaction =
                    ((TLRPC.TL_messages_setDefaultReaction) request).reaction;
            mutateSettings(settings -> {
                try {
                    settings.put("default_reaction",
                            reaction instanceof TLRPC.TL_reactionEmoji
                                    ? ((TLRPC.TL_reactionEmoji) reaction).emoticon
                                    : reaction instanceof TLRPC.TL_reactionCustomEmoji
                                    ? "custom:" + ((TLRPC.TL_reactionCustomEmoji) reaction).document_id
                                    : "");
                } catch (Exception ignored) {}
            }, () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getSavedReactionTags) {
            TLRPC.TL_messages_savedReactionsTags res =
                    new TLRPC.TL_messages_savedReactionsTags();
            res.hash = 0;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_updateSavedReactionTag
                || request instanceof TLRPC.TL_messages_togglePaidReactionPrivacy) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getPaidReactionPrivacy) {
            TL_stars.paidReactionPrivacyDefault res =
                    new TL_stars.paidReactionPrivacyDefault();
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_setChatAvailableReactions) {
            setChatAvailableReactions(
                    (TLRPC.TL_messages_setChatAvailableReactions) request,
                    cb);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_sendPaidReaction) {
            // Real Stars charge on our server (v47/v61): was a
            // no-op stub, so paid reactions never landed/charged.
            TLRPC.TL_messages_sendPaidReaction req =
                    (TLRPC.TL_messages_sendPaidReaction) request;
            String messageUuid = FlashBridge.uuidForInt(req.msg_id);
            FlashBridge.resolveChat(req.peer,
                    new FlashBridge.ChatResolver() {
                @Override public void onChat(String chatUuid,
                                             TLRPC.Peer peer) {
                    try {
                        FlashBridge.client().rpc(
                                "flash_paid_reaction",
                                new JSONObject()
                                        .put("p_chat", chatUuid)
                                        .put("p_message", messageUuid)
                                        .put("p_stars",
                                                Math.max(1, req.count)),
                                new FlashSupabaseClient
                                        .Callback<JSONArray>() {
                                    @Override public void onSuccess(
                                            JSONArray rows) {
                                        FlashBridge.ok(cb,
                                                new TLRPC.TL_updates());
                                    }
                                    @Override public void onError(
                                            int code, String msg) {
                                        FlashBridge.err(cb, 403,
                                                "STARS_BALANCE_TOO_LOW");
                                    }
                                });
                    } catch (Exception e) {
                        FlashBridge.err(cb, 403,
                                "STARS_BALANCE_TOO_LOW");
                    }
                }
                @Override public void onError() {
                    FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_deleteParticipantReaction
                || request instanceof TLRPC.TL_messages_deleteParticipantReactions) {
            TLRPC.InputPeer peer;
            TLRPC.InputPeer participant;
            String messageUuid = null;
            if (request instanceof TLRPC.TL_messages_deleteParticipantReaction) {
                TLRPC.TL_messages_deleteParticipantReaction req =
                        (TLRPC.TL_messages_deleteParticipantReaction) request;
                peer = req.peer;
                participant = req.participant;
                messageUuid = FlashBridge.uuidForInt(req.msg_id);
            } else {
                TLRPC.TL_messages_deleteParticipantReactions req =
                        (TLRPC.TL_messages_deleteParticipantReactions) request;
                peer = req.peer;
                participant = req.participant;
            }
            final String msgUuid = messageUuid;
            FlashBridge.resolveChat(peer, new FlashBridge.ChatResolver() {
                @Override public void onChat(String chatUuid,
                                             TLRPC.Peer p) {
                    FlashBridge.peerIds(participant,
                            (authorId, cId, pp) -> {
                        try {
                            JSONObject body = new JSONObject()
                                    .put("p_chat", chatUuid)
                                    .put("p_participant", authorId);
                            if (msgUuid != null) {
                                body.put("p_message", msgUuid);
                            }
                            FlashBridge.client().rpc(
                                    "flash_delete_participant_reactions",
                                    body,
                                    new FlashSupabaseClient
                                            .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray rows) {
                                            FlashBridge.ok(cb,
                                                    new TLRPC.TL_updates());
                                        }
                                        @Override public void onError(
                                                int code, String msg) {
                                            FlashBridge.err(cb, 403,
                                                    "CHAT_ADMIN_REQUIRED");
                                        }
                                    });
                        } catch (Exception e) {
                            FlashBridge.err(cb, 403,
                                    "CHAT_ADMIN_REQUIRED");
                        }
                    });
                }
                @Override public void onError() {
                    FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getMessageReactionsList) {
            TLRPC.TL_messages_messageReactionsList res =
                    new TLRPC.TL_messages_messageReactionsList();
            res.count = 0;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getMessagesReactions) {
            FlashBridge.ok(cb, new TLRPC.TL_updates());
            return true;
        }
        return false;
    }

    // ---------- catalogs ----------

    // slug, emoticon, light accent, light message gradient (3),
    // light wallpaper gradient (4), dark accent, dark message
    // gradient (3), dark wallpaper gradient (4). RGB, no alpha.
    private static final Object[][] CHAT_THEME_CATALOG = {
        {"blue", "💙", 0x2AABEE, new int[]{0x5DC8F8, 0x2AABEE, 0x1B7FB8},
            new int[]{0xDBDDBB, 0x6BA587, 0xD5D88D, 0x88B884},
            0x5DC8F8, new int[]{0x2A6FA8, 0x1F5C8B, 0x17456B},
            new int[]{0x0E1621, 0x17212B, 0x1C2A3A, 0x0B1220}},
        {"green", "💚", 0x0ACF83, new int[]{0x7BE495, 0x0ACF83, 0x07996A},
            new int[]{0xD9F2D0, 0xA8D8A8, 0xE8F5C8, 0x8FCB9B},
            0x3DDC97, new int[]{0x1E7A5A, 0x16634A, 0x0F4D3A},
            new int[]{0x0C1F1A, 0x122B23, 0x17352B, 0x0A1A15}},
        {"yellow", "💛", 0xF5A623, new int[]{0xFFD93D, 0xF5A623, 0xE8890C},
            new int[]{0xFFF3C4, 0xFFE29A, 0xFFF8DC, 0xF7D774},
            0xFFC94D, new int[]{0x9A6B12, 0x7D560E, 0x5F420A},
            new int[]{0x211A0C, 0x2B2210, 0x352A14, 0x1A150A}},
        {"orange", "🧡", 0xFF7A45, new int[]{0xFFB37E, 0xFF7A45, 0xF45D22},
            new int[]{0xFFE5D4, 0xFFC4A3, 0xFFF0E0, 0xFFAB7A},
            0xFF9A66, new int[]{0xA34E24, 0x85401D, 0x663116},
            new int[]{0x221410, 0x2C1B14, 0x362218, 0x1B100C}},
        {"red", "❤️", 0xE8435F, new int[]{0xFF8FA3, 0xE8435F, 0xC92A42},
            new int[]{0xFFE0E6, 0xFFB3C1, 0xFFF0F3, 0xFF8FA3},
            0xFF6B81, new int[]{0x9E2B40, 0x802233, 0x611A28},
            new int[]{0x220F14, 0x2C141B, 0x361A22, 0x1B0C10}},
        {"purple", "💜", 0x8B5CF6, new int[]{0xC4A7FD, 0x8B5CF6, 0x6D28D9},
            new int[]{0xEDE9FE, 0xD8B4FE, 0xF5F0FF, 0xC4A7FD},
            0xA78BFA, new int[]{0x5B3FA8, 0x4A3387, 0x392766},
            new int[]{0x171126, 0x1E1733, 0x261E40, 0x120D1F}},
        {"pink", "🌸", 0xEC4899, new int[]{0xF9A8D4, 0xEC4899, 0xDB2777},
            new int[]{0xFCE7F3, 0xFBCFE8, 0xFFF5FA, 0xF9A8D4},
            0xF472B6, new int[]{0x9D2C64, 0x7F2351, 0x611B3F},
            new int[]{0x22101A, 0x2C1522, 0x361C2B, 0x1B0D15}},
        {"ocean", "🌊", 0x0891B2, new int[]{0x67E8F9, 0x0891B2, 0x0E7490},
            new int[]{0xCFFAFE, 0xA5F3FC, 0xECFEFF, 0x67E8F9},
            0x22D3EE, new int[]{0x155E75, 0x114C5F, 0x0D3A49},
            new int[]{0x0A1A22, 0x0F242E, 0x142E3A, 0x08151C}},
        {"night", "🌙", 0x6366F1, new int[]{0xA5B4FC, 0x6366F1, 0x4338CA},
            new int[]{0xE0E7FF, 0xC7D2FE, 0xEEF2FF, 0xA5B4FC},
            0x818CF8, new int[]{0x3730A3, 0x2C2785, 0x211D66},
            new int[]{0x0B0B1E, 0x12122B, 0x191938, 0x08081A}},
        {"fire", "🔥", 0xF97316, new int[]{0xFDBA74, 0xF97316, 0xEA580C},
            new int[]{0xFFEDD5, 0xFED7AA, 0xFFF7ED, 0xFDBA74},
            0xFB923C, new int[]{0x9A3412, 0x7C2A0E, 0x5F200B},
            new int[]{0x221208, 0x2C190C, 0x362010, 0x1B0E06}},
        {"leaf", "🍀", 0x16A34A, new int[]{0x86EFAC, 0x16A34A, 0x15803D},
            new int[]{0xDCFCE7, 0xBBF7D0, 0xF0FDF4, 0x86EFAC},
            0x4ADE80, new int[]{0x166534, 0x12522B, 0x0E4021},
            new int[]{0x0B1F12, 0x102A19, 0x15351F, 0x08190E}},
        {"grape", "🍇", 0x9333EA, new int[]{0xD8B4FE, 0x9333EA, 0x7E22CE},
            new int[]{0xF3E8FF, 0xE9D5FF, 0xFAF5FF, 0xD8B4FE},
            0xC084FC, new int[]{0x6B21A8, 0x571B8A, 0x43156B},
            new int[]{0x1B0F2E, 0x24143D, 0x2D1A4C, 0x150B24}},
        {"mono", "🖤", 0x374151, new int[]{0x9CA3AF, 0x4B5563, 0x1F2937},
            new int[]{0xF3F4F6, 0xE5E7EB, 0xFFFFFF, 0xD1D5DB},
            0xD1D5DB, new int[]{0x4B5563, 0x374151, 0x1F2937},
            new int[]{0x0A0A0A, 0x141414, 0x1E1E1E, 0x050505}},
        {"gold", "⭐", 0xD4A017, new int[]{0xFDE68A, 0xD4A017, 0xB45309},
            new int[]{0xFEF3C7, 0xFDE68A, 0xFFFBEB, 0xFCD34D},
            0xFBBF24, new int[]{0x92400E, 0x78350F, 0x5C2A0B},
            new int[]{0x211806, 0x2B2008, 0x35280C, 0x1A1305}},
    };

    private static ArrayList<TLRPC.TL_theme> chatThemes(boolean forChat) {
        ArrayList<TLRPC.TL_theme> result = new ArrayList<>();
        for (Object[] row : CHAT_THEME_CATALOG) {
            result.add(chatTheme(row, forChat));
        }
        return result;
    }

    private static TLRPC.TL_theme chatTheme(Object[] row, boolean forChat) {
        TLRPC.TL_theme theme = new TLRPC.TL_theme();
        theme.id = FlashFiles.stableId("flash-chat-theme/" + row[0]);
        theme.access_hash = theme.id;
        theme.slug = "flash_" + row[0];
        theme.title = (String) row[1];
        theme.emoticon = (String) row[1];
        theme.for_chat = forChat;
        theme.creator = true;
        String emoticon = (String) row[1];
        if (forChat) {
            // ChatTheme constructor reads settings 0=light, 1=dark.
            theme.settings.add(themeSettings(0, (Integer) row[2],
                    (int[]) row[3], (int[]) row[4], theme.id, emoticon));
            theme.settings.add(themeSettings(3, (Integer) row[5],
                    (int[]) row[6], (int[]) row[7], theme.id + 1, emoticon));
        } else {
            // DefaultThemesPreviewCell/MediaDataController require the
            // original four settings in this exact order:
            // 0 Blue(classic), 1 Day, 2 Night, 3 Dark Blue(tinted).
            // Two settings were filtered out (items<4) leaving the
            // Color theme tiles blank/dark placeholders.
            theme.settings.add(themeSettings(0, (Integer) row[2],
                    (int[]) row[3], (int[]) row[4], theme.id, emoticon));
            theme.settings.add(themeSettings(1, (Integer) row[2],
                    (int[]) row[3], (int[]) row[4], theme.id + 2, emoticon));
            theme.settings.add(themeSettings(2, (Integer) row[5],
                    (int[]) row[6], (int[]) row[7], theme.id + 3, emoticon));
            theme.settings.add(themeSettings(3, (Integer) row[5],
                    (int[]) row[6], (int[]) row[7], theme.id + 1, emoticon));
        }
        theme.flags |= 1;          // creator
        if (forChat) theme.flags |= 1 << 5;
        theme.flags |= 1 << 3;     // settings
        theme.flags |= 1 << 6;     // emoticon
        return theme;
    }

    private static TLRPC.TL_themeSettings themeSettings(boolean dark, int accent,
            int[] messageColors, int[] wallpaperColors, long wallpaperId) {
        return themeSettings(dark ? 3 : 0, accent, messageColors,
                wallpaperColors, wallpaperId, null);
    }

    private static TLRPC.TL_themeSettings themeSettings(int base, int accent,
            int[] messageColors, int[] wallpaperColors, long wallpaperId,
            String emoticon) {
        boolean dark = base >= 2;
        TLRPC.TL_themeSettings settings = new TLRPC.TL_themeSettings();
        settings.base_theme = base == 1 ? new TLRPC.TL_baseThemeDay()
                : base == 2 ? new TLRPC.TL_baseThemeNight()
                : base == 3 ? new TLRPC.TL_baseThemeTinted()
                : new TLRPC.TL_baseThemeClassic();
        settings.accent_color = accent;
        settings.outbox_accent_color = accent;
        settings.message_colors_animated = true;
        for (int color : messageColors) settings.message_colors.add(color);
        settings.wallpaper = gradientWallpaper(wallpaperId, null, dark,
                wallpaperColors, 45);
        if (emoticon != null && !emoticon.isEmpty()) {
            settings.wallpaper.pattern = true;
            settings.wallpaper.flags |= 1 << 3;
            settings.wallpaper.settings.emoticon = emoticon;
            settings.wallpaper.settings.intensity = dark ? -50 : 50;
            settings.wallpaper.settings.flags |= (1 << 7) | (1 << 3);
        }
        settings.flags |= 1;       // message_colors
        settings.flags |= 1 << 1;  // wallpaper
        settings.flags |= 1 << 2;  // message_colors_animated
        settings.flags |= 1 << 3;  // outbox_accent_color
        return settings;
    }

    private static TLRPC.TL_wallPaperNoFile gradientWallpaper(long id, String slug,
            boolean dark, int[] colors, int rotation) {
        TLRPC.TL_wallPaperNoFile wallpaper = new TLRPC.TL_wallPaperNoFile();
        wallpaper.id = id;
        wallpaper.slug = slug;
        wallpaper.dark = dark;
        wallpaper.settings = wallpaperSettings(colors, rotation, null);
        wallpaper.flags |= 1 << 2; // settings
        if (dark) wallpaper.flags |= 1 << 4;
        return wallpaper;
    }

    private static TLRPC.TL_wallPaperSettings wallpaperSettings(int[] colors,
            int rotation, String emoticon) {
        TLRPC.TL_wallPaperSettings settings = new TLRPC.TL_wallPaperSettings();
        if (colors != null && colors.length > 0) {
            settings.background_color = colors[0];
            settings.flags |= 1;
        }
        if (colors != null && colors.length > 1) {
            settings.second_background_color = colors[1];
            settings.flags |= 1 << 4;
        }
        if (colors != null && colors.length > 2) {
            settings.third_background_color = colors[2];
            settings.flags |= 1 << 5;
        }
        if (colors != null && colors.length > 3) {
            settings.fourth_background_color = colors[3];
            settings.flags |= 1 << 6;
        }
        settings.rotation = rotation;
        if (emoticon != null && !emoticon.isEmpty()) {
            settings.emoticon = emoticon;
            settings.flags |= 1 << 7;
        }
        return settings;
    }

    private static ArrayList<TLRPC.WallPaper> wallpaperCatalog() {
        ArrayList<TLRPC.WallPaper> result = new ArrayList<>();
        for (Object[] row : CHAT_THEME_CATALOG) {
            String slug = "flash_wp_" + row[0];
            TLRPC.TL_wallPaperNoFile light = gradientWallpaper(
                    FlashFiles.stableId(slug), slug, false, (int[]) row[4], 45);
            light.settings.emoticon = (String) row[1];
            light.settings.flags |= 1 << 7;
            result.add(light);
            String darkSlug = slug + "_dark";
            TLRPC.TL_wallPaperNoFile dark = gradientWallpaper(
                    FlashFiles.stableId(darkSlug), darkSlug, true, (int[]) row[7], 45);
            dark.settings.emoticon = (String) row[1];
            dark.settings.flags |= 1 << 7;
            result.add(dark);
        }
        return result;
    }

    private static TLRPC.WallPaper findWallpaper(TLRPC.InputWallPaper input) {
        if (input == null) return null;
        String slug = null;
        long id = 0;
        if (input instanceof TLRPC.TL_inputWallPaperSlug) {
            slug = ((TLRPC.TL_inputWallPaperSlug) input).slug;
        } else if (input instanceof TLRPC.TL_inputWallPaperNoFile) {
            id = ((TLRPC.TL_inputWallPaperNoFile) input).id;
        } else if (input instanceof TLRPC.TL_inputWallPaper) {
            id = ((TLRPC.TL_inputWallPaper) input).id;
        }
        for (TLRPC.WallPaper wallpaper : wallpaperCatalog()) {
            if (slug != null && slug.equals(wallpaper.slug)) return wallpaper;
            if (id != 0 && id == wallpaper.id) return wallpaper;
        }
        return null;
    }

    private static String wallpaperSlug(TLRPC.InputWallPaper input) {
        TLRPC.WallPaper wallpaper = findWallpaper(input);
        if (wallpaper != null) return wallpaper.slug;
        if (input instanceof TLRPC.TL_inputWallPaperSlug) {
            return ((TLRPC.TL_inputWallPaperSlug) input).slug;
        }
        return null;
    }

    // id, light colors, dark colors. Ids 0-6 are the original
    // standard name colors; 7+ are the premium-style gradients
    // (channel/group level 1, as in the original catalog shape).
    private static final Object[][] PEER_COLOR_CATALOG = {
        {0, new int[]{0xE17076}, new int[]{0xFF8A8A}},
        {1, new int[]{0xFAA774}, new int[]{0xFFB27A}},
        {2, new int[]{0xA695E7}, new int[]{0xB8A6FF}},
        {3, new int[]{0x7BC862}, new int[]{0x8FE07A}},
        {4, new int[]{0x6EC9CB}, new int[]{0x7FE3E5}},
        {5, new int[]{0x65AADD}, new int[]{0x7FC4F5}},
        {6, new int[]{0xEE7AAE}, new int[]{0xFF9CC4}},
        {7, new int[]{0xE8435F, 0xFF8FA3}, new int[]{0xFF6B81, 0xFFB3C1}},
        {8, new int[]{0xF97316, 0xFDBA74}, new int[]{0xFB923C, 0xFED7AA}},
        {9, new int[]{0xD4A017, 0xFDE68A}, new int[]{0xFBBF24, 0xFEF3C7}},
        {10, new int[]{0x16A34A, 0x86EFAC}, new int[]{0x4ADE80, 0xBBF7D0}},
        {11, new int[]{0x0891B2, 0x67E8F9}, new int[]{0x22D3EE, 0xA5F3FC}},
        {12, new int[]{0x2AABEE, 0x5DC8F8}, new int[]{0x5DC8F8, 0xA5E3FF}},
        {13, new int[]{0x8B5CF6, 0xC4A7FD}, new int[]{0xA78BFA, 0xDDD6FE}},
        {14, new int[]{0xEC4899, 0xF9A8D4}, new int[]{0xF472B6, 0xFBCFE8}},
        {15, new int[]{0x374151, 0x9CA3AF}, new int[]{0xD1D5DB, 0xF3F4F6}},
    };

    private static TLRPC.TL_help_peerColors peerColors(boolean profile) {
        TLRPC.TL_help_peerColors res = new TLRPC.TL_help_peerColors();
        res.hash = profile ? PROFILE_COLORS_HASH : PEER_COLORS_HASH;
        for (Object[] row : PEER_COLOR_CATALOG) {
            int id = (Integer) row[0];
            int[] light = (int[]) row[1];
            int[] dark = (int[]) row[2];
            TLRPC.TL_help_peerColorOption option =
                    new TLRPC.TL_help_peerColorOption();
            option.color_id = id;
            option.colors = colorSet(profile, light);
            option.dark_colors = colorSet(profile, dark);
            option.flags |= 1 << 1; // colors
            option.flags |= 1 << 2; // dark_colors
            if (id >= 7) {
                option.channel_min_level = 1;
                option.group_min_level = 1;
                option.flags |= 1 << 3;
                option.flags |= 1 << 4;
            }
            res.colors.add(option);
        }
        return res;
    }

    private static TLRPC.help_PeerColorSet colorSet(boolean profile, int[] colors) {
        if (!profile) {
            TLRPC.TL_help_peerColorSet set = new TLRPC.TL_help_peerColorSet();
            for (int color : colors) set.colors.add(color);
            return set;
        }
        TLRPC.TL_help_peerColorProfileSet set =
                new TLRPC.TL_help_peerColorProfileSet();
        int first = colors[0];
        int second = colors.length > 1 ? colors[1] : colors[0];
        set.palette_colors.add(first);
        set.palette_colors.add(second);
        set.bg_colors.add(second);
        set.bg_colors.add(first);
        set.story_colors.add(first);
        set.story_colors.add(second);
        return set;
    }

    // ---------- reload surfacing (full user / full chat) ----------

    // Original TL_userFull.theme is just the emoticon; the client
    // resolves it against the getChatThemes catalog above.
    static TLRPC.ChatTheme themeForEmoticon(String emoticon) {
        if (emoticon == null || emoticon.isEmpty()
                || "null".equals(emoticon)) return null;
        TLRPC.TL_chatTheme theme = new TLRPC.TL_chatTheme();
        theme.emoticon = emoticon;
        return theme;
    }

    // 1:1 / Saved Messages theme+wallpaper live in the viewer's own
    // user_settings (keys written by setChatTheme/setChatWallPaper).
    // Surface them on TL_userFull so a reload / second device shows
    // the applied theme in the original chat screen, not only the
    // local controller cache. Always runs done, even on read failure.
    static void applyStoredUserTheme(TLRPC.TL_userFull full, String key,
                                     Runnable done) {
        getSettings(settings -> {
            try {
                JSONObject themes = settings.optJSONObject("chat_themes");
                if (themes != null) {
                    full.theme = themeForEmoticon(themes.optString(key, null));
                }
                JSONObject wallpapers =
                        settings.optJSONObject("chat_wallpapers");
                JSONObject stored = wallpapers == null ? null
                        : wallpapers.optJSONObject(key);
                if (stored != null) {
                    full.wallpaper = wallpaperFromJson(
                            healWallpaperJson(stored, settings));
                    // TL_userFull wallpaper is flags FLAG_24 and is not
                    // auto-set from wallpaper != null in serialize.
                    full.flags |= 1 << 24;
                }
            } catch (Exception ignored) {}
            done.run();
        });
    }

    // Group/channel theme+wallpaper live on the chats row (v28
    // columns, written best-effort by setChatTheme/setChatWallPaper;
    // absent pre-v28, optString/optJSONObject keep this a no-op).
    static void applyStoredChatTheme(TLRPC.ChatFull full, JSONObject chat,
                                     boolean channel) {
        try {
            String emoticon = chat.optString("chat_theme_emoticon", null);
            if (emoticon != null && !emoticon.isEmpty()
                    && !"null".equals(emoticon)) {
                full.theme_emoticon = emoticon;
                // TL_chatFull auto-sets FLAG_16 from theme_emoticon;
                // TL_channelFull needs FLAG_27 set by hand.
                if (channel) full.flags |= 1 << 27;
            }
            JSONObject stored = chat.optJSONObject("wallpaper");
            if (stored != null && channel) {
                // Only TL_channelFull serializes wallpaper
                // (flags2 FLAG_7, not auto-set); TL_chatFull has no
                // wallpaper field on the wire, as in original.
                full.wallpaper = wallpaperFromJson(stored);
                full.flags2 |= 1 << 7;
            }
        } catch (Exception ignored) {}
    }


    // Viewer's personal theme/background for a group/channel dialog.
    // A member's choice is personal (original behaviour); an admin's
    // shared choice lives on the chats row. Personal wins on read so
    // reopening never clears what the user just applied.
    static void applyStoredPersonalTheme(TLRPC.ChatFull full, String key,
                                         boolean channel, Runnable done) {
        getSettings(settings -> {
            try {
                JSONObject themes = settings.optJSONObject("chat_themes");
                String emoticon = themes == null ? null
                        : themes.optString(key, null);
                if (emoticon != null && !emoticon.isEmpty()
                        && !"null".equals(emoticon)
                        && !emoticon.startsWith("gift:")) {
                    full.theme_emoticon = emoticon;
                    if (channel) full.flags |= 1 << 27;
                }
                JSONObject wallpapers =
                        settings.optJSONObject("chat_wallpapers");
                JSONObject stored = wallpapers == null ? null
                        : wallpapers.optJSONObject(key);
                if (stored != null && channel) {
                    full.wallpaper = wallpaperFromJson(
                            healWallpaperJson(stored, settings));
                    full.flags2 |= 1 << 7;
                }
            } catch (Exception ignored) {}
            done.run();
        });
    }

    // ---- QR share-theme backdrop palette (original QrShare screen) ----
    // The 80 collectible-gift backdrops the original sheet already
    // draws from its built-in table (Backdrops.java), now served with
    // stable ids (index + 1) so a chosen colour can actually be saved:
    // without getShareThemeBackdrops the palette never got ids and
    // QrShareServer held every non-default choice forever, unsaved.
    // Names/colours/order are byte-identical to that table, so the
    // sheet looks exactly as before, only now it persists.
    private static final int SHARE_BACKDROPS_HASH = 2026122105;
    private static final String[] SHARE_BACKDROP_NAMES = {
        "Rosewood", "Carmine", "Fire Engine", "Seal Brown",
        "Chestnut", "Coral Red", "Strawberry", "Chocolate",
        "Mystic Pearl", "Burnt Sienna", "Tomato", "Cappuccino",
        "Copper", "Carrot Juice", "Persimmon", "Desert Sand",
        "Orange", "Caramel", "Old Gold", "Mustard",
        "Satin Gold", "Amber", "Pure Gold", "Light Olive",
        "Khaki Green", "Lemongrass", "Malachite", "Camo Green",
        "Pistachio", "Shamrock Green", "Dark Green", "Ranger Green",
        "Hunter Green", "Mint Green", "Emerald", "Pine Green",
        "Gunship Green", "Pacific Green", "Tactical Pine", "Jade Green",
        "Aquamarine", "Pacific Cyan", "Deep Cyan", "Turquoise",
        "Moonstone", "Sky Blue", "Azure Blue", "Gunmetal",
        "Celtic Blue", "Sapphire", "Silver Blue", "Indigo Dye",
        "French Blue", "Navy Blue", "Cobalt Blue", "Marine Blue",
        "Midnight Blue", "Neon Blue", "Cyberpunk", "Electric Indigo",
        "Lavender", "Grape", "French Violet", "English Violet",
        "Purple", "Electric Purple", "Dark Lilac", "Fandango",
        "Mexican Pink", "Burgundy", "Raspberry", "Black",
        "Onyx Black", "Rifle Green", "Battleship Grey", "Feldgrau",
        "Steel Grey", "Roman Silver", "Platinum", "Ivory White"
    };
    private static final int[] SHARE_BACKDROP_CENTER = {
        0xFFB77A77, 0xFFE0574A, 0xFFF05F4F, 0xFF664D45, 0xFFBE6F54, 0xFFDA896B,
        0xFFDD8E6F, 0xFFA46E58, 0xFFD08B6D, 0xFFD66F3C, 0xFFE6793E, 0xFFB1907E,
        0xFFD08656, 0xFFDB9867, 0xFFE7A75A, 0xFFB39F82, 0xFFD19A3A, 0xFFD09932,
        0xFFB58D38, 0xFFD4980D, 0xFFBF9B47, 0xFFDAB345, 0xFFCCAB41, 0xFFC2AF64,
        0xFFADB070, 0xFFAEB85A, 0xFF95B457, 0xFF75944D, 0xFF97B07C, 0xFF8AB163,
        0xFF516341, 0xFF5F7849, 0xFF8FAE78, 0xFF7ECB82, 0xFF78C585, 0xFF6BA97C,
        0xFF558A65, 0xFF6FC793, 0xFF44826B, 0xFF55C49C, 0xFF60B195, 0xFF5ABEA6,
        0xFF31B5AA, 0xFF5EC0B8, 0xFF7EB1B4, 0xFF58B4C8, 0xFF5DB1CB, 0xFF4C5D63,
        0xFF45B8ED, 0xFF58A3C8, 0xFF80A4B8, 0xFF537991, 0xFF5C9BC4, 0xFF6C9EDD,
        0xFF6088CF, 0xFF4E689C, 0xFF5C6985, 0xFF7596F9, 0xFF858FF3, 0xFFA980F3,
        0xFFB789E4, 0xFF9D74C1, 0xFFC260E6, 0xFFB186BB, 0xFFAE6CAE, 0xFFCA70C6,
        0xFFB17DA5, 0xFFE28AB6, 0xFFE36692, 0xFFA35E66, 0xFFE07B85, 0xFF363738,
        0xFF464A4D, 0xFF64695C, 0xFF8C8C85, 0xFF899288, 0xFF97A2AC, 0xFFA3A8B5,
        0xFFB2AEA7, 0xFFBAB6B1
    };
    private static final int[] SHARE_BACKDROP_EDGE = {
        0xFF814C52, 0xFFA8383B, 0xFFC43949, 0xFF47362E, 0xFF994838, 0xFFC4654F,
        0xFFB75A60, 0xFF74443B, 0xFFB05770, 0xFFB54B2D, 0xFFD44E3F, 0xFF7C6356,
        0xFF9D6531, 0xFFC76F4F, 0xFFC5675F, 0xFF7E735B, 0xFFC06F47, 0xFFB77431,
        0xFF946925, 0xFFC47712, 0xFF8D7739, 0xFFB1802A, 0xFF987B32, 0xFF887E45,
        0xFF6B7D54, 0xFF559345, 0xFF3D9755, 0xFF547341, 0xFF5C814C, 0xFF559345,
        0xFF2B452F, 0xFF3C4F3B, 0xFF4B825B, 0xFF459E5A, 0xFF42A171, 0xFF3E7970,
        0xFF3D6657, 0xFF3B9C84, 0xFF2F6369, 0xFF3B9977, 0xFF46ABB4, 0xFF3D95BA,
        0xFF189599, 0xFF3D928E, 0xFF588390, 0xFF538BC2, 0xFF448BAB, 0xFF2F3B42,
        0xFF3886D9, 0xFF5379C2, 0xFF607C91, 0xFF416479, 0xFF37739A, 0xFF5C6EC9,
        0xFF5162B8, 0xFF3B4B7A, 0xFF354057, 0xFF6862E4, 0xFF865FD3, 0xFF5B62D8,
        0xFF8A5ABC, 0xFF794DA0, 0xFF914ED9, 0xFF875A91, 0xFF844784, 0xFF9662D4,
        0xFF8C577A, 0xFFA4588B, 0xFFC9497C, 0xFF6D414A, 0xFFB65980, 0xFF0E0F0F,
        0xFF282C2E, 0xFF4B5241, 0xFF6C6C66, 0xFF5E6B63, 0xFF63727C, 0xFF7C808A,
        0xFF88847E, 0xFFA19D97
    };
    private static final int[] SHARE_BACKDROP_PATTERN = {
        0xFF551C22, 0xFF4F0100, 0xFF690009, 0xFF0A0605, 0xFF601508, 0xFF891200,
        0xFFA90C0C, 0xFF3E0A02, 0xFF9B0526, 0xFF6B0902, 0xFF800B00, 0xFFEBD4C8,
        0xFF602901, 0xFF8E2100, 0xFFAD0E00, 0xFF504429, 0xFF9D3907, 0xFF7D3600,
        0xFF4F3302, 0xFF7A2500, 0xFF5D3B00, 0xFF7A3100, 0xFF703C00, 0xFF594C04,
        0xFF39501B, 0xFF466A07, 0xFF046B06, 0xFF163701, 0xFF28471B, 0xFF126B00,
        0xFF000501, 0xFF102209, 0xFF1C491F, 0xFF026B22, 0xFF006532, 0xFF0B4833,
        0xFF07261D, 0xFF006149, 0xFF002624, 0xFF044931, 0xFF035F67, 0xFF02648D,
        0xFF004F4F, 0xFF11534C, 0xFF164552, 0xFF07609B, 0xFF025074, 0xFF04080A,
        0xFF003E85, 0xFF0D45B6, 0xFF15374B, 0xFF031B29, 0xFF073B5C, 0xFF1239A2,
        0xFF13247C, 0xFF010821, 0xFF030A18, 0xFF2828BC, 0xFF4318A6, 0xFF3722AB,
        0xFF5B10AB, 0xFF3E0A6B, 0xFF4A018A, 0xFF54225F, 0xFF470C47, 0xFF620FB4,
        0xFF652852, 0xFF8E054E, 0xFF750230, 0xFF340307, 0xFF890638, 0xFF6C6868,
        0xFF000000, 0xFF0F120B, 0xFF2B2A20, 0xFF1C261F, 0xFF334552, 0xFF3F4550,
        0xFF3D382D, 0xFF665F52
    };
    private static final int[] SHARE_BACKDROP_TEXT = {
        0xFFEDCACD, 0xFFFFB7AD, 0xFFFFB7A6, 0xFFD4BCB5, 0xFFFEC6B9, 0xFFFFD9D2,
        0xFFFFD3D3, 0xFFE4B6AC, 0xFFFEDDE0, 0xFFFFCCB0, 0xFFFFCCBD, 0xFF4A3226,
        0xFFF4D8BE, 0xFFFFD7CA, 0xFFFFE4D7, 0xFFF2E5CD, 0xFFFFE1C3, 0xFFFFD9B3,
        0xFFFFDD8C, 0xFFFFDE9C, 0xFFFEE4A9, 0xFFFFEDC7, 0xFFFFE5AB, 0xFFF5EBBC,
        0xFFD3E6BB, 0xFFD8F2C2, 0xFFC2EFBE, 0xFFCFE8B9, 0xFFD9F2C9, 0xFFD5FBC8,
        0xFFBFD1A9, 0xFFB7C4B5, 0xFFD8F5DE, 0xFFBDFFCC, 0xFFB9F9D9, 0xFFD8F5E5,
        0xFFB5E0D4, 0xFFC6FFF0, 0xFFB7E6D3, 0xFFBEFEE7, 0xFFC7FDFE, 0xFFB6EFFF,
        0xFFD1FFFD, 0xFFBDF8F2, 0xFFDAF5FD, 0xFFCDE8FD, 0xFFB5ECFF, 0xFFB6C5CC,
        0xFFC2E7FF, 0xFFC1DEFF, 0xFFC9E4F4, 0xFFC2DCEE, 0xFFC1E3F9, 0xFFD3E1FF,
        0xFFC2D3F5, 0xFFBBCBF2, 0xFFBFCCE0, 0xFFCFDDFF, 0xFFE0D9FF, 0xFFD8D8FF,
        0xFFE8D1FF, 0xFFE0BDFE, 0xFFEBC7FF, 0xFFE6C7ED, 0xFFF3CBF3, 0xFFEBCEFF,
        0xFFF0C4E2, 0xFFFFC7EB, 0xFFFFD6E6, 0xFFE7BCC0, 0xFFFFD6E6, 0xFF8C8F91,
        0xFF9EA1A2, 0xFFC3C7BD, 0xFFCFCEC4, 0xFFDEE9E1, 0xFFDFE4E8, 0xFFDADFE2,
        0xFFE9E7E2, 0xFFF5F4F2
    };

    static TLRPC.TL_shareThemeBackdropOption shareBackdropOption(int index) {
        TLRPC.TL_shareThemeBackdropOption option =
                new TLRPC.TL_shareThemeBackdropOption();
        option.backdrop_id = index + 1;
        option.name = SHARE_BACKDROP_NAMES[index];
        option.center_color = SHARE_BACKDROP_CENTER[index];
        option.edge_color = SHARE_BACKDROP_EDGE[index];
        option.pattern_color = SHARE_BACKDROP_PATTERN[index];
        option.text_color = SHARE_BACKDROP_TEXT[index];
        return option;
    }

    /** The palette entry a catalog gift wears as a collectible. */
    static TLRPC.TL_shareThemeBackdropOption shareBackdropFor(String seed) {
        int index = Math.floorMod(seed == null ? 0 : seed.hashCode(),
                SHARE_BACKDROP_NAMES.length);
        return shareBackdropOption(index);
    }

    // ---------- QR share theme (original QrShare screen) ----------
    // Root cause of the blank/loading decoration sheet: none of
    // messages.getShareThemeBackdrops / setShareTheme / getShareTheme
    // had a handler, and full user/chat never carried share_theme.
    // Colours drew from the built-in table but could never be saved
    // (no palette ids), emoji/gift choices errored FLASH_UNSUPPORTED,
    // and a reopened QR always came back default. Storage is the
    // public profiles.share_theme / chats.share_theme jsonb (v33) so
    // anyone opening that QR sees its owner's theme, with the own
    // choice mirrored in user_settings as the pre-v33 fallback.

    private interface ShareThemeCallback {
        void onTheme(TLRPC.ShareTheme theme);
    }

    private interface ShareJsonCallback {
        void onJson(JSONObject json);
    }

    private static void shareThemeBackdrops(int hash, RequestDelegate cb) {
        if (hash == SHARE_BACKDROPS_HASH) {
            FlashBridge.ok(cb, new TLRPC.TL_shareThemeBackdropsNotModified());
            return;
        }
        TLRPC.TL_shareThemeBackdrops res = new TLRPC.TL_shareThemeBackdrops();
        res.hash = SHARE_BACKDROPS_HASH;
        for (int i = 0; i < SHARE_BACKDROP_NAMES.length; i++) {
            res.backdrops.add(shareBackdropOption(i));
        }
        FlashBridge.ok(cb, res);
    }

    /** Table + row a share theme belongs to; null when not editable. */
    private static String[] shareThemeTarget(TLRPC.InputPeer peer,
                                             boolean forWrite) {
        String me = FlashBridge.client().getUserId();
        if (peer instanceof TLRPC.TL_inputPeerSelf) {
            return me == null ? null : new String[]{"profiles", me};
        }
        if (peer instanceof TLRPC.TL_inputPeerUser) {
            long userId = ((TLRPC.TL_inputPeerUser) peer).user_id;
            if (me != null && userId == FlashBridge.longId(me)) {
                return new String[]{"profiles", me};
            }
            if (forWrite) return null;
            String uuid = FlashBridge.uuidForLong(userId);
            return uuid == null ? null : new String[]{"profiles", uuid};
        }
        long chatId = peer instanceof TLRPC.TL_inputPeerChat
                ? ((TLRPC.TL_inputPeerChat) peer).chat_id
                : peer instanceof TLRPC.TL_inputPeerChannel
                ? ((TLRPC.TL_inputPeerChannel) peer).channel_id : 0;
        if (chatId == 0) return null;
        String uuid = FlashBridge.uuidForLong(chatId);
        return uuid == null ? null : new String[]{"chats", uuid};
    }

    private static void setShareTheme(TLRPC.TL_messages_setShareTheme req,
                                      RequestDelegate cb) {
        String[] target = shareThemeTarget(req.peer, true);
        if (target == null) {
            FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            return;
        }
        shareThemeToJson(req.theme, json -> {
            if (json == null) {
                // e.g. a gift that is not an owned collectible
                FlashBridge.err(cb, 400, "COLLECTIBLE_INVALID");
                return;
            }
            // Mirror the own choice in settings first: pre-v33 (no
            // share_theme column yet) this is the durable copy the
            // own QR reopens with, instead of an error toast.
            mutateSettings(settings -> {
                try {
                    JSONObject themes = settings.optJSONObject("share_themes");
                    if (themes == null) themes = new JSONObject();
                    themes.put(target[0] + ":" + target[1], json);
                    settings.put("share_themes", themes);
                } catch (Exception ignored) {}
            }, () -> {
                try {
                    JSONObject patch = new JSONObject().put("share_theme",
                            "default".equals(json.optString("type"))
                                    ? JSONObject.NULL : json);
                    FlashBridge.client().update(target[0],
                            "id=eq." + target[1], patch,
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override
                                public void onSuccess(JSONArray rows) {
                                    FlashBridge.ok(cb,
                                            new TLRPC.TL_boolTrue());
                                }

                                @Override
                                public void onError(int code, String msg) {
                                    // Pre-v33 column, or a chat admin
                                    // who is not the chat owner (chats
                                    // RLS): the settings mirror above
                                    // keeps this account's QR correct;
                                    // others see it once v33/owner.
                                    FlashBridge.ok(cb,
                                            new TLRPC.TL_boolTrue());
                                }
                            });
                } catch (Exception e) {
                    FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                }
            }, cb);
        });
    }

    private static void getShareTheme(TLRPC.InputPeer peer,
                                      RequestDelegate cb) {
        String[] target = shareThemeTarget(peer, false);
        if (target == null) {
            FlashBridge.ok(cb, new TLRPC.TL_shareThemeDefault());
            return;
        }
        readShareThemeJson(target[0], target[1],
                json -> shareThemeFromJson(json,
                        theme -> FlashBridge.ok(cb, theme)));
    }

    /** Stored share-theme JSON, settings mirror as fallback. */
    private static void readShareThemeJson(String table, String id,
                                           ShareJsonCallback callback) {
        FlashBridge.client().select(table,
                "id=eq." + id + "&select=share_theme",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override
                    public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        JSONObject json = row == null ? null
                                : row.optJSONObject("share_theme");
                        if (json != null) {
                            callback.onJson(json);
                        } else {
                            settingsShareTheme(table, id, callback);
                        }
                    }

                    @Override
                    public void onError(int code, String msg) {
                        // Pre-v33: no column yet.
                        settingsShareTheme(table, id, callback);
                    }
                });
    }

    private static void settingsShareTheme(String table, String id,
                                           ShareJsonCallback callback) {
        getSettings(settings -> {
            JSONObject themes = settings.optJSONObject("share_themes");
            callback.onJson(themes == null ? null
                    : themes.optJSONObject(table + ":" + id));
        });
    }

    /** TL theme -> stored JSON; null JSON = not a valid theme here. */
    private static void shareThemeToJson(TLRPC.ShareTheme theme,
                                         ShareJsonCallback callback) {
        try {
            if (theme == null
                    || theme instanceof TLRPC.TL_shareThemeDefault) {
                callback.onJson(new JSONObject().put("type", "default"));
                return;
            }
            if (theme instanceof TLRPC.TL_shareThemeEmojiBackdrop) {
                TLRPC.TL_shareThemeEmojiBackdrop t =
                        (TLRPC.TL_shareThemeEmojiBackdrop) theme;
                JSONObject json = new JSONObject().put("type", "emoji");
                if ((t.flags & 1) != 0) {
                    if (t.backdrop_id < 1
                            || t.backdrop_id > SHARE_BACKDROP_NAMES.length) {
                        callback.onJson(null);
                        return;
                    }
                    json.put("backdrop_id", t.backdrop_id);
                }
                JSONArray emojis = new JSONArray();
                if ((t.flags & 2) != 0 && t.emojis != null) {
                    for (TLRPC.Reaction reaction : t.emojis) {
                        if (emojis.length() >= 6) break;
                        if (reaction instanceof TLRPC.TL_reactionCustomEmoji) {
                            long doc = ((TLRPC.TL_reactionCustomEmoji)
                                    reaction).document_id;
                            if (doc != 0) {
                                emojis.put(new JSONObject()
                                        .put("document_id", doc));
                            }
                        } else if (reaction instanceof TLRPC.TL_reactionEmoji) {
                            String emoticon = ((TLRPC.TL_reactionEmoji)
                                    reaction).emoticon;
                            if (emoticon != null && !emoticon.isEmpty()) {
                                emojis.put(new JSONObject()
                                        .put("emoticon", emoticon));
                            }
                        }
                    }
                }
                if (emojis.length() > 0) json.put("emojis", emojis);
                callback.onJson(json);
                return;
            }
            if (theme instanceof TLRPC.TL_inputShareThemeGift) {
                TL_stars.InputSavedStarGift input =
                        ((TLRPC.TL_inputShareThemeGift) theme).stargift;
                resolveShareGift(input, (slug, serial) -> {
                    if (slug == null) {
                        callback.onJson(null);
                        return;
                    }
                    try {
                        callback.onJson(new JSONObject()
                                .put("type", "gift")
                                .put("slug", slug)
                                .put("serial", serial));
                    } catch (Exception e) {
                        callback.onJson(null);
                    }
                });
                return;
            }
            callback.onJson(null);
        } catch (Exception e) {
            callback.onJson(null);
        }
    }

    private interface ShareGiftCallback {
        void onGift(String catalogSlug, int serial);
    }

    /**
     * A gift theme input -> (catalog slug, serial), verified against
     * gift_ownership: only an owned, upgraded (serial-numbered)
     * collectible can style a QR, exactly as the original sheet
     * offers. Plain owned gifts stay plain (Browse -> buy -> upgrade).
     */
    private static void resolveShareGift(TL_stars.InputSavedStarGift input,
                                         ShareGiftCallback callback) {
        String me = FlashBridge.client().getUserId();
        if (input instanceof TL_stars.TL_inputSavedStarGiftSlug) {
            String slug = ((TL_stars.TL_inputSavedStarGiftSlug) input).slug;
            int dash = slug == null ? -1 : slug.lastIndexOf('-');
            if (dash <= 0 || dash == slug.length() - 1) {
                callback.onGift(null, 0);
                return;
            }
            String catalogSlug = slug.substring(0, dash);
            int serial;
            try {
                serial = Integer.parseInt(slug.substring(dash + 1));
            } catch (NumberFormatException e) {
                callback.onGift(null, 0);
                return;
            }
            FlashBridge.client().select("gift_ownership",
                    "owner_id=eq." + me + "&status=eq.owned"
                            + "&serial_number=eq." + serial
                            + "&gifts_catalog.slug=eq." + encode(catalogSlug)
                            + "&select=id,gifts_catalog!inner(slug)",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override
                        public void onSuccess(JSONArray rows) {
                            callback.onGift(rows.length() > 0
                                    ? catalogSlug : null, serial);
                        }

                        @Override
                        public void onError(int code, String msg) {
                            callback.onGift(null, 0);
                        }
                    });
            return;
        }
        if (input instanceof TL_stars.TL_inputSavedStarGiftChat) {
            long savedId = ((TL_stars.TL_inputSavedStarGiftChat) input)
                    .saved_id;
            String uuid = FlashBridge.uuidForLong(savedId);
            if (uuid == null) {
                callback.onGift(null, 0);
                return;
            }
            FlashBridge.client().select("gift_ownership",
                    "id=eq." + uuid + "&status=eq.owned"
                            + "&serial_number=not.is.null"
                            + "&select=serial_number,gifts_catalog(slug)",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override
                        public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            JSONObject catalog = row == null ? null
                                    : row.optJSONObject("gifts_catalog");
                            callback.onGift(catalog == null ? null
                                            : catalog.optString("slug", null),
                                    row == null ? 0
                                            : row.optInt("serial_number", 0));
                        }

                        @Override
                        public void onError(int code, String msg) {
                            callback.onGift(null, 0);
                        }
                    });
            return;
        }
        callback.onGift(null, 0);
    }

    /** Stored JSON -> TL theme; anything stale becomes the default. */
    private static void shareThemeFromJson(JSONObject json,
                                           ShareThemeCallback callback) {
        String type = json == null ? "" : json.optString("type", "");
        if ("emoji".equals(type)) {
            TLRPC.TL_shareThemeEmojiBackdrop theme =
                    new TLRPC.TL_shareThemeEmojiBackdrop();
            int backdropId = json.optInt("backdrop_id", 0);
            if (backdropId >= 1
                    && backdropId <= SHARE_BACKDROP_NAMES.length) {
                theme.flags |= 1;
                theme.backdrop_id = backdropId;
            }
            JSONArray emojis = json.optJSONArray("emojis");
            if (emojis != null) {
                for (int i = 0; i < emojis.length() && i < 6; i++) {
                    JSONObject emoji = emojis.optJSONObject(i);
                    if (emoji == null) continue;
                    long doc = emoji.optLong("document_id", 0);
                    String emoticon = emoji.optString("emoticon", "");
                    if (doc != 0) {
                        TLRPC.TL_reactionCustomEmoji reaction =
                                new TLRPC.TL_reactionCustomEmoji();
                        reaction.document_id = doc;
                        theme.emojis.add(reaction);
                    } else if (!emoticon.isEmpty()) {
                        TLRPC.TL_reactionEmoji reaction =
                                new TLRPC.TL_reactionEmoji();
                        reaction.emoticon = emoticon;
                        theme.emojis.add(reaction);
                    }
                }
            }
            if (!theme.emojis.isEmpty()) theme.flags |= 2;
            callback.onTheme(theme.flags == 0
                    ? new TLRPC.TL_shareThemeDefault() : theme);
            return;
        }
        if ("gift".equals(type)) {
            String slug = json.optString("slug", "");
            int serial = json.optInt("serial", 0);
            if (slug.isEmpty() || serial <= 0) {
                callback.onTheme(new TLRPC.TL_shareThemeDefault());
                return;
            }
            FlashBridge.client().select("gift_ownership",
                    "serial_number=eq." + serial + "&status=eq.owned"
                            + "&gifts_catalog.slug=eq." + encode(slug)
                            + "&select=*,gifts_catalog!inner(*)",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override
                        public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            JSONObject catalog = row == null ? null
                                    : row.optJSONObject("gifts_catalog");
                            if (row == null || catalog == null) {
                                callback.onTheme(
                                        new TLRPC.TL_shareThemeDefault());
                                return;
                            }
                            TLRPC.TL_shareThemeGift theme =
                                    new TLRPC.TL_shareThemeGift();
                            theme.stargift = FlashEconomy.toUniqueGift(
                                    row, catalog);
                            callback.onTheme(theme);
                        }

                        @Override
                        public void onError(int code, String msg) {
                            callback.onTheme(
                                    new TLRPC.TL_shareThemeDefault());
                        }
                    });
            return;
        }
        callback.onTheme(new TLRPC.TL_shareThemeDefault());
    }

    /**
     * Surface the stored QR theme on a full user (the original QR
     * screen reads share_theme from there). Always runs done.
     */
    static void applyStoredUserShareTheme(TLRPC.TL_userFull full,
                                          String userId, Runnable done) {
        if (userId == null) {
            done.run();
            return;
        }
        readShareThemeJson("profiles", userId,
                json -> shareThemeFromJson(json, theme -> {
                    // TL_userFull flags2.27 is auto-set from
                    // share_theme != null in serialize.
                    full.share_theme = theme;
                    done.run();
                }));
    }

    /**
     * Surface the stored QR theme on a full chat. The chats row is
     * read with select=* upstream, so share_theme is already in the
     * JSON post-v33 and simply absent before it. Always runs done.
     * (TL_chatFull has no share_theme on the wire; public chats are
     * TL_channelFull, whose flags2.25 is auto-set in serialize.)
     */
    static void applyStoredChatShareTheme(TLRPC.ChatFull full,
                                          JSONObject chat, Runnable done) {
        JSONObject json = chat == null ? null
                : chat.optJSONObject("share_theme");
        if (json == null && chat != null) {
            settingsShareTheme("chats", chat.optString("id", ""),
                    stored -> shareThemeFromJson(stored, theme -> {
                        full.share_theme = theme;
                        done.run();
                    }));
            return;
        }
        shareThemeFromJson(json, theme -> {
            full.share_theme = theme;
            done.run();
        });
    }

    // ---------- settings persistence (user_settings.settings) ----------

    private interface SettingsMutator { void mutate(JSONObject settings); }
    private interface ThemeCallback { void onTheme(TLRPC.TL_theme theme); }
    private interface IdsCallback { void onIds(ArrayList<Long> ids); }
    private interface ItemsCallback { void onItems(JSONArray items); }

    private static void getSettings(FlashExtra.JsonCallback callback) {
        FlashExtra.getSettings("settings", callback);
    }

    // Read-modify-write the whole settings JSON so theme choices never
    // wipe auto-download/account-TTL keys sharing the same section.
    private static void mutateSettings(SettingsMutator mutator, Runnable done,
                                       RequestDelegate cb) {
        getSettings(settings -> {
            mutator.mutate(settings);
            FlashExtra.saveSettings("settings", settings, done, cb);
        });
    }

    private static String peerKey(TLRPC.InputPeer peer) {
        if (peer instanceof TLRPC.TL_inputPeerSelf) return "self";
        if (peer instanceof TLRPC.TL_inputPeerUser) {
            return "user_" + ((TLRPC.TL_inputPeerUser) peer).user_id;
        }
        if (peer instanceof TLRPC.TL_inputPeerChat) {
            return "chat_" + ((TLRPC.TL_inputPeerChat) peer).chat_id;
        }
        if (peer instanceof TLRPC.TL_inputPeerChannel) {
            return "channel_" + ((TLRPC.TL_inputPeerChannel) peer).channel_id;
        }
        return "self";
    }

    private static TLRPC.Peer peerOf(TLRPC.InputPeer input) {
        if (input instanceof TLRPC.TL_inputPeerChat) {
            TLRPC.TL_peerChat peer = new TLRPC.TL_peerChat();
            peer.chat_id = ((TLRPC.TL_inputPeerChat) input).chat_id;
            return peer;
        }
        if (input instanceof TLRPC.TL_inputPeerChannel) {
            TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
            peer.channel_id = ((TLRPC.TL_inputPeerChannel) input).channel_id;
            return peer;
        }
        TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
        peer.user_id = input instanceof TLRPC.TL_inputPeerUser
                ? ((TLRPC.TL_inputPeerUser) input).user_id
                : FlashBridge.longId(FlashBridge.client().getUserId());
        return peer;
    }

    private static void setChatTheme(TLRPC.InputPeer peer, String emoticon,
                                     RequestDelegate cb) {
        // Local apply already happened in the original controller;
        // persist for this account and, when the v28 column exists, on
        // the chat row so the other side / another device sees it.
        mutateSettings(settings -> {
            try {
                JSONObject themes = settings.optJSONObject("chat_themes");
                if (themes == null) themes = new JSONObject();
                if (emoticon == null || emoticon.isEmpty()
                        || "❌".equals(emoticon)) {
                    themes.remove(peerKey(peer));
                } else {
                    themes.put(peerKey(peer), emoticon);
                }
                settings.put("chat_themes", themes);
            } catch (Exception ignored) {}
        }, () -> {
            FlashBridge.resolveChat(peer, new FlashBridge.ChatResolver() {
                @Override public void onChat(String chatUuid, TLRPC.Peer resolved) {
                    try {
                        JSONObject patch = new JSONObject().put("chat_theme_emoticon",
                                emoticon == null || emoticon.isEmpty()
                                        || "❌".equals(emoticon)
                                        ? JSONObject.NULL : emoticon);
                        if (emoticon != null
                                && emoticon.startsWith("gift:")) {
                            FlashBridge.ok(cb, new TLRPC.TL_updates());
                            return;
                        }
                        // Shared theme: admin change_info checked by
                        // the v38 RPC. A member's refusal is not an
                        // error - their personal copy above is the
                        // applied theme for them.
                        FlashBridge.client().rpc("flash_chat_settings",
                                new JSONObject().put("p_chat", chatUuid)
                                        .put("p_patch", patch),
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray rows) {
                                        FlashBridge.ok(cb, new TLRPC.TL_updates());
                                        FlashBridge.loadDialogs(null);
                                    }
                                    @Override public void onError(int code, String msg) {
                                        FlashBridge.ok(cb, new TLRPC.TL_updates());
                                    }
                                });
                    } catch (Exception e) {
                        FlashBridge.ok(cb, new TLRPC.TL_updates());
                    }
                }
                @Override public void onError() {
                    FlashBridge.ok(cb, new TLRPC.TL_updates());
                }
            });
        }, cb);
    }


    private static TLRPC.WallPaper wallpaperFromInput(
            TLRPC.InputWallPaper input, TLRPC.WallPaperSettings settings) {
        long id = 0;
        String slug = "";
        if (input instanceof TLRPC.TL_inputWallPaper) {
            id = ((TLRPC.TL_inputWallPaper) input).id;
        } else if (input instanceof TLRPC.TL_inputWallPaperNoFile) {
            id = ((TLRPC.TL_inputWallPaperNoFile) input).id;
        } else if (input instanceof TLRPC.TL_inputWallPaperSlug) {
            slug = ((TLRPC.TL_inputWallPaperSlug) input).slug;
            id = FlashFiles.stableId("flash-wallpaper/" + slug);
        }
        if (id == 0) return null;
        TLRPC.TL_wallPaperNoFile wallpaper = new TLRPC.TL_wallPaperNoFile();
        wallpaper.id = id;
        wallpaper.access_hash = id;
        wallpaper.slug = slug;
        wallpaper.settings = settings != null ? settings
                : wallpaperSettings(new int[]{0xDBDDBB, 0x6BA587}, 45, null);
        wallpaper.flags |= 1 << 2;
        return wallpaper;
    }

    private static void setChatWallPaper(TLRPC.TL_messages_setChatWallPaper req,
                                         RequestDelegate cb) {
        final TLRPC.WallPaper[] resolved = new TLRPC.WallPaper[1];
        final JSONObject[] jsonHolder = new JSONObject[1];
        mutateSettings(settings -> {
            try {
                TLRPC.WallPaper wallpaper = req.revert ? null
                        : resolveWallpaper(req.wallpaper, settings, req.settings);
                resolved[0] = wallpaper;
                JSONObject json = wallpaper == null ? null
                        : wallpaperToJson(wallpaper, req.settings);
                jsonHolder[0] = json;
                JSONObject wallpapers = settings.optJSONObject("chat_wallpapers");
                if (wallpapers == null) wallpapers = new JSONObject();
                if (json == null) wallpapers.remove(peerKey(req.peer));
                else wallpapers.put(peerKey(req.peer), json);
                settings.put("chat_wallpapers", wallpapers);
            } catch (Exception ignored) {}
        }, () -> {
            final TLRPC.WallPaper wallpaperFinal = resolved[0];
            final JSONObject json = jsonHolder[0];
            TLRPC.TL_updates updates = new TLRPC.TL_updates();
            TL_update.TL_updatePeerWallpaper update =
                    new TL_update.TL_updatePeerWallpaper();
            update.peer = peerOf(req.peer);
            if (wallpaperFinal != null) {
                update.wallpaper = wallpaperFinal;
                update.flags |= 1;
                update.wallpaper_overridden = req.for_both;
            }
            updates.updates.add(update);
            FlashBridge.resolveChat(req.peer, new FlashBridge.ChatResolver() {
                @Override public void onChat(String chatUuid, TLRPC.Peer resolved) {
                    try {
                        JSONObject patch = new JSONObject().put("wallpaper",
                                json == null ? JSONObject.NULL : json);
                        FlashBridge.client().rpc("flash_chat_settings",
                                new JSONObject().put("p_chat", chatUuid)
                                        .put("p_patch", patch),
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray rows) {
                                        FlashBridge.ok(cb, updates);
                                        FlashBridge.loadDialogs(null);
                                    }
                                    @Override public void onError(int code, String msg) {
                                        // Member: personal background
                                        // above still applies for them.
                                        FlashBridge.ok(cb, updates);
                                    }
                                });
                    } catch (Exception e) {
                        FlashBridge.ok(cb, updates);
                    }
                }
                @Override public void onError() { FlashBridge.ok(cb, updates); }
            });
        }, cb);
    }

    // ---------- colors / emoji status writes ----------


    private static void chatUpdates(String chatId, RequestDelegate cb) {
        ArrayList<String> ids = new ArrayList<>();
        if (chatId != null) ids.add(chatId);
        FlashBridge.loadChats(ids, chats -> {
            TLRPC.TL_updates res = new TLRPC.TL_updates();
            res.chats.addAll(chats);
            FlashBridge.ok(cb, res);
            FlashBridge.loadDialogs(null);
        });
    }

    // One write path for profile/chat color+icon+status fields. Chats go
    // through the guarded v38 RPC (admin change_info checked server-side,
    // refusal is a real error); profiles update directly but an empty
    // representation is a refusal, never a fake success.
    private static void writeRow(String table, String id, JSONObject patch,
                                 Runnable done, RequestDelegate cb) {
        // Clearing profile color/icon sends an updateColor with no
        // flags: the patch is empty and the server rightly refuses
        // '{}' (CHAT_ID_INVALID), which writeRow used to relabel as a
        // fake CHAT_ADMIN_REQUIRED for the channel owner. An empty
        // patch is a no-op success, never a permission error.
        if (patch == null || patch.length() == 0) {
            done.run();
            return;
        }
        try {
            if ("chats".equals(table)) {
                FlashBridge.client().rpc("flash_chat_settings",
                        new JSONObject().put("p_chat", id)
                                .put("p_patch", patch),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                if (rows.length() == 0) {
                                    FlashBridge.err(cb, 403,
                                            "CHAT_ADMIN_REQUIRED");
                                } else {
                                    done.run();
                                }
                            }
                            @Override public void onError(int code, String msg) {
                                // Only a real server refusal is a
                                // permission error; network/timeout
                                // failures must not accuse the owner
                                // of lacking admin rights.
                                if (msg != null && msg.contains(
                                        "CHAT_ADMIN_REQUIRED")) {
                                    FlashBridge.err(cb, 403,
                                            "CHAT_ADMIN_REQUIRED");
                                } else if (msg != null && msg.contains(
                                        "CHAT_ID_INVALID")) {
                                    FlashBridge.err(cb, 400,
                                            "PEER_ID_INVALID");
                                } else {
                                    FlashBridge.err(cb, 500,
                                            "FLASH_ERROR");
                                }
                            }
                        });
                return;
            }
            FlashBridge.client().update(table, "id=eq." + id, patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            if (rows.length() == 0) {
                                FlashBridge.err(cb, 403, "PEER_ID_INVALID");
                                return;
                            }
                            if ("profiles".equals(table)
                                    && rows.optJSONObject(0) != null) {
                                FlashBridge.setSelfProfile(rows.optJSONObject(0));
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

    private static void updatePeerColor(String table, String id, boolean forProfile,
            TLRPC.PeerColor color, Runnable done, RequestDelegate cb) {
        if (id == null) {
            FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            return;
        }
        String styleKey = forProfile ? "profile" : "name";
        // Apply Style from My Gifts sends TL_inputPeerColorCollectible,
        // not TL_peerColor: the old handler dropped it and the style
        // never persisted (reopen showed the plain color again).
        if (color instanceof TLRPC.TL_inputPeerColorCollectible) {
            long collectibleId =
                    ((TLRPC.TL_inputPeerColorCollectible) color).collectible_id;
            lookupCollectibleStyle(collectibleId, style -> {
                if (style == null) {
                    FlashBridge.err(cb, 400, "COLLECTIBLE_INVALID");
                    return;
                }
                mergeCollectibleStyle(table, id, styleKey, style, done, cb);
            });
            return;
        }
        int colorIndex = -1;
        long backgroundEmoji = 0;
        boolean hasColor = false;
        boolean hasBackground = false;
        if (color instanceof TLRPC.TL_peerColor) {
            hasColor = (color.flags & 1) != 0;
            colorIndex = color.color;
            hasBackground = (color.flags & 2) != 0;
            backgroundEmoji = color.background_emoji_id;
        }
        try {
            JSONObject patch = new JSONObject();
            // Absent flag = clear that field (original appearance
            // screen clearing profile color/icon), not "leave as is":
            // leaving it made clear silently keep the old color.
            patch.put(forProfile ? "profile_color_index" : "color_index",
                    hasColor && colorIndex >= 0 ? colorIndex
                            : JSONObject.NULL);
            JSONObject withBackground = new JSONObject(patch.toString());
            if (!hasBackground) {
                withBackground.put(forProfile
                                ? "profile_background_emoji_id"
                                : "background_emoji_id",
                        JSONObject.NULL);
            }
            if (hasBackground) {
                withBackground.put(forProfile
                                ? "profile_background_emoji_id"
                                : "background_emoji_id",
                        backgroundEmoji == 0 ? JSONObject.NULL
                                : String.valueOf(backgroundEmoji));
            }
            // A plain color/icon choice replaces any applied collectible
            // style for that page; mergeCollectibleStyle with a null
            // style clears just that key.
            mergeCollectibleStyle(table, id, styleKey, null, () ->
                    writeRow(table, id, withBackground, done, cb), cb);
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    interface StyleCallback { void onStyle(JSONObject style); }

    /** Owned collectible -> the style JSON stored on profiles/chats. */
    private static void lookupCollectibleStyle(long collectibleId,
                                               StyleCallback callback) {
        String uuid = FlashBridge.uuidForLong(collectibleId);
        if (uuid == null) { callback.onStyle(null); return; }
        FlashBridge.client().select("gift_ownership",
                "id=eq." + uuid + "&status=eq.owned"
                        + "&select=*,gifts_catalog(*)",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        JSONObject catalog = row == null ? null
                                : row.optJSONObject("gifts_catalog");
                        if (row == null || catalog == null
                                || row.isNull("serial_number")) {
                            callback.onStyle(null);
                            return;
                        }
                        try {
                            TLRPC.TL_shareThemeBackdropOption backdrop =
                                    shareBackdropFor(
                                            catalog.optString("slug", ""));
                            long documentId = giftDocumentId(catalog);
                            JSONArray colors = new JSONArray()
                                    .put(backdrop.center_color)
                                    .put(backdrop.edge_color)
                                    .put(backdrop.pattern_color);
                            JSONObject style = new JSONObject()
                                    .put("collectible_id", collectibleId)
                                    .put("gift_emoji_id", documentId)
                                    .put("document_id", documentId)
                                    .put("pattern_document_id", documentId)
                                    .put("colors", colors)
                                    .put("dark_colors", colors)
                                    .put("accent_color", backdrop.center_color)
                                    .put("dark_accent_color", backdrop.edge_color)
                                    .put("background_emoji_id", documentId)
                                    .put("center_color", backdrop.center_color)
                                    .put("edge_color", backdrop.edge_color)
                                    .put("pattern_color", backdrop.pattern_color)
                                    .put("text_color", backdrop.text_color)
                                    .put("title", catalog.optString("name", ""))
                                    .put("slug", catalog.optString("slug", "")
                                            + "-" + row.optInt("serial_number", 0));
                            callback.onStyle(style);
                        } catch (Exception e) {
                            callback.onStyle(null);
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onStyle(null);
                    }
                });
    }

    private static long giftDocumentId(JSONObject catalog) {
        String url = catalog.optString("animation_url", "");
        if (url.isEmpty() || "null".equals(url)) {
            url = catalog.optString("media_url", "");
        }
        String marker = "/storage/v1/object/public/";
        int at = url.indexOf(marker);
        if (at < 0) return 0;
        String rest = url.substring(at + marker.length());
        int slash = rest.indexOf('/');
        if (slash <= 0) return 0;
        String bucket = rest.substring(0, slash);
        String path = rest.substring(slash + 1);
        String name = path.substring(path.lastIndexOf('/') + 1);
        JSONObject media = FlashFiles.mediaJson(bucket, path,
                FlashFiles.mime(name, "application/x-tgsticker"),
                512, 512, 0, catalog.optLong("animation_size", 0), name,
                "sticker");
        TLRPC.TL_document document = FlashFiles.document(media);
        return document == null ? 0 : document.id;
    }

    /** Set (style != null) or clear one key of collectible_style. */
    private static void mergeCollectibleStyle(String table, String id,
            String styleKey, JSONObject style, Runnable done,
            RequestDelegate cb) {
        FlashBridge.client().select(table,
                "id=eq." + id + "&select=collectible_style",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        JSONObject all = row == null ? null
                                : row.optJSONObject("collectible_style");
                        if (all == null) all = new JSONObject();
                        try {
                            if (style == null) all.remove(styleKey);
                            else all.put(styleKey, style);
                            JSONObject patch = new JSONObject()
                                    .put("collectible_style",
                                            all.length() == 0
                                                    ? JSONObject.NULL : all);
                            writeRow(table, id, patch, done, cb);
                        } catch (Exception e) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        if (style == null) done.run();
                        else FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void updateEmojiStatus(String table, String id,
            TLRPC.EmojiStatus status, Runnable done, RequestDelegate cb) {
        if (id == null) {
            FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            return;
        }
        // Apply Style (profile page) sends TL_inputEmojiStatusCollectible;
        // the old handler read document_id off the wrong class, got 0
        // and cleared the status instead of applying the gift style.
        // profile-emoji: long-tap timer. until is written with every
        // status change (0 = no timer / cleared) and honoured on
        // read in FlashBridge.emojiStatusOf.
        final int until = status == null ? 0 : status.until;
        if (status instanceof TLRPC.TL_inputEmojiStatusCollectible) {
            long collectibleId =
                    ((TLRPC.TL_inputEmojiStatusCollectible) status).collectible_id;
            lookupCollectibleStyle(collectibleId, style -> {
                if (style == null) {
                    FlashBridge.err(cb, 400, "COLLECTIBLE_INVALID");
                    return;
                }
                mergeCollectibleStyle(table, id, "emoji_status", style, () -> {
                    try {
                        JSONObject patch = new JSONObject()
                                .put("emoji_status_document_id",
                                        String.valueOf(style.optLong(
                                                "document_id", 0)))
                                .put("emoji_status_until",
                                        until > 0 ? until : JSONObject.NULL);
                        writeRow(table, id, patch, () -> {
                            // Wear: the worn gift must float around
                            // the profile photo (pinned first on the
                            // server), not only set emoji status.
                            if ("profiles".equals(table)) {
                                String own = FlashBridge
                                        .uuidForLong(collectibleId);
                                if (own != null) {
                                    try {
                                        FlashBridge.client().rpc(
                                                "flash_wear_gift",
                                                new JSONObject().put(
                                                        "p_ownership",
                                                        own),
                                                new FlashSupabaseClient
                                                        .Callback<JSONArray>() {
                                                    @Override public void
                                                            onSuccess(
                                                            JSONArray r) {
                                                        FlashBridge
                                                                .loadDialogs(
                                                                        null);
                                                    }
                                                    @Override public void
                                                            onError(int c,
                                                                    String m) {
                                                    }
                                                });
                                    } catch (Exception ignored) {}
                                }
                            }
                            done.run();
                        }, cb);
                    } catch (Exception e) {
                        done.run();
                    }
                }, cb);
            });
            return;
        }
        long documentId = 0;
        if (status instanceof TLRPC.TL_emojiStatus) {
            documentId = ((TLRPC.TL_emojiStatus) status).document_id;
        } else if (status instanceof TLRPC.TL_emojiStatusCollectible) {
            documentId = ((TLRPC.TL_emojiStatusCollectible) status).document_id;
        }
        final long chosen = documentId;
        mergeCollectibleStyle(table, id, "emoji_status", null, () -> {
        try {
            JSONObject patch = new JSONObject().put("emoji_status_document_id",
                    chosen == 0 ? JSONObject.NULL : String.valueOf(chosen))
                    .put("emoji_status_until",
                            chosen != 0 && until > 0 ? until : JSONObject.NULL);
            writeRow(table, id, patch, () -> {
                if (chosen == 0 && "profiles".equals(table)) {
                    // Take Off: unpin the worn gift immediately.
                    try {
                        FlashBridge.client().rpc("flash_unwear_gift",
                                new JSONObject(),
                                new FlashSupabaseClient
                                        .Callback<JSONArray>() {
                                    @Override public void onSuccess(
                                            JSONArray r) {
                                        FlashBridge.loadDialogs(null);
                                    }
                                    @Override public void onError(
                                            int c, String m) {}
                                });
                    } catch (Exception ignored) {}
                }
                if (chosen == 0 || !"profiles".equals(table)) {
                    done.run();
                    return;
                }
                mutateSettings(settings -> {
                    try {
                        JSONArray recent = settings
                                .optJSONArray("recent_emoji_statuses");
                        JSONArray next = new JSONArray();
                        next.put(chosen);
                        if (recent != null) {
                            for (int i = 0; i < recent.length()
                                    && next.length() < 50; i++) {
                                long value = recent.optLong(i, 0);
                                if (value != 0 && value != chosen) {
                                    next.put(value);
                                }
                            }
                        }
                        settings.put("recent_emoji_statuses", next);
                    } catch (Exception ignored) {}
                }, done, cb);
            }, cb);
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
        }, cb);
    }

    private static TLRPC.TL_emojiStatus emojiStatus(long documentId) {
        TLRPC.TL_emojiStatus status = new TLRPC.TL_emojiStatus();
        status.document_id = documentId;
        return status;
    }

    private static ArrayList<Long> statusIds(TL_account.TL_emojiStatuses statuses) {
        ArrayList<Long> ids = new ArrayList<>();
        for (TLRPC.EmojiStatus status : statuses.statuses) {
            if (status instanceof TLRPC.TL_emojiStatus) {
                ids.add(((TLRPC.TL_emojiStatus) status).document_id);
            }
        }
        return ids;
    }

    private static long idsHash(ArrayList<Long> ids) {
        long hash = 1469598103934665603L;
        for (Long id : ids) {
            hash ^= id;
            hash *= 1099511628211L;
        }
        hash &= (1L << 53) - 1;
        return ids.isEmpty() ? 0 : (hash == 0 ? 1 : hash);
    }

    // ---------- custom app themes / wallpapers ----------

    private static String themeSlug(TLRPC.InputTheme input) {
        if (input instanceof TLRPC.TL_inputThemeSlug) {
            return ((TLRPC.TL_inputThemeSlug) input).slug;
        }
        if (input instanceof TLRPC.TL_inputTheme) {
            long id = ((TLRPC.TL_inputTheme) input).id;
            for (TLRPC.TL_theme theme : chatThemes(false)) {
                if (theme.id == id) return theme.slug;
            }
            return "flash_theme_" + id;
        }
        return null;
    }

    private static void findTheme(TLRPC.InputTheme input, ThemeCallback callback) {
        String slug = themeSlug(input);
        for (TLRPC.TL_theme theme : chatThemes(false)) {
            if (theme.slug.equals(slug)) {
                callback.onTheme(theme);
                return;
            }
        }
        getSettings(settings -> {
            JSONArray saved = settings.optJSONArray("app_themes");
            if (saved != null) {
                for (int i = 0; i < saved.length(); i++) {
                    JSONObject row = saved.optJSONObject(i);
                    if (row != null && row.optString("slug").equals(slug)) {
                        callback.onTheme(themeFromJson(row));
                        return;
                    }
                }
            }
            callback.onTheme(null);
        });
    }

    private static void saveCustomTheme(String slug, String title,
            TLRPC.InputDocument document, TLRPC.TL_inputThemeSettings settings,
            RequestDelegate cb) {
        String safeSlug = slug == null || slug.isEmpty()
                ? "flash_custom_" + System.currentTimeMillis() / 1000 : slug;
        getSettings(all -> {
            JSONObject row = new JSONObject();
            try {
                row.put("slug", safeSlug);
                row.put("title", title == null || title.isEmpty() ? safeSlug : title);
                if (document != null) row.put("document_id", document.id);
                if (settings != null) row.put("settings", inputSettingsToJson(settings));
                JSONObject docs = all.optJSONObject("uploaded_theme_docs");
                if (document != null && docs != null) {
                    JSONObject media = docs.optJSONObject(String.valueOf(document.id));
                    if (media != null) row.put("media", media);
                }
                JSONArray saved = all.optJSONArray("app_themes");
                JSONArray next = new JSONArray();
                if (saved != null) {
                    for (int i = 0; i < saved.length(); i++) {
                        JSONObject old = saved.optJSONObject(i);
                        if (old != null && !old.optString("slug").equals(safeSlug)) {
                            next.put(old);
                        }
                    }
                }
                next.put(row);
                all.put("app_themes", next);
            } catch (Exception ignored) {}
            FlashExtra.saveSettings("settings", all,
                    () -> FlashBridge.ok(cb, themeFromJson(row)), cb);
        });
    }

    private static JSONObject inputSettingsToJson(
            TLRPC.TL_inputThemeSettings settings) throws Exception {
        JSONObject json = new JSONObject();
        json.put("dark", settings.base_theme instanceof TLRPC.TL_baseThemeTinted
                || settings.base_theme instanceof TLRPC.TL_baseThemeNight);
        json.put("accent", settings.accent_color);
        json.put("outbox", settings.outbox_accent_color);
        JSONArray colors = new JSONArray();
        if (settings.message_colors != null) {
            for (Integer color : settings.message_colors) colors.put(color);
        }
        json.put("message_colors", colors);
        TLRPC.WallPaper wallpaper = findWallpaper(settings.wallpaper);
        if (wallpaper != null) {
            json.put("wallpaper", wallpaperToJson(wallpaper,
                    settings.wallpaper_settings));
        }
        return json;
    }

    private static TLRPC.TL_theme themeFromJson(JSONObject row) {
        TLRPC.TL_theme theme = new TLRPC.TL_theme();
        theme.slug = row.optString("slug", "flash_custom");
        theme.title = row.optString("title", theme.slug);
        theme.id = FlashFiles.stableId("flash-app-theme/" + theme.slug);
        theme.access_hash = theme.id;
        theme.creator = true;
        theme.flags |= 1;
        JSONObject media = row.optJSONObject("media");
        if (media != null) {
            theme.document = FlashFiles.document(media);
            if (theme.document != null) theme.flags |= 1 << 2;
        }
        JSONObject settings = row.optJSONObject("settings");
        if (settings != null) {
            boolean dark = settings.optBoolean("dark", false);
            JSONArray colors = settings.optJSONArray("message_colors");
            int[] messageColors = new int[colors == null ? 0 : colors.length()];
            for (int i = 0; i < messageColors.length; i++) {
                messageColors[i] = colors.optInt(i);
            }
            int accent = settings.optInt("accent", 0x2AABEE);
            TLRPC.TL_themeSettings value = themeSettings(dark, accent,
                    messageColors.length == 0
                            ? new int[]{accent} : messageColors,
                    new int[]{dark ? 0x0E1621 : 0xDBDDBB,
                            dark ? 0x17212B : 0x6BA587,
                            dark ? 0x1C2A3A : 0xD5D88D,
                            dark ? 0x0B1220 : 0x88B884},
                    theme.id + 2);
            JSONObject wallpaper = settings.optJSONObject("wallpaper");
            if (wallpaper != null) value.wallpaper = wallpaperFromJson(wallpaper);
            theme.settings.add(value);
            theme.flags |= 1 << 3;
        }
        return theme;
    }

    private static void uploadTheme(TL_account.uploadTheme req, RequestDelegate cb) {
        byte[] bytes = FlashFiles.assemble(req.file);
        if (bytes == null) {
            FlashBridge.err(cb, 400, "THEME_FILE_INVALID");
            return;
        }
        String me = FlashBridge.client().getUserId();
        String name = req.file_name == null || req.file_name.isEmpty()
                ? "theme.attheme" : req.file_name;
        String mime = req.mime_type == null || req.mime_type.isEmpty()
                ? "application/octet-stream" : req.mime_type;
        String path = FlashFiles.newPath(me + "/themes", name, mime);
        FlashFiles.upload("media", path, bytes, mime, () -> {
            FlashFiles.forget(req.file);
            JSONObject media = FlashFiles.mediaJson("media", path, mime,
                    0, 0, 0, bytes.length, name, "theme");
            TLRPC.TL_document document = FlashFiles.document(media);
            mutateSettings(settings -> {
                try {
                    JSONObject docs = settings.optJSONObject("uploaded_theme_docs");
                    if (docs == null) docs = new JSONObject();
                    docs.put(String.valueOf(document.id), media);
                    settings.put("uploaded_theme_docs", docs);
                } catch (Exception ignored) {}
            }, () -> FlashBridge.ok(cb, document), cb);
        }, () -> FlashBridge.err(cb, 500, "FLASH_ERROR"));
    }

    private static JSONObject wallpaperToJson(TLRPC.WallPaper wallpaper,
            TLRPC.WallPaperSettings override) {
        JSONObject json = new JSONObject();
        try {
            json.put("id", wallpaper.id);
            json.put("slug", wallpaper.slug == null ? "" : wallpaper.slug);
            json.put("dark", wallpaper.dark);
            json.put("pattern", wallpaper.pattern);
            TLRPC.WallPaperSettings settings = override != null
                    ? override : wallpaper.settings;
            if (settings != null) {
                json.put("background_color", settings.background_color);
                json.put("second_background_color", settings.second_background_color);
                json.put("third_background_color", settings.third_background_color);
                json.put("fourth_background_color", settings.fourth_background_color);
                json.put("rotation", settings.rotation);
                json.put("intensity", settings.intensity);
                json.put("blur", settings.blur);
                json.put("motion", settings.motion);
                if (settings.emoticon != null) json.put("emoticon", settings.emoticon);
            }
            if (wallpaper.document != null
                    && wallpaper.document.file_reference != null) {
                String[] ref = FlashFiles.parseReference(
                        wallpaper.document.file_reference);
                if (ref != null) {
                    json.put("media", FlashFiles.mediaJson(ref[0], ref[1], ref[2],
                            parseInt(ref[4]), parseInt(ref[5]), parseLong(ref[6]),
                            parseLong(ref[3]), ref[7], "wallpaper"));
                }
            }
        } catch (Exception ignored) {}
        return json;
    }

    static TLRPC.WallPaper wallpaperFromJson(JSONObject json) {
        JSONObject media = json.optJSONObject("media");
        TLRPC.WallPaper wallpaper;
        if (media != null) {
            TLRPC.TL_wallPaper file = new TLRPC.TL_wallPaper();
            file.document = FlashFiles.document(media);
            wallpaper = file;
        } else {
            wallpaper = new TLRPC.TL_wallPaperNoFile();
        }
        wallpaper.id = json.optLong("id", FlashFiles.stableId(
                "flash-wallpaper/" + json.optString("slug")));
        wallpaper.access_hash = wallpaper.id;
        wallpaper.slug = json.optString("slug", "");
        wallpaper.dark = json.optBoolean("dark", false);
        wallpaper.pattern = json.optBoolean("pattern", false);
        int[] colors = new int[]{
                json.optInt("background_color", 0xDBDDBB),
                json.optInt("second_background_color", 0x6BA587),
                json.optInt("third_background_color", 0xD5D88D),
                json.optInt("fourth_background_color", 0x88B884)};
        boolean photoNoColors = media != null && colors[0] == 0
                && colors[1] == 0 && colors[2] == 0 && colors[3] == 0;
        if (photoNoColors) {
            // Uploaded photo with no captured colors: fall back to the
            // default gradient, never explicit black, when the document
            // download fails (offline/dead session).
            colors = new int[]{0xDBDDBB, 0x6BA587, 0xD5D88D, 0x88B884};
        }
        wallpaper.settings = wallpaperSettings(
                colors,
                json.optInt("rotation", 45), json.optString("emoticon", null));
        wallpaper.settings.intensity = json.optInt("intensity", 0);
        if (wallpaper.settings.intensity != 0) wallpaper.settings.flags |= 1 << 3;
        wallpaper.settings.blur = json.optBoolean("blur", false);
        wallpaper.settings.motion = json.optBoolean("motion", false);
        wallpaper.flags |= 1 << 2;
        if (wallpaper.dark) wallpaper.flags |= 1 << 4;
        if (wallpaper.pattern) wallpaper.flags |= 1 << 3;
        return wallpaper;
    }

    private static JSONObject findSavedWallpaperRow(JSONObject settings,
            String slug, long id) {
        JSONArray saved = settings == null ? null
                : settings.optJSONArray("saved_wallpapers");
        if (saved == null) return null;
        long slugId = 0;
        if (slug != null && slug.startsWith("flash_wp_upload_")) {
            slugId = parseLong(slug.substring("flash_wp_upload_".length()));
        }
        for (int i = 0; i < saved.length(); i++) {
            JSONObject row = saved.optJSONObject(i);
            if (row == null) continue;
            if (slug != null && !slug.isEmpty()
                    && slug.equals(row.optString("slug"))) return row;
            if (id != 0 && id == row.optLong("id")) return row;
            if (slugId != 0 && slugId == row.optLong("id")) return row;
        }
        return null;
    }

    private static TLRPC.WallPaper findSavedWallpaper(JSONObject settings,
            TLRPC.InputWallPaper input) {
        String slug = input instanceof TLRPC.TL_inputWallPaperSlug
                ? ((TLRPC.TL_inputWallPaperSlug) input).slug : null;
        long id = input instanceof TLRPC.TL_inputWallPaper
                ? ((TLRPC.TL_inputWallPaper) input).id
                : input instanceof TLRPC.TL_inputWallPaperNoFile
                ? ((TLRPC.TL_inputWallPaperNoFile) input).id : 0;
        JSONObject row = findSavedWallpaperRow(settings, slug, id);
        return row == null ? null : wallpaperFromJson(row);
    }

    // Catalog first, then the user's saved uploads (with their
    // document), and only then a settings-only rebuild for an input
    // we truly have no file for.
    private static TLRPC.WallPaper resolveWallpaper(
            TLRPC.InputWallPaper input, JSONObject settings) {
        return resolveWallpaper(input, settings, null);
    }

    private static TLRPC.WallPaper resolveWallpaper(
            TLRPC.InputWallPaper input, JSONObject settings,
            TLRPC.WallPaperSettings fallbackSettings) {
        if (input == null) return null;
        TLRPC.WallPaper wallpaper = findWallpaper(input);
        if (wallpaper != null) return wallpaper;
        wallpaper = findSavedWallpaper(settings, input);
        if (wallpaper != null) return wallpaper;
        return wallpaperFromInput(input, fallbackSettings);
    }

    // Rows written before the setChatWallPaper fix lost their media
    // and kept only the slug; reattach the saved upload's media on
    // read so the already-applied background heals without the user
    // re-picking it.
    private static JSONObject healWallpaperJson(JSONObject stored,
            JSONObject settings) {
        try {
            if (stored == null || stored.optJSONObject("media") != null) {
                return stored;
            }
            JSONObject row = findSavedWallpaperRow(settings,
                    stored.optString("slug", ""), stored.optLong("id", 0));
            if (row == null || row.optJSONObject("media") == null) {
                return stored;
            }
            JSONObject healed = new JSONObject(stored.toString());
            healed.put("media", row.optJSONObject("media"));
            healed.put("id", row.optLong("id", stored.optLong("id", 0)));
            return healed;
        } catch (Exception e) {
            return stored;
        }
    }

    private static void uploadWallPaper(TL_account.uploadWallPaper req,
                                        RequestDelegate cb) {
        byte[] bytes = FlashFiles.assemble(req.file);
        if (bytes == null) {
            FlashBridge.err(cb, 400, "WALLPAPER_FILE_INVALID");
            return;
        }
        String me = FlashBridge.client().getUserId();
        String mime = req.mime_type == null || req.mime_type.isEmpty()
                ? "image/jpeg" : req.mime_type;
        String name = req.file == null ? "wallpaper.jpg" : req.file.name;
        String path = FlashFiles.newPath(me + "/wallpapers", name, mime);
        FlashFiles.upload("media", path, bytes, mime, () -> {
            FlashFiles.forget(req.file);
            int[] size = imageSize(bytes);
            JSONObject media = FlashFiles.mediaJson("media", path, mime,
                    size[0], size[1], 0, bytes.length,
                    name == null ? "wallpaper.jpg" : name, "wallpaper");
            TLRPC.TL_wallPaper wallpaper = new TLRPC.TL_wallPaper();
            wallpaper.document = FlashFiles.document(media);
            wallpaper.id = wallpaper.document.id;
            wallpaper.access_hash = wallpaper.id;
            wallpaper.slug = "flash_wp_upload_" + wallpaper.id;
            wallpaper.creator = true;
            wallpaper.settings = req.settings;
            wallpaper.flags |= 1;
            if (req.settings != null) wallpaper.flags |= 1 << 2;
            mutateSettings(settings -> {
                try {
                    JSONArray saved = settings.optJSONArray("saved_wallpapers");
                    if (saved == null) saved = new JSONArray();
                    saved.put(wallpaperToJson(wallpaper, req.settings));
                    settings.put("saved_wallpapers", saved);
                } catch (Exception ignored) {}
            }, () -> FlashBridge.ok(cb, wallpaper), cb);
        }, () -> FlashBridge.err(cb, 500, "FLASH_ERROR"));
    }

    private static int[] imageSize(byte[] bytes) {
        try {
            android.graphics.BitmapFactory.Options options =
                    new android.graphics.BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(
                    bytes, 0, bytes.length, options);
            if (options.outWidth > 0 && options.outHeight > 0) {
                return new int[]{options.outWidth, options.outHeight};
            }
        } catch (Exception ignored) {}
        return new int[]{0, 0};
    }

    private static int parseInt(String value) {
        try { return Integer.parseInt(value); } catch (Exception e) { return 0; }
    }

    private static long parseLong(String value) {
        try { return Long.parseLong(value); } catch (Exception e) { return 0; }
    }

    // ---------- sticker / custom-emoji documents ----------

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, "UTF-8");
        } catch (Exception e) {
            return value == null ? "" : value;
        }
    }

    // Custom-emoji items cache (speed round 2): emojiItems backs
    // customEmojiDocuments (every profile emoji-status render),
    // availableReactions, default statuses/backgrounds and custom
    // emoji search. Uncached it fired TWO sequential round trips
    // per call -- measured 36,370 sticker_packs kind=custom_emoji
    // + 36,180 sticker_items pack_id=in.(...) calls server-side,
    // saturating the network pool on every screen (the "internet
    // off" slowness). One fetch per hour now, coalesced; empty and
    // error results are cached briefly too, never poll-looped.
    // Callers treat the rows as read-only.
    private static final long EMOJI_ITEMS_TTL_MS = 3_600_000L;
    // Per account slot (viewer-scoped packs; see FlashChats).
    private static final JSONArray[] emojiItemsCache = new JSONArray[4];
    private static final long[] emojiItemsCacheAt = new long[4];
    private static final boolean[] emojiItemsInFlight = new boolean[4];
    @SuppressWarnings("unchecked")
    private static final java.util.List<Object[]>[] emojiItemsWaiters =
            new java.util.List[4];
    static {
        for (int i = 0; i < 4; i++) {
            emojiItemsWaiters[i] = new java.util.ArrayList<>();
        }
    }

    static void invalidateEmojiItemsCache() {
        emojiItemsCache[FlashBridge.currentAccount()] = null;
        emojiItemsCacheAt[FlashBridge.currentAccount()] = 0;
        emojiGroupsCache[FlashBridge.currentAccount()] = null;
        emojiGroupsCacheAt[FlashBridge.currentAccount()] = 0;
    }

    private static void finishEmojiItems(JSONArray items, boolean error) {
        java.util.List<Object[]> waiters;
        synchronized (FlashThemes.class) {
            emojiItemsCache[FlashBridge.currentAccount()] = items == null ? new JSONArray() : items;
            emojiItemsCacheAt[FlashBridge.currentAccount()] = error
                    ? System.currentTimeMillis() - EMOJI_ITEMS_TTL_MS + 60_000L
                    : System.currentTimeMillis();
            emojiItemsInFlight[FlashBridge.currentAccount()] = false;
            waiters = new java.util.ArrayList<>(emojiItemsWaiters[FlashBridge.currentAccount()]);
            emojiItemsWaiters[FlashBridge.currentAccount()].clear();
        }
        for (Object[] waiter : waiters) {
            try {
                FlashSupabaseClient.withAccount((Integer) waiter[1],
                        () -> ((ItemsCallback) waiter[0])
                                .onItems(items == null
                                        ? new JSONArray() : items));
            } catch (Throwable ignored) {}
        }
    }

    private static void emojiItems(ItemsCallback callback) {
        JSONArray cached = emojiItemsCache[FlashBridge.currentAccount()];
        if (cached != null && System.currentTimeMillis()
                - emojiItemsCacheAt[FlashBridge.currentAccount()] < EMOJI_ITEMS_TTL_MS) {
            callback.onItems(cached);
            return;
        }
        synchronized (FlashThemes.class) {
            if (emojiItemsInFlight[FlashBridge.currentAccount()]) {
                emojiItemsWaiters[FlashBridge.currentAccount()].add(new Object[]{callback,
                        FlashBridge.currentAccount()});
                return;
            }
            emojiItemsInFlight[FlashBridge.currentAccount()] = true;
            emojiItemsWaiters[FlashBridge.currentAccount()].add(new Object[]{callback,
                    FlashBridge.currentAccount()});
        }
        FlashBridge.client().select("sticker_packs",
                "kind=eq.custom_emoji&is_active=eq.true&select=id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray packs) {
                        if (packs.length() == 0) {
                            // Fall back to flagged items in any active pack.
                            selectItems("is_custom_emoji=eq.true"
                                    + "&select=*,sticker_packs(slug)"
                                    + "&order=sort_order.asc",
                                    items -> finishEmojiItems(items, false));
                            return;
                        }
                        StringBuilder ids = new StringBuilder();
                        for (int i = 0; i < packs.length(); i++) {
                            JSONObject pack = packs.optJSONObject(i);
                            if (pack == null) continue;
                            if (ids.length() > 0) ids.append(",");
                            ids.append(pack.optString("id"));
                        }
                        selectItems("pack_id=in.(" + ids + ")"
                                + "&select=*,sticker_packs(slug)"
                                + "&order=sort_order.asc",
                                items -> finishEmojiItems(items, false));
                    }
                    @Override public void onError(int code, String msg) {
                        finishEmojiItems(new JSONArray(), true);
                    }
                });
    }

    private static void selectItems(String query, ItemsCallback callback) {
        FlashBridge.client().select("sticker_items", query,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        callback.onItems(rows);
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onItems(new JSONArray());
                    }
                });
    }

    private static void emojiDocuments(IdsCallback callback) {
        emojiItems(items -> {
            ArrayList<Long> ids = new ArrayList<>();
            Set<Long> seen = new HashSet<>();
            Set<String> seenEmoji = new HashSet<>();
            // Special gift-like pack first so its art wins the
            // per-emoticon dedup in status/profile lists.
            java.util.List<JSONObject> ordered = new ArrayList<>();
            for (int pass = 0; pass < 2; pass++) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item != null
                            && (pass == 0)
                                == isSpecialReactionItem(item)) {
                        ordered.add(item);
                    }
                }
            }
            for (int i = 0; i < ordered.size(); i++) {
                JSONObject item = ordered.get(i);
                // Free and premium packs may carry the same art:
                // default-status/reply lists show each emoticon once.
                String emoticon = item.optString("emoji", "");
                if (!emoticon.isEmpty() && !seenEmoji.add(emoticon)) continue;
                long id = FlashBridge.longId(item.optString("id"));
                if (id != 0 && seen.add(id)) ids.add(id);
            }
            callback.onIds(ids);
        });
    }

    private static final JSONArray[][] emojiGroupsCache =
            new JSONArray[4][];
    private static final long[] emojiGroupsCacheAt = new long[4];

    private static void emojiGroups(RequestDelegate cb) {
        JSONArray[] cachedGroups = emojiGroupsCache[FlashBridge.currentAccount()];
        if (cachedGroups != null && System.currentTimeMillis()
                - emojiGroupsCacheAt[FlashBridge.currentAccount()] < EMOJI_ITEMS_TTL_MS) {
            buildEmojiGroups(cachedGroups[0], cachedGroups[1], cb);
            return;
        }
        FlashBridge.client().select("sticker_packs",
                "kind=eq.custom_emoji&is_active=eq.true&select=*&order=title.asc",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray packs) {
                        // Group icon = first item of the pack, as in
                        // original; 0 would render a blank group tile.
                        StringBuilder ids = new StringBuilder();
                        for (int i = 0; i < packs.length(); i++) {
                            JSONObject pack = packs.optJSONObject(i);
                            if (pack == null) continue;
                            if (ids.length() > 0) ids.append(",");
                            ids.append(pack.optString("id"));
                        }
                        if (ids.length() == 0) {
                            FlashBridge.ok(cb,
                                    new TLRPC.TL_messages_emojiGroups());
                            return;
                        }
                        selectItems("pack_id=in.(" + ids + ")"
                                + "&select=id,pack_id,emoji&order=sort_order.asc",
                                items -> {
                                    emojiGroupsCache[FlashBridge.currentAccount()] =
                                            new JSONArray[]{packs, items};
                                    emojiGroupsCacheAt[FlashBridge.currentAccount()] =
                                            System.currentTimeMillis();
                                    buildEmojiGroups(packs, items, cb);
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        TLRPC.TL_messages_emojiGroups res =
                                new TLRPC.TL_messages_emojiGroups();
                        FlashBridge.ok(cb, res);
                    }
                });
    }

    private static void buildEmojiGroups(JSONArray packs, JSONArray items,
                                         RequestDelegate cb) {
                        java.util.HashMap<String, Long> icons =
                                new java.util.HashMap<>();
                        java.util.HashMap<String, ArrayList<String>>
                                emoticons = new java.util.HashMap<>();
                        for (int i = 0; i < items.length(); i++) {
                            JSONObject item =
                                    items.optJSONObject(i);
                            if (item == null) continue;
                            String packId =
                                    item.optString("pack_id");
                            if (!icons.containsKey(packId)) {
                                icons.put(packId, FlashBridge
                                        .longId(item
                                                .optString("id")));
                            }
                            // profile-emoji: category taps
                            // search by these emoticons;
                            // empty meant a blank grid.
                            String emoticon =
                                    item.optString("emoji", "");
                            if (!emoticon.isEmpty()) {
                                ArrayList<String> list =
                                        emoticons.get(packId);
                                if (list == null) {
                                    list = new ArrayList<>();
                                    emoticons.put(packId, list);
                                }
                                if (!list.contains(emoticon)) {
                                    list.add(emoticon);
                                }
                            }
                        }
                        TLRPC.TL_messages_emojiGroups res =
                                new TLRPC.TL_messages_emojiGroups();
                        res.hash = (int) idsHash(packIds(packs));
                        for (int i = 0; i < packs.length(); i++) {
                            JSONObject pack =
                                    packs.optJSONObject(i);
                            if (pack == null) continue;
                            TLRPC.TL_emojiGroup group =
                                    new TLRPC.TL_emojiGroup();
                            group.title =
                                    pack.optString("title", "");
                            Long icon = icons.get(
                                    pack.optString("id"));
                            group.icon_emoji_id =
                                    icon == null ? 0 : icon;
                            ArrayList<String> list = emoticons
                                    .get(pack.optString("id"));
                            if (list != null) {
                                group.emoticons.addAll(list);
                            }
                            if (group.icon_emoji_id != 0
                                    && !group.emoticons.isEmpty()) {
                                res.groups.add(group);
                            }
                        }
                        FlashBridge.ok(cb, res);
    }

    private static ArrayList<Long> packIds(JSONArray packs) {
        ArrayList<Long> ids = new ArrayList<>();
        for (int i = 0; i < packs.length(); i++) {
            JSONObject pack = packs.optJSONObject(i);
            if (pack != null) ids.add(FlashBridge.longId(pack.optString("id")));
        }
        return ids;
    }

    private static TLRPC.TL_document itemDocument(JSONObject item,
                                                  boolean customEmoji) {
        return itemDocument(item, customEmoji, null);
    }

    private static TLRPC.TL_document itemDocument(JSONObject item,
                                                  boolean customEmoji,
                                                  JSONObject pack) {
        JSONObject media = item.optJSONObject("media");
        if (media == null) {
            String bucket = item.optString("bucket", "media");
            String path = item.optString("path", "");
            if (path.isEmpty()) return null;
            String mime = item.optString("mime_type", "application/x-tgsticker");
            media = FlashFiles.mediaJson(bucket, path, mime,
                    item.optInt("width", 512), item.optInt("height", 512), 0,
                    item.optLong("size_bytes", 0),
                    path.substring(path.lastIndexOf('/') + 1),
                    customEmoji ? "custom_emoji" : "sticker");
            try {
                media.put("emoji", item.optString("emoji", ""));
                // profile-emoji: premium packs are not free (original
                // lock for non-Premium, usable for Premium); text
                // colour + pack id feed Add-Icons filtering.
                media.put("free", item.optBoolean("is_free", true));
                media.put("text_color",
                        item.optBoolean("text_color", false));
                media.put("stickerset_id",
                        FlashBridge.longId(item.optString("pack_id", "")));
                if (pack != null) {
                    String shortName = pack.optString("short_name",
                            pack.optString("slug", ""));
                    if (!shortName.isEmpty()) {
                        media.put("stickerset_short_name", shortName);
                    }
                    if (pack.optBoolean("is_premium", false)) {
                        media.put("free", false);
                    }
                }
                media.put("mask", item.optBoolean("is_mask", false));
            } catch (Exception ignored) {}
        }
        TLRPC.TL_document document = FlashFiles.document(media);
        if (document == null) return null;
        // One id everywhere: pack lists, emoji lists, status, reply
        // icon and getCustomEmojiDocuments all use the item row id.
        document.id = FlashBridge.longId(item.optString("id"));
        document.access_hash = document.id;
        return document;
    }

    private static TLRPC.TL_stickerSet toStickerSet(JSONObject row) {
        TLRPC.TL_stickerSet set = new TLRPC.TL_stickerSet();
        set.id = FlashBridge.longId(row.optString("id"));
        set.access_hash = set.id;
        set.title = row.optString("title", "");
        set.short_name = row.optString("short_name", row.optString("slug", ""));
        set.count = row.optInt("count", 0);
        set.hash = (int) row.optLong("hash", 1);
        set.official = row.optBoolean("is_official",
                row.optBoolean("official", false));
        set.emojis = "custom_emoji".equals(row.optString("kind", ""))
                || "emoji".equals(row.optString("kind", ""));
        // profile-emoji: Add-Icons picker only lists text-colour
        // sets; channel status picker only channel_emoji_status sets.
        // Default our official emoji pack to both when the v35
        // columns are absent (pre-migration rows).
        boolean officialEmoji = set.emojis && set.official;
        set.text_color = row.optBoolean("text_color", officialEmoji);
        set.channel_emoji_status =
                row.optBoolean("channel_emoji_status", officialEmoji);
        set.masks = "masks".equals(row.optString("kind", ""));
        set.installed = true;
        set.installed_date = (int) (System.currentTimeMillis() / 1000);
        set.flags |= 1; // installed_date
        String me = FlashBridge.client().getUserId();
        set.creator = me != null
                && me.equals(row.optString("owner_id", ""));
        return set;
    }

    /** Real per-account pack state. Official packs are installed
     *  by default (original sticker tab is never empty); an explicit
     *  row wins: installed / archived / removed. The old code marked
     *  every pack installed forever, so install, remove, archive
     *  and reorder were cosmetic and custom-emoji packs leaked into
     *  the sticker tab as ordinary sticker sets. */
    private static TLRPC.TL_stickerSet toStickerSet(JSONObject row,
                                                    String state) {
        TLRPC.TL_stickerSet set = toStickerSet(row);
        set.installed = "installed".equals(state);
        set.archived = "archived".equals(state);
        if (!set.installed) {
            set.installed_date = 0;
            set.flags &= ~1;
        }
        return set;
    }

    private interface StatesCallback {
        void onStates(java.util.HashMap<String, JSONObject> states);
    }

    private static void packStates(StatesCallback callback) {
        String me = FlashBridge.client().getUserId();
        if (me == null) {
            callback.onStates(new java.util.HashMap<>());
            return;
        }
        FlashBridge.client().select("installed_sticker_packs",
                "user_id=eq." + me + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        java.util.HashMap<String, JSONObject> states =
                                new java.util.HashMap<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row != null) {
                                states.put(row.optString("pack_id"), row);
                            }
                        }
                        callback.onStates(states);
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onStates(new java.util.HashMap<>());
                    }
                });
    }

    private static String stateOf(JSONObject pack,
            java.util.HashMap<String, JSONObject> states) {
        JSONObject row = states.get(pack.optString("id"));
        if (row == null) {
            return pack.optBoolean("is_official", false)
                    ? "installed" : "removed";
        }
        String state = row.optString("state", "");
        if (!state.isEmpty()) return state;
        return row.optBoolean("archived", false)
                ? "archived" : "installed";
    }

    private interface PackUuidCallback { void onPack(String packId); }

    private static void resolvePackUuid(TLRPC.InputStickerSet input,
                                        PackUuidCallback callback) {
        if (input instanceof TLRPC.TL_inputStickerSetID) {
            String id = FlashBridge.uuidForLong(
                    ((TLRPC.TL_inputStickerSetID) input).id);
            if (id != null) { callback.onPack(id); return; }
        }
        String shortName = input instanceof
                TLRPC.TL_inputStickerSetShortName
                ? ((TLRPC.TL_inputStickerSetShortName) input).short_name
                : null;
        FlashBridge.client().select("sticker_packs",
                "select=id,short_name,slug",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            if (shortName != null && (shortName.equals(
                                    row.optString("short_name"))
                                    || shortName.equals(
                                            row.optString("slug")))) {
                                callback.onPack(row.optString("id"));
                                return;
                            }
                            if (input instanceof
                                    TLRPC.TL_inputStickerSetID
                                    && FlashBridge.longId(
                                            row.optString("id"))
                                            == ((TLRPC
                                            .TL_inputStickerSetID) input).id) {
                                callback.onPack(row.optString("id"));
                                return;
                            }
                        }
                        callback.onPack(null);
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onPack(null);
                    }
                });
    }

    private static void setPackState(TLRPC.InputStickerSet input,
                                     String state, int sortOrder,
                                     Runnable done,
                                     RequestDelegate cb) {
        resolvePackUuid(input, packId -> {
            if (packId == null) {
                FlashBridge.err(cb, 400, "STICKERSET_INVALID");
                return;
            }
            writePackState(packId, state, sortOrder, done, cb);
        });
    }

    private static void writePackState(String packId, String state,
                                       int sortOrder, Runnable done,
                                       RequestDelegate cb) {
        try {
            JSONObject row = new JSONObject()
                    .put("user_id", FlashBridge.client().getUserId())
                    .put("pack_id", packId)
                    .put("state", state)
                    .put("archived", "archived".equals(state));
            if (sortOrder >= 0) row.put("sort_order", sortOrder);
            FlashBridge.client().upsert("installed_sticker_packs",
                    "user_id,pack_id", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashChats.invalidateStickerCache();
                            done.run();
                        }
                        @Override public void onError(int code, String msg) {
                            // Pre-v60 server has no state column:
                            // archived bool still carries archive;
                            // removed degrades to archived there.
                            try {
                                JSONObject legacy = new JSONObject()
                                        .put("user_id", FlashBridge
                                                .client().getUserId())
                                        .put("pack_id", packId)
                                        .put("archived",
                                                !"installed".equals(state));
                                if (sortOrder >= 0) {
                                    legacy.put("sort_order", sortOrder);
                                }
                                FlashBridge.client().upsert(
                                        "installed_sticker_packs",
                                        "user_id,pack_id", legacy,
                                        new FlashSupabaseClient
                                                .Callback<JSONArray>() {
                                            @Override public void
                                                    onSuccess(JSONArray r) {
                                                done.run();
                                            }
                                            @Override public void
                                                    onError(int c, String m) {
                                                FlashBridge.err(cb, 500,
                                                        "FLASH_ERROR");
                                            }
                                        });
                            } catch (Exception e) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void togglePacks(
            ArrayList<TLRPC.InputStickerSet> inputs, String state,
            int index, RequestDelegate cb) {
        if (inputs == null || index >= inputs.size()) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return;
        }
        setPackState(inputs.get(index), state, -1,
                () -> togglePacks(inputs, state, index + 1, cb), cb);
    }

    private static void reorderPacks(ArrayList<Long> order, int index,
                                     RequestDelegate cb) {
        if (order == null || index >= order.size()) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return;
        }
        TLRPC.TL_inputStickerSetID input =
                new TLRPC.TL_inputStickerSetID();
        input.id = order.get(index);
        // Reorder keeps installed state, only sort_order changes.
        setPackState(input, "installed", index,
                () -> reorderPacks(order, index + 1, cb), cb);
    }

    private static void myStickers(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashBridge.client().select("sticker_packs",
                "owner_id=eq." + me + "&select=*&order=title.asc",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        packStates(states -> {
                            TLRPC.TL_messages_myStickers res =
                                    new TLRPC.TL_messages_myStickers();
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row == null) continue;
                                TLRPC.TL_stickerSetFullCovered covered =
                                        new TLRPC.TL_stickerSetFullCovered();
                                covered.set = toStickerSet(row,
                                        stateOf(row, states));
                                res.sets.add(covered);
                            }
                            res.count = res.sets.size();
                            FlashBridge.ok(cb, res);
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        TLRPC.TL_messages_myStickers res =
                                new TLRPC.TL_messages_myStickers();
                        res.count = 0;
                        FlashBridge.ok(cb, res);
                    }
                });
    }

    private static void allStickers(boolean emojiOnly, RequestDelegate cb) {
        // Sticker tab = sticker/mask packs only; emoji tab =
        // custom-emoji packs only. Installed packs only, in the
        // account's saved order, with real item counts.
        String query = "is_active=eq.true&select=*&order=title.asc"
                + (emojiOnly ? "&kind=eq.custom_emoji"
                        : "&kind=neq.custom_emoji");
        FlashBridge.client().select("sticker_packs", query,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        packStates(states -> {
                            ArrayList<JSONObject> installed =
                                    new ArrayList<>();
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row != null && "installed".equals(
                                        stateOf(row, states))) {
                                    installed.add(row);
                                }
                            }
                            installed.sort((a, b) -> {
                                JSONObject sa = states.get(
                                        a.optString("id"));
                                JSONObject sb = states.get(
                                        b.optString("id"));
                                int oa = sa == null ? 999
                                        : sa.optInt("sort_order", 999);
                                int ob = sb == null ? 999
                                        : sb.optInt("sort_order", 999);
                                return oa != ob ? Integer.compare(oa, ob)
                                        : a.optString("title")
                                                .compareToIgnoreCase(
                                                        b.optString("title"));
                            });
                            StringBuilder ids = new StringBuilder();
                            for (JSONObject row : installed) {
                                if (ids.length() > 0) ids.append(",");
                                ids.append(row.optString("id"));
                            }
                            if (ids.length() == 0) {
                                TLRPC.TL_messages_allStickers res =
                                        new TLRPC.TL_messages_allStickers();
                                res.hash = "0";
                                res.hash2 = 0;
                                FlashBridge.ok(cb, res);
                                return;
                            }
                            selectItems("pack_id=in.(" + ids + ")"
                                    + "&select=id,pack_id", items -> {
                                java.util.HashMap<String, Integer> counts =
                                        new java.util.HashMap<>();
                                for (int i = 0; i < items.length(); i++) {
                                    JSONObject item =
                                            items.optJSONObject(i);
                                    if (item == null) continue;
                                    String packId =
                                            item.optString("pack_id");
                                    counts.put(packId, counts.getOrDefault(
                                            packId, 0) + 1);
                                }
                                TLRPC.TL_messages_allStickers res =
                                        new TLRPC.TL_messages_allStickers();
                                ArrayList<Long> hashIds = new ArrayList<>();
                                for (JSONObject row : installed) {
                                    TLRPC.TL_stickerSet set =
                                            toStickerSet(row, "installed");
                                    set.count = counts.getOrDefault(
                                            row.optString("id"), 0);
                                    if (set.count == 0) continue;
                                    res.sets.add(set);
                                    hashIds.add(set.id);
                                    hashIds.add((long) set.count);
                                }
                                res.hash2 = idsHash(hashIds);
                                res.hash = String.valueOf(res.hash2);
                                FlashBridge.ok(cb, res);
                            });
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        TLRPC.TL_messages_allStickers res =
                                new TLRPC.TL_messages_allStickers();
                        res.hash = "0";
                        res.hash2 = 0;
                        FlashBridge.ok(cb, res);
                    }
                });
    }

    private static void getStickerSet(TLRPC.InputStickerSet input,
                                      RequestDelegate cb) {
        String query;
        // profile-emoji: the original emoji-status / reply-icon /
        // avatar pickers ask for these special sets, not by name/id.
        // Answering an empty set here is what left the status grid
        // blank under a lone blue star. Map each to our own pack.
        String specialSlug = null;
        if (input instanceof TLRPC.TL_inputStickerSetEmojiDefaultStatuses
                || input instanceof TLRPC.TL_inputStickerSetEmojiChannelDefaultStatuses) {
            // Special gift-like reactions are the default status /
            // profile set (v61 pack); every pack still lists in
            // the full emoji picker via allStickers.
            specialSlug = "flash_special_reactions";
        } else if (input instanceof TLRPC.TL_inputStickerSetAnimatedEmoji
                || input instanceof TLRPC.TL_inputStickerSetEmojiGenericAnimations
                || input instanceof TLRPC.TL_inputStickerSetEmojiDefaultTopicIcons
                || input instanceof TLRPC.TL_inputStickerSetDice) {
            specialSlug = "flash_emoji";
        } else if (input instanceof TLRPC.TL_inputStickerSetPremiumGifts
                || input instanceof TLRPC.TL_inputStickerSetTonGifts) {
            specialSlug = "flash_emoji_premium";
        }
        if (specialSlug != null) {
            query = "slug=eq." + specialSlug + "&select=*";
        } else if (input instanceof TLRPC.TL_inputStickerSetShortName) {
            String name = encode(((TLRPC.TL_inputStickerSetShortName)
                    input).short_name);
            query = "or=(short_name.eq." + name + ",slug.eq." + name
                    + ")&select=*";
        } else if (input instanceof TLRPC.TL_inputStickerSetID) {
            String id = FlashBridge.uuidForLong(
                    ((TLRPC.TL_inputStickerSetID) input).id);
            if (id == null) {
                FlashBridge.err(cb, 400, "STICKERSET_INVALID");
                return;
            }
            query = "id=eq." + id + "&select=*";
        } else {
            TLRPC.TL_messages_stickerSet empty = new TLRPC.TL_messages_stickerSet();
            empty.set = new TLRPC.TL_stickerSet();
            empty.set.title = "";
            empty.set.short_name = "";
            FlashBridge.ok(cb, empty);
            return;
        }
        FlashBridge.client().select("sticker_packs", query,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject pack = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (pack == null) {
                            FlashBridge.err(cb, 400, "STICKERSET_INVALID");
                            return;
                        }
                        boolean customEmoji = "custom_emoji"
                                .equals(pack.optString("kind", ""));
                        selectItems("pack_id=eq." + pack.optString("id")
                                + "&select=*&order=sort_order.asc", items ->
                            packStates(states -> {
                            TLRPC.TL_messages_stickerSet res =
                                    new TLRPC.TL_messages_stickerSet();
                            res.set = toStickerSet(pack,
                                    stateOf(pack, states));
                            res.set.count = items.length();
                            for (int i = 0; i < items.length(); i++) {
                                JSONObject item = items.optJSONObject(i);
                                if (item == null) continue;
                                TLRPC.TL_document document =
                                        itemDocument(item, customEmoji, pack);
                                if (document == null) continue;
                                res.documents.add(document);
                                TLRPC.TL_stickerPack stickerPack = null;
                                String emoticon = item.optString("emoji", "");
                                for (TLRPC.TL_stickerPack existing : res.packs) {
                                    if (existing.emoticon.equals(emoticon)) {
                                        stickerPack = existing;
                                        break;
                                    }
                                }
                                if (stickerPack == null) {
                                    stickerPack = new TLRPC.TL_stickerPack();
                                    stickerPack.emoticon = emoticon;
                                    res.packs.add(stickerPack);
                                }
                                stickerPack.documents.add(document.id);
                            }
                            res.set.count = res.documents.size();
                            FlashBridge.ok(cb, res);
                            }));
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void featuredStickers(boolean emojiOnly,
                                         RequestDelegate cb) {
        String query = "is_active=eq.true&select=*&order=title.asc"
                + (emojiOnly ? "&kind=eq.custom_emoji"
                        : "&kind=neq.custom_emoji");
        FlashBridge.client().select("sticker_packs", query,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                      packStates(states -> {
                        TLRPC.TL_messages_featuredStickers res =
                                new TLRPC.TL_messages_featuredStickers();
                        res.hash = idsHash(packIds(rows));
                        res.count = rows.length();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            if (row.optBoolean("is_premium", false)) {
                                res.premium = true;
                            }
                            if (!"installed".equals(stateOf(row, states))) {
                                res.unread.add(FlashBridge.longId(
                                        row.optString("id")));
                            }
                        }
                        if (rows.length() == 0) {
                            FlashBridge.ok(cb, res);
                            return;
                        }
                        StringBuilder ids = new StringBuilder();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            if (ids.length() > 0) ids.append(",");
                            ids.append(row.optString("id"));
                        }
                        selectItems("pack_id=in.(" + ids + ")"
                                        + "&select=*&order=sort_order.asc",
                                items -> {
                            java.util.HashMap<String, TLRPC.TL_stickerSetFullCovered>
                                    covered = new java.util.HashMap<>();
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row == null) continue;
                                TLRPC.TL_stickerSetFullCovered set =
                                        new TLRPC.TL_stickerSetFullCovered();
                                set.set = toStickerSet(row,
                                        stateOf(row, states));
                                covered.put(row.optString("id"), set);
                                res.sets.add(set);
                            }
                            for (int i = 0; i < items.length(); i++) {
                                JSONObject item = items.optJSONObject(i);
                                if (item == null) continue;
                                TLRPC.TL_stickerSetFullCovered set = covered.get(
                                        item.optString("pack_id"));
                                if (set == null) continue;
                                TLRPC.TL_document document = itemDocument(item,
                                        item.optBoolean("is_custom_emoji", emojiOnly));
                                if (document == null) continue;
                                set.documents.add(document);
                                if (set.cover == null) set.cover = document;
                                set.covers.add(document);
                                String emoticon = item.optString("emoji", "");
                                TLRPC.TL_stickerPack pack = null;
                                for (TLRPC.TL_stickerPack existing : set.packs) {
                                    if (existing.emoticon.equals(emoticon)) {
                                        pack = existing;
                                        break;
                                    }
                                }
                                if (pack == null) {
                                    pack = new TLRPC.TL_stickerPack();
                                    pack.emoticon = emoticon;
                                    set.packs.add(pack);
                                }
                                pack.documents.add(document.id);
                            }
                            for (TLRPC.StickerSetCovered coveredSet : res.sets) {
                                if (coveredSet instanceof TLRPC.TL_stickerSetFullCovered
                                        && coveredSet.set != null) {
                                    coveredSet.set.count =
                                            ((TLRPC.TL_stickerSetFullCovered) coveredSet)
                                                    .documents.size();
                                }
                            }
                            res.sets.removeIf(coveredSet ->
                                    coveredSet instanceof TLRPC.TL_stickerSetFullCovered
                                            && ((TLRPC.TL_stickerSetFullCovered) coveredSet)
                                                    .documents.isEmpty());
                            res.count = res.sets.size();
                            FlashBridge.ok(cb, res);
                        });
                      });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb,
                                new TLRPC.TL_messages_featuredStickers());
                    }
                });
    }

    private static void customEmojiDocuments(ArrayList<Long> documentIds,
                                             RequestDelegate cb) {
        org.telegram.tgnet.Vector<TLRPC.Document> result =
                new org.telegram.tgnet.Vector<>(TLRPC.Document::TLdeserialize);
        if (documentIds == null || documentIds.isEmpty()) {
            FlashBridge.ok(cb, result);
            return;
        }
        Set<Long> wanted = new HashSet<>(documentIds);
        emojiItems(items -> {
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                long id = FlashBridge.longId(item.optString("id"));
                long legacyId = FlashFiles.stableId(
                        item.optString("bucket", "media") + "/"
                                + item.optString("path", ""));
                if (!wanted.contains(id) && !wanted.contains(legacyId)) continue;
                TLRPC.TL_document document = itemDocument(item, true);
                if (document != null) result.objects.add(document);
            }
            // Worn collectible / Apply Style / profile-header gift
            // symbols resolve by gift document id here too
            // (2026-12-22): gift ids are stableId of the catalog
            // animation path and were never in sticker packs, so a
            // worn gift rendered blank in chat list / search / a
            // second account after restart. Same document mapping
            // (with PNG thumb) as every gift cell.
            java.util.Set<Long> found = new HashSet<>();
            for (TLRPC.Document doc : result.objects) found.add(doc.id);
            boolean missing = false;
            for (Long id : wanted) {
                if (!found.contains(id)) { missing = true; break; }
            }
            if (!missing) {
                FlashBridge.ok(cb, result);
                return;
            }
            FlashBridge.client().select("gifts_catalog",
                    "select=*&limit=200",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashEconomy.prefetchGiftArtwork(rows, null);
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row == null) continue;
                                TLRPC.Document document =
                                        FlashEconomy.giftDocument(row);
                                if (document != null && document.id != 0
                                        && wanted.contains(document.id)
                                        && found.add(document.id)) {
                                    result.objects.add(document);
                                }
                            }
                            FlashBridge.ok(cb, result);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.ok(cb, result);
                        }
                    });
        });
    }

    // ---------- profile-emoji: picker catalog helpers ----------

    // Keyword -> emoticons for original emoji search (en + ar).
    // Standard emoticons resolve locally (emoji.pack); ones present
    // in our packs also resolve to custom documents via
    // searchCustomEmoji. Admin packs extend the custom side.
    private static final String[][] EMOJI_KEYWORDS = {
        {"heart", "❤️", "💙", "💚", "💛", "🧡", "💜", "🖤", "🤍", "💔", "❤️‍🔥"},
        {"قلب", "❤️", "💙", "💚", "💛", "🧡", "💜", "🖤", "🤍", "💔"},
        {"love", "❤️", "😍", "🥰", "😘", "🌹"},
        {"حب", "❤️", "😍", "🥰", "😘", "🌹"},
        {"fire", "🔥", "🐉", "⚡"},
        {"نار", "🔥", "🐉"},
        {"star", "⭐", "🌟", "✨", "🌙"},
        {"نجمة", "⭐", "🌟", "✨"},
        {"نجم", "⭐", "🌟", "✨"},
        {"crown", "👑", "🏆"},
        {"تاج", "👑"},
        {"diamond", "💎", "💍"},
        {"الماس", "💎"},
        {"ألماس", "💎"},
        {"rocket", "🚀", "🌌"},
        {"صاروخ", "🚀"},
        {"moon", "🌙", "🌚", "⭐"},
        {"قمر", "🌙", "🌚"},
        {"lightning", "⚡", "🔥"},
        {"برق", "⚡"},
        {"صاعقة", "⚡"},
        {"dragon", "🐉", "🔥"},
        {"تنين", "🐉"},
        {"galaxy", "🌌", "⭐", "🌙", "🚀"},
        {"مجرة", "🌌"},
        {"trophy", "🏆", "👑", "⭐"},
        {"كاس", "🏆"},
        {"كأس", "🏆"},
        {"rose", "🌹", "🌸", "❤️"},
        {"وردة", "🌹", "🌸"},
        {"cake", "🎂", "🎉"},
        {"كيك", "🎂"},
        {"birthday", "🎂", "🎉", "🎈"},
        {"عيد", "🎂", "🎉"},
        {"party", "🎉", "🎂", "🥳"},
        {"احتفال", "🎉", "🥳"},
        {"smile", "😀", "😁", "😂", "🤣", "😊", "😍"},
        {"ضحك", "😂", "🤣", "😁"},
        {"sad", "😢", "😭", "💔"},
        {"حزن", "😢", "😭"},
        {"angry", "😡", "🤬", "😤"},
        {"غضب", "😡", "😤"},
        {"cool", "😎", "🆒"},
        {"like", "👍", "❤️", "👏"},
        {"اعجاب", "👍", "❤️"},
        {"إعجاب", "👍", "❤️"},
        {"ok", "👌", "👍", "✅"},
        {"تمام", "👌", "👍", "✅"},
        {"pray", "🙏", "🤲"},
        {"دعاء", "🙏", "🤲"},
        {"cat", "🐱", "😺"},
        {"قط", "🐱"},
        {"dog", "🐶", "🐕"},
        {"كلب", "🐶"},
        {"flower", "🌸", "🌹", "🌻"},
        {"زهرة", "🌸", "🌹"},
        {"sun", "☀️", "🌞", "⭐"},
        {"شمس", "☀️", "🌞"},
        {"money", "💸", "💰", "💎"},
        {"فلوس", "💸", "💰"},
        {"game", "🎮", "🏆"},
        {"لعبة", "🎮"},
        {"music", "🎵", "🎶", "🎧"},
        {"موسيقى", "🎵", "🎶"},
        {"food", "🍔", "🍕", "🍟"},
        {"اكل", "🍔", "🍕"},
        {"أكل", "🍔", "🍕"},
        {"car", "🚗", "🏎️"},
        {"سيارة", "🚗"},
        {"football", "⚽", "🏆"},
        {"كورة", "⚽"},
        {"كرة", "⚽"},
        {"premium", "⭐", "👑", "💎"},
        {"بريميوم", "⭐", "👑", "💎"},
        {"thumbs", "👍", "👎"},
        {"dislike", "👎"},
        {"clap", "👏"},
        {"تصفيق", "👏"},
        {"wow", "🤩", "😱", "🤯"},
        {"واو", "🤩", "😱"},
        {"cry", "😭", "😢"},
        {"بكاء", "😭", "😢"},
        {"ghost", "👻"},
        {"شبح", "👻"},
        {"eyes", "👀"},
        {"عيون", "👀"},
        {"100", "💯"},
        {"shrug", "🤷"},
        {"sleep", "😴", "🥱"},
        {"نوم", "😴", "🥱"},
        {"flash", "⚡", "🔥", "⭐"},
        {"فلاش", "⚡", "🔥"},
    };

    private static void emojiKeywords(TLObject request, RequestDelegate cb) {
        if (request instanceof TLRPC.TL_messages_getEmojiKeywordsLanguages) {
            org.telegram.tgnet.Vector<TLRPC.TL_emojiLanguage> res =
                    new org.telegram.tgnet.Vector<>(
                            TLRPC.TL_emojiLanguage::TLdeserialize);
            for (String lang : new String[]{"en", "ar"}) {
                TLRPC.TL_emojiLanguage language =
                        new TLRPC.TL_emojiLanguage();
                language.lang_code = lang;
                res.objects.add(language);
            }
            FlashBridge.ok(cb, res);
            return;
        }
        String lang = "en";
        int fromVersion = 0;
        if (request instanceof TLRPC.TL_messages_getEmojiKeywords) {
            lang = ((TLRPC.TL_messages_getEmojiKeywords) request).lang_code;
        } else if (request instanceof TLRPC.TL_messages_getEmojiKeywordsDifference) {
            TLRPC.TL_messages_getEmojiKeywordsDifference req =
                    (TLRPC.TL_messages_getEmojiKeywordsDifference) request;
            lang = req.lang_code;
            fromVersion = req.from_version;
        }
        TLRPC.TL_emojiKeywordsDifference res =
                new TLRPC.TL_emojiKeywordsDifference();
        res.lang_code = lang == null ? "en" : lang;
        res.from_version = fromVersion;
        res.version = 2026122101;
        if (fromVersion < res.version) {
            for (String[] row : EMOJI_KEYWORDS) {
                TLRPC.TL_emojiKeyword keyword = new TLRPC.TL_emojiKeyword();
                keyword.keyword = row[0];
                for (int i = 1; i < row.length; i++) {
                    keyword.emoticons.add(row[i]);
                }
                res.keywords.add(keyword);
            }
        }
        FlashBridge.ok(cb, res);
    }

    private interface PacksCallback {
        void onPacks(JSONArray packs, JSONArray items);
    }

    private static void packsWithItems(boolean emojiOnly, PacksCallback callback) {
        packsWithItemsMode(emojiOnly ? 1 : 0, callback);
    }

    /** mode 0 = sticker packs, 1 = custom-emoji packs, 2 = all
     *  (recent/faved/saved resolution must see every kind). The old
     *  unfiltered query leaked custom-emoji packs into sticker
     *  search/suggestions and sticker packs into emoji search. */
    private static void packsWithItemsMode(int mode, PacksCallback callback) {
        String query = "is_active=eq.true&select=*&order=title.asc"
                + (mode == 1 ? "&kind=eq.custom_emoji"
                        : mode == 0 ? "&kind=neq.custom_emoji" : "");
        FlashBridge.client().select("sticker_packs", query,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray packs) {
                        if (packs.length() == 0) {
                            callback.onPacks(packs, new JSONArray());
                            return;
                        }
                        StringBuilder ids = new StringBuilder();
                        for (int i = 0; i < packs.length(); i++) {
                            JSONObject row = packs.optJSONObject(i);
                            if (row == null) continue;
                            if (ids.length() > 0) ids.append(",");
                            ids.append(row.optString("id"));
                        }
                        selectItems("pack_id=in.(" + ids + ")"
                                        + "&select=*&order=sort_order.asc",
                                items -> callback.onPacks(packs, items));
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onPacks(new JSONArray(), new JSONArray());
                    }
                });
    }

    private static TLRPC.TL_stickerSetFullCovered coveredSet(
            JSONObject pack, JSONArray items) {
        TLRPC.TL_stickerSetFullCovered set =
                new TLRPC.TL_stickerSetFullCovered();
        set.set = toStickerSet(pack);
        boolean customEmoji = "custom_emoji".equals(pack.optString("kind", ""));
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null
                    || !pack.optString("id").equals(item.optString("pack_id"))) {
                continue;
            }
            TLRPC.TL_document document =
                    itemDocument(item, customEmoji, pack);
            if (document == null) continue;
            set.documents.add(document);
            if (set.cover == null) set.cover = document;
            set.covers.add(document);
            String emoticon = item.optString("emoji", "");
            TLRPC.TL_stickerPack stickerPack = null;
            for (TLRPC.TL_stickerPack existing : set.packs) {
                if (existing.emoticon.equals(emoticon)) {
                    stickerPack = existing;
                    break;
                }
            }
            if (stickerPack == null) {
                stickerPack = new TLRPC.TL_stickerPack();
                stickerPack.emoticon = emoticon;
                set.packs.add(stickerPack);
            }
            stickerPack.documents.add(document.id);
        }
        set.set.count = set.documents.size();
        return set;
    }

    private static void searchStickerSets(String q, boolean emojiOnly,
                                          RequestDelegate cb) {
        packsWithItems(emojiOnly, (packs, items) -> packStates(states -> {
            TLRPC.TL_messages_foundStickerSets res =
                    new TLRPC.TL_messages_foundStickerSets();
            String needle = q == null ? "" : q.trim().toLowerCase();
            for (int i = 0; i < packs.length(); i++) {
                JSONObject pack = packs.optJSONObject(i);
                if (pack == null) continue;
                String haystack = (pack.optString("title", "") + " "
                        + pack.optString("slug", "") + " "
                        + pack.optString("short_name", "") + " "
                        + pack.optString("description", "")).toLowerCase();
                if (!needle.isEmpty() && !haystack.contains(needle)) continue;
                TLRPC.TL_stickerSetFullCovered set = coveredSet(pack, items);
                set.set = toStickerSet(pack, stateOf(pack, states));
                set.set.count = set.documents.size();
                if (!set.documents.isEmpty()) res.sets.add(set);
            }
            res.hash = idsHash(packIds(packs));
            FlashBridge.ok(cb, res);
        }));
    }

    private static void searchStickers(String q, String emoticon,
                                       boolean emojis, RequestDelegate cb) {
        java.util.Set<String> wanted = new HashSet<>();
        if (emoticon != null && !emoticon.isEmpty()) wanted.add(emoticon);
        if (q != null && !q.trim().isEmpty()) {
            wanted.add(q.trim());
            for (String[] row : EMOJI_KEYWORDS) {
                if (row[0].equalsIgnoreCase(q.trim())) {
                    for (int k = 1; k < row.length; k++) wanted.add(row[k]);
                }
            }
        }
        packsWithItems(emojis, (packs, items) -> {
            TLRPC.TL_messages_foundStickers res =
                    new TLRPC.TL_messages_foundStickers();
            java.util.HashMap<String, JSONObject> packById =
                    new java.util.HashMap<>();
            for (int i = 0; i < packs.length(); i++) {
                JSONObject pack = packs.optJSONObject(i);
                if (pack != null) packById.put(pack.optString("id"), pack);
            }
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                if (!wanted.isEmpty()
                        && !wanted.contains(item.optString("emoji", ""))) {
                    JSONObject ownerPack =
                            packById.get(item.optString("pack_id"));
                    String needle = q == null ? ""
                            : q.trim().toLowerCase();
                    boolean titleMatch = ownerPack != null
                            && !needle.isEmpty()
                            && (ownerPack.optString("title", "")
                                    + " " + ownerPack.optString(
                                            "description", ""))
                                    .toLowerCase().contains(needle);
                    if (!titleMatch) continue;
                }
                JSONObject pack = packById.get(item.optString("pack_id"));
                boolean customEmoji = pack != null && "custom_emoji"
                        .equals(pack.optString("kind", ""));
                TLRPC.TL_document document =
                        itemDocument(item, customEmoji, pack);
                if (document != null) res.stickers.add(document);
            }
            ArrayList<Long> hashIds = new ArrayList<>();
            for (TLRPC.Document doc : res.stickers) hashIds.add(doc.id);
            res.hash = idsHash(hashIds);
            FlashBridge.ok(cb, res);
        });
    }

    private static void stickersByEmoticon(String emoticon,
                                           RequestDelegate cb) {
        packsWithItems(false, (packs, items) -> {
            TLRPC.TL_messages_stickers res = new TLRPC.TL_messages_stickers();
            java.util.HashMap<String, JSONObject> packById =
                    new java.util.HashMap<>();
            for (int i = 0; i < packs.length(); i++) {
                JSONObject pack = packs.optJSONObject(i);
                if (pack != null) packById.put(pack.optString("id"), pack);
            }
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                if (emoticon != null && !emoticon.isEmpty()
                        && !emoticon.equals(item.optString("emoji", ""))) {
                    continue;
                }
                JSONObject pack = packById.get(item.optString("pack_id"));
                boolean customEmoji = pack != null && "custom_emoji"
                        .equals(pack.optString("kind", ""));
                TLRPC.TL_document document =
                        itemDocument(item, customEmoji, pack);
                if (document != null) res.stickers.add(document);
            }
            ArrayList<Long> hashIds = new ArrayList<>();
            for (TLRPC.Document doc : res.stickers) hashIds.add(doc.id);
            res.hash = idsHash(hashIds);
            FlashBridge.ok(cb, res);
        });
    }

    /** Recent / faved / saved-GIF entries are stored as document
     *  snapshots (id + file reference fields), not bare ids. A bare
     *  id only resolved for pack items: a saved GIF or a non-pack
     *  sticker (maker/upload/forward) silently vanished from the
     *  original Recent/Favorites/GIF tabs on every device. The
     *  InputDocument file_reference already carries bucket/path/
     *  mime/dims/name, so the snapshot needs no extra fetch.
     *  Legacy numeric entries still resolve via pack items. */
    private static void rememberDocumentId(String key,
                                           TLRPC.InputDocument input,
                                           boolean remove,
                                           RequestDelegate cb) {
        long documentId = input == null ? 0 : input.id;
        int limit = "faved_stickers".equals(key) ? 10
                : "saved_gifs".equals(key) ? 400 : 30;
        mutateSettings(settings -> {
            try {
                JSONArray current = settings.optJSONArray(key);
                JSONArray next = new JSONArray();
                if (!remove && documentId != 0) {
                    JSONObject entry = new JSONObject()
                            .put("id", documentId)
                            .put("ts", System.currentTimeMillis() / 1000);
                    String[] ref = FlashFiles.parseReference(
                            input.file_reference);
                    if (ref != null) {
                        String kind = "saved_gifs".equals(key) ? "gif"
                                : "recent_stickers".equals(key)
                                        || "faved_stickers".equals(key)
                                        ? "sticker" : "file";
                        JSONObject media = FlashFiles.mediaJson(ref[0],
                                ref[1], ref[2], parseInt(ref[4]),
                                parseInt(ref[5]), parseLong(ref[6]),
                                parseLong(ref[3]), ref[7], kind);
                        media.put("kind", FlashFiles.effectiveKind(
                                media, kind));
                        entry.put("media", media);
                    }
                    next.put(entry);
                }
                if (current != null) {
                    for (int i = 0; i < current.length()
                            && next.length() < limit; i++) {
                        Object value = current.opt(i);
                        long existingId = value instanceof JSONObject
                                ? ((JSONObject) value).optLong("id", 0)
                                : current.optLong(i, 0);
                        if (existingId != 0 && existingId != documentId) {
                            next.put(value);
                        }
                    }
                }
                settings.put(key, next);
            } catch (Exception ignored) {}
        }, () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
    }

    private interface DocumentsCallback {
        void onDocuments(ArrayList<TLRPC.TL_document> documents,
                         ArrayList<Integer> dates);
    }

    private static void documentsByIds(JSONArray ids,
                                       DocumentsCallback done) {
        packsWithItemsMode(2, (packs, items) -> {
            java.util.HashMap<Long, TLRPC.TL_document> byId =
                    new java.util.HashMap<>();
            java.util.HashMap<String, JSONObject> packById =
                    new java.util.HashMap<>();
            for (int i = 0; i < packs.length(); i++) {
                JSONObject pack = packs.optJSONObject(i);
                if (pack != null) packById.put(pack.optString("id"), pack);
            }
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                JSONObject pack = packById.get(item.optString("pack_id"));
                boolean customEmoji = pack != null && "custom_emoji"
                        .equals(pack.optString("kind", ""));
                TLRPC.TL_document document =
                        itemDocument(item, customEmoji, pack);
                if (document != null) byId.put(document.id, document);
            }
            ArrayList<TLRPC.TL_document> result = new ArrayList<>();
            ArrayList<Integer> dates = new ArrayList<>();
            int now = (int) (System.currentTimeMillis() / 1000);
            if (ids != null) {
                for (int i = 0; i < ids.length(); i++) {
                    Object value = ids.opt(i);
                    long id = value instanceof JSONObject
                            ? ((JSONObject) value).optLong("id", 0)
                            : ids.optLong(i, 0);
                    int ts = value instanceof JSONObject
                            ? ((JSONObject) value).optInt("ts", now) : now;
                    TLRPC.TL_document document = byId.get(id);
                    if (document == null
                            && value instanceof JSONObject) {
                        JSONObject media = ((JSONObject) value)
                                .optJSONObject("media");
                        if (media != null) {
                            document = FlashFiles.document(media);
                            if (document != null && id != 0) {
                                document.id = id;
                                document.access_hash = id;
                            }
                        }
                    }
                    if (document != null) {
                        result.add(document);
                        dates.add(ts > 0 ? ts : now);
                    }
                }
            }
            done.onDocuments(result, dates);
        });
    }

    private static void recentStickers(TLObject request, RequestDelegate cb) {
        if (request instanceof TLRPC.TL_messages_getArchivedStickers) {
            TLRPC.TL_messages_getArchivedStickers req =
                    (TLRPC.TL_messages_getArchivedStickers) request;
            String query = "is_active=eq.true&select=*&order=title.asc"
                    + (req.emojis ? "&kind=eq.custom_emoji"
                            : req.masks ? "&kind=eq.masks"
                            : "&kind=neq.custom_emoji");
            FlashBridge.client().select("sticker_packs", query,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            packStates(states -> {
                                TLRPC.TL_messages_archivedStickers res =
                                        new TLRPC.TL_messages_archivedStickers();
                                for (int i = 0; i < rows.length(); i++) {
                                    JSONObject row = rows.optJSONObject(i);
                                    if (row == null || !"archived".equals(
                                            stateOf(row, states))) continue;
                                    TLRPC.TL_stickerSetFullCovered set =
                                            new TLRPC.TL_stickerSetFullCovered();
                                    set.set = toStickerSet(row, "archived");
                                    res.sets.add(set);
                                }
                                res.count = res.sets.size();
                                FlashBridge.ok(cb, res);
                            });
                        }
                        @Override public void onError(int code, String msg) {
                            TLRPC.TL_messages_archivedStickers res =
                                    new TLRPC.TL_messages_archivedStickers();
                            res.count = 0;
                            FlashBridge.ok(cb, res);
                        }
                    });
            return;
        }
        String key = request instanceof TLRPC.TL_messages_getFavedStickers
                ? "faved_stickers" : "recent_stickers";
        getSettings(settings -> documentsByIds(settings.optJSONArray(key),
                (documents, dates) -> {
                    ArrayList<Long> hashIds = new ArrayList<>();
                    for (TLRPC.TL_document doc : documents) {
                        hashIds.add(doc.id);
                    }
                    if ("faved_stickers".equals(key)) {
                        TLRPC.TL_messages_favedStickers res =
                                new TLRPC.TL_messages_favedStickers();
                        res.hash = idsHash(hashIds);
                        res.stickers.addAll(documents);
                        FlashBridge.ok(cb, res);
                    } else {
                        TLRPC.TL_messages_recentStickers res =
                                new TLRPC.TL_messages_recentStickers();
                        res.hash = idsHash(hashIds);
                        res.stickers.addAll(documents);
                        res.dates.addAll(dates);
                        FlashBridge.ok(cb, res);
                    }
                }));
    }

    private static void savedGifs(RequestDelegate cb) {
        getSettings(settings -> documentsByIds(
                settings.optJSONArray("saved_gifs"), (documents, dates) -> {
                    TLRPC.TL_messages_savedGifs res =
                            new TLRPC.TL_messages_savedGifs();
                    ArrayList<Long> hashIds = new ArrayList<>();
                    for (TLRPC.TL_document doc : documents) {
                        // Saved tab shows GIFs only, typed as GIFs.
                        hashIds.add(doc.id);
                    }
                    res.hash = idsHash(hashIds);
                    res.gifs.addAll(documents);
                    FlashBridge.ok(cb, res);
                }));
    }

    // The original Telegram standard reaction set, in the original
    // order (same list FlashChats served before this handler shadowed
    // it). Naruto 2026-12-21: standard emojis alongside Flash Emoji,
    // never instead of it.
    static final String[] STANDARD_REACTIONS = {
            "\u2764", "\uD83D\uDC4D", "\uD83D\uDC4E", "\uD83D\uDD25",
            "\uD83E\uDD70", "\uD83D\uDC4F", "\uD83D\uDE01",
            "\uD83E\uDD14", "\uD83E\uDD2F", "\uD83D\uDE31",
            "\uD83E\uDD2C", "\uD83D\uDE22", "\uD83C\uDF89",
            "\uD83E\uDD29", "\uD83E\uDD2E", "\uD83D\uDCA9",
            "\uD83D\uDE4F", "\uD83D\uDC4C", "\uD83D\uDD4A",
            "\uD83E\uDD21", "\uD83E\uDD71", "\uD83E\uDD74",
            "\uD83D\uDE0D", "\uD83D\uDC33", "\u2764\u200D\uD83D\uDD25",
            "\uD83C\uDF1A", "\uD83C\uDF2D", "\uD83D\uDCAF",
            "\uD83E\uDD23", "\u26A1", "\uD83C\uDF4C",
            "\uD83C\uDFC6", "\uD83D\uDC94", "\uD83E\uDD28",
            "\uD83D\uDE10", "\uD83C\uDF53", "\uD83C\uDF7E",
            "\uD83D\uDC8B", "\uD83D\uDD95", "\uD83D\uDE08",
            "\uD83D\uDE34", "\uD83D\uDE2D", "\uD83E\uDD13",
            "\uD83D\uDC7B", "\uD83D\uDC68\u200D\uD83D\uDCBB",
            "\uD83D\uDC40", "\uD83C\uDF83", "\uD83D\uDE48",
            "\uD83D\uDE07", "\uD83D\uDE28", "\uD83E\uDD1D",
            "\u270D", "\uD83E\uDD17", "\uD83E\uDEE1",
            "\uD83C\uDF85", "\uD83C\uDF84", "\u2603",
            "\uD83D\uDC85", "\uD83E\uDD2A", "\uD83D\uDDFF",
            "\uD83C\uDD92", "\uD83D\uDC98", "\uD83D\uDE49",
            "\uD83E\uDD84", "\uD83D\uDE18", "\uD83D\uDC8A",
            "\uD83D\uDE4A", "\uD83D\uDE0E", "\uD83D\uDC7E",
            "\uD83E\uDD37\u200D\u2642", "\uD83E\uDD37",
            "\uD83E\uDD37\u200D\u2640", "\uD83D\uDE21"};

    /** Reaction emoticons compare without U+FE0F (\u2764 vs \u2764\uFE0F). */
    static String normalizeReaction(String emoticon) {
        return emoticon == null ? "" : emoticon.replace("\uFE0F", "");
    }

    private static boolean isSpecialReactionItem(JSONObject item) {
        JSONObject pack = item == null ? null
                : item.optJSONObject("sticker_packs");
        return pack != null && "flash_special_reactions".equals(
                pack.optString("slug", ""));
    }

    private static void availableReactions(RequestDelegate cb) {
        // Full original standard set first, exact original order,
        // always the bundled standard emoji drawable: pack twins
        // (gift art keyed to a standard emoticon) used to replace
        // e.g. the heart/lightning with custom art, so the channel
        // Reactions screen showed a few ugly custom spans instead
        // of the original set (2026-12-22 screenshot). Standard
        // reactions carry a TL_documentEmpty with a stable unique
        // id (the editor keys selection by activate_animation.id).
        // Special gift-like reactions (flash_special_reactions
        // pack, v61) and other custom emoticons follow as custom
        // reactions; premium flag from the pack item.
        emojiItems(items -> {
            // Best pack document per emoticon: special pack wins,
            // then free beats premium.
            java.util.HashMap<String, JSONObject> best =
                    new java.util.HashMap<>();
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                String emoticon = normalizeReaction(
                        item.optString("emoji", ""));
                if (emoticon.isEmpty()) continue;
                JSONObject current = best.get(emoticon);
                if (current == null
                        || (isSpecialReactionItem(item)
                            && !isSpecialReactionItem(current))
                        || (!current.optBoolean("is_free", true)
                            && item.optBoolean("is_free", true)
                            && isSpecialReactionItem(item)
                                == isSpecialReactionItem(current))) {
                    best.put(emoticon, item);
                }
            }
            TLRPC.TL_messages_availableReactions res =
                    new TLRPC.TL_messages_availableReactions();
            java.util.Set<String> seen = new HashSet<>();
            for (int i = 0; i < STANDARD_REACTIONS.length; i++) {
                String emoticon = STANDARD_REACTIONS[i];
                seen.add(normalizeReaction(emoticon));
                // Original reaction movement: select/appear/activate/
                // effect animations are real animated documents.
                // TL_documentEmpty in every slot (the old code) made
                // reactions static and ugly. Static icon stays the
                // bundled standard emoji; animation slots use the
                // animated pack document for this emoticon when one
                // exists (tgs/webm/gif), exactly the original shape.
                JSONObject bestItem = best.get(normalizeReaction(emoticon));
                TLRPC.Document anim = bestItem != null
                        && isAnimatedItem(bestItem)
                        ? itemDocument(bestItem, true) : null;
                res.reactions.add(availableReaction(emoticon, null,
                        false, 0x464C0000L + i + 1, anim));
            }
            // Special/custom emoticons beyond the standard set.
            // Special pack first (its order), then the rest.
            for (int pass = 0; pass < 2; pass++) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item == null) continue;
                    if ((pass == 0) != isSpecialReactionItem(item)) {
                        continue;
                    }
                    String emoticon = normalizeReaction(
                            item.optString("emoji", ""));
                    if (emoticon.isEmpty()
                            || !seen.add(emoticon)) continue;
                    JSONObject chosen = best.get(emoticon);
                    TLRPC.Document document = chosen == null ? null
                            : itemDocument(chosen, true);
                    if (document == null) continue;
                    res.reactions.add(availableReaction(emoticon,
                            document,
                            !chosen.optBoolean("is_free", true), 0,
                            document));
                }
            }
            // Versioned hash: caches written by the pack-twin
            // handler must be replaced, not kept as not-modified.
            res.hash = (int) idsHash(statusIdsFromReactions(res))
                    ^ 0x040862;
            FlashBridge.ok(cb, res);
        });
    }

    private static boolean isAnimatedItem(JSONObject item) {
        String mime = item.optString("mime_type", "").toLowerCase();
        String path = item.optString("path", "").toLowerCase();
        return mime.contains("tgsticker") || mime.contains("tgsdice")
                || "video/webm".equals(mime) || "image/gif".equals(mime)
                || path.endsWith(".tgs") || path.endsWith(".webm")
                || path.endsWith(".gif");
    }

    private static TLRPC.TL_availableReaction availableReaction(
            String emoticon, TLRPC.Document document, boolean premium,
            long emptyId, TLRPC.Document animDocument) {
        TLRPC.TL_availableReaction reaction =
                new TLRPC.TL_availableReaction();
        reaction.reaction = emoticon;
        reaction.title = emoticon;
        reaction.premium = premium;
        if (document == null) {
            TLRPC.TL_documentEmpty empty = new TLRPC.TL_documentEmpty();
            empty.id = emptyId;
            document = empty;
        }
        TLRPC.Document anim = animDocument != null
                ? animDocument : document;
        reaction.static_icon = document;
        reaction.select_animation = anim;
        reaction.appear_animation = anim;
        reaction.activate_animation = anim;
        reaction.effect_animation = anim;
        reaction.around_animation = anim;
        reaction.center_icon = anim;
        reaction.flags |= 1 << 1; // around + center present
        if (premium) reaction.flags |= 1 << 2;
        return reaction;
    }

    private static ArrayList<Long> statusIdsFromReactions(
            TLRPC.TL_messages_availableReactions res) {
        ArrayList<Long> ids = new ArrayList<>();
        for (TLRPC.TL_availableReaction reaction : res.reactions) {
            if (reaction.static_icon != null) ids.add(reaction.static_icon.id);
        }
        return ids;
    }

    // Group/channel allowed reactions (original Reactions
    // screens). Single server write (v61
    // flash_set_chat_reactions): admin-checked, validates every
    // standard/special reaction, clamps the distinct cap to
    // 1..11, and writes json + reactions_limit +
    // paid_reactions_enabled + reactions_enabled together. The
    // previous writers split json/columns and disagreed, so
    // reopening reset the slider and paid toggle, and a second
    // divergent copy in FlashChats shadowed fixes.
    private static void setChatAvailableReactions(
            TLRPC.TL_messages_setChatAvailableReactions req,
            RequestDelegate cb) {
        final String mode;
        final JSONArray reactions = new JSONArray();
        boolean allowCustom = true;
        if (req.available_reactions instanceof TLRPC.TL_chatReactionsNone) {
            mode = "none";
        } else if (req.available_reactions
                instanceof TLRPC.TL_chatReactionsSome) {
            mode = "some";
            for (TLRPC.Reaction reaction : ((TLRPC.TL_chatReactionsSome)
                    req.available_reactions).reactions) {
                if (reaction instanceof TLRPC.TL_reactionEmoji) {
                    reactions.put(normalizeReaction(
                            ((TLRPC.TL_reactionEmoji) reaction)
                                    .emoticon));
                } else if (reaction
                        instanceof TLRPC.TL_reactionCustomEmoji) {
                    reactions.put("custom:" + ((TLRPC
                            .TL_reactionCustomEmoji) reaction)
                            .document_id);
                }
            }
        } else {
            mode = "all";
            if (req.available_reactions
                    instanceof TLRPC.TL_chatReactionsAll) {
                allowCustom = ((TLRPC.TL_chatReactionsAll)
                        req.available_reactions).allow_custom;
            }
        }
        final boolean allowCustomFinal = allowCustom;
        final int limit = (req.flags & 1) != 0
                ? Math.max(1, Math.min(11, req.reactions_limit)) : 11;
        final boolean paid = (req.flags & 2) != 0 && req.paid_enabled;
        FlashBridge.resolveChat(req.peer, new FlashBridge.ChatResolver() {
            @Override public void onChat(String chatUuid,
                                         TLRPC.Peer peer) {
                try {
                    FlashBridge.client().rpc(
                            "flash_set_chat_reactions",
                            new JSONObject()
                                    .put("p_chat", chatUuid)
                                    .put("p_mode", mode)
                                    .put("p_reactions", reactions)
                                    .put("p_limit", limit)
                                    .put("p_paid", paid)
                                    .put("p_allow_custom",
                                            allowCustomFinal),
                            new FlashSupabaseClient
                                    .Callback<JSONArray>() {
                                @Override public void onSuccess(
                                        JSONArray rows) {
                                    FlashBridge.ok(cb,
                                            new TLRPC.TL_updates());
                                }
                                @Override public void onError(
                                        int code, String msg) {
                                    FlashBridge.err(cb, 403,
                                            msg != null && msg.contains(
                                                    "CHAT_ADMIN_REQUIRED")
                                                    ? "CHAT_ADMIN_REQUIRED"
                                                    : "REACTIONS_TOO_MANY");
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
    }

    private static void recentReactions(RequestDelegate cb) {
        getSettings(settings -> {
            TLRPC.TL_messages_reactions res = new TLRPC.TL_messages_reactions();
            JSONArray recent = settings.optJSONArray("recent_reactions");
            java.util.Set<String> seen = new HashSet<>();
            if (recent != null) {
                for (int i = 0; i < recent.length(); i++) {
                    String value = recent.optString(i, "");
                    if (value.isEmpty() || !seen.add(value)) continue;
                    if (value.startsWith("custom:")) {
                        TLRPC.TL_reactionCustomEmoji reaction =
                                new TLRPC.TL_reactionCustomEmoji();
                        try {
                            reaction.document_id =
                                    Long.parseLong(value.substring(7));
                        } catch (Exception ignored) { continue; }
                        res.reactions.add(reaction);
                    } else {
                        TLRPC.TL_reactionEmoji reaction =
                                new TLRPC.TL_reactionEmoji();
                        reaction.emoticon = value;
                        res.reactions.add(reaction);
                    }
                }
            }
            // Default top reactions from our catalog when no recents.
            if (res.reactions.isEmpty()) {
                for (String emoticon : new String[]{"❤", "⭐", "🔥", "👑",
                        "💎", "⚡", "🏆", "🌹"}) {
                    TLRPC.TL_reactionEmoji reaction =
                            new TLRPC.TL_reactionEmoji();
                    reaction.emoticon = emoticon;
                    res.reactions.add(reaction);
                }
            }
            res.hash = res.reactions.size();
            FlashBridge.ok(cb, res);
        });
    }
}





