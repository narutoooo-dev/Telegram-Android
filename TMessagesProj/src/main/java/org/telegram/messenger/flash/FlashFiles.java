package org.telegram.messenger.flash;

import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLRPC;

import java.io.ByteArrayOutputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Original upload/download TL backed by Supabase Storage. */
public final class FlashFiles {
    // 8: avatars/thumbs/media ranges download in parallel on chat
    // and profile entry; 4 serialised them behind uploads.
    private static final ExecutorService POOL = Executors.newFixedThreadPool(8);
    private static final Map<String, java.util.List<RequestDelegate>>
            downloadWaiters = new ConcurrentHashMap<>();
    // Upload parts are per account+file: the same file_id in two
    // accounts must never assemble into each other's upload.
    private static final Map<String, TreeMap<Integer, byte[]>> PARTS = new ConcurrentHashMap<>();
    private static final Map<String, Integer> TOTALS = new ConcurrentHashMap<>();

    private static String partKey(long fileId) {
        return FlashBridge.currentAccount() + ":" + fileId;
    }

    /** Pool work re-binds the account that asked for it: an upload /
     *  download for a background account must use THAT account's
     *  token and premium state, never the selected account's. */
    private static void executeBound(Runnable task) {
        final int account = FlashBridge.currentAccount();
        POOL.execute(() -> FlashSupabaseClient.withAccount(account, task));
    }

    private FlashFiles() {}

    public interface BytesCallback {
        void onBytes(byte[] bytes);
        void onError();
    }

