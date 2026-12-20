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
        row("الملصقات", null, true, v -> showStickers());
        row("إعلان رسمي", null, true, v -> showAnnounce());
        row("مفاتيح الميزات والتوزيع", null, true, v -> showFlags());
        row("حدود التطبيق (عادي / بريميوم)", null, true, v -> showLimits());
        row("الحد الأدنى للإصدار", null, true, v -> showMinVersion());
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
        listScreen("الملصقات", "sticker_packs", "select=*&order=created_at.desc&limit=100",
                r -> r.optString("title", "") + " @" + r.optString("short_name", ""),
                r -> toast(r.optString("title", "")));
    }

    private void showMinVersion() {
        screen("الحد الأدنى للإصدار", true);
        info("أقل إصدار مسموح به. من دونه يظهر تحديث إجباري في الشاشة الأصلية.");
        EditTextBoldCursor field = field("رقم الإصدار", false);
        row("حفظ", null, false, v -> {
            try {
                int version = Integer.parseInt(field.getText().toString().trim());
                rpcDone("admin_set_min_version", obj("p_version", version));
            } catch (Exception e) {
                toast("أدخل رقمًا صحيحًا");
            }
        });
        shadow();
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
                r -> sheet("إجراء على البلاغ",
                        new String[]{"قيد المراجعة", "تم الإجراء", "رفض البلاغ"},
                        (d, w) -> rpcDone("admin_set_report_status",
                                obj("p_report", r.optString("id"), "p_status",
                                        new String[]{"reviewing", "actioned", "dismissed"}[w]))));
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
                                    b.optBoolean("is_active") ? "تعليق البوت" : "تفعيل البوت"},
                            (d, w) -> flag("admin_set_bot_flag", b.optString("id"),
                                    fields[w], !b.optBoolean(fields[w])));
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
                                i < rows.length() - 1, v -> grantGift(g));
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
        shadow();
        row("حفظ كمسودة (غير مفعّلة)", null, true,
                v -> saveGift(slug, name, desc, price, supply, rarity, false));
        row("حفظ وتفعيل البيع", null, false,
                v -> saveGift(slug, name, desc, price, supply, rarity, true));
        shadow();
    }

    private void saveGift(EditTextBoldCursor slug, EditTextBoldCursor name,
                          EditTextBoldCursor desc, EditTextBoldCursor price,
                          EditTextBoldCursor supply, EditTextBoldCursor rarity,
                          boolean active) {
        try {
            JSONObject args = obj(
                    "p_slug", slug.getText().toString().trim(),
                    "p_name", name.getText().toString().trim(),
                    "p_description", desc.getText().toString().trim(),
                    "p_price", Long.parseLong(price.getText().toString().trim()),
                    "p_rarity", rarity.getText().toString().trim().isEmpty()
                            ? "common" : rarity.getText().toString().trim(),
                    "p_active", active);
            String s = supply.getText().toString().trim();
            args.put("p_supply", s.isEmpty() ? JSONObject.NULL : Integer.parseInt(s));
            args.put("p_media_url", JSONObject.NULL);
            rpc("admin_create_gift", args, (rows, error) -> runOnUiThread(() -> {
                toast(error == null ? "تم حفظ الهدية ✔" : "رفض السيرفر: " + error);
                if (error == null) showGifts();
            }));
        } catch (Exception e) {
            toast("راجع السعر والكمية");
        }
    }

    private void grantGift(JSONObject gift) {
        screen("منح هدية: " + gift.optString("name"), true);
        header("اختر المستخدم");
        select("profiles", "select=*&order=created_at.desc&limit=50",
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
                                i < rows.length() - 1, null);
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
}

