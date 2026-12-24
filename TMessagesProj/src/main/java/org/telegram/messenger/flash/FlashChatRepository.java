package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Chat data layer over the v1+v3 schema. Every method maps to an original
 * Telegram surface (chat list, chat screen, channel, reactions bar, poll
 * bubble, stories row) — this class only supplies data; screens stay the
 * original ones. Server RPCs enforce membership/ban/channel-admin rules,
 * so a modified client cannot post where it should not.
 */
public final class FlashChatRepository {
    private final FlashSupabaseClient client;

    public FlashChatRepository(FlashSupabaseClient client) { this.client = client; }

    /** Original chat-list screen: chats + last message + unread, pinned first. */
    public void loadChatList(FlashSupabaseClient.Callback<JSONArray> cb) {
        client.rpc("get_chat_list", new JSONObject(), cb);
    }

    /**
     * History page for the original chat screen, newest first.
     * Ordered/paged by the server seq (v38 messages.seq): created_at
     * ties and UUID-hash ids scrambled chronological order in the
     * original screen, which sorts by message id. Falls back to
     * created_at ordering only while the server predates v38.
     */
    public void loadHistory(String chatId, long beforeSeq, String beforeIso,
                            int limit,
                            FlashSupabaseClient.Callback<JSONArray> cb) {
        // Scheduled rows stay out of ordinary history for everyone
        // (sender sees them in the scheduled view) until their time
        // or send-now clears scheduled_at.
        String base = "chat_id=eq." + chatId + "&deleted_at=is.null"
                + "&or=(scheduled_at.is.null,scheduled_at.lte."
                + java.time.Instant.now().toString() + ")";
        String select = "&select=*,message_reactions(user_id,emoji),"
                + "message_attachments(*)";
        String bySeq = base
                + (beforeSeq > 0 ? "&seq=lt." + beforeSeq : "")
                + "&order=seq.desc&limit=" + limit + select;
        String byDate = base
                + (beforeIso != null ? "&created_at=lt." + enc(beforeIso) : "")
                + "&order=created_at.desc&limit=" + limit + select;
        client.select("messages", bySeq,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        cb.onSuccess(rows);
                    }
                    @Override public void onError(int code, String msg) {
                        client.select("messages", byDate, cb);
                    }
                });
    }

    /** Polling fallback until the Realtime WebSocket transport lands:
     *  fetch only messages newer than the last one on screen. */
    public void loadNewerThan(String chatId, String afterIso,
                              FlashSupabaseClient.Callback<JSONArray> cb) {
        client.select("messages", "chat_id=eq." + chatId
                + "&deleted_at=is.null"
                + "&created_at=gt." + enc(afterIso)
                + "&order=seq.asc,created_at.asc&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        cb.onSuccess(rows);
                    }
                    @Override public void onError(int code, String msg) {
                        client.select("messages", "chat_id=eq." + chatId
                                + "&deleted_at=is.null"
                                + "&created_at=gt." + enc(afterIso)
                                + "&order=created_at.asc&select=*", cb);
                    }
                });
    }

    public void sendText(String chatId, String text, String replyToId,
                         FlashSupabaseClient.Callback<JSONArray> cb) {
        send(chatId, text, "text", new JSONObject(), replyToId, null, cb);
    }

    /** kind: photo/video/voice/video_note/audio/file/sticker/gif/location/
     *  contact/poll/album. media carries bucket/path/dimensions/duration. */
    public void send(String chatId, String text, String kind, JSONObject media,
                     String replyToId, String threadRootId,
                     FlashSupabaseClient.Callback<JSONArray> cb) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_chat", chatId)
                    .put("p_text", text == null ? "" : text)
                    .put("p_kind", kind)
                    .put("p_media", media == null ? new JSONObject() : media)
                    .put("p_client_msg_id", UUID.randomUUID().toString())
                    // p_silent exists only on the 11-arg send_message
                    // overload; without it PostgREST sees two matching
                    // overloads (v3 7-arg + v18 11-arg) and the call is
                    // ambiguous.
                    .put("p_silent", false);
            if (replyToId != null) args.put("p_reply_to", replyToId);
            if (threadRootId != null) args.put("p_thread_root", threadRootId);
            client.rpc("send_message", args, cb);
        } catch (Exception e) {
            cb.onError(-1, String.valueOf(e.getMessage()));
        }
    }

    /** Channel comments: comment lives in the linked discussion chat,
     *  thread_root_id points at the channel post. */
    public void sendChannelComment(String discussionChatId, String channelPostId,
                                   String text, FlashSupabaseClient.Callback<JSONArray> cb) {
        send(discussionChatId, text, "text", new JSONObject(), null, channelPostId, cb);
    }

    public void loadComments(String channelPostId, FlashSupabaseClient.Callback<JSONArray> cb) {
        String base = "thread_root_id=eq." + channelPostId
                + "&deleted_at=is.null&select=*";
        client.select("messages", base + "&order=seq.asc",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        cb.onSuccess(rows);
                    }
                    @Override public void onError(int code, String msg) {
                        client.select("messages",
                                base + "&order=created_at.asc", cb);
                    }
                });
    }

    public void createDirectChat(String otherUserId,
                                 FlashSupabaseClient.Callback<JSONArray> cb) {
        try {
            client.rpc("create_direct_chat",
                    new JSONObject().put("p_other", otherUserId), cb);
        } catch (Exception e) { cb.onError(-1, String.valueOf(e.getMessage())); }
    }

    /** Group/channel creation from the original new-group/new-channel screens.
     *  Caller then inserts own chat_members row (owner) — RLS allows the
     *  creator to add members. */
    public void createChat(String type, String title, String username, boolean isPublic,
                           FlashSupabaseClient.Callback<JSONArray> cb) {
        try {
            JSONObject row = new JSONObject()
                    .put("type", type)
                    .put("title", title)
                    .put("is_public", isPublic)
                    .put("owner_id", client.getUserId());
            if (username != null && !username.isEmpty()) row.put("username", username);
            client.insert("chats", row, cb);
        } catch (Exception e) { cb.onError(-1, String.valueOf(e.getMessage())); }
    }

    public void joinPublicChat(String chatId, boolean channel,
                               FlashSupabaseClient.Callback<JSONArray> cb) {
        try {
            client.insert("chat_members", new JSONObject()
                    .put("chat_id", chatId)
                    .put("user_id", client.getUserId())
                    .put("role", channel ? "subscriber" : "member"), cb);
        } catch (Exception e) { cb.onError(-1, String.valueOf(e.getMessage())); }
    }

    public void markRead(String chatId, String messageId,
                         FlashSupabaseClient.Callback<JSONArray> cb) {
        try {
            client.rpc("mark_read", new JSONObject()
                    .put("p_chat", chatId).put("p_message", messageId), cb);
        } catch (Exception e) { cb.onError(-1, String.valueOf(e.getMessage())); }
    }

    public void react(String chatId, String messageId, String emoji,
                      FlashSupabaseClient.Callback<JSONArray> cb) {
        try {
            client.insert("message_reactions", new JSONObject()
                    .put("message_id", messageId)
                    .put("chat_id", chatId)
                    .put("user_id", client.getUserId())
                    .put("emoji", emoji), cb);
        } catch (Exception e) { cb.onError(-1, String.valueOf(e.getMessage())); }
    }

    public void createPoll(String chatId, String messageId, String question,
                           JSONArray options, boolean anonymous, boolean multiple,
                           FlashSupabaseClient.Callback<JSONArray> cb) {
        try {
            client.insert("polls", new JSONObject()
                    .put("message_id", messageId)
                    .put("chat_id", chatId)
                    .put("question", question)
                    .put("options", options)
                    .put("is_anonymous", anonymous)
                    .put("allows_multiple", multiple), cb);
        } catch (Exception e) { cb.onError(-1, String.valueOf(e.getMessage())); }
    }

    public void votePoll(String pollId, int optionIndex,
                         FlashSupabaseClient.Callback<JSONArray> cb) {
        try {
            client.insert("poll_votes", new JSONObject()
                    .put("poll_id", pollId)
                    .put("user_id", client.getUserId())
                    .put("option_index", optionIndex), cb);
        } catch (Exception e) { cb.onError(-1, String.valueOf(e.getMessage())); }
    }

    /** Stories row (original UI): unexpired stories visible to me per RLS. */
    public void loadStories(FlashSupabaseClient.Callback<JSONArray> cb) {
        client.select("stories",
                "order=created_at.desc&select=*,profiles!stories_author_id_fkey(display_name,avatar_url,is_verified)",
                cb);
    }

    private static String cleanQuery(String query) {
        // Strip @ and PostgREST or=() breakers; keep letters,
        // digits, underscore, dot and spaces for name search.
        String q = query == null ? "" : query.replace("@", "").trim();
        return q.replaceAll("[,()\\\\%_*]", " ").trim()
                .replaceAll("\\s+", " ");
    }

    public void searchUsers(String query, FlashSupabaseClient.Callback<JSONArray> cb) {
        // Additional active usernames resolve in search/mentions too:
        // find their owners first, then include those profiles.
        // The profile query must use the @-stripped text as well --
        // searching "@flash" never matched username "flash".
        String q = cleanQuery(query);
        if (q.isEmpty()) { cb.onSuccess(new JSONArray()); return; }
        client.select("premium_usernames",
                "status=eq.owned&is_active=eq.true&owner_id=not.is.null"
                        + "&username.ilike.*" + enc(q)
                        + "*&select=owner_id&limit=30",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        java.util.LinkedHashSet<String> unique =
                                new java.util.LinkedHashSet<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject r = rows.optJSONObject(i);
                            String id = r == null ? ""
                                    : r.optString("owner_id", "");
                            if (!id.isEmpty() && !"null".equals(id)) {
                                unique.add(id);
                            }
                        }
                        String extra = unique.isEmpty() ? ""
                                : ",id.in.(" + String.join(",", unique) + ")";
                        client.select("profiles", "or=(username.ilike.*"
                                + enc(q) + "*,display_name.ilike.*"
                                + enc(q) + "*,first_name.ilike.*"
                                + enc(q) + "*" + extra + ")"
                                + "&select=" + FlashBridge.PROFILE_SELECT
                                + "&limit=30", cb);
                    }
                    @Override public void onError(int code, String msg) {
                        client.select("profiles", "or=(username.ilike.*"
                                + enc(q) + "*,display_name.ilike.*"
                                + enc(q) + "*,first_name.ilike.*"
                                + enc(q) + "*)" + "&select="
                                + FlashBridge.PROFILE_SELECT
                                + "&limit=30", cb);
                    }
                });
    }

    public void searchPublicChats(String query, FlashSupabaseClient.Callback<JSONArray> cb) {
        // Public channel/group/community by primary OR additional
        // owned username; results carry the full username list.
        String q = cleanQuery(query);
        if (q.isEmpty()) { cb.onSuccess(new JSONArray()); return; }
        String select = "*,premium_usernames"
                + "!premium_usernames_owner_chat_id_fkey"
                + "(username,is_active,is_editable,display_order,status)";
        client.select("premium_usernames",
                "status=eq.owned&is_active=eq.true"
                        + "&owner_chat_id=not.is.null&username.ilike.*"
                        + enc(q) + "*&select=owner_chat_id&limit=30",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        java.util.LinkedHashSet<String> unique =
                                new java.util.LinkedHashSet<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject r = rows.optJSONObject(i);
                            String id = r == null ? ""
                                    : r.optString("owner_chat_id", "");
                            if (!id.isEmpty() && !"null".equals(id)) {
                                unique.add(id);
                            }
                        }
                        String extra = unique.isEmpty() ? ""
                                : ",id.in.(" + String.join(",", unique) + ")";
                        client.select("chats", "is_public=eq.true&or=(username.ilike.*"
                                + enc(q) + "*,title.ilike.*" + enc(q) + "*"
                                + extra + ")&select=" + select
                                + "&limit=30", cb);
                    }
                    @Override public void onError(int code, String msg) {
                        client.select("chats", "is_public=eq.true&or=(username.ilike.*"
                                + enc(q) + "*,title.ilike.*" + enc(q)
                                + "*)&select=" + select + "&limit=30", cb);
                    }
                });
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, StandardCharsets.UTF_8.name()); }
        catch (Exception e) { return s; }
    }
}



