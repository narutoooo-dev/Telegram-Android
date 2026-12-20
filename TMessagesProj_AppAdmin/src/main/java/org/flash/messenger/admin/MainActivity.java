package org.flash.messenger.admin;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.FragmentFloatingButton;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.OutlineTextContainerView;
import org.telegram.ui.Components.RLottieImageView;
import org.telegram.ui.Components.TransformableLoginButtonView;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/**
 * Flash Admin (org.flash.messenger.admin).
 * UI is built ONLY from the fork's original Telegram components:
 * LoginActivity original phone-stage components (RLottieImageView, OutlineTextContainerView,
 * EditTextBoldCursor, FragmentFloatingButton + TransformableLoginButtonView),
 * ActionBar, HeaderCell / TextSettingsCell / ShadowSectionCell / TextInfoPrivacyCell,
 * BottomSheet, Theme colors and AndroidUtilities fonts. No invented layouts.
 * Every action is a server RPC that re-checks owner/admin and audits.
 */
public class MainActivity extends Activity {
    private static final String BASE = "https://iupoiaczrjmuuiqawziy.supabase.co";
    private static final String KEY =
            "sb_publishable_nr1INyH3v42i7nRHU4eyAw_Ou6bCYnA";
    private String token;
    private LinearLayout root;
    private final java.util.concurrent.ExecutorService pool =
            Executors.newFixedThreadPool(3);

