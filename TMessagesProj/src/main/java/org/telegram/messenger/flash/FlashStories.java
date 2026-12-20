package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stories;
import org.telegram.tgnet.tl.TL_update;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Original Stories UI backed by our stories/story_views/story_reactions. */
public final class FlashStories {
    private FlashStories() {}

    public static boolean handle(Object object, RequestDelegate cb) {
        try {
            if (object instanceof TL_stories.TL_stories_getAllStories) {
                loadAll(cb);
            } else if (object instanceof TL_stories.TL_stories_getPeerStories) {
                loadPeer(((TL_stories.TL_stories_getPeerStories) object).peer, cb, false);
            } else if (object instanceof TL_stories.TL_stories_canSendStory) {
                TL_stories.canSendStoryCount res = new TL_stories.canSendStoryCount();
                res.count_remains = 100;
                FlashBridge.ok(cb, res);
            } else if (object instanceof TL_stories.TL_stories_sendStory) {
                send((TL_stories.TL_stories_sendStory) object, cb);
            } else if (object instanceof TL_stories.TL_stories_readStories) {
                TL_stories.TL_stories_readStories req =
                        (TL_stories.TL_stories_readStories) object;
                read(req.peer, req.max_id, cb);
            } else if (object instanceof TL_stories.TL_stories_incrementStoryViews) {
                TL_stories.TL_stories_incrementStoryViews req =
                        (TL_stories.TL_stories_incrementStoryViews) object;
                incrementViews(req.peer, req.id, cb);
            } else if (object instanceof TL_stories.TL_stories_getStoriesViews) {
                TL_stories.TL_stories_getStoriesViews req =
                        (TL_stories.TL_stories_getStoriesViews) object;
                views(req.peer, req.id, cb);
            } else if (object instanceof TL_stories.TL_stories_getStoryViewsList) {
                TL_stories.TL_stories_getStoryViewsList req =
                        (TL_stories.TL_stories_getStoryViewsList) object;
                viewsList(req, cb);
            } else if (object instanceof TL_stories.TL_stories_sendReaction) {
                TL_stories.TL_stories_sendReaction req =
                        (TL_stories.TL_stories_sendReaction) object;
                react(req.peer, req.story_id, req.reaction, cb);
            } else if (object instanceof TL_stories.TL_stories_deleteStories) {
                TL_stories.TL_stories_deleteStories req =
                        (TL_stories.TL_stories_deleteStories) object;
                delete(req.peer, req.id, cb);
            } else if (object instanceof TL_stories.TL_stories_editStory) {
                edit((TL_stories.TL_stories_editStory) object, cb);
            } else if (object instanceof TL_stories.TL_stories_getStoriesByID) {
                TL_stories.TL_stories_getStoriesByID req =
                        (TL_stories.TL_stories_getStoriesByID) object;
                byId(req.peer, req.id, cb);
            } else if (object instanceof TL_stories.TL_stories_getPinnedStories) {
                TL_stories.TL_stories_getPinnedStories req =
                        (TL_stories.TL_stories_getPinnedStories) object;
                list(req.peer, true, false, req.limit, cb);
            } else if (object instanceof TL_stories.TL_stories_getStoriesArchive) {
                TL_stories.TL_stories_getStoriesArchive req =
                        (TL_stories.TL_stories_getStoriesArchive) object;
                list(req.peer, false, true, req.limit, cb);
            } else if (object instanceof TL_stories.togglePinned) {
                TL_stories.togglePinned req = (TL_stories.togglePinned) object;
                togglePinned(req.peer, req.id, req.pinned, cb);
            } else if (object instanceof TL_stories.TL_togglePinnedToTop) {
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            } else if (object instanceof TL_stories.TL_stories_togglePeerStoriesHidden) {
                TL_stories.TL_stories_togglePeerStoriesHidden req =
                        (TL_stories.TL_stories_togglePeerStoriesHidden) object;
                toggleHidden(req.peer, req.hidden, cb);
            } else if (object instanceof TL_stories.TL_stories_getAllReadPeerStories) {
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            } else if (object instanceof TL_stories.TL_stories_exportStoryLink) {
                TL_stories.TL_exportedStoryLink res = new TL_stories.TL_exportedStoryLink();
                res.link = FlashBridge.profileLinkBase() + "s/"
                        + ((TL_stories.TL_stories_exportStoryLink) object).id;
                FlashBridge.ok(cb, res);
            } else if (object instanceof TL_stories.TL_stories_getChatsToSend) {
                TLRPC.TL_messages_chats res = new TLRPC.TL_messages_chats();
                FlashBridge.ok(cb, res);
            } else {
                return false;
            }
            return true;
        } catch (Throwable e) {
            FileLog.e(e);
            FlashBridge.err(cb, 500, "FLASH_ERROR");
            return true;
        }
    }