    public static boolean handle(Object object, RequestDelegate cb) {
        if (object instanceof TLRPC.TL_upload_saveFilePart) {
            TLRPC.TL_upload_saveFilePart req = (TLRPC.TL_upload_saveFilePart) object;
            savePart(req.file_id, req.file_part, -1, req.bytes);
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (object instanceof TLRPC.TL_upload_saveBigFilePart) {
            TLRPC.TL_upload_saveBigFilePart req = (TLRPC.TL_upload_saveBigFilePart) object;
            savePart(req.file_id, req.file_part, req.file_total_parts, req.bytes);
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (object instanceof TLRPC.TL_upload_getFile) {
            download((TLRPC.TL_upload_getFile) object, cb);
            return true;
        }
        if (object instanceof TLRPC.TL_upload_getWebFile) {
            FlashBridge.err(cb, 404, "FILE_REFERENCE_EXPIRED");
            return true;
        }
        return false;
    }

    private static void savePart(long fileId, int part, int total, NativeByteBuffer buffer) {
        try {
            byte[] bytes = new byte[buffer.limit()];
            java.nio.ByteBuffer duplicate = buffer.buffer.duplicate();
            duplicate.position(0);
            duplicate.limit(buffer.limit());
            duplicate.get(bytes);
            PARTS.computeIfAbsent(partKey(fileId), k -> new TreeMap<>()).put(part, bytes);
            if (total > 0) TOTALS.put(partKey(fileId), total);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    public static byte[] assemble(TLRPC.InputFile file) {
        if (file == null) return null;
        TreeMap<Integer, byte[]> parts = PARTS.get(partKey(file.id));
        if (parts == null || parts.isEmpty()) return null;
        // Big-file uploads declare their part count; assembling a
        // partial set stored a truncated photo/video that then failed
        // to open everywhere. Fail the send instead (parts are kept,
        // so the original retry can complete the upload).
        Integer total = TOTALS.get(partKey(file.id));
        if (total != null && total > 0 && parts.size() < total) return null;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (Map.Entry<Integer, byte[]> entry : parts.entrySet()) {
                out.write(entry.getValue());
            }
            return out.toByteArray();
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    public static void forget(TLRPC.InputFile file) {
        if (file == null) return;
        PARTS.remove(partKey(file.id));
        TOTALS.remove(partKey(file.id));
    }

    public static String extension(String name, String mime) {
        if (name != null) {
            int dot = name.lastIndexOf('.');
            if (dot >= 0 && dot < name.length() - 1) {
                return name.substring(dot).toLowerCase();
            }
        }
        if (mime == null) return ".bin";
        if (mime.contains("jpeg") || mime.contains("jpg")) return ".jpg";
        if (mime.contains("png")) return ".png";
        if (mime.contains("webp")) return ".webp";
        if (mime.contains("gif")) return ".gif";
        if (mime.contains("mp4")) return ".mp4";
        if (mime.contains("webm")) return ".webm";
        if (mime.contains("ogg")) return ".ogg";
        if (mime.contains("mpeg") && mime.startsWith("audio")) return ".mp3";
        if (mime.contains("pdf")) return ".pdf";
        if (mime.contains("tgsticker")) return ".tgs";
        return ".bin";
    }

    public static String mime(String name, String fallback) {
        // Normalize the non-standard audio/mp3 some pickers/storage
        // rows carry, and never let a generic octet-stream hide a
        // song: the original isMusicDocument keys off the audio
        // attribute, which document() only adds for audio/*, so an
        // mp3 stored as octet-stream rendered as a plain file and
        // the player never started (2026-12-25).
        String fb = fallback == null ? ""
                : fallback.split(";")[0].trim().toLowerCase();
        if ("audio/mp3".equals(fb) || "audio/x-mpeg".equals(fb)) {
            return "audio/mpeg";
        }
        if (!fb.isEmpty() && !"application/octet-stream".equals(fb)
                && !"binary/octet-stream".equals(fb)) {
            return fb;
        }
        String ext = extension(name, null);
        switch (ext) {
            case ".jpg": case ".jpeg": return "image/jpeg";
            case ".png": return "image/png";
            case ".webp": return "image/webp";
            case ".gif": return "image/gif";
            case ".mp4": return "video/mp4";
            case ".webm": return "video/webm";
            case ".ogg": case ".opus": return "audio/ogg";
            case ".mp3": return "audio/mpeg";
            case ".m4a": return "audio/mp4";
            case ".aac": return "audio/aac";
            case ".flac": return "audio/flac";
            case ".wav": return "audio/wav";
            case ".pdf": return "application/pdf";
            case ".tgs": return "application/x-tgsticker";
            default: return fb.isEmpty()
                    ? "application/octet-stream" : fb;
        }
    }

    public static void upload(String bucket, String path, byte[] bytes, String mime,
                              Runnable done, Runnable error) {
        executeBound(() -> {
            try {
                FlashBridge.client().rawBytes("POST",
                        FlashServerConfig.STORAGE_URL + "/object/" + bucket + "/" + path,
                        bytes, mime == null ? "application/octet-stream" : mime, true, null);
                if (done != null) done.run();
            } catch (Exception e) {
                FileLog.e(e);
                if (error != null) error.run();
            }
        });
    }

    /** Best-effort storage delete (own-folder objects only, per RLS). */
    public static void delete(String bucket, String path) {
        if (path == null || path.isEmpty()) return;
        executeBound(() -> {
            try {
                FlashBridge.client().rawBytes("DELETE",
                        FlashServerConfig.STORAGE_URL + "/object/" + bucket
                                + "/" + path,
                        null, null, true, null);
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
    }

    public static String newPath(String prefix, String name, String mime) {
        return prefix + "/" + UUID.randomUUID() + extension(name, mime);
    }

    public static byte[] reference(String bucket, String path, String mime, long size,
                                   int width, int height, long durationMs, String name) {
        try {
            String value = "flash1|" + enc(bucket) + "|" + enc(path) + "|" + enc(mime)
                    + "|" + size + "|" + width + "|" + height + "|" + durationMs
                    + "|" + enc(name);
            return value.getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            return new byte[0];
        }
    }

    public static String[] parseReference(byte[] reference) {
        if (reference == null || reference.length == 0) return null;
        try {
            String value = new String(reference, StandardCharsets.UTF_8);
            if (!value.startsWith("flash1|")) return null;
            String[] raw = value.split("\\|", -1);
            if (raw.length < 9) return null;
            String[] result = new String[8];
            result[0] = dec(raw[1]);
            result[1] = dec(raw[2]);
            result[2] = dec(raw[3]);
            result[3] = raw[4];
            result[4] = raw[5];
            result[5] = raw[6];
            result[6] = raw[7];
            result[7] = dec(raw[8]);
            return result;
        } catch (Exception e) {
            return null;
        }
    }

    private static String enc(String value) throws Exception {
        return URLEncoder.encode(value == null ? "" : value, "UTF-8");
    }

    private static String dec(String value) throws Exception {
        return URLDecoder.decode(value == null ? "" : value, "UTF-8");
    }

    public static long stableId(String value) {
        if (value == null) return 1;
        long hash = 1469598103934665603L;
        for (int i = 0; i < value.length(); i++) {
            hash ^= value.charAt(i);
            hash *= 1099511628211L;
        }
        hash &= (1L << 53) - 1;
        return hash == 0 ? 1 : hash;
    }

    public static JSONObject mediaJson(String bucket, String path, String mime,
                                       int width, int height, long durationMs,
                                       long size, String name, String kind) {
        try {
            return new JSONObject()
                    .put("bucket", bucket).put("path", path).put("mime", mime)
                    .put("width", width).put("height", height)
                    .put("duration_ms", durationMs).put("size_bytes", size)
                    .put("file_name", name == null ? "" : name)
                    .put("kind", kind == null ? "" : kind);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    public static TLRPC.TL_photo photo(JSONObject media) {
        if (media == null || media.optString("path", "").isEmpty()) return null;
        String bucket = media.optString("bucket", "media");
        String path = media.optString("path");
        String mime = media.optString("mime", "image/jpeg");
        long size = media.optLong("size_bytes", 0);
        int width = Math.max(1, media.optInt("width", 720));
        int height = Math.max(1, media.optInt("height", 720));
        TLRPC.TL_photo photo = new TLRPC.TL_photo();
        photo.id = stableId(bucket + "/" + path);
        photo.access_hash = photo.id;
        photo.file_reference = reference(bucket, path, mime, size, width, height,
                media.optLong("duration_ms", 0), media.optString("file_name", ""));
        photo.date = (int) (System.currentTimeMillis() / 1000);
        photo.dc_id = 1;
        TLRPC.TL_photoSize photoSize = new TLRPC.TL_photoSize();
        photoSize.type = "x";
        photoSize.w = width;
        photoSize.h = height;
        photoSize.size = (int) Math.min(Integer.MAX_VALUE, Math.max(1, size));
        photoSize.location = location(photo.file_reference, photo.id);
        photo.sizes.add(photoSize);
        // Animated profile photo (original TL_photo.video_sizes):
        // without it the original profile/chat-list avatar has no
        // video to play and stays a static frame.
        String videoPath = media.optString("video_path", "");
        if (!videoPath.isEmpty()) {
            TLRPC.TL_videoSize videoSize = new TLRPC.TL_videoSize();
            videoSize.type = "u";
            videoSize.w = width;
            videoSize.h = height;
            videoSize.size = (int) Math.min(Integer.MAX_VALUE,
                    Math.max(1, media.optLong("video_size_bytes", 1)));
            videoSize.video_start_ts =
                    media.optDouble("video_start_ts", 0);
            videoSize.location = location(reference(
                    media.optString("video_bucket", bucket), videoPath,
                    media.optString("video_mime", "video/mp4"),
                    media.optLong("video_size_bytes", 0),
                    width, height, 0, "avatar.mp4"),
                    stableId("avatar-video/" + videoPath));
            photo.video_sizes.add(videoSize);
            photo.flags |= 1 << 1; // video_sizes present
        }
        return photo;
    }

    /** Canonical sticker/GIF typing, one place for send, receive,
     *  history, realtime, search, dialog preview, forward, edit and
     *  secret resend. The stored kind alone was not truthful: pack
     *  stickers arrived as kind=custom_emoji/file/photo (mime
     *  x-tgsticker / webp / webm), searched GIFs as file/video, and
     *  the original MessageObject typing keys off mime + attributes,
     *  so those rows rendered and previewed as ordinary messages.
     *  Mime/path evidence wins over a mistyped stored kind; an
     *  explicit sticker/custom_emoji/gif kind wins over a generic
     *  mime. A plain webp photo stays a photo unless sticker
     *  evidence (kind, emoji, stickerset) is present. */
    public static String effectiveKind(JSONObject media, String fallback) {
        String kind = media == null ? null
                : media.optString("kind", "");
        if (kind == null || kind.isEmpty() || "null".equals(kind)) {
            kind = fallback;
        }
        if (kind == null) kind = "";
        String mime = media == null ? ""
                : media.optString("mime",
                        media.optString("mime_type", ""))
                        .split(";")[0].trim().toLowerCase();
        String path = media == null ? ""
                : media.optString("path", "").toLowerCase();
        if (mime.isEmpty()) {
            if (path.endsWith(".tgs")) mime = "application/x-tgsticker";
            else if (path.endsWith(".gif")) mime = "image/gif";
            else if (path.endsWith(".webp")) mime = "image/webp";
            else if (path.endsWith(".webm")) mime = "video/webm";
        }
        boolean stickerEvidence = "sticker".equals(kind)
                || "custom_emoji".equals(kind)
                || (media != null
                    && !media.optString("emoji", "").isEmpty()
                    && (media.optLong("stickerset_id", 0) != 0
                        || !media.optString(
                                "stickerset_short_name", "").isEmpty()));
        if ("application/x-tgsticker".equals(mime)
                || "application/x-tgsdice".equals(mime)) {
            return "custom_emoji".equals(kind)
                    ? "custom_emoji" : "sticker";
        }
        if ("image/gif".equals(mime)) {
            return stickerEvidence && !"gif".equals(kind)
                    ? kind : "gif";
        }
        if ("video/webm".equals(mime) && stickerEvidence) {
            return "custom_emoji".equals(kind)
                    ? "custom_emoji" : "sticker";
        }
        if ("image/webp".equals(mime) && stickerEvidence) {
            return "custom_emoji".equals(kind)
                    ? "custom_emoji" : "sticker";
        }
        if ("gif".equals(kind) || "sticker".equals(kind)
                || "custom_emoji".equals(kind)) {
            return kind;
        }
        return kind.isEmpty() ? "file" : kind;
    }

    public static boolean isStickerKind(String kind) {
        return "sticker".equals(kind) || "custom_emoji".equals(kind);
    }

    private static TLRPC.InputStickerSet inputStickerSet(JSONObject media) {
        String shortName = media.optString("stickerset_short_name", "");
        if (!shortName.isEmpty()) {
            // Animated-sticker typing in original requires a
            // ShortName set when allowWithoutSet is false (secret
            // chats, some cells); an Empty set read as ordinary file.
            TLRPC.TL_inputStickerSetShortName set =
                    new TLRPC.TL_inputStickerSetShortName();
            set.short_name = shortName;
            return set;
        }
        long setId = media.optLong("stickerset_id", 0);
        if (setId != 0) {
            TLRPC.TL_inputStickerSetID set =
                    new TLRPC.TL_inputStickerSetID();
            set.id = setId;
            set.access_hash = setId;
            return set;
        }
        return new TLRPC.TL_inputStickerSetEmpty();
    }

    public static TLRPC.TL_document document(JSONObject media) {
        if (media == null || media.optString("path", "").isEmpty()) return null;
        String bucket = media.optString("bucket", "media");
        String path = media.optString("path");
        String name = media.optString("file_name", "");
        String mime = mime(name, media.optString("mime", ""));
        long size = media.optLong("size_bytes", 0);
        int width = media.optInt("width", 0);
        int height = media.optInt("height", 0);
        long durationMs = media.optLong("duration_ms", 0);
        String kind = effectiveKind(media, media.optString("kind", ""));
        if ("file".equals(kind) && mime.startsWith("audio/")) {
            // A song uploaded/saved as a generic file is still music
            // in the original cells, playlist and Music tab.
            kind = "audio";
        }
        if (isStickerKind(kind)) {
            if (width <= 0) width = 512;
            if (height <= 0) height = 512;
        }
        if ("gif".equals(kind)) {
            if (width <= 0) width = 320;
            if (height <= 0) height = 240;
        }
        if ("wallpaper".equals(kind)) {
            if (width <= 0) width = 720;
            if (height <= 0) height = 1280;
        }
        TLRPC.TL_document document = new TLRPC.TL_document();
        document.id = stableId(bucket + "/" + path);
        document.access_hash = document.id;
        document.file_reference = reference(bucket, path, mime, size, width, height,
                durationMs, name);
        document.date = (int) (System.currentTimeMillis() / 1000);
        document.file_name = name == null ? "" : name;
        document.mime_type = mime == null ? "application/octet-stream" : mime;
        document.size = Math.max(1, size);
        document.dc_id = 1;
        if (width > 0 && height > 0) {
            TLRPC.TL_documentAttributeImageSize imageSize =
                    new TLRPC.TL_documentAttributeImageSize();
            imageSize.w = width;
            imageSize.h = height;
            document.attributes.add(imageSize);
        }
        if (mime.startsWith("video/") || "video".equals(kind) || "video_note".equals(kind)) {
            TLRPC.TL_documentAttributeVideo video = new TLRPC.TL_documentAttributeVideo();
            video.w = Math.max(1, width);
            video.h = Math.max(1, height);
            video.duration = durationMs / 1000.0;
            video.supports_streaming = true;
            video.round_message = "video_note".equals(kind);
            document.attributes.add(video);
        }
        if (mime.startsWith("audio/") || "voice".equals(kind) || "audio".equals(kind)) {
            TLRPC.TL_documentAttributeAudio audio = new TLRPC.TL_documentAttributeAudio();
            audio.duration = (int) Math.max(1, durationMs / 1000);
            audio.voice = "voice".equals(kind);
            // Title/performer/waveform serialize only behind flag bits
            // 0/1/2; setting the fields alone dropped all three in the
            // local DB round-trip, so receivers got a flat waveform
            // bubble with no seek/progress shape (2026-12-22 voice).
            String title = media.optString("title", "");
            audio.title = title.isEmpty() ? name : title;
            if (audio.title != null && !audio.title.isEmpty()) {
                audio.flags |= 1;
            }
            String performer = media.optString("performer", "");
            if (!performer.isEmpty()) {
                audio.performer = performer;
                audio.flags |= 1 << 1;
            }
            String waveform = media.optString("waveform", "");
            if (!waveform.isEmpty()) {
                try {
                    audio.waveform = android.util.Base64.decode(
                            waveform, android.util.Base64.NO_WRAP);
                    if (audio.waveform.length > 0) audio.flags |= 1 << 2;
                } catch (Exception ignored) {}
            }
            document.attributes.add(audio);
        }
        // Stored thumbnail (video/video-note/photo cover uploaded with
        // the media): without document.thumbs the original round-video
        // and video cells had no preview frame until full download.
        String thumbPath = media.optString("thumb_path", "");
        if (!thumbPath.isEmpty()) {
            TLRPC.TL_photoSize thumb = new TLRPC.TL_photoSize();
            thumb.type = "m";
            thumb.w = Math.max(1, media.optInt("thumb_width", 320));
            thumb.h = Math.max(1, media.optInt("thumb_height", 320));
            thumb.size = (int) Math.min(Integer.MAX_VALUE,
                    Math.max(1, media.optLong("thumb_size_bytes", 1)));
            thumb.location = location(reference(
                    media.optString("thumb_bucket", bucket), thumbPath,
                    media.optString("thumb_mime", "image/jpeg"),
                    media.optLong("thumb_size_bytes", 0),
                    thumb.w, thumb.h, 0, "thumb.jpg"),
                    stableId("thumb/" + thumbPath));
            document.thumbs.add(thumb);
            document.flags |= 1; // thumbs present
        }
        if (document.thumbs.isEmpty()
                && ("application/x-tgsticker".equals(mime)
                    || "application/x-tgsdice".equals(mime))) {
            // Original isAnimatedStickerDocument requires a non-empty
            // thumbs list; pack items carry no thumb_path, so every
            // animated sticker typed as an ordinary document. The
            // thumb location is a distinct cache object pointing at
            // the same stored file; the RLottie cell loads the
            // document itself, the thumb is only its placeholder.
            TLRPC.TL_photoSize thumb = new TLRPC.TL_photoSize();
            thumb.type = "m";
            thumb.w = Math.max(1, width);
            thumb.h = Math.max(1, height);
            thumb.size = (int) Math.min(Integer.MAX_VALUE,
                    Math.max(1, size));
            thumb.location = location(reference(bucket, path,
                    "image/webp", size, thumb.w, thumb.h, 0,
                    "sticker-thumb.webp"),
                    stableId("thumb/" + bucket + "/" + path));
            document.thumbs.add(thumb);
            document.flags |= 1;
        }
        if (document.thumbs.isEmpty() && "wallpaper".equals(kind)
                && mime.startsWith("image/")) {
            TLRPC.TL_photoSize thumb = new TLRPC.TL_photoSize();
            thumb.type = "m";
            thumb.w = Math.max(1, width);
            thumb.h = Math.max(1, height);
            thumb.size = (int) Math.min(Integer.MAX_VALUE,
                    Math.max(1, size));
            thumb.location = location(reference(bucket, path, mime, size,
                    thumb.w, thumb.h, 0, name),
                    stableId("thumb/" + bucket + "/" + path));
            document.thumbs.add(thumb);
            document.flags |= 1;
        }
        if ("gif".equals(kind) || "image/gif".equals(mime)) {
            // Original GIF cells key off the animated attribute; without
            // it a GIF rendered/previewed as a plain document file.
            document.attributes.add(
                    new TLRPC.TL_documentAttributeAnimated());
        }
        if ("sticker".equals(kind)) {
            TLRPC.TL_documentAttributeSticker sticker =
                    new TLRPC.TL_documentAttributeSticker();
            sticker.alt = media.optString("emoji", "");
            sticker.mask = media.optBoolean("mask", false);
            // Real set (short name preferred): tap-to-open-pack,
            // add-pack and animated typing all key off it; the old
            // unconditional Empty set broke all three.
            sticker.stickerset = inputStickerSet(media);
            document.attributes.add(sticker);
        }
        if ("custom_emoji".equals(kind)) {
            TLRPC.TL_documentAttributeCustomEmoji emoji =
                    new TLRPC.TL_documentAttributeCustomEmoji();
            emoji.alt = media.optString("emoji", "");
            emoji.free = media.optBoolean("free", true);
            // profile-emoji: without text_color the original
            // Add-Icons (TYPE_SET_REPLY_ICON) picker filters the whole
            // pack out (MessageObject.isTextColorSet), and without a
            // stickerset the attribute serializes a null set.
            emoji.text_color = media.optBoolean("text_color", false);
            emoji.stickerset = inputStickerSet(media);
            document.attributes.add(emoji);
        }
        if (!name.isEmpty() && !isStickerKind(kind)) {
            // A filename attribute on a sticker made several
            // original surfaces (downloads, shared media, save)
            // treat it as a named file instead of a sticker.
            TLRPC.TL_documentAttributeFilename filename =
                    new TLRPC.TL_documentAttributeFilename();
            filename.file_name = name;
            document.attributes.add(filename);
        }
        return document;
    }

    public static TLRPC.MessageMedia messageMedia(JSONObject media, String kind) {
        if (media == null || media.optString("path", "").isEmpty()) return null;
        String mime = media.optString("mime", "")
                .split(";")[0].trim().toLowerCase();
        String effective = effectiveKind(media, kind);
        try { media.put("kind", effective); } catch (Exception ignored) {}
        // Parenthesised + effective-kind aware: the old precedence
        // sent every webp custom-emoji/sticker and gif-mime row
        // down the photo path or the plain-document path.
        if (!isStickerKind(effective) && !"gif".equals(effective)
                && ("photo".equals(effective)
                    || (mime.startsWith("image/")
                        && !"image/gif".equals(mime)))) {
            TLRPC.TL_messageMediaPhoto result = new TLRPC.TL_messageMediaPhoto();
            result.photo = photo(media);
            if (result.photo != null) result.flags |= 1; // photo present
            return result.photo == null ? null : result;
        }
        TLRPC.TL_messageMediaDocument result = new TLRPC.TL_messageMediaDocument();
        result.document = document(media);
        if (result.document != null) result.flags |= 1; // document present
        result.video = mime.startsWith("video/")
                && !isStickerKind(effective) && !"gif".equals(effective);
        result.round = "video_note".equals(effective);
        result.voice = "voice".equals(effective);
        return result.document == null ? null : result;
    }

    public static TLRPC.FileLocation location(byte[] reference, long id) {
        TLRPC.TL_fileLocation_layer97 location = new TLRPC.TL_fileLocation_layer97();
        location.dc_id = 1;
        location.volume_id = id;
        location.local_id = 1;
        location.secret = id;
        location.file_reference = reference;
        return location;
    }

    public static String avatarPath(String avatarUrl) {
        if (avatarUrl == null || avatarUrl.isEmpty() || "null".equals(avatarUrl)) return null;
        String value = avatarUrl;
        int marker = value.indexOf("/avatars/");
        if (marker >= 0) value = value.substring(marker + "/avatars/".length());
        int query = value.indexOf('?');
        if (query >= 0) value = value.substring(0, query);
        return value.isEmpty() ? null : value;
    }

    public static TLRPC.UserProfilePhoto userPhoto(String avatarUrl, String userUuid) {
        return userPhoto(avatarUrl, userUuid, false);
    }

    public static TLRPC.UserProfilePhoto userPhoto(String avatarUrl,
            String userUuid, boolean hasVideo) {
        String path = avatarPath(avatarUrl);
        if (path == null) return new TLRPC.TL_userProfilePhotoEmpty();
        TLRPC.TL_userProfilePhoto photo = new TLRPC.TL_userProfilePhoto();
        // Original has_video flag: server only sends the video path
        // while the profile owner is Premium, so this flag alone
        // decides animation for every viewer (free included).
        photo.has_video = hasVideo;
        if (hasVideo) photo.flags |= 1;
        photo.photo_id = stableId("avatars/" + path);
        byte[] ref = reference("avatars", path, "image/jpeg", 0, 640, 640, 0, "avatar.jpg");
        photo.photo_small = location(ref, photo.photo_id);
        photo.photo_big = location(ref, photo.photo_id);
        photo.dc_id = 1;
        return photo;
    }

    /** Bot profile photo sent to BotFather as a photo message (v42). */
    public static TLRPC.UserProfilePhoto userPhotoMedia(JSONObject media) {
        String bucket = media.optString("bucket", "media");
        String path = media.optString("path", "");
        if (path.isEmpty()) return new TLRPC.TL_userProfilePhotoEmpty();
        TLRPC.TL_userProfilePhoto photo = new TLRPC.TL_userProfilePhoto();
        photo.photo_id = stableId(bucket + "/" + path);
        byte[] ref = reference(bucket, path,
                media.optString("mime", "image/jpeg"),
                media.optLong("size_bytes", 0),
                Math.max(1, media.optInt("width", 640)),
                Math.max(1, media.optInt("height", 640)), 0,
                media.optString("file_name", "avatar.jpg"));
        photo.photo_small = location(ref, photo.photo_id);
        photo.photo_big = location(ref, photo.photo_id);
        photo.dc_id = 1;
        return photo;
    }

    public static TLRPC.ChatPhoto chatPhoto(String avatarUrl, String chatUuid) {
        String path = avatarPath(avatarUrl);
        if (path == null) return new TLRPC.TL_chatPhotoEmpty();
        TLRPC.TL_chatPhoto photo = new TLRPC.TL_chatPhoto();
        photo.photo_id = stableId("avatars/" + path);
        byte[] ref = reference("avatars", path, "image/jpeg", 0, 640, 640, 0, "avatar.jpg");
        photo.photo_small = location(ref, photo.photo_id);
        photo.photo_big = location(ref, photo.photo_id);
        photo.dc_id = 1;
        return photo;
    }

    public static TLRPC.TL_photo avatarPhoto(String avatarUrl) {
        String path = avatarPath(avatarUrl);
        if (path == null) return null;
        return photo(mediaJson("avatars", path, "image/jpeg", 640, 640, 0, 0,
                "avatar.jpg", "photo"));
    }

    private static void download(TLRPC.TL_upload_getFile req, RequestDelegate cb) {
        String[] ref = req.location == null ? null : parseReference(req.location.file_reference);
        if (ref != null) {
            // A document-thumb request (thumb_size set) against a
            // non-image main file used to return the mp4/ogg bytes as
            // the "thumbnail", corrupting the preview; answer the
            // original expired-reference error so the cell falls back
            // to generating/loading the real media instead. Stored
            // thumbs carry their own image reference and pass.
            String thumbSize = req.location.thumb_size;
            if (req.location instanceof TLRPC.TL_inputDocumentFileLocation
                    && thumbSize != null && !thumbSize.isEmpty()
                    && ref[2] != null && !ref[2].startsWith("image/")) {
                FlashBridge.err(cb, 404, "FILE_REFERENCE_EXPIRED");
                return;
            }
            downloadRange(ref[0], ref[1], req.offset, req.limit, cb);
            return;
        }
        if (req.location instanceof TLRPC.TL_inputEncryptedFileLocation) {
            // Secret-chat media: bytes in the private secret-media
            // bucket are the original client's encrypted file (key
            // inside the E2E message); resolve id -> path server-side
            // (participant-only RPC + storage RLS), then range-read.
            TLRPC.TL_inputEncryptedFileLocation encLocation =
                    (TLRPC.TL_inputEncryptedFileLocation) req.location;
            FlashSecret.resolveFilePath(encLocation.id,
                    encLocation.access_hash, path -> {
                if (path == null) {
                    FlashBridge.err(cb, 404, "FILE_REFERENCE_EXPIRED");
                } else {
                    downloadRange("secret-media", path,
                            req.offset, req.limit, cb);
                }
            });
            return;
        }
        if (req.location instanceof TLRPC.TL_inputDocumentFileLocation
                && (req.location.file_reference == null
                    || req.location.file_reference.length == 0)) {
            // Secret-chat external document (sticker): id-only
            // reference, resolve catalog bucket/path, then range-read.
            TLRPC.TL_inputDocumentFileLocation docLocation =
                    (TLRPC.TL_inputDocumentFileLocation) req.location;
            FlashSecret.resolveDocumentPath(docLocation.id,
                    (bucket, path) -> {
                if (bucket == null || path == null) {
                    FlashBridge.err(cb, 404, "FILE_REFERENCE_EXPIRED");
                } else {
                    downloadRange(bucket, path, req.offset, req.limit, cb);
                }
            });
            return;
        }
        if (req.location instanceof TLRPC.TL_inputPeerPhotoFileLocation) {
            TLRPC.TL_inputPeerPhotoFileLocation peerLocation =
                    (TLRPC.TL_inputPeerPhotoFileLocation) req.location;
            FlashBridge.resolvePeerAvatar(peerLocation.peer,
                    (bucket, path) -> {
                        if (bucket == null || path == null) {
                            FlashBridge.err(cb, 404,
                                    "FILE_REFERENCE_EXPIRED");
                        } else {
                            downloadRange(bucket, path,
                                    req.offset, req.limit, cb);
                        }
                    });
            return;
        }
        FlashBridge.err(cb, 404, "FILE_REFERENCE_EXPIRED");
    }

    // Small public objects (gift .tgs/PNG thumbs, sticker/emoji
    // artwork) are asked for several times at once -- grid model,
    // backdrop pattern, detail sheet, worn status -- and each ask
    // used to be its own authenticated range download on the
    // 4-thread pool, so a 21-gift grid painted blank backdrops for
    // many seconds (2026-12-22). Coalesce identical in-flight
    // ranges and keep a small in-memory copy; FileLoader's on-disk
    // cache remains the durable layer across restarts.
    private static final Map<String, byte[]> SMALL_PUBLIC_CACHE =
            new ConcurrentHashMap<>();
    private static final Map<String, java.util.List<RequestDelegate>>
            SMALL_PUBLIC_INFLIGHT = new ConcurrentHashMap<>();

    private static boolean isPublicBucket(String bucket) {
        return "avatars".equals(bucket) || "content".equals(bucket);
    }

    private static void answerDownload(RequestDelegate cb, byte[] bytes) {
        TLRPC.TL_upload_file result = new TLRPC.TL_upload_file();
        result.type = new TLRPC.TL_storage_filePartial();
        result.mtime = (int) (System.currentTimeMillis() / 1000);
        result.dc_id = 1;
        try {
            NativeByteBuffer buffer = new NativeByteBuffer(bytes.length);
            buffer.writeBytes(bytes);
            buffer.buffer.position(0);
            result.bytes = buffer;
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
            return;
        }
        FlashBridge.ok(cb, result);
    }

    /** Truthful chunk from a possibly full-file (200) answer. A
     *  response no longer than the limit is a honoured 206 range and
     *  is returned as-is; a longer one starts at byte 0. */
    private static byte[] sliceRange(byte[] bytes, long offset, int limit) {
        if (bytes == null) return new byte[0];
        int lim = Math.max(1, limit);
        if (bytes.length <= lim) return bytes;
        int from = (int) Math.min(Math.max(0, offset), bytes.length);
        int to = (int) Math.min(bytes.length, Math.max(0, offset) + lim);
        return java.util.Arrays.copyOfRange(bytes, from,
                Math.max(from, to));
    }

    private static void downloadRange(String bucket, String path, long offset, int limit,
                                      RequestDelegate cb) {
        if ("flashassets".equals(bucket)) {
            // Artwork bundled in the APK (seeded crafted gifts): serve
            // the asset bytes through the same original download path.
            executeBound(() -> {
                try (java.io.InputStream in =
                        org.telegram.messenger.ApplicationLoader
                                .applicationContext.getAssets().open(path)) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    answerDownload(cb, sliceRange(out.toByteArray(),
                            offset, limit));
                } catch (Exception e) {
                    FlashBridge.err(cb, 404, "FILE_REFERENCE_EXPIRED");
                }
            });
            return;
        }
        boolean publicBucket = isPublicBucket(bucket);
        String cacheKey = publicBucket && offset == 0
                ? bucket + "/" + path + "|" + limit : null;
        if (cacheKey != null) {
            byte[] cached = SMALL_PUBLIC_CACHE.get(cacheKey);
            if (cached != null) {
                answerDownload(cb, cached);
                return;
            }
            java.util.List<RequestDelegate> waiters =
                    SMALL_PUBLIC_INFLIGHT.get(cacheKey);
            if (waiters != null) {
                synchronized (waiters) {
                    // Re-check under lock: the leader may have just
                    // finished and cleared the in-flight entry.
                    if (SMALL_PUBLIC_INFLIGHT.get(cacheKey) == waiters) {
                        waiters.add(cb);
                        return;
                    }
                }
                byte[] done = SMALL_PUBLIC_CACHE.get(cacheKey);
                if (done != null) {
                    answerDownload(cb, done);
                    return;
                }
            }
        }
        final java.util.List<RequestDelegate> waiters = cacheKey == null
                ? null : java.util.Collections.synchronizedList(
                        new java.util.ArrayList<>());
        if (cacheKey != null) {
            java.util.List<RequestDelegate> raced =
                    SMALL_PUBLIC_INFLIGHT.putIfAbsent(cacheKey, waiters);
            if (raced != null) {
                synchronized (raced) {
                    if (SMALL_PUBLIC_INFLIGHT.get(cacheKey) == raced) {
                        raced.add(cb);
                        return;
                    }
                }
                byte[] done = SMALL_PUBLIC_CACHE.get(cacheKey);
                if (done != null) {
                    answerDownload(cb, done);
                    return;
                }
                // Leader finished with an error; fall through and
                // retry as a fresh download below.
                SMALL_PUBLIC_INFLIGHT.put(cacheKey, waiters);
            }
        }
        executeBound(() -> {
            try {
                long end = offset + Math.max(1, limit) - 1;
                boolean external = "external".equals(bucket);
                // Public buckets go through the public endpoint (CDN
                // cache, no auth-token refresh contention); private
                // buckets keep the authenticated endpoint + RLS.
                String url = external ? path
                        : FlashServerConfig.STORAGE_URL
                        + (publicBucket ? "/object/public/"
                                        : "/object/authenticated/")
                        + bucket + "/" + path;
                byte[] bytes;
                if (!external && limit >= 262144
                        && FlashBridge.viewerIsPremium()) {
                    // Premium double: two parallel sub-range
                    // connections for the same chunk. Free keeps
                    // the single full-speed range below; nothing
                    // is throttled for anyone.
                    long mid = offset + limit / 2;
                    final byte[][] halves = new byte[2][];
                    final Exception[] failure = new Exception[1];
                    final int dlAccount = FlashBridge.currentAccount();
                    Thread second = new Thread(() ->
                            FlashSupabaseClient.withAccount(dlAccount, () -> {
                        try {
                            halves[1] = FlashBridge.client().rawBytes(
                                    "GET", url, null, null,
                                    !publicBucket,
                                    "bytes=" + mid + "-" + end);
                        } catch (Exception e) {
                            failure[0] = e;
                        }
                    }), "flash-premium-download");
                    second.start();
                    halves[0] = FlashBridge.client().rawBytes(
                            "GET", url, null, null, !publicBucket,
                            "bytes=" + offset + "-" + (mid - 1));
                    second.join();
                    if (failure[0] != null) throw failure[0];
                    if (halves[0] == null || halves[1] == null) {
                        throw new java.io.IOException(
                                "premium parallel download incomplete");
                    }
                    // Each half may be a 200 full-file answer when
                    // the CDN ignores Range; slice it to its own
                    // sub-range before joining, or the joined chunk
                    // contains the song start in the middle and the
                    // position jumps to random segments.
                    halves[0] = sliceRange(halves[0], offset,
                            (int) (mid - offset));
                    halves[1] = sliceRange(halves[1], mid,
                            (int) (end - mid + 1));
                    bytes = new byte[halves[0].length + halves[1].length];
                    System.arraycopy(halves[0], 0, bytes, 0,
                            halves[0].length);
                    System.arraycopy(halves[1], 0, bytes,
                            halves[0].length, halves[1].length);
                } else {
                    bytes = FlashBridge.client().rawBytes("GET", url, null, null,
                            !external && !publicBucket,
                            external ? null : "bytes=" + offset + "-" + end);
                }
                if (bytes.length > Math.max(1, limit)) {
                    // A 200 full-file answer to a Range request must
                    // never be handed to FileLoader as if it were
                    // the requested chunk: it writes at offset and
                    // corrupts playback (position jumps randomly).
                    // Always slice from the requested offset: the
                    // old near-EOF branch sliced from 0, writing the
                    // song start over its tail.
                    bytes = sliceRange(bytes, offset, limit);
                }
                if (cacheKey != null && bytes.length <= 262144) {
                    if (SMALL_PUBLIC_CACHE.size() > 512) {
                        SMALL_PUBLIC_CACHE.clear();
                    }
                    SMALL_PUBLIC_CACHE.put(cacheKey, bytes);
                }
                answerDownload(cb, bytes);
                if (waiters != null) {
                    java.util.List<RequestDelegate> copy;
                    synchronized (waiters) {
                        copy = new java.util.ArrayList<>(waiters);
                        waiters.clear();
                    }
                    SMALL_PUBLIC_INFLIGHT.remove(cacheKey, waiters);
                    for (RequestDelegate waiter : copy) {
                        answerDownload(waiter, bytes);
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
                FlashBridge.err(cb, 404, "FILE_REFERENCE_EXPIRED");
                if (waiters != null) {
                    java.util.List<RequestDelegate> copy;
                    synchronized (waiters) {
                        copy = new java.util.ArrayList<>(waiters);
                        waiters.clear();
                    }
                    SMALL_PUBLIC_INFLIGHT.remove(cacheKey, waiters);
                    for (RequestDelegate waiter : copy) {
                        FlashBridge.err(waiter, 404,
                                "FILE_REFERENCE_EXPIRED");
                    }
                }
            }
        });
    }
}