    interface Cb { void run(JSONArray rows, String error); }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        // Original Telegram cells draw with Theme's shared paints/drawables
        // (e.g. TextSettingsCell -> Theme.dividerPaint). LaunchActivity
        // initializes them before any UI; Admin bypasses LaunchActivity,
        // so it must do the same or the first divider crashes with an NPE.
        Theme.createCommonChatResources();
        Theme.createDialogsResources(this);
        token = prefs().getString("token", null);
        if (token == null) showLogin(); else verifyAdmin();
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("flash_admin", MODE_PRIVATE);
    }

    // ---------- original-component screen scaffolding ----------
    private LinearLayout screen(String title, boolean back) {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        frame.addView(column, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        ActionBar actionBar = new ActionBar(this);
        actionBar.setTitle(title);
        if (back) {
            actionBar.setBackButtonImage(R.drawable.ic_ab_back);
            actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
                @Override public void onItemClick(int id) {
                    if (id == -1) verifyAdmin();
                }
            });
        }
        column.addView(actionBar, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(root, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));
        column.addView(scroll, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, 0, 1f));
        setContentView(frame);
        return root;
    }

    private void header(String text) {
        HeaderCell cell = new HeaderCell(this);
        cell.setText(text);
        cell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        root.addView(cell, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void info(String text) {
        TextInfoPrivacyCell cell = new TextInfoPrivacyCell(this);
        cell.setText(text);
        root.addView(cell, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void shadow() {
        root.addView(new ShadowSectionCell(this), LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private TextSettingsCell row(String text, String value, boolean divider,
                                 View.OnClickListener click) {
        TextSettingsCell cell = new TextSettingsCell(this);
        cell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        if (value == null) cell.setText(text, divider);
        else cell.setTextAndValue(text, value, divider);
        if (click != null) {
            cell.setOnClickListener(click);
            cell.setBackground(Theme.getSelectorDrawable(false));
        }
        root.addView(cell, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        return cell;
    }

    private EditTextBoldCursor field(String hint, boolean password) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        OutlineTextContainerView outline = new OutlineTextContainerView(this);
        outline.setText(hint);
        EditTextBoldCursor edit = new EditTextBoldCursor(this);
        edit.setCursorSize(AndroidUtilities.dp(20));
        edit.setCursorWidth(1.5f);
        edit.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        edit.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        edit.setMaxLines(1);
        edit.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        if (password) edit.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        edit.setOnFocusChangeListener((v, hasFocus) ->
                outline.animateSelection(hasFocus ? 1f : 0f));
        edit.setBackground(null);
        edit.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(16),
                AndroidUtilities.dp(16), AndroidUtilities.dp(16));
        outline.attachEditText(edit);
        outline.addView(edit, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
        wrap.addView(outline, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, 58, 16, 12, 16, 12));
        root.addView(wrap, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        return edit;
    }

    private void toast(String text) {
        runOnUiThread(() -> Toast.makeText(this, text, Toast.LENGTH_LONG).show());
    }

    private void sheet(String title, String[] items,
                       android.content.DialogInterface.OnClickListener click) {
        new BottomSheet.Builder(this).setTitle(title).setItems(items, click).show();
    }

    // ---------- network ----------
    private void request(String method, String url, JSONObject body, boolean auth, Cb cb) {
        pool.execute(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestMethod(method);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                conn.setRequestProperty("apikey", KEY);
                conn.setRequestProperty("Authorization", "Bearer "
                        + (auth && token != null ? token : KEY));
                if (body != null) {
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json");
                    conn.setRequestProperty("Prefer", "return=representation");
                    try (OutputStream out = conn.getOutputStream()) {
                        out.write(body.toString().getBytes(StandardCharsets.UTF_8));
                    }
                }
                int code = conn.getResponseCode();
                InputStream in = code >= 200 && code < 300
                        ? conn.getInputStream() : conn.getErrorStream();
                StringBuilder sb = new StringBuilder();
                if (in != null) {
                    try (BufferedReader r = new BufferedReader(
                            new InputStreamReader(in, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = r.readLine()) != null) sb.append(line);
                    }
                }
                String text = sb.toString().trim();
                if (code < 200 || code >= 300) cb.run(null, text);
                else if (text.isEmpty()) cb.run(new JSONArray(), null);
                else if (text.startsWith("[")) cb.run(new JSONArray(text), null);
                else if (text.startsWith("{"))
                    cb.run(new JSONArray().put(new JSONObject(text)), null);
                else cb.run(new JSONArray().put(text), null);
            } catch (Exception e) {
                cb.run(null, String.valueOf(e.getMessage()));
            }
        });
    }

    private void rpc(String fn, JSONObject args, Cb cb) {
        request("POST", BASE + "/rest/v1/rpc/" + fn, args, true, cb);
    }

    private void select(String table, String query, Cb cb) {
        request("GET", BASE + "/rest/v1/" + table + "?" + query, null, true, cb);
    }

    private JSONObject obj(Object... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 1 < kv.length; i += 2)
                o.put(String.valueOf(kv[i]), kv[i + 1]);
        } catch (Exception ignored) {}
        return o;
    }

    // ---------- login: original phone screen + bot verification only ----------
    private String pendingSessionId;
    private String pendingCode;

    private void showLogin() {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        frame.addView(column, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        root = column;

        FrameLayout imageFrame = new FrameLayout(this);
        RLottieImageView image = new RLottieImageView(this);
        image.setAnimation(R.raw.tsv_setup_intro, 120, 120);
        image.setAutoRepeat(false);
        imageFrame.addView(image, LayoutHelper.createFrame(120, 120, Gravity.CENTER_HORIZONTAL));
        column.addView(imageFrame, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));

        TextView title = new TextView(this);
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        title.setTypeface(AndroidUtilities.bold());
        title.setText("إدارة Flash");
        title.setGravity(Gravity.CENTER);
        title.setLineSpacing(AndroidUtilities.dp(2), 1.0f);
        title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        column.addView(title, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL, 32, 16, 32, 0));

        TextView subtitle = new TextView(this);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        subtitle.setGravity(Gravity.CENTER);
        subtitle.setLineSpacing(AndroidUtilities.dp(2), 1.0f);
        subtitle.setText("رقم الهاتف فقط، والتحقق عبر بوت تيليجرام. الدخول بالرقم وحده لا يمنح صلاحية الإدارة.");
        subtitle.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText6));
        column.addView(subtitle, LayoutHelper.createLinear(
                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL, 32, 8, 32, 0));

        EditTextBoldCursor phone = field("رقم الهاتف (+20…)", false);
        phone.setInputType(InputType.TYPE_CLASS_PHONE);
        EditTextBoldCursor code = field("رمز التحقق المكوّن من 6 أرقام", true);

        FragmentFloatingButton floating = new FragmentFloatingButton(this, null);
        floating.setButtonVisible(true, false);
        TransformableLoginButtonView icon = new TransformableLoginButtonView(this);
        icon.setTransformType(TransformableLoginButtonView.TRANSFORM_OPEN_ARROW);
        icon.setProgress(1f);
        icon.setDrawBackground(false);
        floating.addView(icon, LayoutHelper.createFrame(56, 56, Gravity.CENTER));
        floating.addAdditionalView(icon);
        frame.addView(floating, FragmentFloatingButton.createDefaultLayoutParamsBig());
        floating.setOnClickListener(v -> {
            if (pendingSessionId == null) {
                // Step 1: start bot verification, open @FlashMessengerVerifyBot.
                rpcAnon("start_phone_verification",
                        obj("p_phone", phone.getText().toString().trim()),
                        (rows, error) -> runOnUiThread(() -> {
                            JSONObject r = rows != null && rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (r == null || r.has("error")) {
                                toast("تعذّر بدء التحقق، راجع الرقم");
                                return;
                            }
                            pendingSessionId = r.optString("session_id");
                            pendingCode = r.optString("code");
                            code.setText(pendingCode);
                            try {
                                startActivity(new android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        android.net.Uri.parse("https://t.me/"
                                                + r.optString("bot_username")
                                                + "?start=" + pendingCode)));
                            } catch (Exception e) {
                                toast("افتح بوت التحقق في تيليجرام وأرسل الرمز");
                            }
                            toast("أرسل الرمز للبوت وشارك رقمك، ثم عد واضغط السهم");
                        }));
            } else {
                // Step 2: exchange verified session, then server checks admin.
                if (!code.getText().toString().trim().equals(pendingCode)) {
                    toast("الرمز غير صحيح");
                    return;
                }
                request("POST", BASE + "/functions/v1/phone-login",
                        obj("session_id", pendingSessionId, "code", pendingCode), false,
                        (rows, error) -> {
                            if (error != null || rows == null || rows.length() == 0) {
                                toast("لم يكتمل التحقق في البوت بعد");
                                return;
                            }
                            token = rows.optJSONObject(0).optString("access_token", null);
                            String refresh = rows.optJSONObject(0)
                                    .optString("refresh_token", null);
                            prefs().edit().putString("token", token)
                                    .putString("refresh", refresh).apply();
                            pendingSessionId = null;
                            verifyAdmin();
                        });
            }
        });
        setContentView(frame);
    }

    private void rpcAnon(String fn, JSONObject args, Cb cb) {
        request("POST", BASE + "/rest/v1/rpc/" + fn, args, false, cb);
    }

    private void verifyAdmin() {
        rpc("admin_me", new JSONObject(), (rows, error) -> runOnUiThread(() -> {
            JSONObject me = rows != null && rows.length() > 0 ? rows.optJSONObject(0) : null;
            String role = me == null ? "" : me.optString("role", "");
            if (!"owner".equals(role) && !"admin".equals(role)) {
                token = null;
                prefs().edit().remove("token").apply();
                toast("هذا الحساب ليس له صلاحية إدارة");
                showLogin();
            } else {
                showHome(me);
            }
        }));
    }

    // ---------- home: original settings cells ----------
    private void showHome(JSONObject me) {
        screen("إدارة Flash", false);
        header(me.optString("display_name", "") + " (" + me.optString("role", "") + ")");
        TextSettingsCell stats = row("الإحصائيات", "…", false, null);
        shadow();
        header("الإدارة");
        row("المستخدمون", null, true, v -> showUsers());
        row("البلاغات", null, true, v -> showReports());
        row("المجموعات والقنوات", null, true, v -> showChats());
        row("البوتات", null, true, v -> showBots());
        row("تعديل BotFather (المالك فقط)", null, true, v -> editBotFather());
        row("الهدايا وإنشاء هدية", null, true, v -> showGifts());
        row("اليوزرات المميزة", null, true, v -> showUsernames());
        row("الدفع والأسعار (المالك فقط)", null, true, v -> showPayments());
        row("الملصقات", null, true, v -> showStickers());
        row("إعلان رسمي", null, true, v -> showAnnounce());
        row("مفاتيح الميزات والتوزيع", null, true, v -> showFlags());
        row("حدود التطبيق (عادي / بريميوم)", null, true, v -> showLimits());
        row("الحد الأدنى للإصدار", null, true, v -> showMinVersion());
        row("المكالمات واللايف والتفريغ والترجمة", null, true, v -> showCallsAi());
        row("حالة السيرفر والإيرادات والتخزين", null, true, v -> showStatus());
        row("أسعار البريميوم وحزم النجوم", null, true, v -> showPricing());
        row("مزادات اليوزرات", null, true, v -> showAuctions());
        row("سجل التدقيق", null, false, v -> showAudit());
        shadow();
        TextSettingsCell logout = row("تسجيل الخروج", null, false, v -> {
            token = null;
            prefs().edit().remove("token").remove("refresh").apply();
            showLogin();
        });
        logout.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        rpc("admin_stats", new JSONObject(), (rows, error) -> runOnUiThread(() -> {
            if (rows != null && rows.length() > 0) {
                JSONObject st = rows.optJSONObject(0);
                stats.setTextAndValue("المستخدمون / بريميوم / موثّقون",
                        st.optLong("users") + " / " + st.optLong("premium_users")
                                + " / " + st.optLong("verified_users")
                                + " | مجموعات " + st.optLong("groups")
                                + " قنوات " + st.optLong("channels")
                                + " بلاغات " + st.optLong("open_reports"), true);
            } else {
                stats.setTextAndValue("الإحصائيات", "غير متاحة الآن", true);
            }
        }));
    }

    private void showStickers() {
        screen("حزم الملصقات", true);
        row("إنشاء حزمة جديدة", null, false, v -> createStickerPack());
        shadow();
        header("الحزم الحالية");
        select("sticker_packs", "select=*&order=created_at.desc&limit=100",
                (rows, error) -> runOnUiThread(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject pack = rows.optJSONObject(i);
                        if (pack != null) row(pack.optString("title"),
                                "@" + pack.optString("short_name")
                                        + (pack.optBoolean("is_active") ? " (منشورة)" : " (مسودة)")
                                        + (pack.optBoolean("is_scam") ? " SCAM" : ""),
                                i < rows.length() - 1, v -> stickerPackActions(pack));
                    }
                    shadow();
                }));
    }

    private void createStickerPack() {
        screen("إنشاء حزمة ملصقات", true);
        EditTextBoldCursor slug = field("المعرّف الإنجليزي (مثال: flash_cats)", false);
        EditTextBoldCursor title = field("اسم الحزمة", false);
        EditTextBoldCursor shortName = field("الاسم القصير للرابط", false);
        EditTextBoldCursor kind = field("النوع: stickers / custom_emoji / masks", false);
        EditTextBoldCursor desc = field("الوصف", false);
        EditTextBoldCursor cover = field("رابط صورة الغلاف https:// (اختياري)", false);
        shadow();
        row("حفظ كمسودة", null, false, v -> rpc("admin_upsert_sticker_pack", obj(
                "p_slug", slug.getText().toString().trim().toLowerCase(),
                "p_title", title.getText().toString().trim(),
                "p_short_name", shortName.getText().toString().trim(),
                "p_kind", kind.getText().toString().trim().isEmpty()
                        ? "stickers" : kind.getText().toString().trim(),
                "p_description", desc.getText().toString().trim(),
                "p_cover_url", cover.getText().toString().trim().isEmpty()
                        ? JSONObject.NULL : cover.getText().toString().trim(),
                "p_official", true, "p_active", false, "p_scam", false),
                (rows, error) -> runOnUiThread(() -> {
                    toast(error == null ? "تم حفظ الحزمة كمسودة ✔" : "رفض السيرفر: " + error);
                    if (error == null) showStickers();
                })));
        shadow();
    }

    private void stickerPackActions(JSONObject pack) {
        boolean active = pack.optBoolean("is_active");
        sheet(pack.optString("title"), new String[]{
                        "إضافة ملصق (رفع ملف)",
                        active ? "إلغاء النشر" : "نشر الحزمة",
                        pack.optBoolean("is_scam") ? "إزالة SCAM" : "وضع SCAM",
                        "معاينة الملصقات"},
                (d, w) -> {
                    if (w == 0) uploadContent("stickers/" + pack.optString("slug"),
                            url -> addStickerItem(pack, url));
                    else if (w == 1) rpcDone("admin_publish_sticker_pack",
                            obj("p_pack", pack.optString("id"), "p_publish", !active));
                    else if (w == 2) rpcDone("admin_upsert_sticker_pack", obj(
                            "p_slug", pack.optString("slug"),
                            "p_title", pack.optString("title"),
                            "p_short_name", pack.optString("short_name"),
                            "p_kind", pack.optString("kind", "stickers"),
                            "p_description", pack.optString("description"),
                            "p_cover_url", pack.isNull("cover_url")
                                    ? JSONObject.NULL : pack.optString("cover_url"),
                            "p_official", pack.optBoolean("is_official"),
                            "p_active", active,
                            "p_scam", !pack.optBoolean("is_scam")));
                    else previewStickerPack(pack);
                });
    }

    private void addStickerItem(JSONObject pack, String url) {
        String path = url.substring(url.indexOf("/content/") + "/content/".length());
        boolean animated = url.endsWith(".tgs") || url.endsWith(".json");
        boolean video = url.endsWith(".webm");
        rpcDone("admin_upsert_sticker_item", obj(
                "p_pack", pack.optString("id"),
                "p_document_id", path, "p_emoji", "🙂",
                "p_bucket", "content", "p_path", path,
                "p_mime", video ? "video/webm" : animated ? "application/x-tgsticker" : "image/webp",
                "p_width", 512, "p_height", 512, "p_size", 0,
                "p_animated", animated, "p_video", video, "p_sort", 0));
    }

    private void previewStickerPack(JSONObject pack) {
        screen("معاينة: " + pack.optString("title"), true);
        select("sticker_items", "select=*&pack_id=eq." + pack.optString("id")
                        + "&order=sort_order,created_at&limit=200",
                (rows, error) -> runOnUiThread(() -> {
                    if (rows == null || rows.length() == 0) info("لا توجد ملصقات بعد.");
                    else for (int i = 0; i < rows.length(); i++) {
                        JSONObject item = rows.optJSONObject(i);
                        if (item != null) row(item.optString("emoji") + " " + item.optString("path"),
                                item.optString("mime_type"), i < rows.length() - 1,
                                v -> sheet("ملصق", new String[]{"حذف الملصق"},
                                        (d, w) -> rpcDone("admin_delete_sticker_item",
                                                obj("p_item", item.optString("id")))));
                    }
                    shadow();
                }));
    }

    private void showMinVersion() {
        screen("الحد الأدنى للإصدار", true);
        info("أقل إصدار مسموح به. من دونه يظهر التحديث في الشاشة الأصلية. للمالك فقط.");
        EditTextBoldCursor code = field("رقم الإصدار (versionCode)", false);
        code.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor name = field("اسم الإصدار (مثال: 1.2.0)", false);
        EditTextBoldCursor url = field("رابط التحديث https://", false);
        EditTextBoldCursor message = field("رسالة التحديث للمستخدم", false);
        row("حفظ مع تحديث إجباري", null, true, v -> saveMinVersion(code, name, url, message, true));
        row("حفظ بدون إجبار", null, false, v -> saveMinVersion(code, name, url, message, false));
        shadow();
        select("app_config", "select=key,value&key=in.(min_app_version,min_version_name,update_url,force_update)",
                (rows, error) -> runOnUiThread(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject c = rows.optJSONObject(i);
                        if (c != null) row(c.optString("key"), c.optString("value"), true, null);
                    }
                    shadow();
                }));
    }

    private void saveMinVersion(EditTextBoldCursor code, EditTextBoldCursor name,
                                EditTextBoldCursor url, EditTextBoldCursor message,
                                boolean force) {
        try {
            rpcDone("admin_set_min_version_v2", obj(
                    "p_code", Integer.parseInt(code.getText().toString().trim()),
                    "p_name", name.getText().toString().trim(),
                    "p_url", url.getText().toString().trim(),
                    "p_message", message.getText().toString().trim(),
                    "p_force", force));
        } catch (Exception e) { toast("أدخل رقم إصدار صحيحًا"); }
    }

    private void listScreen(String title, String table, String query,
                            java.util.function.Function<JSONObject, String> line,
                            java.util.function.Consumer<JSONObject> onTap) {
        screen(title, true);
        info("جارٍ التحميل…");
        select(table, query, (rows, error) -> runOnUiThread(() -> {
            screen(title, true);
            if (rows == null || rows.length() == 0) info("لا توجد عناصر");
            else for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.optJSONObject(i);
                if (r != null) row(line.apply(r), null, i < rows.length() - 1,
                        v -> onTap.accept(r));
            }
            shadow();
        }));
    }

    // ---------- users ----------
    private void showUsers() {
        screen("المستخدمون", true);
        EditTextBoldCursor search = field("ابحث بالاسم أو اليوزرنيم", false);
        row("بحث", null, false, v -> {
            String q = search.getText().toString().trim();
            String encoded = q;
            try {
                encoded = java.net.URLEncoder.encode(q, "UTF-8");
            } catch (Exception ignored) {}
            String query = "select=id,username,display_name,first_name,last_name,"
                    + "avatar_url,is_verified,is_official,is_premium,premium_until,"
                    + "role,is_banned,is_scam,is_fake,created_at"
                    + "&order=created_at.desc&limit=100"
                    + (q.isEmpty() ? "" : "&or=(display_name.ilike.*" + encoded
                    + "*,username.ilike.*" + encoded + "*)");
            listScreen("المستخدمون", "profiles", query,
                    u -> u.optString("display_name", "") + " @" + u.optString("username", "-")
                            + (u.optBoolean("is_verified") ? " ✔" : "")
                            + (u.optBoolean("is_premium") ? " ⭐" : "")
                            + (u.optBoolean("is_banned") ? " ⛔" : ""),
                    this::userActions);
        });
        shadow();
        info("اترك البحث فارغًا لعرض أحدث المستخدمين.");
    }

    private void userActions(JSONObject u) {
        String id = u.optString("id");
        String[] actions = {
                u.optBoolean("is_verified") ? "إلغاء التوثيق" : "توثيق ✔",
                u.optBoolean("is_official") ? "إلغاء الرسمي" : "حساب رسمي",
                "منح بريميوم 30 يومًا ⭐",
                "إلغاء بريميوم",
                "منح 500 نجمة",
                u.optBoolean("is_scam") ? "إزالة SCAM" : "وضع SCAM",
                u.optBoolean("is_fake") ? "إزالة FAKE" : "وضع FAKE",
                u.optBoolean("is_banned") ? "فك الحظر" : "حظر الحساب ⛔",
                "بريميوم بمدة مخصصة (أيام)",
                "نجوم بمبلغ مخصص (+/-)",
                "admin".equals(u.optString("role")) ? "إلغاء صلاحية الأدمن" : "تعيين أدمن (المالك فقط)",
                "تقييد مؤقت (منع إرسال/إنشاء)",
                "رفع التقييد",
                "فرض تسجيل الخروج من كل الأجهزة",
                "حذف الحساب نهائيًا (المالك فقط) ⛔",
        };
        sheet(u.optString("display_name", "") + " @" + u.optString("username", "-"),
                actions, (dialog, which) -> {
                    switch (which) {
                        case 0: flag("admin_set_user_flag", id, "is_verified", !u.optBoolean("is_verified")); break;
                        case 1: flag("admin_set_user_flag", id, "is_official", !u.optBoolean("is_official")); break;
                        case 2: rpcDone("admin_grant_premium", obj("p_user", id, "p_days", 30)); break;
                        case 3: rpcDone("admin_grant_premium", obj("p_user", id, "p_days", 0)); break;
                        case 4: rpcDone("admin_grant_stars", obj("p_user", id, "p_amount", 500)); break;
                        case 5: flag("admin_set_user_flag", id, "is_scam", !u.optBoolean("is_scam")); break;
                        case 6: flag("admin_set_user_flag", id, "is_fake", !u.optBoolean("is_fake")); break;
                        case 7: flag("admin_set_user_flag", id, "is_banned", !u.optBoolean("is_banned")); break;
                        case 8: customAmount("مدة البريميوم بالأيام", days ->
                                rpcDone("admin_grant_premium", obj("p_user", id, "p_days", (int) days))); break;
                        case 9: customAmount("مبلغ النجوم (سالب للخصم)", amount ->
                                rpcDone("admin_adjust_stars", obj("p_user", id, "p_delta", amount,
                                        "p_note", "admin", "p_idempotency_key",
                                        "admin-" + java.util.UUID.randomUUID()))); break;
                        case 10: rpcDone("admin_set_role", obj("p_user", id, "p_role",
                                "admin".equals(u.optString("role")) ? "user" : "admin")); break;
                        case 11: restrictUser(u); break;
                        case 12: rpcDone("admin_restrict_user", obj("p_user", id, "p_hours", 0,
                                "p_reason", JSONObject.NULL, "p_can_send", true,
                                "p_can_create", true)); break;
                        case 13: rpcDone("admin_force_logout", obj("p_user", id)); break;
                        case 14: confirmDeleteAccount(u); break;
                    }
                });
    }

    private void flag(String fn, String id, String field, boolean value) {
        String key = fn.contains("chat") ? "p_chat" : fn.contains("bot") ? "p_bot" : "p_user";
        rpcDone(fn, obj(key, id, "p_field", field, "p_value", value));
    }

    private void rpcDone(String fn, JSONObject args) {
        rpc(fn, args, (rows, error) -> toast(error == null
                ? "تم التنفيذ على السيرفر ✔" : "رفض السيرفر: " + error));
    }

    // ---------- reports / chats / bots ----------
    private void showReports() {
        listScreen("البلاغات", "reports", "select=*&order=created_at.desc&limit=50",
                r -> r.optString("target_type") + " | " + r.optString("category")
                        + " | " + r.optString("status") + " | " + r.optString("details"),
                r -> {
                    String[] labels = {"قيد المراجعة", "رفض البلاغ",
                            "حظر المستخدم المُبلَّغ عنه", "SCAM على المستخدم",
                            "FAKE على المستخدم", "إغلاق المجموعة/القناة",
                            "SCAM على المجموعة/القناة", "تعليق البوت 30 يومًا",
                            "SCAM على البوت", "حذف الرسالة المُبلَّغ عنها"};
                    String[] actions = {"reviewing", "dismiss", "ban_user", "scam_user",
                            "fake_user", "close_chat", "scam_chat", "suspend_bot",
                            "scam_bot", "delete_message"};
                    sheet("إجراء مباشر على البلاغ", labels,
                            (d, w) -> rpcDone("admin_report_action",
                                    obj("p_report", r.optString("id"),
                                            "p_action", actions[w], "p_note", "admin")));
                });
    }

    private void showChats() {
        listScreen("المجموعات والقنوات", "chats",
                "select=*&type=in.(group,channel)&order=created_at.desc&limit=50",
                c -> c.optString("type") + " | " + c.optString("title")
                        + " @" + c.optString("username", "-")
                        + (c.optBoolean("is_verified") ? " ✔" : "")
                        + (c.optBoolean("is_closed") ? " ⛔" : ""),
                c -> {
                    String[] fields = {"is_verified", "is_scam", "is_fake", "is_closed"};
                    sheet(c.optString("title"), new String[]{
                                    c.optBoolean("is_verified") ? "إلغاء التوثيق" : "توثيق ✔",
                                    c.optBoolean("is_scam") ? "إزالة SCAM" : "وضع SCAM",
                                    c.optBoolean("is_fake") ? "إزالة FAKE" : "وضع FAKE",
                                    c.optBoolean("is_closed") ? "فتح" : "إغلاق ⛔"},
                            (d, w) -> flag("admin_set_chat_flag", c.optString("id"),
                                    fields[w], !c.optBoolean(fields[w])));
                });
    }

    private void showBots() {
        listScreen("البوتات", "bots", "select=*&order=created_at.desc&limit=50",
                b -> b.optString("display_name") + " @" + b.optString("username")
                        + (b.optBoolean("is_active") ? "" : " ⛔"),
                b -> {
                    String[] fields = {"is_verified", "is_scam", "is_fake", "is_active"};
                    sheet("@" + b.optString("username"), new String[]{
                                    b.optBoolean("is_verified") ? "إلغاء التوثيق" : "توثيق ✔",
                                    b.optBoolean("is_scam") ? "إزالة SCAM" : "وضع SCAM",
                                    b.optBoolean("is_fake") ? "إزالة FAKE" : "وضع FAKE",
                                    b.optBoolean("is_active") ? "إيقاف البوت" : "تفعيل البوت",
                                    "تعليق مؤقت 24 ساعة",
                                    "رفع التعليق المؤقت",
                                    "إلغاء توكن البوت فورًا"},
                            (d, w) -> {
                                if (w < 4) flag("admin_set_bot_flag", b.optString("id"),
                                        fields[w], !b.optBoolean(fields[w]));
                                else if (w == 4) rpcDone("admin_suspend_bot", obj(
                                        "p_bot", b.optString("id"), "p_hours", 24,
                                        "p_reason", "admin"));
                                else if (w == 5) rpcDone("admin_suspend_bot", obj(
                                        "p_bot", b.optString("id"), "p_hours", 0,
                                        "p_reason", JSONObject.NULL));
                                else rpcDone("admin_revoke_bot_token",
                                        obj("p_bot", b.optString("id")));
                            });
                });
    }

    // ---------- gifts ----------
    private void showGifts() {
        screen("الهدايا", true);
        row("إنشاء هدية جديدة", null, false, v -> createGift());
        shadow();
        header("الكتالوج الحالي");
        select("gifts_catalog", "select=*&order=created_at.desc&limit=50",
                (rows, error) -> runOnUiThread(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject g = rows.optJSONObject(i);
                        if (g != null) row("🎁 " + g.optString("name"),
                                g.optLong("stars_price") + " نجمة"
                                        + (g.optBoolean("is_active") ? "" : " (متوقفة)"),
                                i < rows.length() - 1, v -> giftActions(g));
                    }
                    shadow();
                }));
    }

    private void createGift() {
        screen("إنشاء هدية", true);
        info("المعاينة: 🎁 ستظهر بهذا الاسم والسعر في كتالوج الهدايا. جرّبها أولًا بمنحها لنفسك قبل تفعيل البيع.");
        EditTextBoldCursor slug = field("المعرّف الإنجليزي (مثال: golden_star)", false);
        EditTextBoldCursor name = field("اسم الهدية", false);
        EditTextBoldCursor desc = field("الوصف", false);
        EditTextBoldCursor price = field("السعر بالنجوم", false);
        price.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor supply = field("الكمية المحدودة (فارغ = غير محدود)", false);
        supply.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor rarity = field("الندرة: common / rare / epic / legendary", false);
        EditTextBoldCursor animation = field("رابط الأنيميشن https:// (tgs/lottie/webm/gif)", false);
        EditTextBoldCursor animationType = field("نوع الأنيميشن: tgs / lottie / webm / gif / png", false);
        row("رفع ملف أنيميشن من الجهاز", null, true,
                v -> uploadContent("gifts", url -> runOnUiThread(() -> {
                    animation.setText(url);
                    toast("تم الرفع ✔ عاين الرابط ثم احفظ");
                })));
        shadow();
        row("حفظ كمسودة (غير مفعّلة)", null, true,
                v -> saveGift(slug, name, desc, price, supply, rarity, animation, animationType, false));
        row("حفظ ونشر للبيع", null, false,
                v -> saveGift(slug, name, desc, price, supply, rarity, animation, animationType, true));
        shadow();
    }

    private void saveGift(EditTextBoldCursor slug, EditTextBoldCursor name,
                          EditTextBoldCursor desc, EditTextBoldCursor price,
                          EditTextBoldCursor supply, EditTextBoldCursor rarity,
                          EditTextBoldCursor animation, EditTextBoldCursor animationType,
                          boolean active) {
        try {
            String anim = animation.getText().toString().trim();
            JSONObject args = obj(
                    "p_slug", slug.getText().toString().trim(),
                    "p_name", name.getText().toString().trim(),
                    "p_description", desc.getText().toString().trim(),
                    "p_price", Long.parseLong(price.getText().toString().trim()),
                    "p_rarity", rarity.getText().toString().trim().isEmpty()
                            ? "common" : rarity.getText().toString().trim(),
                    "p_media_url", JSONObject.NULL,
                    "p_animation_url", anim.isEmpty() ? JSONObject.NULL : anim,
                    "p_animation_type", anim.isEmpty() ? JSONObject.NULL
                            : animationType.getText().toString().trim().isEmpty()
                            ? "tgs" : animationType.getText().toString().trim(),
                    "p_preview_url", anim.isEmpty() ? JSONObject.NULL : anim,
                    "p_active", active);
            String s = supply.getText().toString().trim();
            args.put("p_supply", s.isEmpty() ? JSONObject.NULL : Integer.parseInt(s));
            rpc("admin_upsert_gift_v2", args, (rows, error) -> runOnUiThread(() -> {
                toast(error == null ? "تم حفظ الهدية ✔" : "رفض السيرفر: " + error);
                if (error == null) showGifts();
            }));
        } catch (Exception e) {
            toast("راجع السعر والكمية");
        }
    }

    private void giftActions(JSONObject gift) {
        boolean active = gift.optBoolean("is_active");
        sheet(gift.optString("name"), new String[]{
                        "معاينة الأنيميشن/الصورة",
                        "اختبار: منح نسخة تجريبية لمستخدم",
                        active ? "إلغاء النشر" : "نشر الهدية للبيع",
                        "منح هدية لمستخدم"},
                (d, w) -> {
                    if (w == 0) previewGift(gift);
                    else if (w == 1) pickUserForGift(gift, true);
                    else if (w == 2) rpcDone("admin_publish_gift",
                            obj("p_gift", gift.optString("id"), "p_publish", !active));
                    else pickUserForGift(gift, false);
                });
    }

    private void previewGift(JSONObject gift) {
        screen("معاينة: " + gift.optString("name"), true);
        String url = gift.optString("preview_url", "");
        if (url.isEmpty() || "null".equals(url)) url = gift.optString("animation_url", "");
        if (url.isEmpty() || "null".equals(url)) url = gift.optString("media_url", "");
        info("السعر: " + gift.optLong("stars_price") + " نجمة | الندرة: "
                + gift.optString("rarity") + " | النوع: "
                + gift.optString("animation_type", "-"));
        info(url.isEmpty() || "null".equals(url)
                ? "لا توجد صورة أو أنيميشن بعد — ارفع ملفًا أولًا."
                : "رابط المعاينة: " + url);
        shadow();
    }

    private void pickUserForGift(JSONObject gift, boolean test) {
        screen((test ? "اختبار هدية: " : "منح هدية: ") + gift.optString("name"), true);
        header("اختر المستخدم");
        select("profiles", "select=id,username,display_name&order=created_at.desc&limit=50",
                (rows, error) -> runOnUiThread(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject u = rows.optJSONObject(i);
                        if (u != null) row(u.optString("display_name"),
                                "@" + u.optString("username", "-"),
                                i < rows.length() - 1,
                                v -> rpcDone(test ? "admin_test_gift" : "admin_grant_gift",
                                        obj("p_gift", gift.optString("id"),
                                                "p_user", u.optString("id"))));
                    }
                    shadow();
                }));
    }

    private void grantGift(JSONObject gift) {
        screen("منح هدية: " + gift.optString("name"), true);
        header("اختر المستخدم");
        select("profiles", "select=id,username,display_name&order=created_at.desc&limit=50",
                (rows, error) -> runOnUiThread(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject u = rows.optJSONObject(i);
                        if (u != null) row(u.optString("display_name"),
                                "@" + u.optString("username", "-"),
                                i < rows.length() - 1,
                                v -> rpcDone("admin_grant_gift",
                                        obj("p_gift", gift.optString("id"),
                                                "p_user", u.optString("id"))));
                    }
                    shadow();
                }));
    }

    // ---------- usernames / announce / flags / audit ----------
    private void showUsernames() {
        screen("اليوزرات المميزة", true);
        EditTextBoldCursor username = field("اليوزرنيم (بدون @)", false);
        EditTextBoldCursor price = field("السعر بالنجوم", false);
        price.setInputType(InputType.TYPE_CLASS_NUMBER);
        row("حجز / تسعير", null, false, v -> {
            try {
                rpcDone("admin_reserve_username", obj(
                        "p_username", username.getText().toString().trim().toLowerCase(),
                        "p_kind", "premium",
                        "p_price", Long.parseLong(price.getText().toString().trim())));
            } catch (Exception e) { toast("راجع السعر"); }
        });
        shadow();
        header("المحجوزة حاليًا");
        select("premium_usernames", "select=*&order=created_at.desc&limit=50",
                (rows, error) -> runOnUiThread(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject u = rows.optJSONObject(i);
                        if (u != null) row("@" + u.optString("username"),
                                u.optString("status") + " — "
                                        + u.optLong("price_stars") + " نجمة",
                                i < rows.length() - 1, v -> sheet("@" + u.optString("username"),
                                        new String[]{"نقل اليوزر لمستخدم (المالك فقط)"},
                                        (d, w) -> transferUsername(u.optString("username"))));
                    }
                    shadow();
                }));
    }

    private void showAnnounce() {
        screen("إعلان رسمي", true);
        EditTextBoldCursor title = field("العنوان", false);
        EditTextBoldCursor body = field("نص الإعلان", false);
        row("نشر الإعلان", null, false, v -> rpcDone("admin_announce",
                obj("p_title", title.getText().toString().trim(),
                        "p_body", body.getText().toString().trim())));
        shadow();
    }

    private void showFlags() {
        screen("مفاتيح الميزات", true);
        EditTextBoldCursor key = field("مفتاح الميزة (مثال: channels_beta)", false);
        EditTextBoldCursor rollout = field("نسبة التوزيع 0-100", false);
        rollout.setInputType(InputType.TYPE_CLASS_NUMBER);
        row("تفعيل", null, true, v -> setFlag(key, rollout, true));
        row("إيقاف", null, false, v -> setFlag(key, rollout, false));
        shadow();
        header("الحالية");
        select("feature_flags", "select=*&order=key",
                (rows, error) -> runOnUiThread(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject f = rows.optJSONObject(i);
                        if (f != null) row(f.optString("key"),
                                (f.optBoolean("is_enabled") ? "مفعّلة" : "متوقفة")
                                        + " — " + f.optInt("rollout_percent") + "%",
                                i < rows.length() - 1, null);
                    }
                    shadow();
                }));
    }

    private void setFlag(EditTextBoldCursor key, EditTextBoldCursor rollout,
                         boolean enabled) {
        try {
            rpcDone("admin_set_flag", obj(
                    "p_key", key.getText().toString().trim(),
                    "p_enabled", enabled,
                    "p_rollout", Integer.parseInt(rollout.getText().toString().trim()),
                    "p_audience", "all"));
        } catch (Exception e) { toast("راجع النسبة"); }
    }

    private void editBotFather() {
        screen("تعديل BotFather", true);
        info("للمالك فقط. اليوزرنيم @botfather محمي ولا يتغير. التعديلات تصل للمستخدمين لحظيًا وتُسجَّل في التدقيق. المستخدمون العاديون يستخدمون أوامر BotFather فقط لإنشاء بوتاتهم.");
        EditTextBoldCursor name = field("الاسم", false);
        EditTextBoldCursor desc = field("النبذة / الوصف", false);
        EditTextBoldCursor welcome = field("رسالة الترحيب / البدء", false);
        EditTextBoldCursor commands = field("قائمة الأوامر ونصوصها", false);
        EditTextBoldCursor photo = field("رابط الصورة", false);
        EditTextBoldCursor maintenance = field("رسالة الصيانة عند الإيقاف", false);
        select("bots", "select=*&username=eq.botfather", (rows, error) ->
                runOnUiThread(() -> {
                    JSONObject b = rows != null && rows.length() > 0
                            ? rows.optJSONObject(0) : null;
                    if (b != null) {
                        name.setText(b.optString("display_name"));
                        desc.setText(b.optString("description"));
                        welcome.setText(b.optString("welcome_message"));
                        commands.setText(b.optString("commands_text"));
                        photo.setText(b.optString("photo_url", ""));
                        maintenance.setText(b.optString("maintenance_message"));
                    }
                }));
        row("حفظ وتفعيل (موثّق + رسمي)", null, true, v -> saveBotFather(
                name, desc, welcome, commands, photo, maintenance, true));
        row("حفظ وإيقاف مع رسالة الصيانة", null, false, v -> saveBotFather(
                name, desc, welcome, commands, photo, maintenance, false));
        shadow();
    }

    private void saveBotFather(EditTextBoldCursor name, EditTextBoldCursor desc,
            EditTextBoldCursor welcome, EditTextBoldCursor commands,
            EditTextBoldCursor photo, EditTextBoldCursor maintenance, boolean active) {
        rpc("admin_edit_botfather", obj(
                "p_name", name.getText().toString().trim(),
                "p_description", desc.getText().toString().trim(),
                "p_welcome", welcome.getText().toString().trim(),
                "p_commands", commands.getText().toString().trim(),
                "p_photo_url", photo.getText().toString().trim(),
                "p_verified", true, "p_official", true,
                "p_active", active,
                "p_maintenance", maintenance.getText().toString().trim()),
                (rows, error) -> toast(error == null
                        ? "تم حفظ BotFather ووصل لحظيًا ✔"
                        : "رفض السيرفر (المالك فقط): " + error));
    }

    private void showLimits() {
        listScreen("حدود التطبيق", "app_limits", "select=*&order=key",
                l -> l.optString("key") + "  |  "
                        + (l.isNull("free_value") ? "∞" : l.optLong("free_value"))
                        + " / "
                        + (l.isNull("premium_value") ? "∞" : l.optLong("premium_value")),
                this::editLimit);
    }

    private void editLimit(JSONObject l) {
        screen(l.optString("key"), true);
        info("القيم الأصلية لتيليجرام. التعديل للمالك فقط، ويصل للتطبيقات لحظيًا عبر Realtime ويُسجَّل في سجل التدقيق. اترك القيمة فارغة لغير محدود.");
        EditTextBoldCursor free = field("العادي", false);
        free.setInputType(InputType.TYPE_CLASS_NUMBER);
        if (!l.isNull("free_value")) free.setText(String.valueOf(l.optLong("free_value")));
        EditTextBoldCursor premium = field("بريميوم", false);
        premium.setInputType(InputType.TYPE_CLASS_NUMBER);
        if (!l.isNull("premium_value")) premium.setText(String.valueOf(l.optLong("premium_value")));
        row("حفظ الحد", null, false, v -> {
            try {
                JSONObject args = obj("p_key", l.optString("key"));
                String f = free.getText().toString().trim();
                String pr = premium.getText().toString().trim();
                args.put("p_free", f.isEmpty() ? JSONObject.NULL : Long.parseLong(f));
                args.put("p_premium", pr.isEmpty() ? JSONObject.NULL : Long.parseLong(pr));
                rpc("admin_set_limit", args, (rows, error) -> runOnUiThread(() -> {
                    toast(error == null ? "تم حفظ الحد ووصل لحظيًا ✔"
                            : "رفض السيرفر (المالك فقط): " + error);
                    if (error == null) showLimits();
                }));
            } catch (Exception e) { toast("راجع الأرقام"); }
        });
        shadow();
    }


    // ---------- payments: prices/plans/providers (owner only, v22) ----------
    private void showPayments() {
        screen("الدفع والأسعار", true);
        info("جارٍ التحميل…");
        rpc("admin_payment_overview", new JSONObject(), (rows, error) ->
                runOnUiThread(() -> {
                    JSONObject root = rows != null && rows.length() > 0
                            ? rows.optJSONObject(0) : null;
                    screen("الدفع والأسعار", true);
                    if (root == null) {
                        info("هذا القسم للمالك فقط. رفض السيرفر: " + error);
                        shadow();
                        return;
                    }
                    JSONObject status = root.optJSONObject("status");
                    boolean configured = status != null
                            && status.optBoolean("configured", false);
                    info(configured
                            ? "الدفع مهيأ عبر: " + status.optString("provider")
                            : "الدفع غير مهيأ بعد: لا مزوّد مفعّل أو لا خطط نشطة، "
                                    + "لذلك تظهر نقاط الشراء في التطبيق غير متاحة "
                                    + "ولا يُفعَّل أي شراء. مفاتيح التاجر توضع في "
                                    + "أسرار الخادم فقط، لا هنا ولا في المحادثة.");
                    header("المزوّدون");
                    JSONArray providers = root.optJSONArray("providers");
                    if (providers != null) for (int i = 0; i < providers.length(); i++) {
                        JSONObject c = providers.optJSONObject(i);
                        if (c == null) continue;
                        row(c.optString("provider"),
                                (c.optBoolean("is_enabled") ? "مفعّل" : "متوقف")
                                        + " — " + c.optString("mode"),
                                i < providers.length() - 1,
                                v -> providerSheet(c));
                    }
                    shadow();
                    header("الخطط والأسعار (بالجنيه)");
                    JSONArray plans = root.optJSONArray("plans");
                    if (plans != null) for (int i = 0; i < plans.length(); i++) {
                        JSONObject plan = plans.optJSONObject(i);
                        if (plan == null) continue;
                        row(plan.optString("title") + " (" + plan.optString("kind") + ")",
                                (plan.optLong("amount_minor") / 100.0) + " "
                                        + plan.optString("currency", "EGP")
                                        + (plan.optBoolean("is_active")
                                                ? " — نشطة" : " — متوقفة"),
                                i < plans.length() - 1,
                                v -> editPaymentPlan(plan));
                    }
                    row("إنشاء خطة جديدة", null, false,
                            v -> editPaymentPlan(null));
                    shadow();
                    header("أحدث الطلبات");
                    JSONArray orders = root.optJSONArray("recent_orders");
                    if (orders == null || orders.length() == 0) {
                        info("لا توجد طلبات بعد.");
                    } else for (int i = 0; i < orders.length(); i++) {
                        JSONObject o = orders.optJSONObject(i);
                        if (o == null) continue;
                        row(o.optString("sku") + " — " + o.optString("status"),
                                (o.optLong("amount_minor") / 100.0) + " "
                                        + o.optString("currency", "EGP")
                                        + " عبر " + o.optString("provider"),
                                i < orders.length() - 1,
                                v -> orderSheet(o));
                    }
                    shadow();
                }));
    }

    private void providerSheet(JSONObject c) {
        String provider = c.optString("provider");
        if ("mock".equals(provider)) {
            toast("المحاكاة لا تُفعَّل من الأدمن أبدًا");
            return;
        }
        sheet(provider, new String[]{
                "تفعيل (اختبار)", "تفعيل (حقيقي)", "إيقاف",
                "تعليمات التحويل اليدوي"}, (dialog, which) -> {
            if (which == 3) {
                screen("تعليمات التحويل اليدوي", true);
                info("تظهر للمشتري عند اختيار الدفع اليدوي. اكتب تعليمات "
                        + "قصيرة؛ التفعيل لا يحدث إلا بعد تأكيدك استلام التحويل.");
                EditTextBoldCursor instructions = field("التعليمات", false);
                JSONObject pub = c.optJSONObject("public_config");
                if (pub != null) {
                    instructions.setText(pub.optString("instructions", ""));
                }
                row("حفظ التعليمات", null, false, v -> {
                    try {
                        JSONObject config = new JSONObject().put("instructions",
                                instructions.getText().toString().trim());
                        rpc("admin_set_payment_provider", obj(
                                "p_provider", provider,
                                "p_enabled", c.optBoolean("is_enabled"),
                                "p_mode", c.optString("mode", "test"),
                                "p_public_config", config),
                                (rows, error) -> runOnUiThread(() -> {
                                    toast(error == null ? "تم الحفظ ✔"
                                            : "رفض السيرفر: " + error);
                                    if (error == null) showPayments();
                                }));
                    } catch (Exception e) { toast("تعذّر الحفظ"); }
                });
                shadow();
                return;
            }
            boolean enabled = which != 2;
            String mode = which == 1 ? "live" : "test";
            rpc("admin_set_payment_provider", obj(
                    "p_provider", provider, "p_enabled", enabled,
                    "p_mode", mode, "p_public_config", JSONObject.NULL),
                    (rows, error) -> runOnUiThread(() -> {
                        toast(error == null ? "تم التنفيذ على السيرفر ✔"
                                : "رفض السيرفر: " + error);
                        if (error == null) showPayments();
                    }));
        });
    }

    private void editPaymentPlan(JSONObject plan) {
        screen(plan == null ? "خطة جديدة" : plan.optString("title"), true);
        info("النوع: stars أو premium أو gift أو username. السعر بالجنيه. "
                + "للنجوم املأ عدد النجوم، وللبريميوم عدد الأيام، وللهدية "
                + "معرّف الهدية، ولليوزرنيم اليوزرنيم المميز. التعديل للمالك "
                + "فقط ويُسجَّل في التدقيق.");
        EditTextBoldCursor sku = field("الرمز (مثال: stars_100)", false);
        EditTextBoldCursor kind = field("النوع", false);
        EditTextBoldCursor title = field("العنوان", false);
        EditTextBoldCursor amount = field("السعر بالجنيه", false);
        amount.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditTextBoldCursor stars = field("عدد النجوم (لخطط النجوم)", false);
        stars.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor days = field("أيام البريميوم (لخطط البريميوم)", false);
        days.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor giftId = field("معرّف الهدية (لخطط الهدايا)", false);
        EditTextBoldCursor username = field("اليوزرنيم (لخطط اليوزرنيم)", false);
        if (plan != null) {
            sku.setText(plan.optString("sku"));
            kind.setText(plan.optString("kind"));
            title.setText(plan.optString("title"));
            amount.setText(String.valueOf(plan.optLong("amount_minor") / 100.0));
            if (!plan.isNull("stars_amount")) {
                stars.setText(String.valueOf(plan.optLong("stars_amount")));
            }
            if (!plan.isNull("premium_days")) {
                days.setText(String.valueOf(plan.optInt("premium_days")));
            }
            if (!plan.isNull("gift_id")) giftId.setText(plan.optString("gift_id"));
            if (!plan.isNull("username")) username.setText(plan.optString("username"));
        }
        row("حفظ وتفعيل", null, true, v -> savePaymentPlan(
                sku, kind, title, amount, stars, days, giftId, username, true));
        row("حفظ وإيقاف", null, false, v -> savePaymentPlan(
                sku, kind, title, amount, stars, days, giftId, username, false));
        shadow();
    }

    private void savePaymentPlan(EditTextBoldCursor sku, EditTextBoldCursor kind,
            EditTextBoldCursor title, EditTextBoldCursor amount,
            EditTextBoldCursor stars, EditTextBoldCursor days,
            EditTextBoldCursor giftId, EditTextBoldCursor username,
            boolean active) {
        try {
            String kindValue = kind.getText().toString().trim().toLowerCase();
            JSONObject args = obj(
                    "p_sku", sku.getText().toString().trim().toLowerCase(),
                    "p_kind", kindValue,
                    "p_title", title.getText().toString().trim(),
                    "p_amount_minor", Math.round(Double.parseDouble(
                            amount.getText().toString().trim()) * 100),
                    "p_currency", "EGP",
                    "p_stars_amount", "stars".equals(kindValue)
                            ? Long.parseLong(stars.getText().toString().trim())
                            : JSONObject.NULL,
                    "p_premium_days", "premium".equals(kindValue)
                            ? Integer.parseInt(days.getText().toString().trim())
                            : JSONObject.NULL,
                    "p_gift_id", "gift".equals(kindValue)
                            ? giftId.getText().toString().trim()
                            : JSONObject.NULL,
                    "p_username", "username".equals(kindValue)
                            ? username.getText().toString().trim().toLowerCase()
                            : JSONObject.NULL,
                    "p_active", active,
                    "p_sort_order", 0);
            rpc("admin_upsert_payment_plan", args, (rows, error) ->
                    runOnUiThread(() -> {
                        toast(error == null ? "تم حفظ الخطة ✔"
                                : "رفض السيرفر: " + error);
                        if (error == null) showPayments();
                    }));
        } catch (Exception e) {
            toast("راجع الحقول والأرقام");
        }
    }

    private void orderSheet(JSONObject o) {
        String id = o.optString("id");
        boolean manualPending = "manual".equals(o.optString("provider"))
                && ("pending".equals(o.optString("status"))
                        || "awaiting_payment".equals(o.optString("status")));
        String[] items = manualPending
                ? new String[]{"تأكيد استلام التحويل وتفعيل الطلب",
                        "رفض الطلب", "تسجيل استرداد وإلغاء التفعيل"}
                : new String[]{"تسجيل استرداد وإلغاء التفعيل"};
        sheet(o.optString("sku") + " — " + o.optString("status"), items,
                (dialog, which) -> {
                    if (manualPending && which == 0) {
                        rpcDone("admin_confirm_manual_payment", obj(
                                "p_order", id, "p_note", "manual transfer confirmed"));
                    } else if (manualPending && which == 1) {
                        rpcDone("admin_reject_manual_payment", obj(
                                "p_order", id, "p_note", "manual transfer not received"));
                    } else {
                        rpcDone("admin_refund_payment_order", obj(
                                "p_order", id, "p_note", "owner recorded refund"));
                    }
                });
    }

    private void showAudit() {
        listScreen("سجل التدقيق", "admin_audit_log",
                "select=*&order=created_at.desc&limit=50",
                a -> a.optString("action") + " | " + a.optString("target_type")
                        + " | " + a.optString("created_at"),
                a -> new AlertDialog.Builder(this)
                        .setTitle(a.optString("action"))
                        .setMessage(a.optString("details"))
                        .setPositiveButton("حسنًا", null).show());
    }

    // ---------- calls / live / transcription / translation (v23) ----------
    // Original Telegram cells only. Provider API keys are NEVER entered
    // here or in chat: they go in Supabase Edge Function secrets. TURN
    // username/credential go to the private server table via the
    // owner-only RPC and are never shown back.
    private void showCallsAi() {
        screen("المكالمات واللايف والذكاء", true);
        TextSettingsCell status = row("الحالة", "…", false, null);
        shadow();
        header("المكالمات الفردية والجماعية");
        info("الفردي يعمل بإشارة السيرفر وSTUN، وTURN للشبكات المقفولة. الجماعي واللايف يحتاجان مزوّد SFU (LiveKit مثلًا)؛ حتى ضبطه تظهر الميزة غير متاحة بصدق في الشاشة الأصلية.");
        EditTextBoldCursor turnUrls = field("روابط TURN (مفصولة بفاصلة)", false);
        EditTextBoldCursor turnUser = field("اسم مستخدم TURN", false);
        EditTextBoldCursor turnPass = field("كلمة سر TURN (لا تظهر بعد الحفظ)", true);
        row("حفظ إعداد TURN (المالك فقط)", null, true, v -> {
            try {
                org.json.JSONArray urls = new org.json.JSONArray();
                for (String u : turnUrls.getText().toString().split(",")) {
                    if (!u.trim().isEmpty()) urls.put(u.trim());
                }
                JSONObject p = new JSONObject().put("turn_urls", urls);
                String user = turnUser.getText().toString().trim();
                String pass = turnPass.getText().toString().trim();
                if (!user.isEmpty()) p.put("turn_username", user);
                if (!pass.isEmpty()) p.put("turn_credential", pass);
                rpcDone("admin_set_call_config", obj("p", p));
                turnPass.setText("");
            } catch (Exception e) { toast("راجع القيم"); }
        });
        EditTextBoldCursor sfuUrl = field("رابط SFU (wss://…)", false);
        row("مزود SFU", null, true, v -> sheet("مزود SFU",
                new String[]{"بدون (مغلق)", "LiveKit", "mediasoup", "Cloudflare", "مخصص"},
                (d, w) -> {
                    String[] providers = {"none", "livekit", "mediasoup", "cloudflare", "custom"};
                    try {
                        JSONObject p = new JSONObject()
                                .put("sfu_provider", providers[w])
                                .put("sfu_url", sfuUrl.getText().toString().trim());
                        rpcDone("admin_set_call_config", obj("p", p));
                    } catch (Exception e) { toast("راجع القيم"); }
                }));
        shadow();
        header("التفريغ الصوتي والترجمة");
        info("مفاتيح المزودين في أسرار Edge Functions فقط (GROQ_API_KEY وغيرها)، لا هنا ولا في الشات. التفعيل والحصص اليومية من هنا، للمالك فقط.");
        row("تفعيل التفريغ (Groq Whisper)", null, true, v -> sheet("التفريغ الصوتي",
                new String[]{"تفعيل", "إيقاف"},
                (d, w) -> {
                    try {
                        JSONObject t = new JSONObject()
                                .put("provider", "groq")
                                .put("model", "whisper-large-v3-turbo")
                                .put("enabled", w == 0);
                        rpcDone("admin_set_ai_config",
                                obj("p", new JSONObject().put("transcribe", t)));
                    } catch (Exception e) { toast("راجع القيم"); }
                }));
        row("مزود الترجمة وتفعيلها", null, true, v -> sheet("الترجمة",
                new String[]{"LibreTranslate (ذاتي)", "Azure", "Google", "إيقاف"},
                (d, w) -> {
                    try {
                        String[] providers = {"libretranslate", "azure", "google", "libretranslate"};
                        JSONObject t = new JSONObject()
                                .put("provider", providers[w])
                                .put("enabled", w != 3);
                        rpcDone("admin_set_ai_config",
                                obj("p", new JSONObject().put("translate", t)));
                    } catch (Exception e) { toast("راجع القيم"); }
                }));
        EditTextBoldCursor freeSeconds = field("ثواني تفريغ يوميًا (عادي)", false);
        freeSeconds.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor premiumSeconds = field("ثواني تفريغ يوميًا (بريميوم)", false);
        premiumSeconds.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor freeChars = field("حروف ترجمة يوميًا (عادي)", false);
        freeChars.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor premiumChars = field("حروف ترجمة يوميًا (بريميوم)", false);
        premiumChars.setInputType(InputType.TYPE_CLASS_NUMBER);
        row("حفظ الحصص (المالك فقط)", null, false, v -> {
            try {
                JSONObject p = new JSONObject();
                JSONObject t = new JSONObject();
                if (!freeSeconds.getText().toString().trim().isEmpty())
                    t.put("free_seconds_per_day",
                            Long.parseLong(freeSeconds.getText().toString().trim()));
                if (!premiumSeconds.getText().toString().trim().isEmpty())
                    t.put("premium_seconds_per_day",
                            Long.parseLong(premiumSeconds.getText().toString().trim()));
                if (t.length() > 0) p.put("transcribe", t);
                JSONObject l = new JSONObject();
                if (!freeChars.getText().toString().trim().isEmpty())
                    l.put("free_chars_per_day",
                            Long.parseLong(freeChars.getText().toString().trim()));
                if (!premiumChars.getText().toString().trim().isEmpty())
                    l.put("premium_chars_per_day",
                            Long.parseLong(premiumChars.getText().toString().trim()));
                if (l.length() > 0) p.put("translate", l);
                if (p.length() == 0) { toast("أدخل قيمة واحدة على الأقل"); return; }
                rpcDone("admin_set_ai_config", obj("p", p));
            } catch (Exception e) { toast("راجع الأرقام"); }
        });
        shadow();
        rpc("admin_ai_usage", new JSONObject(), (rows, error) -> runOnUiThread(() -> {
            if (rows != null && rows.length() > 0) {
                JSONObject u = rows.optJSONObject(0);
                status.setTextAndValue("استخدام اليوم / غرف حية / دفع معلّق",
                        u.optLong("transcribe_seconds") + "ث تفريغ | "
                                + u.optLong("translate_chars") + " حرف | "
                                + u.optLong("live_rooms") + " غرفة | "
                                + u.optLong("pending_call_pushes") + " دفع", true);
            } else {
                status.setTextAndValue("الحالة", "غير متاحة الآن", true);
            }
        }));
        rpc("get_call_config", new JSONObject(), (rows, error) -> runOnUiThread(() -> {
            if (rows != null && rows.length() > 0) {
                JSONObject cfg = rows.optJSONObject(0);
                JSONObject sfu = cfg.optJSONObject("sfu");
                toast("TURN: " + (cfg.optBoolean("turn_configured") ? "مضبوط" : "غير مضبوط")
                        + " | SFU: " + (sfu == null ? "none" : sfu.optString("provider", "none")));
            }
        }));
    }

    // ---------- scope D: status / pricing / auctions / helpers ----------
    private void showStatus() {
        screen("حالة السيرفر", true);
        info("جارٍ التحميل…");
        rpc("admin_status", new JSONObject(), (rows, error) -> runOnUiThread(() -> {
            screen("حالة السيرفر والإيرادات والتخزين", true);
            if (rows == null || rows.length() == 0) {
                info("تعذّر التحميل: " + error);
                shadow();
                return;
            }
            JSONObject st = rows.optJSONObject(0);
            if (st == null) { info("لا توجد بيانات."); shadow(); return; }
            header("المستخدمون والمحتوى");
            row("المستخدمون", String.valueOf(st.optLong("users")), true, null);
            row("بريميوم / محظورون / مقيدون", st.optLong("premium_users") + " / "
                    + st.optLong("banned_users") + " / " + st.optLong("restricted_users"), true, null);
            row("مجموعات / قنوات / رسائل", st.optLong("groups") + " / "
                    + st.optLong("channels") + " / " + st.optLong("messages"), true, null);
            row("بلاغات مفتوحة", String.valueOf(st.optLong("open_reports")), false, null);
            shadow();
            header("البوتات");
            row("بوتات / معلّقة", st.optLong("bots") + " / " + st.optLong("bots_suspended"), true, null);
            row("تحديثات بوت معلّقة / فاشلة", st.optLong("bot_updates_pending")
                    + " / " + st.optLong("bot_updates_failed"), false, null);
            shadow();
            header("النجوم والهدايا (الإيرادات)");
            row("نجوم متداولة لدى المستخدمين", String.valueOf(st.optLong("stars_outstanding")), true, null);
            row("نجوم مشتراة (إيراد فعلي)", String.valueOf(st.optLong("stars_purchased_total")), true, null);
            row("نجوم منحها الأدمن", String.valueOf(st.optLong("stars_admin_granted_total")), true, null);
            row("هدايا منشورة / مصكوكة", st.optLong("gifts_published")
                    + " / " + st.optLong("gifts_minted"), true, null);
            row("مزادات يوزرات نشطة", String.valueOf(st.optLong("auctions_active")), false, null);
            shadow();
            header("التخزين");
            row("حجم قاعدة البيانات", (st.optLong("db_size_bytes") / 1048576) + " MB", true, null);
            JSONArray storage = st.optJSONArray("storage");
            if (storage != null) for (int i = 0; i < storage.length(); i++) {
                JSONObject b = storage.optJSONObject(i);
                if (b != null) row("bucket: " + b.optString("bucket"),
                        b.optLong("objects") + " ملف | "
                                + (b.optLong("bytes") / 1048576) + " MB",
                        i < storage.length() - 1, null);
            }
            shadow();
        }));
    }

    private void showPricing() {
        screen("أسعار البريميوم والنجوم", true);
        info("للمالك فقط. خطط البريميوم بصيغة JSON: [{\"days\":30,\"stars\":250}] وحزم النجوم: [{\"stars\":100,\"price_egp\":50}]");
        EditTextBoldCursor premium = field("خطط البريميوم JSON", false);
        premium.setMaxLines(4);
        row("حفظ خطط البريميوم", null, true, v -> savePricing("premium_plans", premium));
        EditTextBoldCursor stars = field("حزم النجوم JSON", false);
        stars.setMaxLines(4);
        row("حفظ حزم النجوم", null, false, v -> savePricing("stars_packages", stars));
        shadow();
        select("app_config", "select=key,value&key=in.(premium_plans,stars_packages)",
                (rows, error) -> runOnUiThread(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject c = rows.optJSONObject(i);
                        if (c != null) info(c.optString("key") + ": " + c.optString("value"));
                    }
                    shadow();
                }));
    }

    private void savePricing(String key, EditTextBoldCursor field) {
        try {
            rpcDone("admin_set_pricing", obj("p_key", key,
                    "p_value", new JSONArray(field.getText().toString().trim())));
        } catch (Exception e) { toast("صيغة JSON غير صحيحة"); }
    }

    private void showAuctions() {
        screen("مزادات اليوزرات", true);
        EditTextBoldCursor username = field("اليوزرنيم (بدون @)", false);
        EditTextBoldCursor minBid = field("أقل مزايدة بالنجوم", false);
        minBid.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor hours = field("المدة بالساعات", false);
        hours.setInputType(InputType.TYPE_CLASS_NUMBER);
        row("بدء مزاد (المالك فقط)", null, false, v -> {
            try {
                rpcDone("admin_create_username_auction", obj(
                        "p_username", username.getText().toString().trim().toLowerCase(),
                        "p_min_bid", Long.parseLong(minBid.getText().toString().trim()),
                        "p_hours", Integer.parseInt(hours.getText().toString().trim())));
            } catch (Exception e) { toast("راجع الأرقام"); }
        });
        shadow();
        header("المزادات الحالية");
        select("username_auctions", "select=*&order=created_at.desc&limit=50",
                (rows, error) -> runOnUiThread(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject a = rows.optJSONObject(i);
                        if (a != null) row("@" + a.optString("username"),
                                a.optString("status") + " | الحالي "
                                        + a.optLong("current_bid_stars") + " نجمة",
                                i < rows.length() - 1,
                                v -> sheet("@" + a.optString("username"), new String[]{
                                                "إنهاء وتسليم للفائز (المالك فقط)",
                                                "إلغاء المزاد (المالك فقط)"},
                                        (d, w) -> rpcDone(w == 0
                                                        ? "admin_settle_username_auction"
                                                        : "admin_cancel_username_auction",
                                                obj("p_auction", a.optString("id")))));
                    }
                    shadow();
                }));
    }

    private void transferUsername(String username) {
        screen("نقل @" + username, true);
        header("اختر المستخدم المستلم");
        select("profiles", "select=id,username,display_name&order=created_at.desc&limit=50",
                (rows, error) -> runOnUiThread(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject u = rows.optJSONObject(i);
                        if (u != null) row(u.optString("display_name"),
                                "@" + u.optString("username", "-"),
                                i < rows.length() - 1,
                                v -> rpcDone("admin_transfer_username",
                                        obj("p_username", username,
                                                "p_to_user", u.optString("id"))));
                    }
                    shadow();
                }));
    }

    private interface AmountCb { void run(long amount); }

    private void customAmount(String title, AmountCb cb) {
        screen(title, true);
        EditTextBoldCursor amount = field(title, false);
        amount.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
        row("تنفيذ", null, false, v -> {
            try {
                cb.run(Long.parseLong(amount.getText().toString().trim()));
            } catch (Exception e) { toast("أدخل رقمًا صحيحًا"); }
        });
        shadow();
    }

    private void restrictUser(JSONObject u) {
        screen("تقييد مؤقت: " + u.optString("display_name"), true);
        EditTextBoldCursor hours = field("المدة بالساعات", false);
        hours.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor reason = field("السبب", false);
        row("تقييد: منع الإرسال والإنشاء", null, true, v -> {
            try {
                rpcDone("admin_restrict_user", obj("p_user", u.optString("id"),
                        "p_hours", Integer.parseInt(hours.getText().toString().trim()),
                        "p_reason", reason.getText().toString().trim(),
                        "p_can_send", false, "p_can_create", false));
            } catch (Exception e) { toast("راجع المدة"); }
        });
        row("تقييد: منع الإرسال فقط", null, false, v -> {
            try {
                rpcDone("admin_restrict_user", obj("p_user", u.optString("id"),
                        "p_hours", Integer.parseInt(hours.getText().toString().trim()),
                        "p_reason", reason.getText().toString().trim(),
                        "p_can_send", false, "p_can_create", true));
            } catch (Exception e) { toast("راجع المدة"); }
        });
        shadow();
    }

    private void confirmDeleteAccount(JSONObject u) {
        screen("حذف الحساب نهائيًا", true);
        info("سيُمحى الاسم واليوزرنيم والصورة والرقم، ويُحظر الدخول وتُقتل الجلسات. "
                + "الرسائل تبقى لدى الطرف الآخر. للمالك فقط ولا يمكن التراجع.");
        EditTextBoldCursor confirm = field("اكتب اليوزرنيم للتأكيد: @"
                + u.optString("username", ""), false);
        row("حذف الحساب الآن ⛔", null, false, v -> rpcDone("admin_delete_account",
                obj("p_user", u.optString("id"),
                        "p_confirm", confirm.getText().toString().trim().replace("@", ""))));
        shadow();
    }

    // ---------- content upload (sticker/gift animation) ----------
    private java.util.function.Consumer<String> pendingUpload;
    private String pendingUploadFolder;

    private void uploadContent(String folder, java.util.function.Consumer<String> done) {
        pendingUpload = done;
        pendingUploadFolder = folder;
        android.content.Intent intent = new android.content.Intent(
                android.content.Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("*/*");
        intent.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        startActivityForResult(intent, 4242);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode,
                                              android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != 4242 || resultCode != RESULT_OK || data == null
                || data.getData() == null || pendingUpload == null) return;
        android.net.Uri uri = data.getData();
        java.util.function.Consumer<String> done = pendingUpload;
        String folder = pendingUploadFolder;
        pendingUpload = null;
        pool.execute(() -> {
            try {
                String name = "file-" + System.currentTimeMillis();
                try (android.database.Cursor cursor = getContentResolver().query(
                        uri, null, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst()) {
                        int idx = cursor.getColumnIndex(
                                android.provider.OpenableColumns.DISPLAY_NAME);
                        if (idx >= 0) name = cursor.getString(idx);
                    }
                }
                name = name.replaceAll("[^A-Za-z0-9._-]", "_");
                String path = folder + "/" + System.currentTimeMillis() + "-" + name;
                byte[] bytes;
                try (InputStream in = getContentResolver().openInputStream(uri);
                     java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
                    byte[] buf = new byte[8192];
                    int n;
                    while (in != null && (n = in.read(buf)) > 0) out.write(buf, 0, n);
                    bytes = out.toByteArray();
                }
                HttpURLConnection conn = (HttpURLConnection) new URL(
                        BASE + "/storage/v1/object/content/" + path).openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("apikey", KEY);
                conn.setRequestProperty("Authorization", "Bearer " + token);
                conn.setRequestProperty("Content-Type", "application/octet-stream");
                conn.setRequestProperty("x-upsert", "true");
                try (OutputStream out = conn.getOutputStream()) { out.write(bytes); }
                int code = conn.getResponseCode();
                if (code >= 200 && code < 300) {
                    done.accept(BASE + "/storage/v1/object/public/content/" + path);
                } else {
                    toast("فشل الرفع (" + code + ") — تأكد أنك أدمن");
                }
            } catch (Exception e) {
                toast("فشل الرفع: " + e.getMessage());
            }
        });
    }
}
