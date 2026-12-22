package org.telegram.messenger.flash;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.core.app.NotificationCompat;

import com.google.firebase.messaging.FirebaseMessaging;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;

import java.util.Map;

/**
 * FCM token registration + killed-app push display for Naruto's own
 * Supabase server.
 *
 * Registration: device_tokens (RLS: own rows only), from the original
 * GcmPushListenerService.onNewToken and after login.
 *
 * Display: our server sends DATA-ONLY high-priority FCM messages with
 * flash_type=message|call (see edge-functions/push-send). The original
 * service hands those to handlePush() here, which posts a notification
 * with the original small icon and the original open-chat intent
 * (action "com.tmessages.openchat" + userId/chatId extras, exactly what
 * LaunchActivity already handles). No new screens. Reply/mark-read
 * inline actions are NOT faked: they need the original
 * NotificationCallbackReceiver wired to our server first.
 *
 * Push SENDING is server-side only (Firebase service-account key in
 * Supabase Edge Function secrets, entered securely by Naruto, never in
 * the app or chat). Until that key exists push-send returns
 * not_configured and no notification is sent; nothing here pretends
 * otherwise.
 */
public final class FlashPush {
    private FlashPush() {}

    private static final String CHANNEL_MESSAGES = "flash_messages";
    private static final String CHANNEL_CALLS = "flash_calls";

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext
                .getSharedPreferences("flash_push", Context.MODE_PRIVATE);
    }

    /** Called from GcmPushListenerService.onNewToken (original service). */
    public static void onNewToken(String token) {
        if (token == null || token.isEmpty()) return;
        prefs().edit().putString("fcm_token", token).apply();
        register(token);
    }

    /** Called after login: fetch current token and register it. */
    public static void registerCurrent() {
        try {
            FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
                if (task.isSuccessful() && task.getResult() != null) {
                    onNewToken(task.getResult());
                } else {
                    String saved = prefs().getString("fcm_token", null);
                    if (saved != null) register(saved);
                }
            });
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** Called on sign-out so a shared device stops receiving this account. */
    public static void unregisterCurrent() {
        String token = prefs().getString("fcm_token", null);
        if (token == null) return;
        FlashSupabaseClient client =
                FlashSupabaseClient.get(ApplicationLoader.applicationContext);
        if (!client.isLoggedIn()) return;
        try {
            client.delete("device_tokens",
                    "token=eq." + java.net.URLEncoder.encode(token, "UTF-8"),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray r) {}
                        @Override public void onError(int c, String m) {}
                    });
        } catch (Exception ignored) {}
    }

    private static void register(String token) {
        FlashSupabaseClient client =
                FlashSupabaseClient.get(ApplicationLoader.applicationContext);
        if (!client.isLoggedIn()) return; // registered after login instead
        try {
            JSONObject row = new JSONObject()
                    .put("user_id", client.getUserId())
                    .put("token", token)
                    .put("platform", "android")
                    .put("package_name",
                            ApplicationLoader.applicationContext.getPackageName());
            client.insert("device_tokens", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FileLog.d("FlashPush token registered");
                        }
                        @Override public void onError(int code, String msg) {
                            // Token already known: refresh owner/package.
                            // RLS only lets the current owner update, so a
                            // token left by a previous account on this
                            // device is reclaimed via the RPC below.
                            reclaim(token);
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void reclaim(String token) {
        FlashSupabaseClient client =
                FlashSupabaseClient.get(ApplicationLoader.applicationContext);
        try {
            JSONObject args = new JSONObject()
                    .put("p_token", token)
                    .put("p_package", ApplicationLoader.applicationContext
                            .getPackageName());
            client.rpc("claim_device_token", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray r) {
                            FileLog.d("FlashPush token claimed");
                        }
                        @Override public void onError(int c, String m) {
                            FileLog.d("FlashPush token claim failed: " + c);
                        }
                    });
        } catch (Exception ignored) {}
    }

    // ---------- requesting a push (sender side) ----------

    /** After a message is stored, ask the server to push other members. */
    public static void requestMessagePush(String messageId) {
        if (messageId == null || messageId.isEmpty()) return;
        try {
            requestPush(new JSONObject()
                    .put("type", "message")
                    .put("message_id", messageId));
        } catch (Exception ignored) {}
    }

    /** After a secret-chat invite/message, ask the server to push
     *  the other participant. Payload is generic by design (original
     *  secret push): sender name + "You have a new message", never
     *  content, which the server cannot read anyway. */
    public static void requestSecretPush(long secretChatId) {
        if (secretChatId <= 0) return;
        try {
            requestPush(new JSONObject()
                    .put("type", "secret")
                    .put("secret_chat_id", secretChatId));
        } catch (Exception ignored) {}
    }

    /** When starting a 1:1 call, ask the server to ring the callee. */
    public static void requestCallPush(String toUserId, boolean video) {
        if (toUserId == null || toUserId.isEmpty()) return;
        try {
            requestPush(new JSONObject()
                    .put("type", "call")
                    .put("to_user_id", toUserId)
                    .put("video", video));
        } catch (Exception ignored) {}
    }

    private static void requestPush(JSONObject body) {
        FlashSupabaseClient client =
                FlashSupabaseClient.get(ApplicationLoader.applicationContext);
        if (!client.isLoggedIn()) return;
        client.request("POST", FlashServerConfig.FUNCTIONS_URL + "/push-send",
                body, true, new FlashSupabaseClient.Callback<JSONObject>() {
                    @Override public void onSuccess(JSONObject r) {}
                    @Override public void onError(int c, String m) {
                        // 503 not_configured until Naruto sets the Firebase
                        // service-account secret; message itself is stored.
                        FileLog.d("FlashPush push-send: " + c);
                    }
                });
    }

    // ---------- displaying a push (receiver side, killed app) ----------

    public static void handlePush(Map<String, String> data) {
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null || data == null) return;
            String type = data.get("flash_type");
            boolean isCall = "call".equals(type);
            String title = data.getOrDefault("title", "Flash");
            String body = data.getOrDefault("body", "");
            long userId = parseLong(data.get("sender_dialog_id"));
            long chatId = parseLong(data.get("chat_dialog_id"));
            long topicId = parseLong(data.get("topic_id"));
            long messageSeq = parseLong(data.get("message_seq"));
            long secretChatId = parseLong(data.get("secret_chat_id"));
            String chatUuid = data.getOrDefault("chat_id", "");

            ensureChannels(context);

            Intent intent = new Intent("com.tmessages.openchat");
            intent.setPackage(context.getPackageName());
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            if (secretChatId != 0
                    && secretChatId <= Integer.MAX_VALUE) {
                // Original openchat encId extra -> secret chat.
                // LaunchActivity checks it only when chat/user are 0.
                intent.putExtra("encId", (int) secretChatId);
            } else {
                if (chatId != 0) intent.putExtra("chatId", chatId);
                if (userId != 0) intent.putExtra("userId", userId);
            }
            // Original LaunchActivity openchat extras: land in the
            // exact topic/message, not the forum topic list.
            if (topicId != 0) intent.putExtra("topicId", topicId);
            if (messageSeq != 0 && messageSeq <= Integer.MAX_VALUE) {
                intent.putExtra("message_id", (int) messageSeq);
            }
            intent.putExtra("currentAccount", 0);
            int requestCode = (int) ((chatUuid + ":" + topicId)
                        .hashCode() & 0x7fffffff);
            PendingIntent content = PendingIntent.getActivity(context,
                    requestCode, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_IMMUTABLE);

            NotificationCompat.Builder builder = new NotificationCompat.Builder(
                    context, isCall ? CHANNEL_CALLS : CHANNEL_MESSAGES)
                    .setSmallIcon(R.drawable.notification)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                    .setContentIntent(content)
                    .setAutoCancel(!isCall)
                    .setCategory(isCall ? NotificationCompat.CATEGORY_CALL
                            : NotificationCompat.CATEGORY_MESSAGE)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setDefaults(Notification.DEFAULT_SOUND
                            | Notification.DEFAULT_VIBRATE)
                    .setGroup(isCall ? "flash_calls" : "flash_messages");
            if (isCall) {
                builder.setFullScreenIntent(content, true)
                        .setOngoing(true)
                        .setTimeoutAfter(45000);
            }
            NotificationManager manager = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                // One notification per chat: a newer message replaces the
                // older one instead of stacking duplicates.
                // One notification per topic so topics do not replace
                // each other's alerts.
                manager.notify(chatUuid.isEmpty() ? "flash"
                                : chatUuid + ":" + topicId,
                        isCall ? 2001 : 1001, builder.build());
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void ensureChannels(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        if (manager.getNotificationChannel(CHANNEL_MESSAGES) == null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_MESSAGES, "Messages",
                    NotificationManager.IMPORTANCE_HIGH);
            channel.enableVibration(true);
            manager.createNotificationChannel(channel);
        }
        if (manager.getNotificationChannel(CHANNEL_CALLS) == null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_CALLS, "Calls",
                    NotificationManager.IMPORTANCE_HIGH);
            channel.enableVibration(true);
            channel.setSound(android.provider.Settings.System.DEFAULT_RINGTONE_URI,
                    Notification.AUDIO_ATTRIBUTES_DEFAULT);
            manager.createNotificationChannel(channel);
        }
    }

    private static long parseLong(String value) {
        try {
            return value == null ? 0 : Long.parseLong(value);
        } catch (Exception e) {
            return 0;
        }
    }
}

