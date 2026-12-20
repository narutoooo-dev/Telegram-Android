package org.telegram.messenger.flash;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.util.UUID;

/**
 * Media upload/download against Supabase Storage buckets created in v3:
 *  - avatars (public):  avatars/<uid>/<file>
 *  - media   (private): media/<chat_id>/<uid>/<file>   (members read via RLS)
 *  - stories (private): stories/<uid>/<file>
 * Upload first, then send_message(kind, media={bucket,path,mime,width,
 * height,duration_ms}) so the bubble renders from metadata.
 */
public final class FlashMedia {
    private final FlashSupabaseClient client;

    public FlashMedia(FlashSupabaseClient client) { this.client = client; }

    public String chatMediaPath(String chatId, String extension) {
        return chatId + "/" + client.getUserId() + "/"
                + UUID.randomUUID() + (extension == null ? "" : extension);
    }

    public String avatarPath(String extension) {
        return client.getUserId() + "/" + UUID.randomUUID()
                + (extension == null ? ".jpg" : extension);
    }

    public String storyPath(String extension) {
        return client.getUserId() + "/" + UUID.randomUUID()
                + (extension == null ? ".jpg" : extension);
    }

    /** Blocking upload — call off the UI thread (original app: Utilities
     *  stage queue). Returns the storage path to embed in message media. */
    public String uploadBlocking(String bucket, String path, File file, String mimeType)
            throws Exception {
        byte[] bytes = new byte[(int) file.length()];
        try (FileInputStream in = new FileInputStream(file)) {
            int off = 0, read;
            while (off < bytes.length && (read = in.read(bytes, off, bytes.length - off)) > 0) {
                off += read;
            }
        }
        client.rawRequest("POST",
                FlashServerConfig.STORAGE_URL + "/object/" + bucket + "/" + path,
                bytes, mimeType, true);
        return path;
    }

    /** Authenticated download URL for private buckets (media/stories);
     *  the original image loader must attach apikey + Authorization headers
     *  (see WIRING.md). Avatars are public: use publicUrl(). */
    public String authenticatedUrl(String bucket, String path) {
        return FlashServerConfig.STORAGE_URL + "/object/authenticated/" + bucket + "/" + path;
    }

    public String publicUrl(String bucket, String path) {
        return FlashServerConfig.STORAGE_URL + "/object/public/" + bucket + "/" + path;
    }

    public static JSONObject mediaJson(String bucket, String path, String mime,
                                       int width, int height, long durationMs,
                                       long sizeBytes) {
        try {
            return new JSONObject()
                    .put("bucket", bucket).put("path", path).put("mime", mime)
                    .put("width", width).put("height", height)
                    .put("duration_ms", durationMs).put("size_bytes", sizeBytes);
        } catch (Exception e) {
            return new JSONObject();
        }
    }
}