    private static String select() {
        return "select=*&order=created_at.asc&limit=200";
    }

    private static void loadAll(RequestDelegate cb) {
        String now = Instant.now().toString();
        FlashBridge.client().select("stories",
                "or=(expires_at.gt." + now + ",is_pinned.eq.true)&" + select(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        buildAll(rows, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        TL_stories.TL_stories_allStories res =
                                new TL_stories.TL_stories_allStories();
                        res.state = "";
                        FlashBridge.ok(cb, res);
                    }
                });
    }

    private static void buildAll(JSONArray rows, RequestDelegate cb) {
        Map<String, ArrayList<JSONObject>> byAuthor = new LinkedHashMap<>();
        Set<String> authors = new HashSet<>();
        Set<String> chats = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String key = row.optString("chat_id", "");
            if (key.isEmpty() || "null".equals(key)) key = row.optString("author_id");
            else chats.add(key);
            authors.add(row.optString("author_id"));
            byAuthor.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
        }
        loadViewsAndReactions(rows, () -> {
            FlashBridge.loadProfiles(new ArrayList<>(authors), users -> {
                FlashBridge.loadChats(new ArrayList<>(chats), chatList -> {
                    TL_stories.TL_stories_allStories res =
                            new TL_stories.TL_stories_allStories();
                    res.users.addAll(users);
                    res.chats.addAll(chatList);
                    int count = 0;
                    for (Map.Entry<String, ArrayList<JSONObject>> entry : byAuthor.entrySet()) {
                        TL_stories.TL_peerStories peerStories =
                                new TL_stories.TL_peerStories();
                        JSONObject first = entry.getValue().get(0);
                        String chatId = first.optString("chat_id", "");
                        if (!chatId.isEmpty() && !"null".equals(chatId)) {
                            TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
                            peer.channel_id = FlashBridge.longId(chatId);
                            peerStories.peer = peer;
                        } else {
                            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
                            peer.user_id = FlashBridge.longId(first.optString("author_id"));
                            peerStories.peer = peer;
                        }
                        for (JSONObject row : entry.getValue()) {
                            peerStories.stories.add(toStory(row));
                            count++;
                        }
                        if (!peerStories.stories.isEmpty()) {
                            peerStories.max_read_id =
                                    peerStories.stories.get(peerStories.stories.size() - 1).id;
                        }
                        res.peer_stories.add(peerStories);
                    }
                    res.count = count;
                    res.state = String.valueOf(System.currentTimeMillis());
                    FlashBridge.ok(cb, res);
                });
            });
        });
    }

    private static final Map<String, ArrayList<JSONObject>> viewCache = new HashMap<>();
    private static final Map<String, ArrayList<JSONObject>> reactionCache = new HashMap<>();

    private static void loadViewsAndReactions(JSONArray rows, Runnable done) {
        ArrayList<String> ids = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null) ids.add(row.optString("id"));
        }
        viewCache.clear();
        reactionCache.clear();
        if (ids.isEmpty()) { done.run(); return; }
        String in = "story_id=in.(" + String.join(",", ids) + ")";
        FlashBridge.client().select("story_views", in + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray views) {
                        for (int i = 0; i < views.length(); i++) {
                            JSONObject row = views.optJSONObject(i);
                            if (row != null) viewCache
                                    .computeIfAbsent(row.optString("story_id"),
                                            k -> new ArrayList<>()).add(row);
                        }
                        loadReactions(in, done);
                    }
                    @Override public void onError(int code, String msg) {
                        loadReactions(in, done);
                    }
                });
    }

    private static void loadReactions(String in, Runnable done) {
        FlashBridge.client().select("story_reactions", in + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray reactions) {
                        for (int i = 0; i < reactions.length(); i++) {
                            JSONObject row = reactions.optJSONObject(i);
                            if (row != null) reactionCache
                                    .computeIfAbsent(row.optString("story_id"),
                                            k -> new ArrayList<>()).add(row);
                        }
                        done.run();
                    }
                    @Override public void onError(int code, String msg) { done.run(); }
                });
    }

    static TL_stories.TL_storyItem toStory(JSONObject row) {
        TL_stories.TL_storyItem item = new TL_stories.TL_storyItem();
        item.id = FlashBridge.intId(row.optString("id"));
        item.date = (int) FlashBridge.epochSeconds(row.optString("created_at", null));
        item.expire_date = (int) FlashBridge.epochSeconds(row.optString("expires_at", null));
        item.caption = row.optString("caption", "");
        item.pinned = row.optBoolean("is_pinned", false);
        item.noforwards = row.optBoolean("noforwards", false);
        String privacy = row.optString("privacy", "everyone");
        item.isPublic = "everyone".equals(privacy);
        item.contacts = "contacts".equals(privacy);
        item.close_friends = "close_friends".equals(privacy);
        item.selected_contacts = "selected".equals(privacy);
        item.out = row.optString("author_id").equals(FlashBridge.client().getUserId());
        TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
        from.user_id = FlashBridge.longId(row.optString("author_id"));
        item.from_id = from;
        JSONObject media = row.optJSONObject("media");
        String kind = row.optString("kind", "photo");
        if (media != null) {
            if (!media.has("kind")) {
                try { media.put("kind", kind); } catch (Exception ignored) {}
            }
            item.media = FlashFiles.messageMedia(media, kind);
        }
        if (item.media == null) {
            item.media = new TLRPC.TL_messageMediaEmpty();
        }
        item.privacy.add(privacyRule(privacy));
        item.views = viewsObject(row.optString("id"));
        String me = FlashBridge.client().getUserId();
        ArrayList<JSONObject> reactions = reactionCache.get(row.optString("id"));
        if (reactions != null) {
            for (JSONObject reaction : reactions) {
                if (me != null && me.equals(reaction.optString("user_id"))) {
                    item.sent_reaction = reactionObject(reaction.optString("emoji", ""));
                }
            }
        }
        return item;
    }

    private static TLRPC.PrivacyRule privacyRule(String privacy) {
        if ("contacts".equals(privacy)) return new TLRPC.TL_privacyValueAllowContacts();
        if ("close_friends".equals(privacy)) {
            return new TLRPC.TL_privacyValueAllowCloseFriends();
        }
        if ("selected".equals(privacy)) return new TLRPC.TL_privacyValueAllowUsers();
        if ("nobody".equals(privacy)) return new TLRPC.TL_privacyValueDisallowAll();
        return new TLRPC.TL_privacyValueAllowAll();
    }

    private static TL_stories.TL_storyViews viewsObject(String storyId) {
        TL_stories.TL_storyViews views = new TL_stories.TL_storyViews();
        ArrayList<JSONObject> rows = viewCache.get(storyId);
        if (rows != null) {
            views.views_count = rows.size();
            views.has_viewers = !rows.isEmpty();
            for (int i = Math.max(0, rows.size() - 3); i < rows.size(); i++) {
                views.recent_viewers.add(
                        FlashBridge.longId(rows.get(i).optString("viewer_id")));
            }
        }
        ArrayList<JSONObject> reactions = reactionCache.get(storyId);
        if (reactions != null) {
            views.reactions_count = reactions.size();
            Map<String, TLRPC.TL_reactionCount> byEmoji = new HashMap<>();
            String me = FlashBridge.client().getUserId();
            for (JSONObject row : reactions) {
                String emoji = row.optString("emoji", "");
                if (emoji.isEmpty()) continue;
                TLRPC.TL_reactionCount count = byEmoji.get(emoji);
                if (count == null) {
                    count = new TLRPC.TL_reactionCount();
                    count.reaction = reactionObject(emoji);
                    byEmoji.put(emoji, count);
                    views.reactions.add(count);
                }
                count.count++;
                if (me != null && me.equals(row.optString("user_id"))) count.chosen = true;
            }
        }
        return views;
    }

    static TLRPC.Reaction reactionObject(String emoji) {
        if (emoji != null && emoji.startsWith("custom:")) {
            TLRPC.TL_reactionCustomEmoji reaction = new TLRPC.TL_reactionCustomEmoji();
            try { reaction.document_id = Long.parseLong(emoji.substring(7)); }
            catch (Exception ignored) {}
            return reaction;
        }
        TLRPC.TL_reactionEmoji reaction = new TLRPC.TL_reactionEmoji();
        reaction.emoticon = emoji == null ? "" : emoji;
        return reaction;
    }

    static String reactionString(TLRPC.Reaction reaction) {
        if (reaction instanceof TLRPC.TL_reactionEmoji) {
            return ((TLRPC.TL_reactionEmoji) reaction).emoticon;
        }
        if (reaction instanceof TLRPC.TL_reactionCustomEmoji) {
            return "custom:" + ((TLRPC.TL_reactionCustomEmoji) reaction).document_id;
        }
        return "";
    }

    private static void peerIds(TLRPC.InputPeer input, FlashBridge.PeerIdsCallback callback) {
        FlashBridge.peerIds(input, callback);
    }

    private static void loadPeer(TLRPC.InputPeer input, RequestDelegate cb, boolean full) {
        peerIds(input, (authorId, chatId, peer) -> {
            String filter = chatId != null ? "chat_id=eq." + chatId
                    : "author_id=eq." + authorId;
            String now = Instant.now().toString();
            FlashBridge.client().select("stories",
                    filter + "&or=(expires_at.gt." + now + ",is_pinned.eq.true)&" + select(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            loadViewsAndReactions(rows, () -> {
                                ArrayList<String> authors = new ArrayList<>();
                                if (authorId != null) authors.add(authorId);
                                FlashBridge.loadProfiles(authors, users -> {
                                    TL_stories.TL_stories_peerStories res =
                                            new TL_stories.TL_stories_peerStories();
                                    TL_stories.TL_peerStories peerStories =
                                            new TL_stories.TL_peerStories();
                                    peerStories.peer = peer;
                                    for (int i = 0; i < rows.length(); i++) {
                                        JSONObject row = rows.optJSONObject(i);
                                        if (row != null) peerStories.stories.add(toStory(row));
                                    }
                                    if (!peerStories.stories.isEmpty()) {
                                        peerStories.max_read_id = peerStories.stories
                                                .get(peerStories.stories.size() - 1).id;
                                    }
                                    res.stories = peerStories;
                                    res.users.addAll(users);
                                    FlashBridge.ok(cb, res);
                                });
                            });
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        });
    }

    private static void list(TLRPC.InputPeer input, boolean pinned, boolean archive,
                             int limit, RequestDelegate cb) {
        peerIds(input, (authorId, chatId, peer) -> {
            String filter = chatId != null ? "chat_id=eq." + chatId
                    : "author_id=eq." + authorId;
            if (pinned) filter += "&is_pinned=eq.true";
            if (archive) filter += "&expires_at=lte." + Instant.now().toString();
            FlashBridge.client().select("stories",
                    filter + "&select=*&order=created_at.desc&limit="
                            + Math.max(1, Math.min(limit <= 0 ? 50 : limit, 100)),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            loadViewsAndReactions(rows, () -> {
                                TL_stories.TL_stories_stories res =
                                        new TL_stories.TL_stories_stories();
                                for (int i = rows.length() - 1; i >= 0; i--) {
                                    JSONObject row = rows.optJSONObject(i);
                                    if (row != null) res.stories.add(toStory(row));
                                }
                                res.count = res.stories.size();
                                FlashBridge.ok(cb, res);
                            });
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        });
    }

    private static void byId(TLRPC.InputPeer input, ArrayList<Integer> ids,
                             RequestDelegate cb) {
        ArrayList<String> uuids = new ArrayList<>();
        if (ids != null) {
            for (Integer id : ids) {
                String uuid = id == null ? null : FlashBridge.uuidForInt(id);
                if (uuid != null) uuids.add(uuid);
            }
        }
        if (uuids.isEmpty()) {
            FlashBridge.ok(cb, new TL_stories.TL_stories_stories());
            return;
        }
        FlashBridge.client().select("stories",
                "id=in.(" + String.join(",", uuids) + ")&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        loadViewsAndReactions(rows, () -> {
                            TL_stories.TL_stories_stories res =
                                    new TL_stories.TL_stories_stories();
                            Set<String> authors = new HashSet<>();
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row != null) {
                                    res.stories.add(toStory(row));
                                    authors.add(row.optString("author_id"));
                                }
                            }
                            res.count = res.stories.size();
                            FlashBridge.loadProfiles(new ArrayList<>(authors), users -> {
                                res.users.addAll(users);
                                FlashBridge.ok(cb, res);
                            });
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static class Privacy {
        String value = "everyone";
        JSONArray allow = new JSONArray();
        JSONArray disallow = new JSONArray();
    }

    private static Privacy parsePrivacy(ArrayList<TLRPC.InputPrivacyRule> rules) {
        Privacy privacy = new Privacy();
        if (rules == null || rules.isEmpty()) return privacy;
        for (TLRPC.InputPrivacyRule rule : rules) {
            if (rule instanceof TLRPC.TL_inputPrivacyValueAllowAll) {
                privacy.value = "everyone";
            } else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowContacts) {
                privacy.value = "contacts";
            } else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowCloseFriends) {
                privacy.value = "close_friends";
            } else if (rule instanceof TLRPC.TL_inputPrivacyValueDisallowAll) {
                privacy.value = "nobody";
            } else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowUsers) {
                privacy.value = "selected";
                for (TLRPC.InputUser user :
                        ((TLRPC.TL_inputPrivacyValueAllowUsers) rule).users) {
                    String uuid = FlashBridge.uuidForLong(user.user_id);
                    if (uuid != null) privacy.allow.put(uuid);
                }
            } else if (rule instanceof TLRPC.TL_inputPrivacyValueDisallowUsers) {
                for (TLRPC.InputUser user :
                        ((TLRPC.TL_inputPrivacyValueDisallowUsers) rule).users) {
                    String uuid = FlashBridge.uuidForLong(user.user_id);
                    if (uuid != null) privacy.disallow.put(uuid);
                }
            }
        }
        return privacy;
    }

    private static void send(TL_stories.TL_stories_sendStory req, RequestDelegate cb) {
        peerIds(req.peer, (authorId, chatId, peer) -> {
            String me = FlashBridge.client().getUserId();
            FlashBridge.uploadInputMedia(req.media, "stories", me, (media, kind) -> {
                if (media == null) {
                    FlashBridge.err(cb, 400, "MEDIA_INVALID");
                    return;
                }
                Privacy privacy = parsePrivacy(req.privacy_rules);
                int period = req.period <= 0 ? 86400 : req.period;
                try {
                    JSONObject row = new JSONObject()
                            .put("author_id", me)
                            .put("kind", kind)
                            .put("media", media)
                            .put("caption", req.caption == null ? "" : req.caption)
                            .put("privacy", privacy.value)
                            .put("privacy_allow_users", privacy.allow)
                            .put("privacy_disallow_users", privacy.disallow)
                            .put("is_pinned", req.pinned)
                            .put("noforwards", req.noforwards)
                            .put("random_id", req.random_id)
                            .put("expires_at", Instant.now().plusSeconds(period).toString());
                    if (chatId != null) row.put("chat_id", chatId);
                    FlashBridge.client().insert("stories", row,
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    JSONObject story = rows.length() > 0
                                            ? rows.optJSONObject(0) : null;
                                    if (story == null) {
                                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                                        return;
                                    }
                                    viewCache.clear();
                                    reactionCache.clear();
                                    TLRPC.TL_updates updates = new TLRPC.TL_updates();
                                    TL_stories.TL_updateStory update =
                                            new TL_stories.TL_updateStory();
                                    update.peer = peer;
                                    update.story = toStory(story);
                                    updates.updates.add(update);
                                    updates.date = (int) (System.currentTimeMillis() / 1000);
                                    FlashBridge.ok(cb, updates);
                                }
                                @Override public void onError(int code, String msg) {
                                    FlashBridge.err(cb, 403, "STORY_SEND_FORBIDDEN");
                                }
                            });
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
        });
    }

    private static void edit(TL_stories.TL_stories_editStory req, RequestDelegate cb) {
        String storyId = FlashBridge.uuidForInt(req.id);
        if (storyId == null) { FlashBridge.err(cb, 400, "STORY_ID_INVALID"); return; }
        Runnable save = () -> {
            try {
                Privacy privacy = parsePrivacy(req.privacy_rules);
                JSONObject row = new JSONObject()
                        .put("caption", req.caption == null ? "" : req.caption)
                        .put("privacy", privacy.value)
                        .put("privacy_allow_users", privacy.allow)
                        .put("privacy_disallow_users", privacy.disallow)
                        .put("edited_at", Instant.now().toString());
                FlashBridge.client().update("stories", "id=eq." + storyId, row,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.ok(cb, new TLRPC.TL_updates());
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.err(cb, 403, "STORY_EDIT_FORBIDDEN");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        };
        if (req.media == null) {
            save.run();
        } else {
            FlashBridge.uploadInputMedia(req.media, "stories",
                    FlashBridge.client().getUserId(), (media, kind) -> {
                        if (media == null) { save.run(); return; }
                        try {
                            FlashBridge.client().update("stories", "id=eq." + storyId,
                                    new JSONObject().put("media", media).put("kind", kind),
                                    new FlashSupabaseClient.Callback<JSONArray>() {
                                        @Override public void onSuccess(JSONArray rows) {
                                            save.run();
                                        }
                                        @Override public void onError(int code, String msg) {
                                            save.run();
                                        }
                                    });
                        } catch (Exception e) { save.run(); }
                    });
        }
    }

    private static void read(TLRPC.InputPeer input, int maxId, RequestDelegate cb) {
        peerIds(input, (authorId, chatId, peer) -> {
            String me = FlashBridge.client().getUserId();
            if (authorId != null && !authorId.equals(me)) {
                try {
                    FlashBridge.client().upsert("story_read_state", "viewer_id,author_id",
                            new JSONObject().put("viewer_id", me)
                                    .put("author_id", authorId)
                                    .put("max_story_created_at", Instant.now().toString()),
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {}
                                @Override public void onError(int code, String msg) {}
                            });
                } catch (Exception ignored) {}
            }
            ArrayList<Integer> ids = new ArrayList<>();
            ids.add(maxId);
            incrementViews(input, ids, cb);
        });
    }

    private static void incrementViews(TLRPC.InputPeer input, ArrayList<Integer> ids,
                                       RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (ids == null || ids.isEmpty()) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return;
        }
        final int[] remaining = {ids.size()};
        for (Integer id : ids) {
            String storyId = id == null ? null : FlashBridge.uuidForInt(id);
            if (storyId == null) {
                if (--remaining[0] == 0) FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                continue;
            }
            try {
                FlashBridge.client().upsert("story_views", "story_id,viewer_id",
                        new JSONObject().put("story_id", storyId)
                                .put("viewer_id", me)
                                .put("viewed_at", Instant.now().toString()),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                if (--remaining[0] == 0) {
                                    FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                                }
                            }
                            @Override public void onError(int code, String msg) {
                                if (--remaining[0] == 0) {
                                    FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                                }
                            }
                        });
            } catch (Exception e) {
                if (--remaining[0] == 0) FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            }
        }
    }

    private static void views(TLRPC.InputPeer input, ArrayList<Integer> ids,
                              RequestDelegate cb) {
        ArrayList<String> uuids = new ArrayList<>();
        if (ids != null) {
            for (Integer id : ids) {
                String uuid = id == null ? null : FlashBridge.uuidForInt(id);
                if (uuid != null) uuids.add(uuid);
            }
        }
        if (uuids.isEmpty()) {
            FlashBridge.ok(cb, new TL_stories.TL_stories_storyViews());
            return;
        }
        FlashBridge.client().select("stories",
                "id=in.(" + String.join(",", uuids) + ")&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        loadViewsAndReactions(rows, () -> {
                            TL_stories.TL_stories_storyViews res =
                                    new TL_stories.TL_stories_storyViews();
                            Set<String> viewers = new HashSet<>();
                            for (String uuid : uuids) {
                                res.views.add(viewsObject(uuid));
                                ArrayList<JSONObject> viewRows = viewCache.get(uuid);
                                if (viewRows != null) {
                                    for (JSONObject row : viewRows) {
                                        viewers.add(row.optString("viewer_id"));
                                    }
                                }
                            }
                            FlashBridge.loadProfiles(new ArrayList<>(viewers), users -> {
                                res.users.addAll(users);
                                FlashBridge.ok(cb, res);
                            });
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void viewsList(TL_stories.TL_stories_getStoryViewsList req,
                                  RequestDelegate cb) {
        String storyId = FlashBridge.uuidForInt(req.id);
        if (storyId == null) {
            FlashBridge.ok(cb, new TL_stories.TL_storyViewsList());
            return;
        }
        FlashBridge.client().select("story_views",
                "story_id=eq." + storyId + "&select=*&order=viewed_at.desc&limit="
                        + Math.max(1, Math.min(req.limit <= 0 ? 50 : req.limit, 100)),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        FlashBridge.client().select("story_reactions",
                                "story_id=eq." + storyId + "&select=*",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray reactions) {
                                        buildViewsList(rows, reactions, cb);
                                    }
                                    @Override public void onError(int code, String msg) {
                                        buildViewsList(rows, new JSONArray(), cb);
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void buildViewsList(JSONArray rows, JSONArray reactions,
                                       RequestDelegate cb) {
        Map<String, String> reactionByUser = new HashMap<>();
        for (int i = 0; i < reactions.length(); i++) {
            JSONObject row = reactions.optJSONObject(i);
            if (row != null) reactionByUser.put(row.optString("user_id"),
                    row.optString("emoji", ""));
        }
        TL_stories.TL_storyViewsList res = new TL_stories.TL_storyViewsList();
        res.count = rows.length();
        res.views_count = rows.length();
        res.reactions_count = reactions.length();
        Set<String> viewers = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String viewer = row.optString("viewer_id");
            viewers.add(viewer);
            TL_stories.TL_storyView view = new TL_stories.TL_storyView();
            view.user_id = FlashBridge.longId(viewer);
            view.date = (int) FlashBridge.epochSeconds(row.optString("viewed_at", null));
            String emoji = reactionByUser.get(viewer);
            if (emoji != null && !emoji.isEmpty()) view.reaction = reactionObject(emoji);
            res.views.add(view);
        }
        FlashBridge.loadProfiles(new ArrayList<>(viewers), users -> {
            res.users.addAll(users);
            FlashBridge.ok(cb, res);
        });
    }

    private static void react(TLRPC.InputPeer input, int storyIntId,
                              TLRPC.Reaction reaction, RequestDelegate cb) {
        String storyId = FlashBridge.uuidForInt(storyIntId);
        String emoji = reactionString(reaction);
        if (storyId == null) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return;
        }
        if (emoji.isEmpty()) {
            FlashBridge.client().delete("story_reactions",
                    "story_id=eq." + storyId + "&user_id=eq."
                            + FlashBridge.client().getUserId(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                    });
            return;
        }
        try {
            FlashBridge.client().upsert("story_reactions", "story_id,user_id",
                    new JSONObject().put("story_id", storyId)
                            .put("user_id", FlashBridge.client().getUserId())
                            .put("emoji", emoji),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403, "STORY_REACTION_FORBIDDEN");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void delete(TLRPC.InputPeer input, ArrayList<Integer> ids,
                               RequestDelegate cb) {
        ArrayList<String> uuids = new ArrayList<>();
        if (ids != null) {
            for (Integer id : ids) {
                String uuid = id == null ? null : FlashBridge.uuidForInt(id);
                if (uuid != null) uuids.add(uuid);
            }
        }
        if (uuids.isEmpty()) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return;
        }
        FlashBridge.client().delete("stories",
                "id=in.(" + String.join(",", uuids) + ")",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 403, "STORY_DELETE_FORBIDDEN");
                    }
                });
    }

    private static void togglePinned(TLRPC.InputPeer input, ArrayList<Integer> ids,
                                     boolean pinned, RequestDelegate cb) {
        ArrayList<String> uuids = new ArrayList<>();
        if (ids != null) {
            for (Integer id : ids) {
                String uuid = id == null ? null : FlashBridge.uuidForInt(id);
                if (uuid != null) uuids.add(uuid);
            }
        }
        if (uuids.isEmpty()) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return;
        }
        try {
            FlashBridge.client().update("stories",
                    "id=in.(" + String.join(",", uuids) + ")",
                    new JSONObject().put("is_pinned", pinned),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403, "STORY_PIN_FORBIDDEN");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void toggleHidden(TLRPC.InputPeer input, boolean hidden,
                                     RequestDelegate cb) {
        peerIds(input, (authorId, chatId, peer) -> {
            if (authorId == null) {
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                return;
            }
            String me = FlashBridge.client().getUserId();
            if (hidden) {
                try {
                    FlashBridge.client().upsert("story_hidden_peers", "viewer_id,author_id",
                            new JSONObject().put("viewer_id", me)
                                    .put("author_id", authorId),
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                                }
                                @Override public void onError(int code, String msg) {
                                    FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                                }
                            });
                } catch (Exception e) {
                    FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                }
            } else {
                FlashBridge.client().delete("story_hidden_peers",
                        "viewer_id=eq." + me + "&author_id=eq." + authorId,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                            }
                        });
            }
        });
    }

    public static void realtime(String table, String event, JSONObject record,
                                JSONObject oldRecord) {
        JSONObject row = record != null ? record : oldRecord;
        if (row == null) return;
        if ("stories".equals(table)) {
            TLRPC.TL_updates updates = new TLRPC.TL_updates();
            TL_stories.TL_updateStory update = new TL_stories.TL_updateStory();
            String chatId = row.optString("chat_id", "");
            if (!chatId.isEmpty() && !"null".equals(chatId)) {
                TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
                peer.channel_id = FlashBridge.longId(chatId);
                update.peer = peer;
            } else {
                TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
                peer.user_id = FlashBridge.longId(row.optString("author_id"));
                update.peer = peer;
            }
            if ("DELETE".equals(event)) {
                TL_stories.TL_storyItemDeleted deleted =
                        new TL_stories.TL_storyItemDeleted();
                deleted.id = FlashBridge.intId(row.optString("id"));
                update.story = deleted;
            } else {
                update.story = toStory(row);
            }
            updates.updates.add(update);
            FlashBridge.pushUpdates(updates);
        } else if ("story_views".equals(table) || "story_reactions".equals(table)) {
            // Views/reactions refresh through getStoriesViews; realtime event
            // still wakes the original controller via a story update when the
            // story row is known locally.
            String storyId = row.optString("story_id", "");
            if (!storyId.isEmpty()) {
                FlashBridge.client().select("stories", "id=eq." + storyId + "&select=*",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                if (rows.length() > 0 && rows.optJSONObject(0) != null) {
                                    realtime("stories", "UPDATE",
                                            rows.optJSONObject(0), null);
                                }
                            }
                            @Override public void onError(int code, String msg) {}
                        });
            }
        }
    }
}
