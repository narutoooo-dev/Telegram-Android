package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_feed;

import java.util.ArrayList;

/**
 * Voice-to-text + translation behind the ORIGINAL Telegram UI
 * (transcribe button on voice messages, translate action on messages).
 * Work happens in Edge Functions (transcribe = Groq Whisper Large v3
 * Turbo; translate = LibreTranslate/Azure/Google abstraction) with
 * server cache + per-user daily quotas. Provider keys are Edge Function
 * secrets only; until Naruto enters them and enables the provider in
 * Admin, the functions return not_configured and the original UI gets
 * an honest TRANSCRIPTION_UNAVAILABLE / TRANSLATION_UNAVAILABLE error —
 * never fake text.
 */
final class FlashAi {

    private FlashAi() {}

    static boolean handle(TLObject request, RequestDelegate cb) {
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
        if (request instanceof TLRPC.TL_messages_getTranscriptionLangs) {
            // Original DictationLanguages expects Vector.Strings; Whisper
            // auto-detects, Arabic first for Naruto's users.
            org.telegram.tgnet.Vector.Strings res =
                    new org.telegram.tgnet.Vector.Strings();
            res.values.add("ar");
            res.values.add("en");
            FlashBridge.ok(cb, res);
            return true;
        }
        return false;
    }

    private static void postFunction(String name, JSONObject body,
                                     FlashSupabaseClient.Callback<JSONObject> cb) {
        FlashBridge.client().request("POST",
                FlashServerConfig.FUNCTIONS_URL + "/" + name, body, true, cb);
    }

    private static void mapError(RequestDelegate cb, int code, String msg,
                                 String unavailable) {
        if (msg != null && msg.contains("not_configured")) {
            FlashBridge.err(cb, 403, unavailable);
        } else if (msg != null && msg.contains("quota_exceeded")) {
            FlashBridge.err(cb, 429, "FLOOD_WAIT");
        } else {
            FileLog.e("FlashAi " + code + " " + msg);
            FlashBridge.err(cb, code > 0 ? code : 500, unavailable);
        }
    }

    private static void transcribe(TLRPC.TL_messages_transcribeAudio req,
                                   RequestDelegate cb) {
        String messageUuid = FlashBridge.uuidForInt(req.msg_id);
        if (messageUuid == null) {
            FlashBridge.err(cb, 400, "MSG_ID_INVALID");
            return;
        }
        try {
            JSONObject body = new JSONObject().put("message_id", messageUuid);
            postFunction("transcribe", body,
                    new FlashSupabaseClient.Callback<JSONObject>() {
                        @Override public void onSuccess(JSONObject json) {
                            TLRPC.TL_messages_transcribedAudio res =
                                    new TLRPC.TL_messages_transcribedAudio();
                            res.pending = false;
                            res.transcription_id = req.msg_id;
                            res.text = json.optString("text", "");
                            long used = json.optLong("used", 0);
                            long limit = json.optLong("limit", 0);
                            res.trial_remains_num = limit > 0
                                    ? (int) Math.max(0, limit - used) : 0;
                            res.trial_remains_until_date = 0;
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            mapError(cb, code, msg, "TRANSCRIPTION_UNAVAILABLE");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "TRANSCRIPTION_UNAVAILABLE");
        }
    }

    private static void translateText(TLRPC.TL_messages_translateText req,
                                      RequestDelegate cb) {
        ArrayList<String> texts = new ArrayList<>();
        if (req.text != null) {
            for (TLRPC.TL_textWithEntities t : req.text) {
                texts.add(t == null ? "" : t.text);
            }
        }
        if (!texts.isEmpty()) {
            doTranslate(texts, req.to_lang, cb);
            return;
        }
        // Message-id form: resolve our message uuids, read their text.
        if (req.id == null || req.id.isEmpty()) {
            FlashBridge.err(cb, 400, "TEXT_EMPTY");
            return;
        }
        StringBuilder ids = new StringBuilder();
        for (Integer id : req.id) {
            String uuid = FlashBridge.uuidForInt(id);
            if (uuid != null) {
                if (ids.length() > 0) ids.append(',');
                ids.append(uuid);
            }
        }
        if (ids.length() == 0) {
            FlashBridge.err(cb, 400, "MSG_ID_INVALID");
            return;
        }
        FlashBridge.client().select("messages",
                "id=in.(" + ids + ")&select=id,text",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ArrayList<String> found = new ArrayList<>();
                        for (Integer id : req.id) {
                            String uuid = FlashBridge.uuidForInt(id);
                            String text = "";
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row != null && uuid != null
                                        && uuid.equals(row.optString("id"))) {
                                    text = row.optString("text", "");
                                    break;
                                }
                            }
                            found.add(text);
                        }
                        doTranslate(found, req.to_lang, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        mapError(cb, code, msg, "TRANSLATION_UNAVAILABLE");
                    }
                });
    }

    static void translateFeed(TL_feed.TL_feed_translatePosts req,
                              RequestDelegate cb) {
        // Feed posts carry no resolvable text mapping yet; honest gate
        // instead of translating the wrong posts.
        FlashBridge.err(cb, 403, "TRANSLATION_UNAVAILABLE");
    }

    private static void doTranslate(ArrayList<String> texts, String toLang,
                                    RequestDelegate cb) {
        try {
            JSONArray arr = new JSONArray();
            for (String t : texts) arr.put(t);
            JSONObject body = new JSONObject()
                    .put("texts", arr)
                    .put("to", toLang == null ? "ar" : toLang);
            postFunction("translate", body,
                    new FlashSupabaseClient.Callback<JSONObject>() {
                        @Override public void onSuccess(JSONObject json) {
                            TLRPC.TL_messages_translateResult res =
                                    new TLRPC.TL_messages_translateResult();
                            JSONArray out = json.optJSONArray("texts");
                            for (int i = 0; i < texts.size(); i++) {
                                TLRPC.TL_textWithEntities item =
                                        new TLRPC.TL_textWithEntities();
                                item.text = out == null ? texts.get(i)
                                        : out.optString(i, texts.get(i));
                                res.result.add(item);
                            }
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            mapError(cb, code, msg, "TRANSLATION_UNAVAILABLE");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "TRANSLATION_UNAVAILABLE");
        }
    }
}
