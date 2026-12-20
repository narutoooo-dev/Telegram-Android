package org.flash.messenger.admin;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/**
 * Flash Admin — separate owner/admin app (org.flash.messenger.admin).
 * Design follows the main app: Telegram-style rows, blue accent, dark
 * surface, RTL Fusha. Every action is a server RPC that re-checks
 * owner/admin and writes an audit row; nothing is cosmetic.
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
        getWindow().getDecorView().setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        token = prefs().getString("token", null);
        if (token == null) showLogin(); else verifyAdmin();
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("flash_admin", MODE_PRIVATE);
    }

    private LinearLayout screen(String title) {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(14, 22, 33));
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 64, 48, 64);
        scroll.addView(root);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.WHITE);
        t.setTextSize(24);
        t.setGravity(Gravity.RIGHT);
        root.addView(t);
        setContentView(scroll);
        return root;
    }

    private TextView label(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.rgb(170, 185, 200));
        t.setTextSize(15);
        t.setPadding(0, 24, 0, 8);
        root.addView(t);
        return t;
    }

    private EditText field(String hint, boolean password) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(Color.rgb(120, 135, 150));
        e.setTextColor(Color.WHITE);
        e.setGravity(Gravity.RIGHT);
        if (password) e.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        root.addView(e);
        return e;
    }

    private Button button(String text, View.OnClickListener click) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.rgb(42, 171, 238));
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 16, 0, 0);
        root.addView(b, lp);
        return b;
    }

    private void toast(String text) {
        runOnUiThread(() -> Toast.makeText(this, text, Toast.LENGTH_LONG).show());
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
                if (code < 200 || code >= 300) {
                    cb.run(null, text);
                } else if (text.isEmpty()) {
                    cb.run(new JSONArray(), null);
                } else if (text.startsWith("[")) {
                    cb.run(new JSONArray(text), null);
                } else if (text.startsWith("{")) {
                    cb.run(new JSONArray().put(new JSONObject(text)), null);
                } else {
                    cb.run(new JSONArray().put(text), null);
                }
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
            for (int i = 0; i + 1 < kv.length; i += 2) o.put(String.valueOf(kv[i]), kv[i + 1]);
        } catch (Exception ignored) {}
        return o;
    }

    // ---------- login ----------
    private void showLogin() {
        screen("إدارة Flash");
        label("تسجيل دخول المالك أو المشرف فقط");
        EditText email = field("البريد الإلكتروني", false);
        EditText pin = field("الرمز المكوّن من 6 أرقام", true);
        button("تسجيل الدخول", v -> {
            request("POST", BASE + "/auth/v1/token?grant_type=password",
                    obj("email", email.getText().toString().trim(),
                            "password", pin.getText().toString().trim()), false,
                    (rows, error) -> {
                        if (error != null || rows == null || rows.length() == 0) {
                            toast("بيانات الدخول غير صحيحة");
                            return;
                        }
                        token = rows.optJSONObject(0).optString("access_token", null);
                        prefs().edit().putString("token", token).apply();
                        verifyAdmin();
                    });
        });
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

    // ---------- home ----------
    private void showHome(JSONObject me) {
        screen("إدارة Flash");
        label("مرحبًا " + me.optString("display_name", "") + " (" + me.optString("role", "") + ")");
        TextView stats = label("جارٍ تحميل الإحصائيات…");
        rpc("admin_stats", new JSONObject(), (rows, error) -> runOnUiThread(() -> {
            if (rows != null && rows.length() > 0) {
                JSONObject s = rows.optJSONObject(0);
                stats.setText("المستخدمون: " + s.optLong("users")
                        + " | بريميوم: " + s.optLong("premium_users")
                        + " | موثّقون: " + s.optLong("verified_users")
                        + " | محظورون: " + s.optLong("banned_users")
                        + "\nالمجموعات: " + s.optLong("groups")
                        + " | القنوات: " + s.optLong("channels")
                        + " | الرسائل: " + s.optLong("messages")
                        + "\nبلاغات مفتوحة: " + s.optLong("open_reports")
                        + " | بوتات: " + s.optLong("bots")
                        + " | هدايا: " + s.optLong("gifts")
                        + " | نجوم: " + s.optLong("stars_total"));
            }
        }));
        button("المستخدمون", v -> showUsers());
        button("البلاغات", v -> showReports());
        button("المجموعات والقنوات", v -> showChats());
        button("البوتات", v -> showBots());
        button("الهدايا وإنشاء هدية", v -> showGifts());
        button("اليوزرات المميزة", v -> showUsernames());
        button("إعلان رسمي", v -> showAnnounce());
        button("مفاتيح الميزات والتوزيع", v -> showFlags());
        button("سجل التدقيق", v -> showAudit());
        button("تسجيل الخروج", v -> {
            token = null;
            prefs().edit().remove("token").apply();
            showLogin();
        });
    }

    private void back(JSONObject me) {
        button("عودة", v -> verifyAdmin());
    }

    private void listScreen(String title, String table, String query,
                            java.util.function.Function<JSONObject, String> line,
                            java.util.function.Consumer<JSONObject> onTap) {
        screen(title);
        label("جارٍ التحميل…");
        select(table, query, (rows, error) -> runOnUiThread(() -> {
            screen(title);
            if (rows == null || rows.length() == 0) label("لا توجد عناصر");
            else for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row != null) button(line.apply(row), v -> onTap.accept(row));
            }
            back(null);
        }));
    }

    // ---------- users ----------
    private void showUsers() {
        screen("المستخدمون");
        EditText search = field("ابحث بالاسم أو اليوزرنيم (اتركه فارغًا للكل)", false);
        button("بحث", v -> {
            String q = search.getText().toString().trim();
            String query = "select=*&order=created_at.desc&limit=50"
                    + (q.isEmpty() ? "" : "&or=(display_name.ilike.*" + q
                    + "*,username.ilike.*" + q + "*)");
            listScreen("المستخدمون", "profiles", query,
                    u -> u.optString("display_name", "") + " @" + u.optString("username", "-")
                            + (u.optBoolean("is_verified") ? " ✔" : "")
                            + (u.optBoolean("is_premium") ? " ⭐" : "")
                            + (u.optBoolean("is_banned") ? " ⛔" : ""),
                    this::userActions);
        });
        back(null);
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
        new AlertDialog.Builder(this)
                .setTitle(u.optString("display_name", "") + " @" + u.optString("username", "-"))
                .setItems(actions, (dialog, which) -> {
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
                }).show();
    }

    private void flag(String fn, String id, String field, boolean value) {
        String key = fn.contains("chat") ? "p_chat" : fn.contains("bot") ? "p_bot" : "p_user";
        rpcDone(fn, obj(key, id, "p_field", field, "p_value", value));
    }

    private void rpcDone(String fn, JSONObject args) {
        rpc(fn, args, (rows, error) -> toast(error == null ? "تم التنفيذ على السيرفر ✔" : "رفض السيرفر: " + error));
    }

    // ---------- reports / chats / bots ----------
    private void showReports() {
        listScreen("البلاغات", "reports", "select=*&order=created_at.desc&limit=50",
                r -> r.optString("target_type") + " | " + r.optString("category")
                        + " | " + r.optString("status") + " | " + r.optString("details"),
                r -> new AlertDialog.Builder(this).setTitle("إجراء على البلاغ")
                        .setItems(new String[]{"قيد المراجعة", "تم الإجراء", "رفض البلاغ"},
                                (d, w) -> rpcDone("admin_set_report_status",
                                        obj("p_report", r.optString("id"), "p_status",
                                                new String[]{"reviewing", "actioned", "dismissed"}[w])))
                        .show());
    }

    private void showChats() {
        listScreen("المجموعات والقنوات", "chats",
                "select=*&type=in.(group,channel)&order=created_at.desc&limit=50",
                c -> c.optString("type") + " | " + c.optString("title")
                        + " @" + c.optString("username", "-")
                        + (c.optBoolean("is_verified") ? " ✔" : "")
                        + (c.optBoolean("is_closed") ? " ⛔" : ""),
                c -> new AlertDialog.Builder(this).setTitle(c.optString("title"))
                        .setItems(new String[]{
                                        c.optBoolean("is_verified") ? "إلغاء التوثيق" : "توثيق ✔",
                                        c.optBoolean("is_scam") ? "إزالة SCAM" : "وضع SCAM",
                                        c.optBoolean("is_fake") ? "إزالة FAKE" : "وضع FAKE",
                                        c.optBoolean("is_closed") ? "فتح" : "إغلاق ⛔"},
                                (d, w) -> flag("admin_set_chat_flag", c.optString("id"),
                                        new String[]{"is_verified", "is_scam", "is_fake", "is_closed"}[w],
                                        !c.optBoolean(new String[]{"is_verified", "is_scam", "is_fake", "is_closed"}[w])))
                        .show());
    }

    private void showBots() {
        listScreen("البوتات", "bots", "select=*&order=created_at.desc&limit=50",
                b -> b.optString("display_name") + " @" + b.optString("username")
                        + (b.optBoolean("is_active") ? "" : " ⛔"),
                b -> new AlertDialog.Builder(this).setTitle("@" + b.optString("username"))
                        .setItems(new String[]{
                                        b.optBoolean("is_verified") ? "إلغاء التوثيق" : "توثيق ✔",
                                        b.optBoolean("is_scam") ? "إزالة SCAM" : "وضع SCAM",
                                        b.optBoolean("is_fake") ? "إزالة FAKE" : "وضع FAKE",
                                        b.optBoolean("is_active") ? "تعليق البوت" : "تفعيل البوت"},
                                (d, w) -> flag("admin_set_bot_flag", b.optString("id"),
                                        new String[]{"is_verified", "is_scam", "is_fake", "is_active"}[w],
                                        !b.optBoolean(new String[]{"is_verified", "is_scam", "is_fake", "is_active"}[w])))
                        .show());
    }

    // ---------- gifts ----------
    private void showGifts() {
        screen("الهدايا");
        button("➕ إنشاء هدية جديدة", v -> createGift());
        label("الكتالوج الحالي:");
        select("gifts_catalog", "select=*&order=created_at.desc&limit=50",
                (rows, error) -> runOnUiThread(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject g = rows.optJSONObject(i);
                        if (g != null) button("🎁 " + g.optString("name") + " — "
                                        + g.optLong("stars_price") + " نجمة"
                                        + (g.optBoolean("is_active") ? "" : " (متوقفة)"),
                                v -> grantGift(g));
                    }
                    back(null);
                }));
    }

    private void createGift() {
        screen("إنشاء هدية");
        label("المعاينة: 🎁 ستظهر بهذا الاسم والسعر في كتالوج الهدايا. جرّبها أولًا بمنحها لنفسك قبل تفعيل البيع.");
        EditText slug = field("المعرّف الإنجليزي (مثال: golden_star)", false);
        EditText name = field("اسم الهدية", false);
        EditText desc = field("الوصف", false);
        EditText price = field("السعر بالنجوم", false);
        price.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditText supply = field("الكمية المحدودة (اتركه فارغًا لغير محدود)", false);
        supply.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditText rarity = field("الندرة: common / rare / epic / legendary", false);
        button("حفظ كمسودة (غير مفعّلة)", v -> saveGift(slug, name, desc, price, supply, rarity, false));
        button("حفظ وتفعيل البيع", v -> saveGift(slug, name, desc, price, supply, rarity, true));
        back(null);
    }

    private void saveGift(EditText slug, EditText name, EditText desc, EditText price,
                          EditText supply, EditText rarity, boolean active) {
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
        screen("منح هدية: " + gift.optString("name"));
        label("اختر المستخدم:");
        select("profiles", "select=*&order=created_at.desc&limit=50",
                (rows, error) -> runOnUiThread(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject u = rows.optJSONObject(i);
                        if (u != null) button(u.optString("display_name") + " @"
                                        + u.optString("username", "-"),
                                v -> rpcDone("admin_grant_gift",
                                        obj("p_gift", gift.optString("id"),
                                                "p_user", u.optString("id"))));
                    }
                    back(null);
                }));
    }

    // ---------- usernames / announce / flags / audit ----------
    private void showUsernames() {
        screen("اليوزرات المميزة");
        EditText username = field("اليوزرنيم (بدون @)", false);
        EditText price = field("السعر بالنجوم", false);
        price.setInputType(InputType.TYPE_CLASS_NUMBER);
        button("حجز / تسعير", v -> {
            try {
                rpcDone("admin_reserve_username", obj(
                        "p_username", username.getText().toString().trim().toLowerCase(),
                        "p_kind", "premium",
                        "p_price", Long.parseLong(price.getText().toString().trim())));
            } catch (Exception e) { toast("راجع السعر"); }
        });
        label("المحجوزة حاليًا:");
        select("premium_usernames", "select=*&order=created_at.desc&limit=50",
                (rows, error) -> runOnUiThread(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject u = rows.optJSONObject(i);
                        if (u != null) label("@" + u.optString("username") + " — "
                                + u.optString("status") + " — " + u.optLong("price_stars") + " نجمة");
                    }
                    back(null);
                }));
    }

    private void showAnnounce() {
        screen("إعلان رسمي");
        EditText title = field("العنوان", false);
        EditText body = field("نص الإعلان", false);
        button("نشر الإعلان", v -> rpcDone("admin_announce",
                obj("p_title", title.getText().toString().trim(),
                        "p_body", body.getText().toString().trim())));
        back(null);
    }

    private void showFlags() {
        screen("مفاتيح الميزات");
        EditText key = field("مفتاح الميزة (مثال: channels_beta)", false);
        EditText rollout = field("نسبة التوزيع 0-100", false);
        rollout.setInputType(InputType.TYPE_CLASS_NUMBER);
        button("تفعيل", v -> setFlag(key, rollout, true));
        button("إيقاف", v -> setFlag(key, rollout, false));
        label("الحالية:");
        select("feature_flags", "select=*&order=key",
                (rows, error) -> runOnUiThread(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject f = rows.optJSONObject(i);
                        if (f != null) label(f.optString("key") + " — "
                                + (f.optBoolean("is_enabled") ? "مفعّلة" : "متوقفة")
                                + " — " + f.optInt("rollout_percent") + "%");
                    }
                    back(null);
                }));
    }

    private void setFlag(EditText key, EditText rollout, boolean enabled) {
        try {
            rpcDone("admin_set_flag", obj(
                    "p_key", key.getText().toString().trim(),
                    "p_enabled", enabled,
                    "p_rollout", Integer.parseInt(rollout.getText().toString().trim()),
                    "p_audience", "all"));
        } catch (Exception e) { toast("راجع النسبة"); }
    }

    private void showAudit() {
        listScreen("سجل التدقيق", "admin_audit_log",
                "select=*&order=created_at.desc&limit=50",
                a -> a.optString("action") + " | " + a.optString("target_type")
                        + " | " + a.optString("created_at"),
                a -> toast(a.optString("details")));
    }
}
