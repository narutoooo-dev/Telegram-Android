package org.flash.messenger.admin;

import android.app.Activity;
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
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.flash.FlashSessionStore;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.SimpleTextView;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.ChatActionCell;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.ProfileSearchCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextDetailSettingsCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.CombinedDrawable;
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
 * Flash X Admin (org.flash.messenger.admin).
 * UI is built ONLY from the fork's original Telegram components:
 * LoginActivity original phone-stage components (RLottieImageView, OutlineTextContainerView,
 * EditTextBoldCursor, FragmentFloatingButton + TransformableLoginButtonView),
 * ActionBar (+ original search field), ProfileSearchCell peer rows (original avatar,
 * verified badge artwork, premium star, SCAM/FAKE labels), profile-header preview
 * (BackupImageView + AvatarDrawable + SimpleTextView with the original verified /
 * premium / scam drawables beside the name), ChatActionCell official banner,
 * HeaderCell / TextSettingsCell / TextDetailSettingsCell / ShadowSectionCell /
 * TextInfoPrivacyCell, BottomSheet, AlertDialog, Theme colors/fonts, dark theme
 * following the system, Arabic RTL. No invented layouts, no emoji badges.
 * Every mutating action first shows a live before/after preview exactly as the
 * peer appears in the main app, then runs a server RPC that re-checks
 * owner/admin and audits.
 */
public class MainActivity extends Activity {
    private static final String BASE = "https://iupoiaczrjmuuiqawziy.supabase.co";
    private static final String KEY =
            "sb_publishable_nr1INyH3v42i7nRHU4eyAw_Ou6bCYnA";
    // Session: short-lived access token + rotating refresh token,
    // Keystore-encrypted and committed synchronously (FlashSessionStore).
    // After one phone+bot login the session restores itself on reopen,
    // process death, restart and update; it ends only on explicit
    // logout, server revocation/force-logout/ban, or permission
    // removal confirmed by admin_me. Access-token expiry alone never
    // sends Naruto back to the login screen.
    private volatile String token;
    private volatile String refreshToken;
    private FlashSessionStore store;
    private final Object refreshLock = new Object();
    private boolean sessionEnded;
    private LinearLayout root;
    private boolean homeShownFromCache;
    private final java.util.concurrent.ExecutorService pool =
            Executors.newFixedThreadPool(8);
    private final java.util.concurrent.ScheduledExecutorService
            deadlineScheduler = Executors.newScheduledThreadPool(2);
    // Admin account bound to the saved session (JWT subject). A
    // request started as one admin must never paint/act as another
    // if the session changes underneath it.
    private volatile String adminAccountId;

    interface Cb { void run(JSONArray rows, String error); }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        // Admin bypasses LaunchActivity, so it must perform the same original
        // initialization LaunchActivity does before any UI, or the original
        // cells render at density 1, LTR, with missing shared paints:
        // applicationContext for Theme/ImageLoader, real display density,
        // Arabic RTL, and the original Night theme when the system is dark.
        if (ApplicationLoader.applicationContext == null) {
            ApplicationLoader.applicationContext = getApplicationContext();
        }
        AndroidUtilities.checkDisplaySize(this, null);
        LocaleController.isRTL = true;
        try {
            int night = getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            if (night == android.content.res.Configuration.UI_MODE_NIGHT_YES
                    && !Theme.isCurrentThemeDark()) {
                Theme.ThemeInfo nightTheme = Theme.getTheme("Night");
                if (nightTheme != null) Theme.applyTheme(nightTheme, false, true);
            }
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            org.telegram.messenger.FileLog.e(e);
        }
        // Original Telegram cells draw with Theme's shared paints/drawables
        // (e.g. TextSettingsCell -> Theme.dividerPaint, ProfileSearchCell ->
        // Theme.dialogs_verifiedDrawable / dialogs_scamDrawable).
        try {
            Theme.createCommonChatResources();
            Theme.createDialogsResources(this);
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            org.telegram.messenger.FileLog.e(e);
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher
                            .PRIORITY_DEFAULT,
                    () -> onBackPressed());
        }
        store = new FlashSessionStore(this, "flash_admin");
        token = store.get("token");
        refreshToken = store.get("refresh");
        adminAccountId = FlashSessionStore.jwtSubject(token);
        // Migrate legacy plaintext tokens to Keystore ciphertext so the
        // update itself does not log the admin out. Only on a complete
        // read: saveSession writes null as removal, so a partial read
        // must never delete the surviving token.
        if (token != null && refreshToken != null) saveSession(token, refreshToken);
        if (token == null && refreshToken == null) {
            showLogin();
        } else {
            JSONObject cachedMe = cachedAdminMe();
            if (cachedMe != null) {
                // Instant first frame from the last server-verified
                // profile; verifyAdmin below still re-checks role
                // and ban state on the server before any action can
                // succeed (RLS/RPC are the real gate).
                try {
                    homeShownFromCache = true;
                    showHome(cachedMe);
                }
                catch (Throwable e) {
                    if (e instanceof VirtualMachineError) {
                        throw (VirtualMachineError) e;
                    }
                    org.telegram.messenger.FileLog.e(e);
                }
            }
            verifyAdmin();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        // Returning to Admin after a while: silently rotate an expired
        // or expiring access token before the next action needs it.
        if (store == null || refreshToken == null) return;
        if (token != null && FlashSessionStore.jwtSecondsLeft(token) > 60) return;
        final String stale = token;
        pool.execute(() -> {
            if (refreshSession(stale) == REFRESH_REJECTED) {
                ui(() -> endSession("انتهت الجلسة، سجّل الدخول من جديد"));
            }
        });
    }

    private void saveSession(String access, String refresh) {
        token = access;
        refreshToken = refresh;
        String subject = FlashSessionStore.jwtSubject(access);
        if (subject != null) adminAccountId = subject;
        java.util.Map<String, String> session = new java.util.LinkedHashMap<>();
        session.put("token", access);
        session.put("refresh", refresh);
        // Synchronous commit: rotation revokes the old refresh token
        // server-side, so the new pair must reach disk before use or
        // process death strands the app with a dead refresh token.
        store.acquireProcessLock();
        try {
            store.putAll(session);
        } finally {
            store.releaseProcessLock();
        }
    }

    /** Last server-verified admin profile, display cache only. */
    private JSONObject cachedAdminMe() {
        try {
            String json = getSharedPreferences("flash_admin_cache",
                    MODE_PRIVATE).getString("me", null);
            if (json == null) return null;
            JSONObject me = new JSONObject(json);
            String role = me.optString("role", "");
            return ("owner".equals(role) || "admin".equals(role))
                    && !me.optBoolean("is_banned") ? me : null;
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) {
                throw (VirtualMachineError) e;
            }
            return null;
        }
    }

    private void cacheAdminMe(JSONObject me) {
        try {
            getSharedPreferences("flash_admin_cache", MODE_PRIVATE)
                    .edit().putString("me", me.toString()).apply();
        } catch (Throwable ignored) {}
    }

    private void clearSessionLocal() {
        try {
            getSharedPreferences("flash_admin_cache", MODE_PRIVATE)
                    .edit().remove("me").apply();
        } catch (Throwable ignored) {}
        token = null;
        refreshToken = null;
        adminAccountId = null;
        store.acquireProcessLock();
        try {
            store.clear("token", "refresh");
        } finally {
            store.releaseProcessLock();
        }
    }

    /** The ONLY path back to login besides explicit logout: the server
     *  definitively rejected the refresh token (revoked, force-logged
     *  out, banned) or admin_me confirmed the role is gone. Idempotent
     *  so concurrent failures cannot stack login screens/toasts. */
    private void endSession(String message) {
        if (sessionEnded) return;
        sessionEnded = true;
        clearSessionLocal();
        toast(message);
        showLogin();
    }

    // ---------- original-component screen scaffolding ----------
    private ActionBar currentActionBar;
    private boolean atHomeScreen = true;

    // System back / swipe-back returns to the previous Admin
    // screen; only the home screen exits the app, like the
    // original. Without this, back finished the activity from
    // every inner screen.
    @Override public void onBackPressed() {
        if (!atHomeScreen) {
            verifyAdmin();
        } else {
            super.onBackPressed();
        }
    }

    private LinearLayout screen(String title, boolean back) {
        reportsGen++;
        atHomeScreen = !back;
        FrameLayout frame = new FrameLayout(this);
        frame.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        frame.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        frame.addView(column, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        ActionBar actionBar = new ActionBar(this);
        currentActionBar = actionBar;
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
        // Original-style screen entrance: short fade + rise, like fragment opens.
        root.setAlpha(0f);
        root.setTranslationY(AndroidUtilities.dp(12));
        root.animate().alpha(1f).translationY(0f).setDuration(220).start();
        return root;
    }

    /** Original ActionBar search field (same component as the main app search). */
    private void addSearch(String hint, java.util.function.Consumer<String> onQuery) {
        if (currentActionBar == null) return;
        ActionBarMenuItem searchItem = currentActionBar.createMenu()
                .addItem(1, R.drawable.outline_header_search)
                .setIsSearchField(true)
                .setActionBarMenuItemSearchListener(
                        new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                            @Override public void onSearchExpand() {}
                            @Override public void onSearchCollapse() { onQuery.accept(""); }
                            @Override public void onTextChanged(android.widget.EditText editText) {
                                onQuery.accept(editText.getText().toString().trim());
                            }
                        });
        searchItem.setSearchFieldHint(hint);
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

    /**
     * Same footer logic as the main app settings/profile footer
     * (SettingsActivity.getVersionName): app name with its version on
     * top, copyright line under it, no universal/abi line. The Admin
     * name stays distinct so the two apps are never confused.
     */
    private String adminFooterText() {
        try {
            android.content.pm.PackageInfo pInfo = getPackageManager()
                    .getPackageInfo(getPackageName(), 0);
            return String.format(java.util.Locale.US,
                    "Flash X Admin v%s\n\u00A9\uFE0F Flash Team - 2026",
                    pInfo.versionName);
        } catch (Exception e) {
            return "Flash X Admin\n\u00A9\uFE0F Flash Team - 2026";
        }
    }

    private TextInfoPrivacyCell adminFooterCell() {
        TextInfoPrivacyCell cell = new TextInfoPrivacyCell(this);
        cell.getTextView().setGravity(Gravity.CENTER_HORIZONTAL);
        cell.getTextView().setTextColor(
                Theme.getColor(Theme.key_windowBackgroundWhiteGrayText3));
        cell.getTextView().setMovementMethod(null);
        cell.setText(adminFooterText());
        cell.getTextView().setPadding(0, AndroidUtilities.dp(14),
                0, AndroidUtilities.dp(14));
        return cell;
    }

    private void adminFooter() {
        root.addView(adminFooterCell(), LayoutHelper.createLinear(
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
        ui(() -> Toast.makeText(this, text, Toast.LENGTH_LONG).show());
    }

    /**
     * Local boundary for every Admin UI update: an exception while
     * rendering one Admin screen/result shows a friendly toast and keeps
     * Admin (and its saved session) alive instead of exiting the whole
     * app. Logged, never silent; VirtualMachineError still propagates.
     */
    private void ui(Runnable r) {
        runOnUiThread(() -> {
            try {
                r.run();
            } catch (VirtualMachineError e) {
                throw e;
            } catch (Throwable e) {
                android.util.Log.e("FlashAdmin", "ui update failed", e);
                try {
                    Toast.makeText(this,
                            "حدث خطأ في هذه الشاشة. حاول مرة أخرى.",
                            Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {}
            }
        });
    }

    /** Server/PostgREST errors are NEVER shown raw (no JSON, no SQLSTATE,
     *  no P0001). Every known code maps to a friendly Fusha reason; the
     *  fallback is generic. */
    private String friendlyError(String raw) {
        String e = raw == null ? "" : raw;
        try {
            if (e.trim().startsWith("{")) {
                String m = new JSONObject(e).optString("message", "");
                if (!m.isEmpty()) e = m;
            }
        } catch (Exception ignored) {}
        String[][] map = {
            {"bad_username", "اليوزرنيم غير صحيح: من 5 إلى 32 حرفًا، يبدأ بحرف إنجليزي صغير، وبعده حروف صغيرة أو أرقام أو شرطة سفلية."},
            {"username_in_use", "هذا اليوزرنيم مستخدم بالفعل."},
            {"username_taken", "هذا اليوزرنيم مستخدم بالفعل."},
            {"username_owned", "هذا اليوزرنيم مملوك بالفعل ولا يمكن طرحه."},
            {"username_reserved", "هذا اليوزرنيم محجوز للنظام ولا يمكن استخدامه."},
            {"username_unavailable", "هذا اليوزرنيم غير متاح الآن."},
            {"auction_already_active", "يوجد مزاد نشط على هذا اليوزرنيم بالفعل."},
            {"auction_not_found", "لم يُعثر على المزاد."},
            {"auction_not_active", "هذا المزاد ليس نشطًا."},
            {"bad_auction_terms", "راجع شروط المزاد: أقل مزايدة أكبر من صفر، والمدة من ساعة إلى 720 ساعة."},
            {"no_bids", "لا توجد مزايدات بعد، فلا يمكن التسليم."},
            {"owner_only", "هذا الإجراء للمالك فقط."},
            {"admin_only", "هذا الإجراء للمسؤولين فقط."},
            {"not authorized", "ليس لديك صلاحية تنفيذ هذا الإجراء."},
            {"owner_protected", "حساب المالك محمي ولا يمكن تنفيذ هذا الإجراء عليه."},
            {"botfather_protected", "BotFather محمي ولا يمكن إيقافه أو تعليقه من هنا."},
            {"freeze_forbidden", "صلاحية التجميد هذه غير ممنوحة لك. يمنحها المالك من صفحة المسؤول."},
            {"freeze_too_long", "مدة التجميد أطول من الحد الممنوح لك."},
            {"freeze_not_found", "لا يوجد تجميد نشط على هذا الهدف."},
            {"freeze_permanent", "هذا التجميد دائم؛ حدّد مدة متبقية أو فكّ التجميد."},
            {"bad_freeze_scope", "نوع التجميد غير صحيح."},
            {"freeze_permission_target_invalid", "صلاحيات التجميد تُمنح للمسؤولين المعيّنين فقط."},
            {"account_frozen", "الحساب مجمّد حاليًا."},
            {"chat_frozen", "هذه المحادثة مجمّدة حاليًا."},
            {"bot_frozen", "هذا البوت مجمّد حاليًا."},
            {"economy_frozen", "النجوم والهدايا مجمّدة حاليًا."},
            {"user_not_found", "لم يُعثر على المستخدم."},
            {"target_user_invalid", "المستخدم المستلم غير صالح أو محظور."},
            {"confirm_mismatch", "نص التأكيد غير مطابق لليوزرنيم."},
            {"bad_field", "هذا الحقل غير قابل للتعديل من هنا."},
            {"bad_action", "هذا الإجراء غير متاح على السيرفر بعد. طبّق تحديث السيرفر ثم حاول مرة أخرى."},
            {"bad_hours", "راجع المدة بالساعات."},
            {"bad_days", "راجع عدد الأيام."},
            {"bad_price", "راجع السعر: يجب أن يكون أكبر من صفر."},
            {"username_not_found", "لا يوجد يوزر مميز بهذا الاسم بعد: احجزه أولًا من «حجز / تسعير»."},
            {"bad_supply", "راجع الكمية: يجب أن تكون أكبر من صفر أو تُترك فارغة."},
            {"bad_slug", "المعرّف الإنجليزي غير صحيح: يبدأ بحرف صغير وبعده حروف صغيرة أو أرقام أو شرطة سفلية."},
            {"bad_kind", "النوع غير صحيح، راجع القيم المسموحة."},
            {"bad_key", "المفتاح غير صحيح."},
            {"bad_version_code", "رقم الإصدار غير صحيح."},
            {"bad_name", "الاسم غير صحيح أو طويل جدًا."},
            {"name_required", "أدخل الاسم أولًا."},
            {"gift_not_found", "لم يُعثر على الهدية."},
            {"gift_needs_media_or_animation", "الهدية تحتاج صورة أو أنيميشن قبل النشر."},
            {"gift_unavailable", "هذه الهدية غير متاحة الآن."},
            {"sold_out", "نفدت كمية هذه الهدية."},
            {"supply_below_minted", "الكمية أقل مما صُكّ بالفعل."},
            {"sold_out", "نفدت كمية هذه الهدية."},
            {"pack_not_found", "لم يُعثر على حزمة الملصقات."},
            {"pack_has_no_items", "الحزمة فارغة: أضف ملصقًا واحدًا على الأقل قبل النشر."},
            {"item_not_found", "لم يُعثر على الملصق."},
            {"item_exists", "هذا الملصق موجود في الحزمة بالفعل."},
            {"bot_not_found", "لم يُعثر على البوت."},
            {"bot_not_found_or_not_owner", "لم يُعثر على البوت أو أنه ليس بوتك."},
            {"username_must_end_bot", "يوزرنيم البوت يجب أن ينتهي بـ bot وأن يكون من 5 إلى 32 حرفًا."},
            {"bot_limit", "وصلت إلى حد عدد البوتات المسموح به."},
            {"account_banned", "هذا الحساب محظور."},
            {"auth_required", "انتهت الجلسة، سجّل الدخول من جديد."},
            {"not authenticated", "انتهت الجلسة، سجّل الدخول من جديد."},
            {"report_not_found", "لم يُعثر على البلاغ."},
            {"no_target_user", "هذا البلاغ لا يستهدف مستخدمًا."},
            {"no_target_chat", "هذا البلاغ لا يستهدف مجموعة أو قناة."},
            {"no_target_bot", "هذا البلاغ لا يستهدف بوتًا."},
            {"no_target_message", "هذا البلاغ لا يستهدف رسالة."},
            {"no_target_story", "هذا البلاغ لا يستهدف قصة."},
            {"no_target_sticker", "هذا البلاغ لا يستهدف حزمة ملصقات."},
            {"report_rate_limited", "بلاغات كثيرة في وقت قصير، حاول لاحقًا."},
            {"unknown_limit", "هذا الحد غير معروف."},
            {"plans_must_be_array", "صيغة الأسعار غير صحيحة."},
            {"bad_pricing", "راجع الأسعار: كل القيم يجب أن تكون أرقامًا موجبة."},
            {"mock_cannot_be_enabled", "وضع المحاكاة لا يُفعَّل أبدًا."},
            {"provider_not_found", "لم يُعثر على مزوّد الدفع."},
            {"plan_not_found", "لم يُعثر على خطة الدفع."},
            {"order_not_found", "لم يُعثر على الطلب."},
            {"order_not_payable", "هذا الطلب لا يمكن تأكيده أو رفضه في حالته الحالية."},
            {"not_manual_order", "هذا الطلب ليس طلب دفع يدوي."},
            {"role_invalid", "الصلاحية غير صحيحة."},
            {"insufficient balance", "رصيد النجوم لا يكفي لهذا الخصم."},
            {"delta must be non-zero", "أدخل مبلغ نجوم غير صفري."},
            {"bad_amount", "راجع المبلغ."},
            {"bad_config", "راجع قيم الإعداد."},
            {"giveaways_disabled_for_channel", "سحوبات هذه القناة موقوفة من الإدارة."},
            {"giveaways_disabled", "السحوبات موقوفة حاليًا من الإدارة."},
            {"giveaway_not_found", "لم يُعثر على هذا السحب."},
            {"giveaway_not_active", "هذا السحب ليس نشطًا الآن."},
            {"giveaway_closed", "انتهى هذا السحب أو أُلغي."},
            {"channel_admin_only", "هذا الإجراء لمسؤولي القناة فقط."},
            {"channel_not_found", "لم يُعثر على هذه القناة."},
            {"bad_winners_count", "راجع عدد الفائزين ضمن الحد المسموح."},
            {"bad_end_time", "راجع تاريخ انتهاء السحب ضمن المدة المسموحة."},
            {"bad_premium_plan", "مدة Premium هذه غير متاحة في خطط السيرفر."},
            {"insufficient_stars", "رصيد النجوم لا يكفي لحجز الجوائز."},
            {"bad_plan", "راجع بيانات خطة الدفع."},
            {"empty_announcement", "اكتب عنوان الإعلان ونصه أولًا."},
            {"PGRST202", "هذه الميزة غير متاحة على السيرفر بعد. حدّث التطبيق أو راجع الإدارة."},
            {"42883", "هذه الميزة غير متاحة على السيرفر بعد. حدّث التطبيق أو راجع الإدارة."},
            {"22P02", "راجع البيانات المدخلة، فبعضها بصيغة غير صحيحة."},
            {"23505", "هذا العنصر موجود بالفعل."},
            {"23503", "عنصر مرتبط بهذا الإجراء غير موجود."},
            {"23514", "راجع البيانات المدخلة، فبعض القيم غير مسموحة."},
            {"23502", "بيانات ناقصة، راجع كل الحقول."},
            {"JWT", "انتهت الجلسة، سجّل الدخول من جديد."},
            {"401", "انتهت الجلسة، سجّل الدخول من جديد."},
            {"403", "ليس لديك صلاحية تنفيذ هذا الإجراء."},
            {"UnknownHost", "لا يوجد اتصال بالإنترنت الآن."},
            {"timed out", "انتهت مهلة الاتصال، حاول مرة أخرى."},
            {"timeout", "انتهت مهلة الاتصال، حاول مرة أخرى."},
        };
        for (String[] pair : map) if (e.contains(pair[0])) return pair[1];
        return "رفض السيرفر تنفيذ الإجراء. راجع البيانات وحاول مرة أخرى.";
    }

    private boolean validUsername(String name) {
        // Admin only: 3-character premium usernames may be reserved
        // or granted from here (server enforces the same rule);
        // ordinary users keep the 5-character minimum in the app.
        return name != null && name.matches("^[a-z][a-z0-9_]{2,31}$");
    }

    private boolean checkUsername(String name) {
        if (validUsername(name)) return true;
        toast(name != null && name.length() < 3
                ? "اليوزرنيم قصير جدًا: الحد الأدنى 3 أحرف في الأدمن."
                : "اليوزرنيم غير صحيح: من 3 إلى 32 حرفًا، يبدأ بحرف إنجليزي صغير، وبعده حروف صغيرة أو أرقام أو شرطة سفلية.");
        return false;
    }

    private void sheet(String title, String[] items,
                       android.content.DialogInterface.OnClickListener click) {
        new BottomSheet.Builder(this).setTitle(title).setItems(items, click).show();
    }

    // ---------- original peer rows + previews (same as main app) ----------
    private long peerId(String uuid) {
        long h = uuid == null ? 1 : (uuid.hashCode() & 0x7fffffffL);
        return h == 0 ? 1 : h;
    }

    private JSONObject cloneWith(JSONObject src, Object... kv) {
        JSONObject copy = new JSONObject();
        try {
            java.util.Iterator<String> keys = src.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                copy.put(k, src.opt(k));
            }
            for (int i = 0; i + 1 < kv.length; i += 2)
                copy.put(String.valueOf(kv[i]), kv[i + 1]);
        } catch (Exception ignored) {}
        return copy;
    }

    private String userStatus(JSONObject u) {
        StringBuilder sb = new StringBuilder();
        String username = u.optString("username", "");
        sb.append(username.isEmpty() || "null".equals(username)
                ? "بدون يوزرنيم" : "@" + username);
        if (u.optBoolean("is_official")) sb.append(" • توثيق رسمي من ممثلي التطبيق");
        if (u.optBoolean("is_support")) sb.append(" • support");
        if ("owner".equals(u.optString("role"))) sb.append(" • المالك");
        else if ("admin".equals(u.optString("role"))) sb.append(" • مسؤول");
        if (u.optBoolean("is_premium")) sb.append(" • بريميوم");
        if (u.optBoolean("is_scam")) sb.append(" • SCAM");
        if (u.optBoolean("is_fake")) sb.append(" • FAKE");
        if (u.optBoolean("is_banned")) sb.append(" • محظور");
        return sb.toString();
    }

    // Official-representative mark document id: same fixed UUID the
    // main app maps (FlashBridge.OFFICIAL_ICON_UUID, seeded v43). The
    // Admin preview also prefixes the name with the Flash mark so the
    // before/after sheet is readable even before the animated custom
    // emoji document resolves in this app.
    private long officialIconId() {
        try {
            java.util.UUID u = java.util.UUID.fromString(
                    "f1a50000-0000-4000-8000-000000000044");
            long id = (u.getMostSignificantBits()
                    ^ u.getLeastSignificantBits()) & ((1L << 53) - 1);
            return id == 0 ? 1 : id;
        } catch (Exception e) {
            return 1;
        }
    }

    private TLRPC.User tlUser(JSONObject u, boolean bot) {
        TLRPC.TL_user user = new TLRPC.TL_user();
        user.id = peerId(u.optString("id"));
        String name = u.optString("display_name", "");
        if (name.isEmpty() || "null".equals(name)) name = u.optString("first_name", "");
        user.first_name = name;
        user.username = u.optString("username", "");
        user.verified = u.optBoolean("is_verified");
        if (u.optBoolean("is_official")) {
            user.bot_verification_icon = officialIconId();
        }
        user.premium = u.optBoolean("is_premium");
        user.scam = u.optBoolean("is_scam");
        user.fake = u.optBoolean("is_fake");
        user.support = u.optBoolean("is_support");
        user.bot = bot;
        return user;
    }

    private TLRPC.Chat tlChat(JSONObject c) {
        TLRPC.Chat chat = "community".equals(c.optString("type"))
                ? new TLRPC.TL_community()
                : "channel".equals(c.optString("type"))
                ? new TLRPC.TL_channel() : new TLRPC.TL_chat();
        chat.id = peerId(c.optString("id"));
        chat.title = c.optString("title", "");
        chat.verified = c.optBoolean("is_verified");
        if (c.optBoolean("is_official")) {
            chat.bot_verification_icon = officialIconId();
        }
        chat.scam = c.optBoolean("is_scam");
        chat.fake = c.optBoolean("is_fake");
        chat.broadcast = "channel".equals(c.optString("type"));
        chat.megagroup = "group".equals(c.optString("type"));
        return chat;
    }

    /** Exact original search/chat peer row: avatar, name, verified badge
     *  artwork beside the name, premium star, status line. */
    private ProfileSearchCell peerCell(Object peer, String name, String status,
                                       boolean divider) {
        ProfileSearchCell cell = new ProfileSearchCell(this);
        cell.useSeparator = divider;
        cell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        cell.setData(peer, null, name, status, false, false);
        return cell;
    }

    private void addPeerRow(LinearLayout parent, Object peer, String name,
                            String status, boolean divider, View.OnClickListener click) {
        ProfileSearchCell cell = peerCell(peer, name, status, divider);
        if (click != null) {
            cell.setOnClickListener(click);
            cell.setBackground(Theme.getSelectorDrawable(false));
        }
        parent.addView(cell, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void userRow(JSONObject u, boolean divider, View.OnClickListener click) {
        addPeerRow(root, tlUser(u, false), u.optString("display_name", ""),
                userStatus(u), divider, click);
    }

    private android.graphics.drawable.Drawable verifiedBadge() {
        // Same combined original artwork ProfileSearchCell/DialogCell draw.
        return new CombinedDrawable(Theme.dialogs_verifiedDrawable,
                Theme.dialogs_verifiedCheckDrawable, 0, 0);
    }

    private android.graphics.drawable.Drawable premiumStar() {
        android.graphics.drawable.Drawable star = getResources()
                .getDrawable(R.drawable.msg_premium_liststar).mutate();
        star.setColorFilter(new android.graphics.PorterDuffColorFilter(
                Theme.getColor(Theme.key_chats_verifiedBackground),
                android.graphics.PorterDuff.Mode.MULTIPLY));
        return star;
    }

    /**
     * Profile preview exactly like the main app profile header: round avatar
     * (real photo when avatar_url exists, original initials avatar otherwise),
     * name with the original verified badge beside it and the premium star,
     * SCAM/FAKE original label artwork, @username/status line, and the
     * official-account banner (ChatActionCell service pill) when official.
     */
    private LinearLayout profilePreview(String name, String username, String status,
                                        String avatarUrl, String seedId,
                                        boolean verified, boolean official,
                                        boolean premium, boolean scam, boolean fake) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        box.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        box.setPadding(0, AndroidUtilities.dp(14), 0, AndroidUtilities.dp(14));

        BackupImageView avatar = new BackupImageView(this);
        avatar.setRoundRadius(AndroidUtilities.dp(43));
        AvatarDrawable avatarDrawable = new AvatarDrawable();
        avatarDrawable.setInfo(peerId(seedId), name, null);
        if (avatarUrl != null && avatarUrl.startsWith("http")) {
            avatar.setImage(avatarUrl, "86_86", avatarDrawable);
        } else {
            avatar.setImageDrawable(avatarDrawable);
        }
        LinearLayout avatarWrap = new LinearLayout(this);
        avatarWrap.setGravity(Gravity.CENTER_HORIZONTAL);
        avatarWrap.addView(avatar, LayoutHelper.createLinear(86, 86));
        box.addView(avatarWrap, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        SimpleTextView nameView = new SimpleTextView(this);
        nameView.setTextSize(20);
        nameView.setTypeface(AndroidUtilities.bold());
        nameView.setGravity(Gravity.CENTER);
        nameView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        // Representative mark sits BEFORE the name (original
        // bot_verification_icon placement); blue badge beside it.
        nameView.setText(official ? "⚡ " + name : name);
        if (verified) nameView.setLeftDrawable(verifiedBadge());
        if (premium) nameView.setRightDrawable(premiumStar());
        if (scam) nameView.setRightDrawable2(Theme.dialogs_scamDrawable);
        else if (fake) nameView.setRightDrawable2(Theme.dialogs_fakeDrawable);
        box.addView(nameView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL, 16, 10, 16, 0));

        TextView sub = new TextView(this);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        sub.setGravity(Gravity.CENTER);
        sub.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText6));
        sub.setText((username == null || username.isEmpty() ? "" : "@" + username + "\n")
                + status);
        box.addView(sub, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL, 16, 4, 16, 0));

        if (official) {
            // Exact original profile banner row (info-section shadow
            // text): representative icon + description, Flash Team
            // wording — never Telegram representatives.
            TextInfoPrivacyCell banner = new TextInfoPrivacyCell(this);
            banner.setText("⚡ This account is verified as official by "
                    + "the representatives of Flash Team.");
            box.addView(banner, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
        if (scam || fake) {
            ChatActionCell warn = new ChatActionCell(this);
            warn.setCustomText(scam
                    ? "تحذير: هذا الحساب مُبلَّغ عنه كاحتيالي (SCAM) كما يظهر للمستخدمين."
                    : "تحذير: هذا الحساب مُبلَّغ عنه كمنتحل (FAKE) كما يظهر للمستخدمين.");
            box.addView(warn, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 10, 16, 0));
        }
        return box;
    }

    private LinearLayout userPreview(JSONObject u) {
        String until = u.optString("premium_until", "");
        String status = userStatus(u)
                + (u.optBoolean("is_premium") && !until.isEmpty() && !"null".equals(until)
                        ? "\nبريميوم حتى: " + until.substring(0, Math.min(10, until.length()))
                        : "");
        return profilePreview(u.optString("display_name", ""), u.optString("username", ""),
                status, u.optString("avatar_url", ""), u.optString("id"),
                u.optBoolean("is_verified"), u.optBoolean("is_official"),
                u.optBoolean("is_premium"), u.optBoolean("is_scam"), u.optBoolean("is_fake"));
    }

    private LinearLayout chatPreview(JSONObject c) {
        String kind = "community".equals(c.optString("type")) ? "مجتمع"
                : "channel".equals(c.optString("type")) ? "قناة" : "مجموعة";
        String status = kind
                + (c.optBoolean("is_closed") ? " • مغلقة" : "")
                + (c.optBoolean("is_scam") ? " • SCAM" : "")
                + (c.optBoolean("is_fake") ? " • FAKE" : "");
        return profilePreview(c.optString("title", ""), c.optString("username", ""),
                status, c.optString("avatar_url", ""), c.optString("id"),
                c.optBoolean("is_verified"), c.optBoolean("is_official"), false,
                c.optBoolean("is_scam"), c.optBoolean("is_fake"));
    }

    private LinearLayout botPreview(JSONObject b) {
        String status = "بوت"
                + (b.optBoolean("is_official")
                        ? " • توثيق رسمي من ممثلي التطبيق" : "")
                + (b.optBoolean("is_active") ? "" : " • متوقف")
                + (b.optBoolean("is_scam") ? " • SCAM" : "")
                + (b.optBoolean("is_fake") ? " • FAKE" : "");
        String desc = b.optString("description", "");
        if (!desc.isEmpty() && !"null".equals(desc)) status += "\n" + desc;
        return profilePreview(b.optString("display_name", ""), b.optString("username", ""),
                status, b.optString("photo_url", ""), b.optString("id"),
                b.optBoolean("is_verified"), b.optBoolean("is_official"), false,
                b.optBoolean("is_scam"), b.optBoolean("is_fake"));
    }

    private void addTo(LinearLayout parent, View view) {
        parent.addView(view, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private HeaderCell headerCell(String text) {
        HeaderCell cell = new HeaderCell(this);
        cell.setText(text);
        cell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        return cell;
    }

    private TextSettingsCell actionCell(String text, boolean danger,
                                        View.OnClickListener click) {
        TextSettingsCell cell = new TextSettingsCell(this);
        cell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        cell.setText(text, false);
        if (danger) cell.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        cell.setOnClickListener(click);
        cell.setBackground(Theme.getSelectorDrawable(false));
        return cell;
    }

    /**
     * Live before/after preview sheet shown before EVERY mutating action:
     * «الآن» preview, «بعد التنفيذ» preview, then confirm/cancel original cells.
     */
    private void confirmPreview(String title, View before, View after,
                                String actionLabel, boolean danger, Runnable action) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        if (before != null) {
            addTo(box, headerCell("الآن — كما يظهر في التطبيق"));
            addTo(box, before);
        }
        if (after != null) {
            addTo(box, headerCell(before == null
                    ? "معاينة — كما سيظهر بعد التنفيذ"
                    : "بعد التنفيذ — معاينة حية"));
            addTo(box, after);
        }
        final BottomSheet[] holder = new BottomSheet[1];
        addTo(box, actionCell(actionLabel, danger, v -> {
            if (holder[0] != null) holder[0].dismiss();
            action.run();
        }));
        addTo(box, actionCell("إلغاء", false,
                v -> { if (holder[0] != null) holder[0].dismiss(); }));
        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        scroll.addView(box, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));
        holder[0] = new BottomSheet.Builder(this).setTitle(title)
                .setCustomView(scroll).show();
    }

    private JSONObject firstRow(JSONArray rows) {
        if (rows == null || rows.length() == 0) return null;
        JSONObject row = rows.optJSONObject(0);
        if (row != null) return row;
        JSONArray inner = rows.optJSONArray(0);
        return inner != null && inner.length() > 0
                ? inner.optJSONObject(0) : null;
    }

    /** Summary preview sheet for form/config actions (original detail cells). */
    private void confirmSummary(String title, String[] labels, String[] values,
                                String actionLabel, boolean danger, Runnable action) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        addTo(box, headerCell("معاينة قبل التنفيذ"));
        for (int i = 0; i < labels.length; i++) {
            TextDetailSettingsCell cell = new TextDetailSettingsCell(this);
            cell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            cell.setTextAndValue(labels[i], values[i], i < labels.length - 1);
            addTo(box, cell);
        }
        confirmPreview(title, null, box, actionLabel, danger, action);
    }

    private void detailRow(String text, String value, boolean divider,
                           View.OnClickListener click) {
        TextDetailSettingsCell cell = new TextDetailSettingsCell(this);
        cell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        cell.setTextAndValue(text, value, divider);
        if (click != null) {
            cell.setOnClickListener(click);
            cell.setBackground(Theme.getSelectorDrawable(false));
        }
        root.addView(cell, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void iconRow(String text, int iconRes, boolean divider,
                         View.OnClickListener click) {
        TextSettingsCell cell = new TextSettingsCell(this);
        cell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        cell.setTextAndIcon(text, iconRes, divider);
        if (click != null) {
            cell.setOnClickListener(click);
            cell.setBackground(Theme.getSelectorDrawable(false));
        }
        root.addView(cell, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    /** Original thumbnail row (gift/sticker/pack) like the app lists. */
    private void thumbRow(String imageUrl, String seed, String title, String status,
                          boolean divider, View.OnClickListener click) {
        LinearLayout rowBox = new LinearLayout(this);
        rowBox.setOrientation(LinearLayout.HORIZONTAL);
        rowBox.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        rowBox.setGravity(Gravity.CENTER_VERTICAL);
        rowBox.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        rowBox.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(8),
                AndroidUtilities.dp(14), AndroidUtilities.dp(8));
        BackupImageView thumb = new BackupImageView(this);
        thumb.setRoundRadius(AndroidUtilities.dp(10));
        AvatarDrawable fallback = new AvatarDrawable();
        fallback.setInfo(peerId(seed), title, null);
        if (imageUrl != null && imageUrl.startsWith("asset://")) {
            try (java.io.InputStream in = getAssets().open(
                    imageUrl.substring("asset://".length()))) {
                thumb.setImageDrawable(new android.graphics.drawable
                        .BitmapDrawable(getResources(),
                                android.graphics.BitmapFactory
                                        .decodeStream(in)));
            } catch (Exception e) {
                thumb.setImageDrawable(fallback);
            }
        } else if (imageUrl != null && imageUrl.startsWith("http")
                && !imageUrl.endsWith(".tgs") && !imageUrl.endsWith(".webm")) {
            thumb.setImage(imageUrl, "48_48", fallback);
        } else {
            thumb.setImageDrawable(fallback);
        }
        rowBox.addView(thumb, LayoutHelper.createLinear(48, 48));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        SimpleTextView titleView = new SimpleTextView(this);
        titleView.setTextSize(16);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        titleView.setText(title);
        texts.addView(titleView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        TextView statusView = new TextView(this);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        statusView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText6));
        statusView.setText(status);
        texts.addView(statusView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        rowBox.addView(texts, LayoutHelper.createLinear(0,
                LayoutHelper.WRAP_CONTENT, 1f, 12, 0, 0, 0));
        if (click != null) {
            rowBox.setOnClickListener(click);
            rowBox.setBackground(Theme.getSelectorDrawable(false));
        }
        root.addView(rowBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        if (divider) {
            View line = new View(this);
            line.setBackgroundColor(Theme.getColor(Theme.key_divider));
            root.addView(line, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, 1, 74, 0, 0, 0));
        }
    }


    // ---------- network ----------
    interface Cb2 { void run(JSONArray rows, String error, int code); }

    private static final int REFRESH_OK = 0;
    private static final int REFRESH_REJECTED = 1;
    private static final int REFRESH_TRANSIENT = 2;

    private void request(String method, String url, JSONObject body,
                         boolean auth, Cb cb) {
        // Total deadline + exactly-once callback for every Admin
        // request. A lost callback left «المستخدمون» empty with no
        // loading and no error. GETs (users/profiles lists) also
        // retry transient failures; mutating RPCs never auto-retry.
        final java.util.concurrent.atomic.AtomicBoolean delivered =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final String boundAccount = adminAccountId;
        final long startedAt = System.currentTimeMillis();
        final java.util.concurrent.ScheduledFuture<?> watchdog =
                deadlineScheduler.schedule(() -> {
                    if (delivered.compareAndSet(false, true)) {
                        org.telegram.messenger.FileLog.e(
                                "FlashAdmin request deadline method="
                                        + method + " afterMs="
                                        + (System.currentTimeMillis()
                                        - startedAt));
                        cb.run(null, "FLASH_DEADLINE_EXCEEDED");
                    }
                }, 30_000, java.util.concurrent.TimeUnit.MILLISECONDS);
        Cb2 once = (rows, error, code) -> {
            if (!delivered.compareAndSet(false, true)) {
                org.telegram.messenger.FileLog.e(
                        "FlashAdmin late callback dropped method="
                                + method);
                return;
            }
            watchdog.cancel(false);
            if (boundAccount != null && adminAccountId != null
                    && !boundAccount.equals(adminAccountId)) {
                cb.run(null, "ADMIN_ACCOUNT_CHANGED");
                return;
            }
            cb.run(rows, error);
        };
        int attempts = "GET".equals(method) ? 3 : 1;
        requestInternal(method, url, body, auth, false, attempts, once);
    }

    /**
     * Every authenticated Admin request: on 401 (expired access token)
     * refresh once — rotating the refresh token — and retry the SAME
     * request exactly once. This used to exist only on the reopen path,
     * so an hour after login every action failed with "session ended".
     * A transient refresh failure (network/5xx) surfaces the original
     * error and KEEPS the session; only a definitive server rejection
     * ends it.
     */
    private void requestInternal(String method, String url, JSONObject body,
                                 boolean auth, boolean retried, Cb2 cb) {
        requestInternal(method, url, body, auth, retried, 1, cb);
    }

    private void requestInternal(String method, String url, JSONObject body,
                                 boolean auth, boolean retried,
                                 int attemptsLeft, Cb2 cb) {
        pool.execute(() -> {
            String sentToken = token;
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestMethod(method);
                conn.setConnectTimeout(6000);
                conn.setRequestProperty("Connection", "keep-alive");
                conn.setRequestProperty("Accept-Encoding", "gzip");
                conn.setReadTimeout(15000);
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
                if (in != null && "gzip".equalsIgnoreCase(
                        conn.getContentEncoding())) {
                    in = new java.util.zip.GZIPInputStream(in);
                }
                StringBuilder sb = new StringBuilder();
                if (in != null) {
                    try (BufferedReader r = new BufferedReader(
                            new InputStreamReader(in, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = r.readLine()) != null) sb.append(line);
                    }
                }
                String text = sb.toString().trim();
                if (code == 401 && auth && !retried && refreshToken != null) {
                    int outcome = refreshSession(sentToken);
                    if (outcome == REFRESH_OK) {
                        requestInternal(method, url, body, auth, true,
                                attemptsLeft, cb);
                        return;
                    }
                    if (outcome == REFRESH_REJECTED) {
                        ui(() -> endSession("انتهت الجلسة، سجّل الدخول من جديد"));
                    }
                    cb.run(null, text, code);
                    return;
                }
                if ((code == 429 || code == 502 || code == 503
                        || code == 504) && attemptsLeft > 1) {
                    scheduleRequestRetry(method, url, body, auth,
                            retried, attemptsLeft, cb);
                    return;
                }
                if (code < 200 || code >= 300) cb.run(null, text, code);
                else if (text.isEmpty()) cb.run(new JSONArray(), null, code);
                else if (text.startsWith("[")) cb.run(new JSONArray(text), null, code);
                else if (text.startsWith("{"))
                    cb.run(new JSONArray().put(new JSONObject(text)), null, code);
                else cb.run(new JSONArray().put(text), null, code);
            } catch (Exception e) {
                if (attemptsLeft > 1) {
                    scheduleRequestRetry(method, url, body, auth,
                            retried, attemptsLeft, cb);
                } else {
                    cb.run(null, String.valueOf(e.getMessage()), -1);
                }
            }
        });
    }

    private void scheduleRequestRetry(String method, String url,
                                      JSONObject body, boolean auth,
                                      boolean retried, int attemptsLeft,
                                      Cb2 cb) {
        long delayMs = attemptsLeft >= 3 ? 500 : 1_500;
        org.telegram.messenger.FileLog.e("FlashAdmin request transient"
                + " method=" + method + "; retrying in " + delayMs + "ms");
        try {
            deadlineScheduler.schedule(() -> requestInternal(method, url,
                    body, auth, retried, attemptsLeft - 1, cb),
                    delayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) {
                throw (VirtualMachineError) e;
            }
            cb.run(null, "FLASH_DEADLINE_EXCEEDED", -2);
        }
    }

    /**
     * Single-flight refresh-token rotation, blocking: call off the UI
     * thread. Concurrent 401s queue on refreshLock; the first rotates
     * and commits the new pair, the rest reuse the fresh access token
     * instead of presenting the same refresh token twice (reuse can
     * revoke the whole session family server-side).
     */
    private boolean retriedRefresh;

    private int refreshSession(String staleAccessToken) {
        synchronized (refreshLock) {
            retriedRefresh = false;
            boolean lockHeld = store == null
                    || store.acquireProcessLock();
            try {
                if (store != null) {
                    String storedRefresh = store.getFresh("refresh");
                    if (storedRefresh != null
                            && !storedRefresh.equals(refreshToken)) {
                        // Another Admin process rotated: adopt its
                        // pair instead of presenting the old token.
                        token = store.getFresh("token");
                        refreshToken = storedRefresh;
                        String subject = FlashSessionStore
                                .jwtSubject(token);
                        if (subject != null) adminAccountId = subject;
                        if (token != null && FlashSessionStore
                                .jwtSecondsLeft(token) > 60) {
                            return REFRESH_OK;
                        }
                    } else if (!lockHeld) {
                        // Rotation in flight elsewhere: transient,
                        // session kept, never present superseded.
                        return REFRESH_TRANSIENT;
                    }
                }
                return refreshSessionLocked(staleAccessToken);
            } finally {
                if (store != null) store.releaseProcessLock();
            }
        }
    }

    private int refreshSessionLocked(String staleAccessToken) {
        {
            if (refreshToken == null) return REFRESH_REJECTED;
            if (staleAccessToken != null && !staleAccessToken.equals(token)
                    && token != null
                    && FlashSessionStore.jwtSecondsLeft(token) > 0) {
                return REFRESH_OK; // another thread already refreshed
            }
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(
                        BASE + "/auth/v1/token?grant_type=refresh_token")
                        .openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(6000);
                conn.setRequestProperty("Connection", "keep-alive");
                conn.setRequestProperty("Accept-Encoding", "gzip");
                conn.setReadTimeout(15000);
                conn.setDoOutput(true);
                conn.setRequestProperty("apikey", KEY);
                conn.setRequestProperty("Authorization", "Bearer " + KEY);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(obj("refresh_token", refreshToken).toString()
                            .getBytes(StandardCharsets.UTF_8));
                }
                int code = conn.getResponseCode();
                InputStream in = code >= 200 && code < 300
                        ? conn.getInputStream() : conn.getErrorStream();
                if (in != null && "gzip".equalsIgnoreCase(
                        conn.getContentEncoding())) {
                    in = new java.util.zip.GZIPInputStream(in);
                }
                StringBuilder sb = new StringBuilder();
                if (in != null) {
                    try (BufferedReader r = new BufferedReader(
                            new InputStreamReader(in, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = r.readLine()) != null) sb.append(line);
                    }
                }
                String text = sb.toString().trim();
                if (code >= 200 && code < 300) {
                    JSONObject session = new JSONObject(text);
                    String fresh = session.optString("access_token", null);
                    if (fresh == null || fresh.isEmpty()) return REFRESH_TRANSIENT;
                    saveSession(fresh,
                            session.optString("refresh_token", refreshToken));
                    return REFRESH_OK;
                }
                // Only a DEFINITIVE rejection ends the session.
                // A bare 400/401 can be a transient auth-server
                // hiccup or refresh-token reuse inside the server
                // reuse interval (process died after rotation but
                // before the response landed): retry once after a
                // short wait, then keep the session on anything
                // that is not an explicit invalid/revoked grant.
                // already_used/invalid_grant/not_found can be a
                // rotation race or process death mid-rotation:
                // keep the session (never logout for it), exactly
                // like the main app. Only ban/revocation ends it.
                boolean definitive = text.contains("session_not_found")
                        || text.contains("user_banned")
                        || (code == 403 && text.contains("banned"));
                if ((code == 400 || code == 401) && !definitive
                        && !retriedRefresh) {
                    retriedRefresh = true;
                    try { Thread.sleep(2000); }
                    catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    return refreshSessionLocked(staleAccessToken);
                }
                retriedRefresh = false;
                if (definitive) return REFRESH_REJECTED;
                return REFRESH_TRANSIENT;
            } catch (Exception e) {
                return REFRESH_TRANSIENT; // network hiccup: keep session
            }
        }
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
        title.setText("إدارة Flash X");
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
        View footerSpacer = new View(this);
        column.addView(footerSpacer, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, 0, 1f));
        column.addView(adminFooterCell(), LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        frame.addView(floating, FragmentFloatingButton.createDefaultLayoutParamsBig());
        // One tap = one start request. Repeated taps used to create
        // (and cancel) a server session each, burning the flood quota
        // until start was refused for an hour (2026-12-26 report).
        final boolean[] loginInFlight = {false};
        floating.setOnClickListener(v -> {
            if (loginInFlight[0]) return;
            if (pendingSessionId == null) {
                // Step 1: start bot verification, open @FlashMessengerVerifyBot.
                loginInFlight[0] = true;
                rpcAnon("start_phone_verification",
                        obj("p_phone", phone.getText().toString().trim(),
                                "p_app_target", "admin"),
                        (rows, error) -> ui(() -> {
                            loginInFlight[0] = false;
                            JSONObject r = rows != null && rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (r == null || r.has("error")) {
                                // Say the real reason: flood_wait is not
                                // a wrong number (that hid the 05:29 lockout).
                                String e = r == null ? ""
                                        : r.optString("error", "");
                                if ("flood_wait".equals(e)) {
                                    int mins = Math.max(1, (int) Math.ceil(
                                            r.optInt("retry_after_seconds", 600)
                                                    / 60.0));
                                    toast("محاولات كثيرة، حاول بعد "
                                            + mins + " دقيقة");
                                } else if ("phone_invalid".equals(e)) {
                                    toast("رقم الهاتف غير صحيح، راجعه");
                                } else if (error != null || r == null) {
                                    toast("تعذّر الاتصال بالخادم، حاول مرة أخرى");
                                } else {
                                    toast("تعذّر بدء التحقق الآن، حاول مرة أخرى");
                                }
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
                loginInFlight[0] = true;
                request("POST", BASE + "/functions/v1/phone-login",
                        obj("session_id", pendingSessionId, "code", pendingCode), false,
                        (rows, error) -> {
                            loginInFlight[0] = false;
                            if (error != null || rows == null || rows.length() == 0) {
                                toast("لم يكتمل التحقق في البوت بعد");
                                return;
                            }
                            String access = rows.optJSONObject(0)
                                    .optString("access_token", null);
                            String refresh = rows.optJSONObject(0)
                                    .optString("refresh_token", null);
                            if (access == null || access.isEmpty()) {
                                toast("لم يكتمل التحقق في البوت بعد");
                                return;
                            }
                            // One phone+bot login, then the refresh
                            // token keeps this session alive across
                            // reopen/restart/update until explicit
                            // logout or server revocation.
                            sessionEnded = false;
                            saveSession(access, refresh);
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

    /**
     * Restore path on reopen/process death/restart/update, and the
     * server role recheck: refresh first if the access token already
     * expired, then admin_me re-reads the role from the server (never
     * trusted from local storage). Outcomes:
     *  - owner/admin and not banned -> home, no login asked;
     *  - server answered but role is gone / account banned -> session
     *    ends (permission removal), back to login;
     *  - network/5xx -> session KEPT, retry surface with the original
     *    components. The old code wiped the session on ANY failure,
     *    including a flaky connection at open — the reported bug.
     */
    private void verifyAdmin() {
        pool.execute(() -> {
            if (refreshToken != null
                    && (token == null
                        || FlashSessionStore.jwtSecondsLeft(token) <= 60)) {
                int outcome = refreshSession(token);
                if (outcome == REFRESH_REJECTED) {
                    ui(() -> endSession("انتهت الجلسة، سجّل الدخول من جديد"));
                    return;
                }
                if (outcome == REFRESH_TRANSIENT && token == null) {
                    ui(() -> {
                        if (!homeShownFromCache) showRestoreRetry();
                    });
                    return;
                }
            }
            // request() = 30 s total deadline + exactly-once, so a
            // lost admin_me answer can never hang restore forever.
            request("POST", BASE + "/rest/v1/rpc/admin_me",
                    new JSONObject(), true, (rows, error) -> ui(() -> {
                JSONObject me = rows != null && rows.length() > 0
                        ? rows.optJSONObject(0) : null;
                String role = me == null ? "" : me.optString("role", "");
                if (error == null
                        && ("owner".equals(role) || "admin".equals(role))
                        && !me.optBoolean("is_banned")) {
                    sessionEnded = false;
                    cacheAdminMe(me);
                    // Cached-first home already painted (and its
                    // admin_stats already fired): re-rendering the
                    // whole home + refetching stats on verify made
                    // Admin opening visibly restart. Only re-render
                    // when there was no cached frame.
                    if (!homeShownFromCache) showHome(me);
                    homeShownFromCache = false;
                } else if (error == null) {
                    endSession(me != null && me.optBoolean("is_banned")
                            ? "هذا الحساب محظور."
                            : "هذا الحساب ليس له صلاحية إدارة");
                } else if (token == null && refreshToken == null) {
                    // Refresh was definitively rejected and endSession
                    // already routed to login.
                } else if (homeShownFromCache) {
                    // Transient failure with a cached home on screen:
                    // keep it (session saved), re-verify shortly.
                    homeShownFromCache = false;
                    toast("تعذّر الاتصال الآن. جلستك محفوظة.");
                    deadlineScheduler.schedule(this::verifyAdmin,
                            30_000,
                            java.util.concurrent.TimeUnit.MILLISECONDS);
                } else {
                    showRestoreRetry();
                }
            }));
        });
    }

    /** Original-component retry surface while the saved session waits
     *  for connectivity; it never demands a fresh login. */
    private void showRestoreRetry() {
        screen("إدارة Flash X", false);
        info("تعذّر الاتصال بالسيرفر الآن. جلستك محفوظة على هذا الجهاز، "
                + "ولن تحتاج إلى تسجيل الدخول من جديد.");
        shadow();
        row("إعادة المحاولة", null, false, v -> verifyAdmin());
        row("تسجيل الخروج", null, false, v -> {
            sessionEnded = true;
            clearSessionLocal();
            showLogin();
        });
        shadow();
        adminFooter();
    }

    // ---------- home: owner profile preview + stats detail cells + icon menu ----------
    private void showHome(JSONObject me) {
        screen("إدارة Flash X", false);
        if (currentActionBar != null) {
            currentActionBar.setSubtitle("owner".equals(me.optString("role"))
                    ? "المالك" : "مسؤول");
        }
        // Owner/admin exactly as the profile appears in the main app.
        addTo(root, userPreview(me));
        shadow();
        header("الإحصائيات");
        LinearLayout statsBox = new LinearLayout(this);
        statsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(statsBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        detailRowInto(statsBox, "المستخدمون", "…", true);
        shadow();
        header("الإدارة");
        iconRow("المستخدمون", R.drawable.msg_contacts, true, v -> showUsers());
        iconRow("البلاغات", R.drawable.msg_report, true, v -> showReports());
        iconRow("المجموعات والقنوات", R.drawable.msg_groups, true, v -> showChats());
        iconRow("المجتمعات", R.drawable.msg_groups, true, v -> showCommunities());
        iconRow("البوتات", R.drawable.msg_bots, true, v -> showBots());
        iconRow("تعديل BotFather (المالك فقط)", R.drawable.msg_bot, true, v -> editBotFather());
        iconRow("الهدايا وإنشاء هدية", R.drawable.msg_gift_premium, true, v -> showGifts());
        iconRow("تقييم النجوم والمستويات", R.drawable.msg_premium_liststar, true, v -> showRatingConfig());
        iconRow("اليوزرات المميزة", R.drawable.msg_premium_badge, true, v -> showUsernames());
        iconRow("الدفع والأسعار (المالك فقط)", R.drawable.msg_payment_card, true, v -> showPayments());
        iconRow("المحفظة الداخلية (بطاقة GRAM)", R.drawable.msg_payment_card, true, v -> showWallet());
        iconRow("الصورة العامة (Public Photo)", R.drawable.msg_contacts, true, v -> showPublicPhoto());
        iconRow("الملصقات", R.drawable.msg_premium_stickers, true, v -> showStickers());
        iconRow("إعلان رسمي", R.drawable.msg_channel, true, v -> showAnnounce());
        iconRow("مفاتيح الميزات والتوزيع", R.drawable.msg_settings, true, v -> showFlags());
        iconRow("الحذف التلقائي للرسائل", R.drawable.msg_settings, true, v -> showAutoDelete());
        iconRow("حدود التطبيق (عادي / بريميوم)", R.drawable.msg_premium_limits, true, v -> showLimits());
        iconRow("ألبومات القصص المحفوظة", R.drawable.msg_archive, true, v -> showStoryAlbums());
        iconRow("إعدادات الأعمال والبريميوم", R.drawable.settings_business, true, v -> showBusiness());
        iconRow("الحد الأدنى للإصدار", R.drawable.msg_info, true, v -> showMinVersion());
        iconRow("المكالمات واللايف والتفريغ والترجمة", R.drawable.msg_calls, true, v -> showCallsAi());
        iconRow("حالة السيرفر والإيرادات والتخزين", R.drawable.msg_recent, true, v -> showStatus());
        iconRow("أسعار البريميوم وحزم النجوم", R.drawable.msg_premium_liststar, true, v -> showPricing());
        iconRow("مزادات اليوزرات", R.drawable.msg_link, true, v -> showAuctions());
        iconRow("السوق والعمولة", R.drawable.msg_gift_premium, true, v -> showMarketplace());
        iconRow("سحوبات القنوات", R.drawable.msg_channel, true, v -> showGiveaways());
        iconRow("التجميد (حساب / مجموعة / قناة / مجتمع / بوت / اقتصاد)", R.drawable.msg_archive, true, v -> showFreezes());
        iconRow("سجل التدقيق", R.drawable.msg_archive, false, v -> showAudit());
        shadow();
        TextSettingsCell logout = row("تسجيل الخروج", null, false, v ->
                confirmSummary("تسجيل الخروج",
                        new String[]{"الحساب", "الإجراء"},
                        new String[]{me.optString("display_name", ""), "إنهاء جلسة الإدارة على هذا الجهاز"},
                        "تسجيل الخروج", true, () -> {
                            // scope=local: end Admin's session only;
                            // the default global scope also revoked
                            // the main app's session. Explicit logout
                            // clears locally whatever the server says.
                            request("POST", BASE + "/auth/v1/logout?scope=local",
                                    new JSONObject(), true, (rows, error) -> ui(() -> {
                                        if (sessionEnded) return;
                                        sessionEnded = true;
                                        clearSessionLocal();
                                        showLogin();
                                    }));
                        }));
        logout.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        shadow();
        adminFooter();
        rpc("admin_stats", new JSONObject(), (rows, error) -> ui(() -> {
            statsBox.removeAllViews();
            if (rows != null && rows.length() > 0) {
                JSONObject st = rows.optJSONObject(0);
                detailRowInto(statsBox, "المستخدمون", String.valueOf(st.optLong("users")), true);
                detailRowInto(statsBox, "بريميوم", String.valueOf(st.optLong("premium_users")), true);
                detailRowInto(statsBox, "موثّقون", String.valueOf(st.optLong("verified_users")), true);
                detailRowInto(statsBox, "المجموعات", String.valueOf(st.optLong("groups")), true);
                detailRowInto(statsBox, "القنوات", String.valueOf(st.optLong("channels")), true);
                detailRowInto(statsBox, "رسائل قبل / بعد", String.valueOf(st.optLong("before_after_messages")), true);
                detailRowInto(statsBox, "مرسلو قبل / بعد", String.valueOf(st.optLong("before_after_senders")), true);
                detailRowInto(statsBox, "بلاغات مفتوحة", String.valueOf(st.optLong("open_reports")), false);
            } else {
                detailRowInto(statsBox, "الإحصائيات", "غير متاحة الآن", false);
            }
        }));
    }

    // ---------- Internal wallet (Flash Gram): server ledger, not TON ----------
    private void showWallet() {
        screen("المحفظة الداخلية", true);
        info("محفظة داخلية على سيرفرنا: رصيد وتحويل فوري بين المستخدمين برسوم وحد يومي. ليست TON ولا بلوكتشين، ولا يوجد إيداع أو سحب خارجي.");
        header("النظرة العامة");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        detailRowInto(box, "جارٍ التحميل", "…", false);
        shadow();
        header("الإعدادات");
        row("الرسوم (نقاط أساس، 50 = 0.5٪)", null, true, v -> customAmount(
                "الرسوم بنقاط الأساس", bps -> walletConfig(bps, -1, -1)));
        row("الحد اليومي (وحدات كاملة)", null, true, v -> customAmount(
                "الحد اليومي بالوحدات", units -> walletConfig(-1, units, -1)));
        row("للمميزين فقط / للجميع (تبديل)", null, true, v -> walletConfig(-1, -1, 1));
        row("تفعيل / إيقاف المحفظة (تبديل)", null, false, v -> walletConfig(-1, -1, 2));
        shadow();
        info("منح الرصيد وتجميد محفظة مستخدم من شاشة المستخدم. كل إجراء يُسجَّل في سجل التدقيق.");
        rpc("admin_wallet_overview", new JSONObject(), (rows, error) -> ui(() -> {
            box.removeAllViews();
            if (rows == null || rows.length() == 0) {
                detailRowInto(box, "النظرة العامة", "غير متاحة الآن", false);
                return;
            }
            JSONObject o = rows.optJSONObject(0);
            JSONObject cfg = o.optJSONObject("config");
            detailRowInto(box, "الحسابات", String.valueOf(o.optLong("accounts")), true);
            detailRowInto(box, "المجمّدة", String.valueOf(o.optLong("frozen")), true);
            detailRowInto(box, "إجمالي الرصيد (نانو)", String.valueOf(o.optLong("total_balance")), true);
            detailRowInto(box, "الرسوم المحصّلة (نانو)", String.valueOf(o.optLong("fees_collected")), true);
            detailRowInto(box, "التحويلات", String.valueOf(o.optLong("transfers")), true);
            if (cfg != null) {
                detailRowInto(box, "مفعّلة", String.valueOf(cfg.optBoolean("enabled")), true);
                detailRowInto(box, "للمميزين فقط", String.valueOf(cfg.optBoolean("premium_only")), true);
                detailRowInto(box, "الرسوم (نقاط أساس)", String.valueOf(cfg.optLong("fee_bps")), true);
                detailRowInto(box, "الحد اليومي (نانو)", String.valueOf(cfg.optLong("daily_limit_nano")), false);
            }
        }));
    }

    private void walletConfig(long bps, long dailyUnits, int toggle) {
        rpc("admin_wallet_overview", new JSONObject(), (rows, error) -> {
            if (rows == null || rows.length() == 0) { ui(() -> toast("تعذّر قراءة الإعدادات")); return; }
            JSONObject cfg = rows.optJSONObject(0).optJSONObject("config");
            if (cfg == null) cfg = new JSONObject();
            boolean enabled = cfg.optBoolean("enabled", true);
            boolean premiumOnly = cfg.optBoolean("premium_only", false);
            if (toggle == 1) premiumOnly = !premiumOnly;
            if (toggle == 2) enabled = !enabled;
            rpcDone("admin_wallet_config", obj(
                    "p_enabled", enabled, "p_premium_only", premiumOnly,
                    "p_fee_bps", bps >= 0 ? (int) bps : cfg.optInt("fee_bps", 50),
                    "p_fee_min_nano", cfg.optLong("fee_min_nano", 1000000L),
                    "p_daily_limit_nano", dailyUnits >= 0 ? dailyUnits * 1000000000L
                            : cfg.optLong("daily_limit_nano", 100000000000L),
                    "p_min_transfer_nano", cfg.optLong("min_transfer_nano", 1000000L)));
        });
    }

    private void showPublicPhoto() {
        screen("الصورة العامة", true);
        info("الصورة التي يراها من لا تسمح له خصوصية الصورة برؤية الصورة الأساسية. الإيقاف يخفيها فورًا عن الجميع، وإزالة صورة مستخدم من شاشته.");
        row("تشغيل الصورة العامة", null, true, v -> confirmSummary(
                "تشغيل الصورة العامة", new String[]{"الميزة"},
                new String[]{"الصورة العامة مفعّلة"}, "تنفيذ", false,
                () -> rpcDone("admin_public_photo",
                        obj("p_enabled", true))));
        row("إيقاف الصورة العامة", null, false, v -> confirmSummary(
                "إيقاف الصورة العامة", new String[]{"الميزة"},
                new String[]{"لن تظهر أي صورة عامة"}, "تنفيذ", true,
                () -> rpcDone("admin_public_photo",
                        obj("p_enabled", false))));
        shadow();
    }

    // ---------- Business + Premium: stats, per-user config, disable ----------
    private void showBusiness() {
        screen("إعدادات الأعمال والبريميوم", true);
        header("الإحصائيات");
        LinearLayout statsBox = new LinearLayout(this);
        statsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(statsBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        detailRowInto(statsBox, "الإحصائيات", "…", false);
        shadow();
        header("الحسابات ذات إعدادات الأعمال");
        LinearLayout usersBox = new LinearLayout(this);
        usersBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(usersBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        detailRowInto(usersBox, "الحسابات", "…", false);
        shadow();
        info("رسالة الغياب تُرسل من السيرفر خارج ساعات العمل فقط عند "
                + "اختيار هذا الجدول، مع استثناء الشاتات المحددة، "
                + "وبحد أقصى رد واحد لكل شات في الساعة. إعدادات "
                + "الأعمال متاحة لحسابات البريميوم فقط، ويفرضها السيرفر.");
        rpc("admin_business_stats", new JSONObject(), (rows, error) ->
                ui(() -> {
            statsBox.removeAllViews();
            JSONObject st = rows != null && rows.length() > 0
                    ? rows.optJSONObject(0) : null;
            if (st == null) {
                detailRowInto(statsBox, "الإحصائيات",
                        "غير متاحة الآن", false);
                return;
            }
            detailRowInto(statsBox, "حسابات البريميوم",
                    String.valueOf(st.optLong("premium_users")), true);
            detailRowInto(statsBox, "ساعات عمل مضبوطة",
                    String.valueOf(st.optLong("work_hours_profiles")), true);
            detailRowInto(statsBox, "رسائل غياب مفعّلة",
                    String.valueOf(st.optLong("away_configs")), true);
            detailRowInto(statsBox, "غياب خارج ساعات العمل",
                    String.valueOf(st.optLong(
                            "away_outside_work_hours")), true);
            detailRowInto(statsBox, "غياب دائم / مخصص",
                    st.optLong("away_always") + " / "
                            + st.optLong("away_custom"), true);
            detailRowInto(statsBox, "غياب عند عدم الاتصال فقط",
                    String.valueOf(st.optLong("away_offline_only")), true);
            detailRowInto(statsBox, "رسائل ترحيب مفعّلة",
                    String.valueOf(st.optLong("greeting_configs")), true);
            detailRowInto(statsBox, "ردود سريعة / روابط محادثة / بوتات",
                    st.optLong("quick_reply_users") + " / "
                            + st.optLong("chat_link_users") + " / "
                            + st.optLong("connected_bot_users"), true);
            detailRowInto(statsBox, "شاتات تلقت ردًا تلقائيًا (غياب/ترحيب)",
                    st.optLong("auto_reply_away_chats") + " / "
                            + st.optLong("auto_reply_greeting_chats"), true);
            String last = st.optString("auto_reply_last_at", "");
            detailRowInto(statsBox, "آخر رد تلقائي",
                    last.isEmpty() || "null".equals(last)
                            ? "لا يوجد بعد" : last, false);
        }));
        rpc("admin_business_users", new JSONObject(), (rows, error) ->
                ui(() -> {
            usersBox.removeAllViews();
            if (rows == null || rows.length() == 0) {
                detailRowInto(usersBox, "الحسابات",
                        error != null ? "تعذّر التحميل"
                                : "لا توجد إعدادات أعمال بعد", false);
                return;
            }
            LinearLayout saved = root;
            root = usersBox;
            for (int i = 0; i < rows.length(); i++) {
                JSONObject u = rows.optJSONObject(i);
                if (u == null) continue;
                final JSONObject user = u;
                String schedule = u.optString("away_schedule", "");
                StringBuilder value = new StringBuilder();
                value.append(u.optBoolean("is_premium")
                        ? "بريميوم" : "مجاني");
                if (u.optBoolean("has_work_hours")) {
                    value.append(" • ساعات عمل");
                    String tz = u.optString("timezone_id", "");
                    if (!tz.isEmpty() && !"null".equals(tz)) {
                        value.append(" (").append(tz).append(")");
                    }
                }
                if (!schedule.isEmpty() && !"null".equals(schedule)) {
                    value.append(" • غياب: ").append(
                            "outside_work_hours".equals(schedule)
                                    ? "خارج ساعات العمل"
                                    : "custom".equals(schedule)
                                            ? "مخصص" : "دائم");
                    if (u.optBoolean("away_offline_only")) {
                        value.append("، عند عدم الاتصال فقط");
                    }
                }
                if (u.optBoolean("has_greeting")) {
                    value.append(" • ترحيب");
                }
                value.append(" • ردود سريعة ")
                        .append(u.optLong("quick_replies"))
                        .append(" • روابط ")
                        .append(u.optLong("chat_links"))
                        .append(" • بوتات ")
                        .append(u.optLong("connected_bots"))
                        .append(" • ردود تلقائية ")
                        .append(u.optLong("auto_replies"));
                String name = u.optString("display_name", "");
                String username = u.optString("username", "");
                detailRow(name.isEmpty() ? username : name,
                        value.toString(), i < rows.length() - 1,
                        v -> businessUserActions(user));
            }
            root = saved;
        }));
    }

    private void businessUserActions(JSONObject u) {
        String name = u.optString("display_name", "");
        if (name.isEmpty()) name = u.optString("username", "");
        final String label = name;
        String[] actions = {
                "تعطيل رسالة الغياب",
                "تعطيل رسالة الترحيب",
                "مسح كل إعدادات الأعمال"};
        String[] whats = {"away", "greeting", "all"};
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        final BottomSheet[] holder = new BottomSheet[1];
        for (int i = 0; i < actions.length; i++) {
            final String action = actions[i];
            final String what = whats[i];
            TextSettingsCell cell = new TextSettingsCell(this);
            cell.setBackgroundColor(
                    Theme.getColor(Theme.key_windowBackgroundWhite));
            cell.setText(action, i < actions.length - 1);
            cell.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                confirmSummary(action,
                        new String[]{"الحساب", "الإجراء"},
                        new String[]{label, action},
                        action, true,
                        () -> rpc("admin_business_disable",
                                obj("p_user", u.optString("user_id"),
                                        "p_what", what),
                                (rows, error) -> ui(() -> {
                                    toast(error == null
                                            ? "تم التنفيذ على السيرفر"
                                            : friendlyError(error));
                                    if (error == null) showBusiness();
                                })));
            });
            addTo(box, cell);
        }
        holder[0] = new BottomSheet.Builder(this)
                .setTitle(label.isEmpty() ? "إعدادات الأعمال" : label)
                .setCustomView(box).show();
    }

    private void detailRowInto(LinearLayout parent, String text, String value,
                               boolean divider) {
        TextDetailSettingsCell cell = new TextDetailSettingsCell(this);
        cell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        cell.setTextAndValue(text, value, divider);
        parent.addView(cell, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void showStickers() {
        screen("حزم الملصقات", true);
        iconRow("إنشاء حزمة جديدة", R.drawable.msg_premium_stickers, false,
                v -> createStickerPack());
        shadow();
        header("الحزم الحالية — كما تظهر للمستخدمين");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        select("sticker_packs", "select=id,slug,title,short_name,kind,description,cover_url,is_official,is_active,is_scam&order=created_at.desc&limit=100",
                (rows, error) -> ui(() -> {
                    box.removeAllViews();
                    if (rows == null || rows.length() == 0) {
                        TextInfoPrivacyCell empty = new TextInfoPrivacyCell(this);
                        empty.setText(error != null ? "تعذّر التحميل" : "لا توجد حزم بعد");
                        addTo(box, empty);
                        return;
                    }
                    LinearLayout saved = root;
                    root = box;
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject pack = rows.optJSONObject(i);
                        if (pack == null) continue;
                        final JSONObject p = pack;
                        thumbRow(p.optString("cover_url", ""), p.optString("id"),
                                p.optString("title", ""),
                                "@" + p.optString("short_name")
                                        + (p.optBoolean("is_active")
                                                ? " • منشورة" : " • مسودة")
                                        + (p.optBoolean("is_scam") ? " • SCAM" : ""),
                                i < rows.length() - 1, v -> stickerPackDetail(p));
                    }
                    root = saved;
                }));
    }

    private LinearLayout stickerPackPreview(JSONObject pack) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        box.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        box.setPadding(0, AndroidUtilities.dp(14), 0, AndroidUtilities.dp(14));
        LinearLayout coverWrap = new LinearLayout(this);
        coverWrap.setGravity(Gravity.CENTER_HORIZONTAL);
        BackupImageView cover = new BackupImageView(this);
        cover.setRoundRadius(AndroidUtilities.dp(16));
        AvatarDrawable fallback = new AvatarDrawable();
        fallback.setInfo(peerId(pack.optString("id")), pack.optString("title", ""), null);
        String coverUrl = pack.optString("cover_url", "");
        if (coverUrl.startsWith("http")) cover.setImage(coverUrl, "100_100", fallback);
        else cover.setImageDrawable(fallback);
        coverWrap.addView(cover, LayoutHelper.createLinear(100, 100));
        box.addView(coverWrap, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        SimpleTextView title = new SimpleTextView(this);
        title.setTextSize(18);
        title.setTypeface(AndroidUtilities.bold());
        title.setGravity(Gravity.CENTER);
        title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        title.setText(pack.optString("title", ""));
        if (pack.optBoolean("is_scam"))
            title.setRightDrawable(Theme.dialogs_scamDrawable);
        box.addView(title, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL, 16, 10, 16, 0));
        TextView meta = new TextView(this);
        meta.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        meta.setGravity(Gravity.CENTER);
        meta.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText6));
        meta.setText("@" + pack.optString("short_name")
                + " • " + pack.optString("kind", "stickers")
                + (pack.optBoolean("is_active") ? " • منشورة" : " • مسودة"));
        box.addView(meta, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL, 16, 4, 16, 0));
        return box;
    }

    private void stickerPackDetail(JSONObject pack) {
        screen(pack.optString("title", ""), true);
        header("معاينة الحزمة كما تظهر للمستخدمين");
        addTo(root, stickerPackPreview(pack));
        shadow();
        header("إجراءات");
        boolean active = pack.optBoolean("is_active");
        row("معاينة الملصقات", null, true, v -> previewStickerPack(pack));
        row("إضافة ملصق (رفع ملف)", null, true,
                v -> uploadContent("stickers/" + pack.optString("slug"),
                        url -> addStickerItem(pack, url)));
        row(active ? "إلغاء النشر" : "نشر الحزمة", null, true,
                v -> confirmPreview(active ? "إلغاء النشر" : "نشر الحزمة",
                        stickerPackPreview(pack),
                        stickerPackPreview(cloneWith(pack, "is_active", !active)),
                        active ? "إلغاء النشر" : "نشر الحزمة", active,
                        () -> rpcDone("admin_publish_sticker_pack",
                                obj("p_pack", pack.optString("id"),
                                        "p_publish", !active))));
        row(pack.optBoolean("is_scam") ? "إزالة تحذير SCAM" : "وضع تحذير SCAM",
                null, false,
                v -> confirmPreview("تحذير SCAM", stickerPackPreview(pack),
                        stickerPackPreview(cloneWith(pack, "is_scam",
                                !pack.optBoolean("is_scam"))),
                        pack.optBoolean("is_scam") ? "إزالة SCAM" : "وضع SCAM",
                        !pack.optBoolean("is_scam"),
                        () -> rpcDone("admin_upsert_sticker_pack", obj(
                                "p_slug", pack.optString("slug"),
                                "p_title", pack.optString("title"),
                                "p_short_name", pack.optString("short_name"),
                                "p_kind", pack.optString("kind", "stickers"),
                                "p_description", pack.optString("description"),
                                "p_cover_url", pack.isNull("cover_url")
                                        ? JSONObject.NULL : pack.optString("cover_url"),
                                "p_official", pack.optBoolean("is_official"),
                                "p_active", active,
                                "p_scam", !pack.optBoolean("is_scam")))));
        shadow();
    }

    private void createStickerPack() {
        screen("إنشاء حزمة ملصقات", true);
        header("معاينة حية للحزمة");
        LinearLayout previewBox = new LinearLayout(this);
        previewBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(previewBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        EditTextBoldCursor slug = field("المعرّف الإنجليزي (مثال: flash_cats)", false);
        EditTextBoldCursor title = field("اسم الحزمة", false);
        EditTextBoldCursor shortName = field("الاسم القصير للرابط", false);
        EditTextBoldCursor kind = field("النوع: stickers / custom_emoji / masks", false);
        EditTextBoldCursor desc = field("الوصف", false);
        EditTextBoldCursor cover = field("رابط صورة الغلاف https:// (اختياري)", false);
        Runnable refresh = () -> {
            previewBox.removeAllViews();
            addTo(previewBox, stickerPackPreview(obj(
                    "id", slug.getText().toString().trim(),
                    "title", title.getText().toString().trim().isEmpty()
                            ? "اسم الحزمة" : title.getText().toString().trim(),
                    "short_name", shortName.getText().toString().trim(),
                    "kind", kind.getText().toString().trim().isEmpty()
                            ? "stickers" : kind.getText().toString().trim(),
                    "cover_url", cover.getText().toString().trim(),
                    "is_active", false, "is_scam", false)));
        };
        android.text.TextWatcher watcher = new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                refresh.run();
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        };
        title.addTextChangedListener(watcher);
        shortName.addTextChangedListener(watcher);
        kind.addTextChangedListener(watcher);
        cover.addTextChangedListener(watcher);
        refresh.run();
        shadow();
        row("حفظ كمسودة", null, false, v -> {
            String slugValue = slug.getText().toString().trim().toLowerCase();
            String kindValue = kind.getText().toString().trim().isEmpty()
                    ? "stickers" : kind.getText().toString().trim().toLowerCase();
            if (!slugValue.matches("^[a-z][a-z0-9_]{2,63}$")) {
                toast("المعرّف الإنجليزي يبدأ بحرف صغير وبعده حروف صغيرة أو أرقام أو شرطة سفلية");
                return;
            }
            if (title.getText().toString().trim().isEmpty()) {
                toast("اكتب اسم الحزمة أولًا"); return;
            }
            if (!kindValue.matches("stickers|custom_emoji|masks")) {
                toast("النوع: stickers أو custom_emoji أو masks"); return;
            }
            confirmPreview("حفظ الحزمة كمسودة",
                null, stickerPackPreview(obj(
                        "id", slug.getText().toString().trim(),
                        "title", title.getText().toString().trim(),
                        "short_name", shortName.getText().toString().trim(),
                        "kind", kind.getText().toString().trim().isEmpty()
                                ? "stickers" : kind.getText().toString().trim(),
                        "cover_url", cover.getText().toString().trim(),
                        "is_active", false, "is_scam", false)),
                "حفظ كمسودة", false,
                () -> rpc("admin_upsert_sticker_pack", obj(
                        "p_slug", slug.getText().toString().trim().toLowerCase(),
                        "p_title", title.getText().toString().trim(),
                        "p_short_name", shortName.getText().toString().trim(),
                        "p_kind", kind.getText().toString().trim().isEmpty()
                                ? "stickers" : kind.getText().toString().trim(),
                        "p_description", desc.getText().toString().trim(),
                        "p_cover_url", cover.getText().toString().trim().isEmpty()
                                ? JSONObject.NULL : cover.getText().toString().trim(),
                        "p_official", true, "p_active", false, "p_scam", false),
                        (rows, error) -> ui(() -> {
                            toast(error == null ? "تم حفظ الحزمة كمسودة"
                                    : friendlyError(error));
                            if (error == null) showStickers();
                        })));
        });
        shadow();
    }

    private void addStickerItem(JSONObject pack, String url) {
        String path = url.substring(url.indexOf("/content/") + "/content/".length());
        boolean animated = url.endsWith(".tgs") || url.endsWith(".json");
        boolean video = url.endsWith(".webm");
        ui(() -> confirmSummary("إضافة ملصق",
                new String[]{"الحزمة", "الملف", "النوع"},
                new String[]{pack.optString("title", ""), path,
                        video ? "فيديو" : animated ? "متحرك" : "ثابت"},
                "إضافة الملصق", false,
                () -> rpcDone("admin_upsert_sticker_item", obj(
                        "p_pack", pack.optString("id"),
                        "p_document_id", path, "p_emoji", "🙂",
                        "p_bucket", "content", "p_path", path,
                        "p_mime", video ? "video/webm"
                                : animated ? "application/x-tgsticker" : "image/webp",
                        "p_width", 512, "p_height", 512, "p_size", 0,
                        "p_animated", animated, "p_video", video, "p_sort", 0))));
    }

    private void previewStickerPack(JSONObject pack) {
        screen("معاينة: " + pack.optString("title"), true);
        addTo(root, stickerPackPreview(pack));
        shadow();
        header("الملصقات");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        select("sticker_items", "select=id,pack_id,document_id,emoji,path,mime_type&pack_id=eq." + pack.optString("id")
                        + "&order=sort_order,created_at&limit=200",
                (rows, error) -> ui(() -> {
                    box.removeAllViews();
                    if (rows == null || rows.length() == 0) {
                        TextInfoPrivacyCell empty = new TextInfoPrivacyCell(this);
                        empty.setText("لا توجد ملصقات بعد.");
                        addTo(box, empty);
                        return;
                    }
                    LinearLayout saved = root;
                    root = box;
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject item = rows.optJSONObject(i);
                        if (item == null) continue;
                        final JSONObject sticker = item;
                        String url = BASE + "/storage/v1/object/public/content/"
                                + sticker.optString("path");
                        thumbRow(url, sticker.optString("id"),
                                sticker.optString("emoji") + "  "
                                        + sticker.optString("path"),
                                sticker.optString("mime_type"),
                                i < rows.length() - 1,
                                v -> confirmSummary("حذف الملصق",
                                        new String[]{"الحزمة", "الملصق"},
                                        new String[]{pack.optString("title", ""),
                                                sticker.optString("path")},
                                        "حذف الملصق", true,
                                        () -> rpcDone("admin_delete_sticker_item",
                                                obj("p_item", sticker.optString("id")))));
                    }
                    root = saved;
                }));
    }

    private void showMinVersion() {
        screen("الحد الأدنى للإصدار", true);
        info("أقل إصدار مسموح به. من دونه يظهر التحديث في الشاشة الأصلية. اكتب الرقم المعروض في الإعدادات لا الخام: لنسخة 13.4.9 اكتب 7424 (وليس 74249) واسم الإصدار 13.4.9. للمالك فقط.");
        EditTextBoldCursor code = field("رقم الإصدار المعروض (مثال: 7424)", false);
        code.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor name = field("اسم الإصدار (مثال: 13.4.9)", false);
        EditTextBoldCursor url = field("رابط التحديث https://", false);
        EditTextBoldCursor message = field("رسالة التحديث للمستخدم", false);
        row("حفظ مع تحديث إجباري", null, true, v -> confirmMinVersion(code, name, url, message, true));
        row("حفظ بدون إجبار", null, false, v -> confirmMinVersion(code, name, url, message, false));
        shadow();
        select("app_config", "select=key,value&key=in.(min_app_version,min_version_name,update_url,force_update,force_update_message)",
                (rows, error) -> ui(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject c = rows.optJSONObject(i);
                        if (c == null) continue;
                        String k = c.optString("key");
                        String val = c.optString("value");
                        if ("min_app_version".equals(k)) code.setText(val);
                        else if ("min_version_name".equals(k)) name.setText(val);
                        else if ("update_url".equals(k)) url.setText(val);
                        else if ("force_update_message".equals(k)) message.setText(val);
                        row("min_app_version".equals(k) ? "رقم الإصدار الحالي"
                                : "min_version_name".equals(k) ? "اسم الإصدار الحالي"
                                : "update_url".equals(k) ? "رابط التحديث الحالي"
                                : "force_update_message".equals(k) ? "رسالة التحديث الحالية"
                                : "التحديث الإجباري",
                                "force_update".equals(k)
                                        ? ("true".equals(val) ? "مفعّل" : "متوقف") : val,
                                true, null);
                    }
                    shadow();
                }));
    }

    private void confirmMinVersion(EditTextBoldCursor code, EditTextBoldCursor name,
                                   EditTextBoldCursor url, EditTextBoldCursor message,
                                   boolean force) {
        confirmSummary("الحد الأدنى للإصدار",
                new String[]{"رقم الإصدار", "اسم الإصدار", "رابط التحديث",
                        "رسالة التحديث", "إجباري"},
                new String[]{code.getText().toString().trim(),
                        name.getText().toString().trim(),
                        url.getText().toString().trim(),
                        message.getText().toString().trim(),
                        force ? "نعم — يمنع الدخول قبل التحديث" : "لا"},
                force ? "حفظ مع تحديث إجباري" : "حفظ بدون إجبار", force,
                () -> saveMinVersion(code, name, url, message, force));
    }

    private void saveMinVersion(EditTextBoldCursor code, EditTextBoldCursor name,
                                EditTextBoldCursor url, EditTextBoldCursor message,
                                boolean force) {
        try {
            int codeValue = Integer.parseInt(code.getText().toString().trim());
            if (codeValue <= 0) { toast("رقم الإصدار يجب أن يكون أكبر من صفر"); return; }
            if (!url.getText().toString().trim().startsWith("https://")) {
                toast("التحديث يحتاج رابط APK يبدأ بـ https://"); return;
            }
            rpcDone("admin_set_min_version_v2", obj(
                    "p_code", codeValue,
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
        select(table, query, (rows, error) -> ui(() -> {
            screen(title, true);
            if (rows == null || rows.length() == 0)
                info(error != null ? "تعذّر التحميل" : "لا توجد عناصر");
            else for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.optJSONObject(i);
                if (r != null) {
                    final JSONObject item = r;
                    detailRow(line.apply(r), "", i < rows.length() - 1,
                            v -> onTap.accept(item));
                }
            }
            shadow();
        }));
    }

    // ---------- users: original search + peer rows + before/after previews ----------
    private LinearLayout usersListBox;
    private int usersRequestSeq;

    private void showUsers() {
        screen("المستخدمون", true);
        addSearch("ابحث بالاسم أو اليوزرنيم", q -> loadUsers(q));
        header("المستخدمون — كما يظهرون في التطبيق");
        usersListBox = new LinearLayout(this);
        usersListBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(usersListBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        loadUsers("");
    }

    private void loadUsers(String q) {
        String encoded = q.replaceAll("[,()*%]", "");
        try {
            encoded = java.net.URLEncoder.encode(encoded, "UTF-8")
                    .replace("+", "%20");
        } catch (Exception ignored) {}
        String query = "select=id,username,display_name,first_name,last_name,"
                + "avatar_url,is_verified,is_official,is_support,is_premium,premium_until,"
                + "role,is_banned,is_scam,is_fake,created_at"
                + "&order=created_at.desc&limit=100"
                + (q.isEmpty() ? "" : "&or=(display_name.ilike.*" + encoded
                + "*,username.ilike.*" + encoded + "*)");
        final int seq = ++usersRequestSeq;
        final String boundAccount = adminAccountId;
        final LinearLayout box = usersListBox;
        if (box != null) {
            box.removeAllViews();
            TextInfoPrivacyCell loading = new TextInfoPrivacyCell(this);
            loading.setText("جارٍ تحميل المستخدمين…");
            addTo(box, loading);
        }
        // Silent session renewal before the list request; a transient
        // refresh failure keeps the session and the request deadline/
        // retry below still answers with a visible error + retry.
        if (refreshToken != null && (token == null
                || FlashSessionStore.jwtSecondsLeft(token) <= 60)) {
            final String stale = token;
            pool.execute(() -> refreshSession(stale));
        }
        select("profiles", query, (rows, error) -> ui(() -> {
            if (usersListBox == null || usersListBox != box
                    || seq != usersRequestSeq) return;
            if (boundAccount != null && adminAccountId != null
                    && !boundAccount.equals(adminAccountId)) return;
            usersListBox.removeAllViews();
            if (error != null) {
                TextInfoPrivacyCell failed = new TextInfoPrivacyCell(this);
                failed.setText("تعذّر تحميل المستخدمين. تحقق من الاتصال"
                        + " ثم حاول مرة أخرى.");
                addTo(usersListBox, failed);
                TextSettingsCell retry = new TextSettingsCell(this);
                retry.setBackgroundColor(Theme.getColor(
                        Theme.key_windowBackgroundWhite));
                retry.setText("إعادة المحاولة", false);
                retry.setOnClickListener(v -> loadUsers(q));
                retry.setBackground(Theme.getSelectorDrawable(false));
                addTo(usersListBox, retry);
                return;
            }
            if (rows == null || rows.length() == 0) {
                TextInfoPrivacyCell empty = new TextInfoPrivacyCell(this);
                empty.setText("لا توجد نتائج");
                addTo(usersListBox, empty);
                return;
            }
            for (int i = 0; i < rows.length(); i++) {
                JSONObject u = rows.optJSONObject(i);
                if (u == null) continue;
                final JSONObject user = u;
                addPeerRow(usersListBox, tlUser(user, false),
                        user.optString("display_name", ""), userStatus(user),
                        i < rows.length() - 1, v -> userDetail(user));
            }
        }));
    }

    /** User page: profile preview exactly like the app + every action with
     *  a live before/after preview before it runs. */
    private void userDetail(JSONObject u) {
        screen(u.optString("display_name", ""), true);
        addTo(root, userPreview(u));
        shadow();
        header("كما يظهر في البحث والمحادثات");
        userRow(u, false, null);
        shadow();
        header("التوثيق والبريميوم");
        row(u.optBoolean("is_verified") ? "إلغاء الشارة الزرقاء" : "الشارة الزرقاء (توثيق الحساب)", null, true,
                v -> confirmUserFlag(u, "is_verified", !u.optBoolean("is_verified"),
                        u.optBoolean("is_verified") ? "إلغاء الشارة الزرقاء" : "الشارة الزرقاء"));
        officialToggleRow(u.optBoolean("is_official"), true,
                v -> confirmUserFlag(u, "is_official", !u.optBoolean("is_official"),
                        "توثيق رسمي من ممثلي التطبيق"));
        row(u.optBoolean("is_support") ? "إلغاء شارة Support" : "شارة Support (الدعم)", null, true,
                v -> confirmUserFlag(u, "is_support", !u.optBoolean("is_support"),
                        u.optBoolean("is_support") ? "إلغاء شارة Support" : "شارة Support"));
        info("شارة Support الأصلية: تظهر كلمة support تحت الاسم في البروفايل والشات والبحث وقائمة الشاتات. مستقلة عن الشارة الزرقاء والتوثيق الرسمي والبريميوم، وتصل للمستخدمين realtime.");
        row("تعيينه حساب الدعم (زر Ask a volunteer)", null, true,
                v -> {
                    String name = u.optString("username", "");
                    if (name.isEmpty() || "null".equals(name)) {
                        toast("الحساب بدون يوزرنيم؛ عيّن له يوزرنيم أولًا");
                        return;
                    }
                    confirmPreview("حساب الدعم", userPreview(u),
                            userPreview(cloneWith(u, "is_support", true)),
                            "تعيينه حساب الدعم", false,
                            () -> rpcDone("admin_set_support_account",
                                    obj("p_username", name)));
                });
        info("زر Ask a volunteer في شاشة Ask a Question سيفتح شات هذا الحساب مباشرة عند كل المستخدمين realtime.");
        row("منح بريميوم 30 يومًا", null, true, v -> confirmPreview(
                "منح بريميوم", userPreview(u),
                userPreview(cloneWith(u, "is_premium", true)),
                "منح بريميوم 30 يومًا", false,
                () -> rpcDone("admin_grant_premium",
                        obj("p_user", u.optString("id"), "p_days", 30))));
        row("بريميوم بمدة مخصصة (أيام)", null, true, v -> customAmount(
                "مدة البريميوم بالأيام", days -> {
                    if (days < 1 || days > 3650) {
                        toast("مدة البريميوم من يوم إلى 3650 يومًا"); return;
                    }
                    confirmPreview(
                        "منح بريميوم", userPreview(u),
                        userPreview(cloneWith(u, "is_premium", days > 0)),
                        "منح بريميوم " + days + " يومًا", false,
                        () -> rpcDone("admin_grant_premium",
                                obj("p_user", u.optString("id"), "p_days", (int) days)));
                }));
        row("إلغاء بريميوم", null, false, v -> confirmPreview(
                "إلغاء بريميوم", userPreview(u),
                userPreview(cloneWith(u, "is_premium", false)),
                "إلغاء بريميوم", true,
                () -> rpcDone("admin_grant_premium",
                        obj("p_user", u.optString("id"), "p_days", 0))));
        shadow();
        header("النجوم والهدايا");
        row("منح 500 نجمة", null, true, v -> confirmSummary("منح نجوم",
                new String[]{"المستخدم", "المبلغ"},
                new String[]{u.optString("display_name", "") + " @" + u.optString("username", "-"), "+500 نجمة"},
                "منح 500 نجمة", false,
                () -> rpcDone("admin_grant_stars",
                        obj("p_user", u.optString("id"), "p_amount", 500))));
        row("نجوم بمبلغ مخصص (+/-)", null, false, v -> customAmount(
                "مبلغ النجوم (سالب للخصم)", amount -> {
                    if (amount == 0) { toast("أدخل مبلغ نجوم غير صفري"); return; }
                    confirmSummary("تعديل النجوم",
                        new String[]{"المستخدم", "المبلغ"},
                        new String[]{u.optString("display_name", ""), (amount >= 0 ? "+" : "") + amount + " نجمة"},
                        "تنفيذ", amount < 0,
                        () -> rpcDone("admin_adjust_stars", obj("p_user_id", u.optString("id"),
                                "p_delta", amount, "p_note", "admin",
                                "p_idempotency_key", "admin-" + java.util.UUID.randomUUID())));
                }));
        row("تقييم النجوم والمستوى", null, false,
                v -> showUserRating(u));
        shadow();
        header("المحفظة الداخلية");
        info("رصيد داخلي على سيرفرنا فقط، ليس TON ولا بلوكتشين. المنح والخصم والتجميد تُسجَّل في التدقيق.");
        row("منح رصيد محفظة (وحدات كاملة)", null, true, v -> customAmount(
                "وحدات المحفظة", amount -> {
                    if (amount <= 0) { toast("أدخل مبلغًا موجبًا للمنح"); return; }
                    confirmSummary("منح رصيد محفظة",
                        new String[]{"المستخدم", "المبلغ"},
                        new String[]{u.optString("display_name", ""), "+" + amount + " GRAM"},
                        "تنفيذ", false,
                        () -> rpcDone("admin_wallet_adjust", obj("p_user", u.optString("id"),
                                "p_amount", amount * 1000000000L, "p_note", "admin grant",
                                "p_idempotency_key", "admin-wallet-" + java.util.UUID.randomUUID())));
                }));
        row("خصم رصيد محفظة (وحدات كاملة)", null, true, v -> customAmount(
                "وحدات المحفظة", amount -> {
                    if (amount <= 0) { toast("أدخل مبلغًا موجبًا للخصم"); return; }
                    confirmSummary("خصم رصيد محفظة",
                        new String[]{"المستخدم", "المبلغ"},
                        new String[]{u.optString("display_name", ""), "-" + amount + " GRAM"},
                        "تنفيذ", true,
                        () -> rpcDone("admin_wallet_adjust", obj("p_user", u.optString("id"),
                                "p_amount", -amount * 1000000000L, "p_note", "admin deduct",
                                "p_idempotency_key", "admin-wallet-" + java.util.UUID.randomUUID())));
                }));
        row("تجميد المحفظة", null, true, v -> rpcDone("admin_wallet_freeze",
                obj("p_user", u.optString("id"), "p_frozen", true, "p_reason", "admin")));
        row("فك تجميد المحفظة", null, false, v -> rpcDone("admin_wallet_freeze",
                obj("p_user", u.optString("id"), "p_frozen", false, "p_reason", JSONObject.NULL)));
        row("إزالة الصورة العامة المخالفة", null, false, v -> confirmSummary(
                "إزالة الصورة العامة",
                new String[]{"المستخدم"},
                new String[]{u.optString("display_name", "")},
                "تنفيذ", true,
                () -> rpcDone("admin_public_photo",
                        obj("p_remove_user", u.optString("id")))));
        row("إزالة فيديو البروفايل المخالف", null, false, v -> confirmSummary(
                "إزالة فيديو البروفايل",
                new String[]{"المستخدم"},
                new String[]{u.optString("display_name", "")},
                "تنفيذ", true,
                () -> rpcDone("admin_profile_video",
                        obj("p_remove_user", u.optString("id")))));
        shadow();
        header("التحذيرات والحظر");
        row(u.optBoolean("is_scam") ? "إزالة تحذير SCAM" : "وضع تحذير SCAM", null, true,
                v -> confirmUserFlag(u, "is_scam", !u.optBoolean("is_scam"),
                        u.optBoolean("is_scam") ? "إزالة SCAM" : "وضع SCAM"));
        row(u.optBoolean("is_fake") ? "إزالة تحذير FAKE" : "وضع تحذير FAKE", null, true,
                v -> confirmUserFlag(u, "is_fake", !u.optBoolean("is_fake"),
                        u.optBoolean("is_fake") ? "إزالة FAKE" : "وضع FAKE"));
        TextSettingsCell ban = row(u.optBoolean("is_banned") ? "فك الحظر" : "حظر الحساب",
                null, false, v -> confirmUserFlag(u, "is_banned", !u.optBoolean("is_banned"),
                        u.optBoolean("is_banned") ? "فك الحظر" : "حظر الحساب"));
        if (!u.optBoolean("is_banned"))
            ban.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        shadow();
        header("التجميد");
        if ("owner".equals(u.optString("role"))) {
            info("حساب المالك محمي: لا يمكن تجميده ولا تجميد اقتصاده.");
        } else {
            row("تجميد الحساب (للقراءة فقط)", null, true,
                    v -> freezeForm("account", u.optString("id"),
                            u.optString("display_name", "")));
            row("حالة تجميد الحساب والعدّاد", null, true,
                    v -> freezeStatus("account", u.optString("id"),
                            u.optString("display_name", "")));
            row("تجميد الاقتصاد (نجوم وهدايا وسوق)", null, true,
                    v -> freezeForm("economy", u.optString("id"),
                            u.optString("display_name", "")));
            row("حالة تجميد الاقتصاد والعدّاد", null, false,
                    v -> freezeStatus("economy", u.optString("id"),
                            u.optString("display_name", "")));
        }
        shadow();
        header("الصلاحيات والتقييد");
        row("admin".equals(u.optString("role"))
                        ? "إلغاء صلاحية المسؤول" : "تعيين مسؤول (المالك فقط)", null, true,
                v -> confirmPreview("صلاحية المسؤول", userPreview(u),
                        userPreview(cloneWith(u, "role",
                                "admin".equals(u.optString("role")) ? "user" : "admin")),
                        "admin".equals(u.optString("role"))
                                ? "إلغاء صلاحية المسؤول" : "تعيين مسؤول", false,
                        () -> rpcDone("admin_set_role", obj("p_user", u.optString("id"),
                                "p_role", "admin".equals(u.optString("role"))
                                        ? "user" : "admin"))));
        if ("admin".equals(u.optString("role")))
            row("صلاحيات التجميد لهذا المسؤول (المالك فقط)", null, true,
                    v -> freezePermissionForm(u));
        row("تقييد مؤقت (منع إرسال/إنشاء)", null, true, v -> restrictUser(u));
        row("رفع التقييد", null, true, v -> confirmSummary("رفع التقييد",
                new String[]{"المستخدم", "الإجراء"},
                new String[]{u.optString("display_name", ""), "رفع كل القيود المؤقتة"},
                "رفع التقييد", false,
                () -> rpcDone("admin_restrict_user", obj("p_user", u.optString("id"),
                        "p_hours", 0, "p_reason", JSONObject.NULL,
                        "p_can_send", true, "p_can_create", true))));
        row("فرض تسجيل الخروج من كل الأجهزة", null, false,
                v -> confirmPreview("فرض تسجيل الخروج", userPreview(u), null,
                        "فرض تسجيل الخروج", true,
                        () -> rpcDone("admin_force_logout",
                                obj("p_user", u.optString("id")))));
        shadow();
        TextSettingsCell del = row("حذف الحساب نهائيًا (المالك فقط)", null, false,
                v -> confirmDeleteAccount(u));
        del.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        shadow();
    }

    /** Original switch cell for the representative-verification toggle:
     *  label is exactly «توثيق رسمي من ممثلي التطبيق», separate from the
     *  blue badge / Premium / SCAM / FAKE / Admin-access rows. Tapping
     *  opens the live before/after profile preview before anything runs. */
    private void officialToggleRow(boolean official, boolean divider,
                                   View.OnClickListener click) {
        TextCheckCell cell = new TextCheckCell(this);
        cell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        cell.setTextAndCheck("توثيق رسمي من ممثلي التطبيق", official, divider);
        cell.setOnClickListener(click);
        cell.setBackground(Theme.getSelectorDrawable(false));
        root.addView(cell, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        info("علامة ⚡ قبل الاسم + سطر «This account is verified as "
                + "official by the representatives of Flash Team.» في "
                + "الملف الشخصي. مستقلة عن الشارة الزرقاء والبريميوم.");
    }

    private void confirmUserFlag(JSONObject u, String field, boolean value, String label) {
        boolean danger = value && ("is_banned".equals(field)
                || "is_scam".equals(field) || "is_fake".equals(field));
        confirmPreview(label, userPreview(u),
                userPreview(cloneWith(u, field, value)), label, danger,
                () -> flag("admin_set_user_flag", u.optString("id"), field, value));
    }

    private void flag(String fn, String id, String field, boolean value) {
        String key = fn.contains("chat") ? "p_chat" : fn.contains("bot") ? "p_bot" : "p_user";
        rpcDone(fn, obj(key, id, "p_field", field, "p_value", value));
    }

    private void rpcDone(String fn, JSONObject args) {
        rpc(fn, args, (rows, error) -> toast(error == null
                ? "تم التنفيذ على السيرفر" : friendlyError(error)));
    }

    // ---------- reports: filter + pagination + auto-refresh + detail ----------
    // Reports are written by the main app (FlashReports) into public.reports;
    // RLS lets owner/appointed admins read them. The list auto-refreshes
    // every 5s while open (generation guard stops it on navigation), so a
    // new report appears without leaving the screen. Detail shows ONLY the
    // reported context snapshot (v39 context / embedded reported message),
    // never the reporter's or target's private chats.
    private String reportsFilter = "open";
    private int reportsOffset = 0;
    private int reportsGen = 0;

    private String reportCategoryLabel(String c) {
        switch (c == null ? "" : c) {
            case "spam": return "رسائل مزعجة";
            case "scam": return "احتيال";
            case "fake": return "حساب وهمي";
            case "impersonation": return "انتحال شخصية";
            case "violence": return "عنف";
            case "child_safety": return "سلامة الأطفال";
            case "pornography": return "محتوى إباحي";
            case "illegal_drugs": return "مخدرات";
            case "personal_details": return "بيانات شخصية";
            case "copyright": return "حقوق نشر";
            case "geo_irrelevant": return "موقع غير ذي صلة";
            default: return "أخرى";
        }
    }

    private String reportTypeLabel(String t) {
        switch (t == null ? "" : t) {
            case "user": return "مستخدم";
            case "chat": return "مجموعة/قناة";
            case "message": return "رسالة";
            case "bot": return "بوت";
            case "story": return "قصة";
            case "sticker": return "ملصقات/إيموجي";
            case "reaction": return "تفاعل";
            case "photo": return "صورة شخصية";
            case "gift": return "هدية";
            case "username": return "يوزرنيم";
            default: return t == null ? "" : t;
        }
    }

    private String reportStatusLabel(String st) {
        switch (st == null ? "" : st) {
            case "open": return "مفتوح";
            case "reviewing": return "قيد المراجعة";
            case "actioned": return "تم الإجراء";
            case "dismissed": return "مرفوض";
            default: return st == null ? "" : st;
        }
    }

    private String reportTime(String iso) {
        if (iso == null || iso.isEmpty() || "null".equals(iso)) return "—";
        String t = iso.replace('T', ' ');
        return t.length() > 16 ? t.substring(0, 16) : t;
    }

    private String peerLabel(JSONObject o, String nameKey) {
        if (o == null) return "—";
        String name = o.optString(nameKey, "");
        String username = o.optString("username", "");
        if (name.isEmpty() || "null".equals(name)) name = "بدون اسم";
        return username.isEmpty() || "null".equals(username)
                ? name : name + " (@" + username + ")";
    }

    private void showReports() {
        screen("البلاغات", true);
        final int gen = reportsGen;
        header("تصفية حسب الحالة");
        String[][] filters = {
                {"open", "المفتوحة"}, {"reviewing", "قيد المراجعة"},
                {"actioned", "تم الإجراء"}, {"dismissed", "المرفوضة"},
                {"", "الكل"}};
        for (int i = 0; i < filters.length; i++) {
            final String f = filters[i][0];
            row(filters[i][1],
                    f.equals(reportsFilter) ? "✓" : null,
                    i < filters.length - 1,
                    v -> { reportsFilter = f; reportsOffset = 0; showReports(); });
        }
        shadow();
        header("البلاغات — تُحدَّث تلقائيًا");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        TextInfoPrivacyCell loading = new TextInfoPrivacyCell(this);
        loading.setText("جارٍ التحميل…");
        addTo(box, loading);
        shadow();
        loadReports(box, gen, false);
        scheduleReportsRefresh(box, gen);
    }

    private void scheduleReportsRefresh(LinearLayout box, int gen) {
        new android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed(() -> {
                    if (gen != reportsGen || reportsOffset != 0) return;
                    loadReports(box, gen, true);
                    scheduleReportsRefresh(box, gen);
                }, 5000);
    }

    private void loadReports(LinearLayout box, int gen, boolean silent) {
        String query = "select=id,reporter_id,target_type,target_user_id,"
                + "target_chat_id,target_message_id,target_ref,category,"
                + "details,status,resolution,assigned_admin_id,created_at,"
                + "updated_at,resolved_at,"
                + "reporter:profiles!reports_reporter_id_fkey"
                + "(id,display_name,username),"
                + "target_user:profiles!reports_target_user_id_fkey"
                + "(id,display_name,username,is_verified,is_official,is_support,"
                + "is_premium,is_scam,is_fake,is_banned),"
                + "target_chat:chats!reports_target_chat_id_fkey"
                + "(id,title,type,username,is_verified,is_scam,is_fake,"
                + "is_closed),"
                + "target_message:messages!reports_target_message_id_fkey"
                + "(id,text,kind,created_at,sender_id)"
                + (reportsFilter.isEmpty() ? ""
                        : "&status=eq." + reportsFilter)
                + "&order=created_at.desc&limit=50&offset=" + reportsOffset;
        select("reports", query, (rows, error) -> ui(() -> {
            if (gen != reportsGen) return;
            if (error != null) {
                if (silent) return;
                box.removeAllViews();
                TextInfoPrivacyCell err = new TextInfoPrivacyCell(this);
                err.setText("تعذّر تحميل البلاغات: " + friendlyError(error));
                addTo(box, err);
                TextSettingsCell retry = new TextSettingsCell(this);
                retry.setBackgroundColor(
                        Theme.getColor(Theme.key_windowBackgroundWhite));
                retry.setText("إعادة المحاولة", false);
                retry.setOnClickListener(v -> loadReports(box, gen, false));
                retry.setBackground(Theme.getSelectorDrawable(false));
                addTo(box, retry);
                return;
            }
            if (reportsOffset == 0) box.removeAllViews();
            if (rows == null || rows.length() == 0) {
                if (reportsOffset == 0) {
                    TextInfoPrivacyCell empty = new TextInfoPrivacyCell(this);
                    empty.setText("لا توجد بلاغات في هذه الحالة");
                    addTo(box, empty);
                }
                return;
            }
            for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.optJSONObject(i);
                if (r == null) continue;
                final JSONObject report = r;
                String target = reportTargetLabel(report);
                TextDetailSettingsCell cell = new TextDetailSettingsCell(this);
                cell.setBackgroundColor(
                        Theme.getColor(Theme.key_windowBackgroundWhite));
                cell.setTextAndValue(
                        reportCategoryLabel(report.optString("category"))
                                + " — "
                                + reportTypeLabel(report.optString("target_type"))
                                + ": " + target,
                        reportStatusLabel(report.optString("status"))
                                + " • " + reportTime(report.optString("created_at"))
                                + " • المُبلِّغ: "
                                + peerLabel(report.optJSONObject("reporter"),
                                        "display_name"),
                        true);
                cell.setOnClickListener(v -> reportDetail(report));
                cell.setBackground(Theme.getSelectorDrawable(false));
                addTo(box, cell);
            }
            if (rows.length() == 50) {
                TextSettingsCell more = new TextSettingsCell(this);
                more.setBackgroundColor(
                        Theme.getColor(Theme.key_windowBackgroundWhite));
                more.setText("تحميل المزيد", false);
                more.setOnClickListener(v -> {
                    reportsOffset += 50;
                    box.removeView(more);
                    loadReports(box, gen, false);
                });
                more.setBackground(Theme.getSelectorDrawable(false));
                addTo(box, more);
            }
        }));
    }

    private String reportTargetLabel(JSONObject r) {
        JSONObject user = r.optJSONObject("target_user");
        if (user != null) return peerLabel(user, "display_name");
        JSONObject chat = r.optJSONObject("target_chat");
        if (chat != null) return peerLabel(chat, "title");
        String ref = r.optString("target_ref", "");
        if (!ref.isEmpty() && !"null".equals(ref)) return ref;
        JSONObject msg = r.optJSONObject("target_message");
        if (msg != null) {
            String text = msg.optString("text", "");
            return text.isEmpty() ? "رسالة" : text;
        }
        return "—";
    }

    private void reportDetail(JSONObject r) {
        screen("بلاغ", true);
        header("تفاصيل البلاغ");
        detailRow("الحالة", reportStatusLabel(r.optString("status")), true, null);
        detailRow("النوع", reportTypeLabel(r.optString("target_type")), true, null);
        detailRow("التصنيف", reportCategoryLabel(r.optString("category")), true, null);
        detailRow("وقت البلاغ", reportTime(r.optString("created_at")), true, null);
        detailRow("المُبلِّغ",
                peerLabel(r.optJSONObject("reporter"), "display_name"), true, null);
        detailRow("المستهدف", reportTargetLabel(r), true, null);
        String details = r.optString("details", "");
        detailRow("تفاصيل المُبلِّغ",
                details.isEmpty() || "null".equals(details) ? "—" : details,
                true, null);
        JSONObject msg = r.optJSONObject("target_message");
        if (msg != null) {
            String text = msg.optString("text", "");
            detailRow("الرسالة المُبلَّغ عنها",
                    text.isEmpty() || "null".equals(text)
                            ? "(" + msg.optString("kind", "وسائط") + ")" : text,
                    true, null);
            detailRow("وقت الرسالة",
                    reportTime(msg.optString("created_at")), true, null);
        }
        String resolution = r.optString("resolution", "");
        if (!resolution.isEmpty() && !"null".equals(resolution)) {
            detailRow("الحل المسجل", resolution, true, null);
        }
        if (!r.isNull("resolved_at")) {
            detailRow("وقت الحل", reportTime(r.optString("resolved_at")),
                    false, null);
        }
        // Reported-context snapshot (v39). Pre-v39 this select errors and
        // is ignored; the embedded reported message above still shows.
        LinearLayout contextBox = new LinearLayout(this);
        contextBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(contextBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        select("reports", "id=eq." + r.optString("id") + "&select=context",
                (rows, error) -> ui(() -> {
                    if (error != null || rows == null || rows.length() == 0) return;
                    JSONObject ctx = rows.optJSONObject(0) == null ? null
                            : rows.optJSONObject(0).optJSONObject("context");
                    if (ctx == null || ctx.length() == 0) return;
                    String[][] fields = {
                            {"sender_name", "صاحب المحتوى"},
                            {"chat_title", "المحادثة"},
                            {"message_text", "نص الرسالة"},
                            {"story_caption", "نص القصة"},
                            {"target_name", "اسم المستهدف"},
                            {"media_kind", "نوع الوسائط"}};
                    for (String[] f : fields) {
                        String v = ctx.optString(f[0], "");
                        if (!v.isEmpty() && !"null".equals(v)) {
                            detailRowInto(contextBox, f[1], v, true);
                        }
                    }
                }));
        shadow();
        header("سجل الإجراءات");
        LinearLayout historyBox = new LinearLayout(this);
        historyBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(historyBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        TextInfoPrivacyCell histLoading = new TextInfoPrivacyCell(this);
        histLoading.setText("جارٍ التحميل…");
        addTo(historyBox, histLoading);
        select("admin_audit_log",
                "target_type=eq.report&target_id=eq." + r.optString("id")
                        + "&select=action,details,created_at,actor_id"
                        + "&order=created_at.desc&limit=20",
                (rows, error) -> ui(() -> {
                    historyBox.removeAllViews();
                    if (error != null || rows == null || rows.length() == 0) {
                        TextInfoPrivacyCell empty = new TextInfoPrivacyCell(this);
                        empty.setText(error != null
                                ? "تعذّر تحميل السجل" : "لا إجراءات بعد");
                        addTo(historyBox, empty);
                        return;
                    }
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject h = rows.optJSONObject(i);
                        if (h == null) continue;
                        JSONObject d = h.optJSONObject("details");
                        String act = d == null ? h.optString("action")
                                : d.optString("action", h.optString("action"));
                        detailRowInto(historyBox, act,
                                reportTime(h.optString("created_at")),
                                i < rows.length() - 1);
                    }
                }));
        shadow();
        header("إجراء مباشر");
        java.util.List<String> labelList = new java.util.ArrayList<>();
        java.util.List<String> actionList = new java.util.ArrayList<>();
        labelList.add("قيد المراجعة"); actionList.add("reviewing");
        labelList.add("حل البلاغ"); actionList.add("resolve");
        labelList.add("رفض البلاغ"); actionList.add("dismiss");
        if (!r.isNull("target_user_id")) {
            labelList.add("تحذير المستخدم"); actionList.add("warn_user");
            labelList.add("تقييد المستخدم 7 أيام"); actionList.add("restrict_user");
            labelList.add("حظر المستخدم المُبلَّغ عنه"); actionList.add("ban_user");
            labelList.add("SCAM على المستخدم"); actionList.add("scam_user");
            labelList.add("FAKE على المستخدم"); actionList.add("fake_user");
            labelList.add("توثيق المستخدم"); actionList.add("verify_user");
            labelList.add("توثيق رسمي من ممثلي التطبيق"); actionList.add("official_user");
            labelList.add("منح بريميوم 30 يومًا"); actionList.add("premium_user");
            labelList.add("منح 100 نجمة"); actionList.add("stars_user");
        }
        if (!r.isNull("target_chat_id")) {
            labelList.add("إغلاق المجموعة/القناة"); actionList.add("close_chat");
            labelList.add("SCAM على المجموعة/القناة"); actionList.add("scam_chat");
            labelList.add("FAKE على المجموعة/القناة"); actionList.add("fake_chat");
            labelList.add("توثيق المجموعة/القناة"); actionList.add("verify_chat");
        }
        String ref = r.optString("target_ref", "");
        boolean botTarget = "bot".equals(r.optString("target_type"))
                || (!ref.isEmpty() && !"null".equals(ref)
                        && !ref.contains(":") && r.isNull("target_user_id")
                        && r.isNull("target_chat_id"));
        if (botTarget) {
            labelList.add("تعليق البوت 30 يومًا"); actionList.add("suspend_bot");
            labelList.add("SCAM على البوت"); actionList.add("scam_bot");
            labelList.add("FAKE على البوت"); actionList.add("fake_bot");
            labelList.add("توثيق البوت"); actionList.add("verify_bot");
        }
        if (!r.isNull("target_message_id")) {
            labelList.add("حذف الرسالة المُبلَّغ عنها"); actionList.add("delete_message");
        }
        if ("story".equals(r.optString("target_type"))) {
            labelList.add("حذف القصة المُبلَّغ عنها"); actionList.add("delete_story");
        }
        if ("sticker".equals(r.optString("target_type"))) {
            labelList.add("إيقاف حزمة الملصقات"); actionList.add("deactivate_sticker");
        }
        String[] labels = labelList.toArray(new String[0]);
        String[] actions = actionList.toArray(new String[0]);
        for (int i = 0; i < labels.length; i++) {
            final int w = i;
            boolean danger = actions[w].startsWith("ban")
                    || actions[w].startsWith("close")
                    || actions[w].startsWith("delete")
                    || actions[w].startsWith("suspend")
                    || actions[w].startsWith("scam")
                    || actions[w].startsWith("fake")
                    || actions[w].startsWith("restrict")
                    || actions[w].startsWith("deactivate");
            TextSettingsCell cell = row(labels[i], null, i < labels.length - 1,
                    v -> confirmSummary(labels[w],
                            new String[]{"البلاغ", "المستهدف", "الإجراء"},
                            new String[]{reportCategoryLabel(
                                            r.optString("category")) + " — "
                                            + reportTypeLabel(
                                                    r.optString("target_type")),
                                    reportTargetLabel(r), labels[w]},
                            labels[w], danger,
                            () -> rpc("admin_report_action",
                                    obj("p_report", r.optString("id"),
                                            "p_action", actions[w],
                                            "p_note", labels[w]),
                                    (rows, error) -> ui(() -> {
                                        if (error == null) {
                                            toast("تم التنفيذ على السيرفر");
                                            reportsOffset = 0;
                                            showReports();
                                        } else {
                                            toast(friendlyError(error));
                                        }
                                    }))));
            if (danger) cell.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        }
        if (!r.isNull("target_user_id")) {
            row("منح هدية للمستخدم (من شاشة الهدايا)", null, false,
                    v -> showGifts());
        }
        shadow();
    }

    private void showChats() {
        screen("المجموعات والقنوات", true);
        header("المجموعات والقنوات — كما تظهر في التطبيق");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        select("chats", "select=id,type,title,username,description,avatar_url,is_public,is_verified,is_official,is_scam,is_fake,is_closed&type=in.(group,channel,megagroup,forum)&order=created_at.desc&limit=50",
                (rows, error) -> ui(() -> {
                    box.removeAllViews();
                    if (rows == null || rows.length() == 0) {
                        TextInfoPrivacyCell empty = new TextInfoPrivacyCell(this);
                        empty.setText(error != null ? "تعذّر التحميل" : "لا توجد مجموعات أو قنوات");
                        addTo(box, empty);
                        return;
                    }
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject c = rows.optJSONObject(i);
                        if (c == null) continue;
                        final JSONObject chat = c;
                        String status = ("channel".equals(chat.optString("type"))
                                ? "قناة" : "مجموعة")
                                + (chat.optString("username", "").isEmpty()
                                        ? "" : " • @" + chat.optString("username"))
                                + (chat.optBoolean("is_official")
                                        ? " • توثيق رسمي من ممثلي التطبيق" : "")
                                + (chat.optBoolean("is_scam") ? " • SCAM" : "")
                                + (chat.optBoolean("is_fake") ? " • FAKE" : "")
                                + (chat.optBoolean("is_closed") ? " • مغلقة" : "");
                        addPeerRow(box, tlChat(chat), chat.optString("title", ""),
                                status, i < rows.length() - 1, v -> chatDetail(chat));
                    }
                }));
    }

    private void chatDetail(JSONObject c) {
        screen(c.optString("title", ""), true);
        addTo(root, chatPreview(c));
        shadow();
        header("كما تظهر في البحث والمحادثات");
        addPeerRow(root, tlChat(c), c.optString("title", ""),
                "channel".equals(c.optString("type")) ? "قناة" : "مجموعة", false, null);
        shadow();
        String[] fields = {"is_verified", "is_scam", "is_fake", "is_closed"};
        String[] labels = {
                c.optBoolean("is_verified") ? "إلغاء الشارة الزرقاء" : "الشارة الزرقاء (توثيق)",
                c.optBoolean("is_scam") ? "إزالة تحذير SCAM" : "وضع تحذير SCAM",
                c.optBoolean("is_fake") ? "إزالة تحذير FAKE" : "وضع تحذير FAKE",
                c.optBoolean("is_closed") ? "فتح" : "إغلاق"};
        header("إجراءات");
        for (int i = 0; i < fields.length; i++) {
            final int w = i;
            boolean value = !c.optBoolean(fields[w]);
            boolean danger = value && w > 0;
            TextSettingsCell cell = row(labels[i], null, true,
                    v -> confirmPreview(labels[w], chatPreview(c),
                            chatPreview(cloneWith(c, fields[w], value)),
                            labels[w], danger,
                            () -> flag("admin_set_chat_flag", c.optString("id"),
                                    fields[w], value)));
            if (danger) cell.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        }
        officialToggleRow(c.optBoolean("is_official"), false,
                v -> confirmPreview("توثيق رسمي من ممثلي التطبيق",
                        chatPreview(c),
                        chatPreview(cloneWith(c, "is_official",
                                !c.optBoolean("is_official"))),
                        "توثيق رسمي من ممثلي التطبيق", false,
                        () -> flag("admin_set_chat_flag", c.optString("id"),
                                "is_official", !c.optBoolean("is_official"))));
        shadow();
        header("Boost والمستوى");
        final LinearLayout boostBox = new LinearLayout(this);
        boostBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(boostBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        rpc("flash_boost_status", obj("p_chat", c.optString("id")),
                (rows, error) -> ui(() -> {
                    JSONObject st = firstRow(rows);
                    if (st == null) {
                        detailRowInto(boostBox, "Boost", "تعذّر التحميل", false);
                        return;
                    }
                    detailRowInto(boostBox, "عدد Boosts",
                            String.valueOf(st.optLong("boosts")), true);
                    detailRowInto(boostBox, "المستوى",
                            String.valueOf(st.optLong("level")), true);
                    detailRowInto(boostBox, "للمستوى التالي",
                            String.valueOf(st.optLong("next_level_boosts")), false);
                }));
        row("منح Boost واحد", null, true, v -> confirmSummary("منح Boost",
                new String[]{"القناة/المجموعة", "المقدار"},
                new String[]{c.optString("title", ""), "+1 Boost"},
                "تنفيذ", false,
                () -> rpcDone("admin_boost_grant", obj(
                        "p_chat", c.optString("id"),
                        "p_multiplier", 1, "p_source", "admin"))));
        row("إزالة أحدث Boost إداري", null, false, v -> select("chat_boosts",
                "select=id,created_at&chat_id=eq." + c.optString("id")
                        + "&source=eq.admin&order=created_at.desc&limit=1",
                (rows, error) -> ui(() -> {
                    JSONObject b = firstRow(rows);
                    if (b == null) { toast("لا يوجد Boost إداري لإزالته"); return; }
                    confirmSummary("إزالة Boost",
                        new String[]{"القناة/المجموعة"},
                        new String[]{c.optString("title", "")},
                        "تنفيذ", true,
                        () -> rpcDone("admin_boost_remove",
                                obj("p_boost", b.optString("id"))));
                })));
        shadow();
        header("التجميد");
        row("channel".equals(c.optString("type"))
                        ? "تجميد القناة" : "تجميد المجموعة", null, true,
                v -> freezeForm("chat", c.optString("id"),
                        c.optString("title", "")));
        row("حالة التجميد والعدّاد", null, false,
                v -> freezeStatus("chat", c.optString("id"),
                        c.optString("title", "")));
        shadow();
    }

    // Communities moderation (v45): same original components as
    // groups/channels; data/actions via admin_communities /
    // admin_community_action (audit-logged server-side).
    private void showCommunities() {
        screen("المجتمعات", true);
        header("المجتمعات — كما تظهر في التطبيق");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        rpc("admin_communities", obj(), (rows, error) -> ui(() -> {
            box.removeAllViews();
            if (rows == null || rows.length() == 0) {
                TextInfoPrivacyCell empty = new TextInfoPrivacyCell(this);
                empty.setText(error != null
                        ? "تعذّر التحميل — تأكد من تطبيق تحديث الخادم"
                        : "لا توجد مجتمعات بعد");
                addTo(box, empty);
                return;
            }
            for (int i = 0; i < rows.length(); i++) {
                JSONObject c = rows.optJSONObject(i);
                if (c == null) continue;
                final JSONObject community = c;
                try { community.put("type", "community"); }
                catch (Exception ignored) {}
                String status = "مجتمع • "
                        + community.optInt("peers_count") + " محادثة مرتبطة • "
                        + community.optInt("members_count") + " عضو"
                        + (community.optInt("requests_pending") > 0
                                ? " • " + community.optInt("requests_pending")
                                        + " طلب معلّق" : "")
                        + (community.optInt("open_reports") > 0
                                ? " • " + community.optInt("open_reports")
                                        + " بلاغ مفتوح" : "")
                        + (community.optBoolean("is_scam") ? " • SCAM" : "")
                        + (community.optBoolean("is_fake") ? " • FAKE" : "")
                        + (community.optBoolean("is_closed")
                                ? " • مغلق" : "");
                addPeerRow(box, tlChat(community),
                        community.optString("title", ""), status,
                        i < rows.length() - 1,
                        v -> communityDetail(community));
            }
        }));
    }

    private void communityDetail(JSONObject c) {
        screen(c.optString("title", ""), true);
        addTo(root, chatPreview(c));
        shadow();
        header("بيانات المجتمع");
        detailRow("المالك", c.optString("owner_name", ""), true, null);
        detailRow("المحادثات المرتبطة",
                String.valueOf(c.optInt("peers_count")), true, null);
        detailRow("الأعضاء", String.valueOf(c.optInt("members_count")),
                true, null);
        detailRow("المشرفون", String.valueOf(c.optInt("admins_count")),
                true, null);
        detailRow("المحظورون", String.valueOf(c.optInt("banned_count")),
                true, null);
        detailRow("طلبات الربط المعلّقة",
                String.valueOf(c.optInt("requests_pending")), true, null);
        detailRow("البلاغات المفتوحة",
                String.valueOf(c.optInt("open_reports")), false, null);
        shadow();
        header("إجراءات");
        String[] fields = {"is_verified", "is_official", "is_scam",
                "is_fake", "is_closed"};
        String[] labels = {
                c.optBoolean("is_verified")
                        ? "إلغاء الشارة الزرقاء" : "الشارة الزرقاء (توثيق)",
                c.optBoolean("is_official")
                        ? "إلغاء التوثيق الرسمي" : "التوثيق الرسمي",
                c.optBoolean("is_scam")
                        ? "إزالة تحذير SCAM" : "وضع تحذير SCAM",
                c.optBoolean("is_fake")
                        ? "إزالة تحذير FAKE" : "وضع تحذير FAKE",
                c.optBoolean("is_closed") ? "فتح المجتمع" : "إغلاق المجتمع"};
        for (int i = 0; i < fields.length; i++) {
            final int w = i;
            boolean value = !c.optBoolean(fields[w]);
            boolean danger = value && w >= 2;
            TextSettingsCell cell = row(labels[i], null, true,
                    v -> confirmPreview(labels[w], chatPreview(c),
                            chatPreview(cloneWith(c, fields[w], value)),
                            labels[w], danger,
                            () -> rpcDone("admin_community_action",
                                    obj("p_community", c.optString("id"),
                                            "p_action", fields[w],
                                            "p_value", value))));
            if (danger) {
                cell.setTextColor(
                        Theme.getColor(Theme.key_text_RedRegular));
            }
        }
        row("تجميد المجتمع", null, true,
                v -> freezeForm("chat", c.optString("id"),
                        c.optString("title", "")));
        row("حالة تجميد المجتمع والعدّاد", null, true,
                v -> freezeStatus("chat", c.optString("id"),
                        c.optString("title", "")));
        TextSettingsCell unlink = row("فك ربط جميع المحادثات", null, true,
                v -> confirmSummary("فك ربط جميع المحادثات",
                        new String[]{"المجتمع", "المحادثات المرتبطة"},
                        new String[]{c.optString("title", ""),
                                String.valueOf(c.optInt("peers_count"))},
                        "فك الربط", true,
                        () -> rpcDone("admin_community_action",
                                obj("p_community", c.optString("id"),
                                        "p_action", "unlink_all",
                                        "p_value", true))));
        unlink.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        TextSettingsCell delete = row("حذف المجتمع", null, false,
                v -> confirmSummary("حذف المجتمع",
                        new String[]{"المجتمع", "المالك"},
                        new String[]{c.optString("title", ""),
                                c.optString("owner_name", "")},
                        "حذف", true,
                        () -> rpcDone("admin_community_action",
                                obj("p_community", c.optString("id"),
                                        "p_action", "delete",
                                        "p_value", true))));
        delete.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        shadow();
    }

    private void showBots() {
        screen("البوتات", true);
        header("البوتات — كما تظهر في التطبيق");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        select("bots", "select=id,username,display_name,description,photo_url,is_active,is_verified,is_official,is_scam,is_fake,suspended_until&order=created_at.desc&limit=50",
                (rows, error) -> ui(() -> {
                    box.removeAllViews();
                    if (rows == null || rows.length() == 0) {
                        TextInfoPrivacyCell empty = new TextInfoPrivacyCell(this);
                        empty.setText(error != null ? "تعذّر التحميل" : "لا توجد بوتات");
                        addTo(box, empty);
                        return;
                    }
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject b = rows.optJSONObject(i);
                        if (b == null) continue;
                        final JSONObject bot = b;
                        String status = "بوت • @" + bot.optString("username")
                                + (bot.optBoolean("is_official")
                                        ? " • توثيق رسمي من ممثلي التطبيق" : "")
                                + (bot.optBoolean("is_scam") ? " • SCAM" : "")
                                + (bot.optBoolean("is_fake") ? " • FAKE" : "")
                                + (bot.optBoolean("is_active") ? "" : " • متوقف");
                        addPeerRow(box, tlUser(bot, true),
                                bot.optString("display_name", ""), status,
                                i < rows.length() - 1, v -> botDetail(bot));
                    }
                }));
    }

    private void botDetail(JSONObject b) {
        screen(b.optString("display_name", ""), true);
        addTo(root, botPreview(b));
        shadow();
        header("كما يظهر في البحث والمحادثات");
        addPeerRow(root, tlUser(b, true), b.optString("display_name", ""),
                "بوت • @" + b.optString("username"), false, null);
        shadow();
        header("إجراءات");
        String[] fields = {"is_verified", "is_scam", "is_fake", "is_active"};
        String[] labels = {
                b.optBoolean("is_verified") ? "إلغاء الشارة الزرقاء" : "الشارة الزرقاء (توثيق البوت)",
                b.optBoolean("is_scam") ? "إزالة تحذير SCAM" : "وضع تحذير SCAM",
                b.optBoolean("is_fake") ? "إزالة تحذير FAKE" : "وضع تحذير FAKE",
                b.optBoolean("is_active") ? "إيقاف البوت" : "تفعيل البوت"};
        for (int i = 0; i < fields.length; i++) {
            final int w = i;
            boolean value = !b.optBoolean(fields[w]);
            boolean danger = (w == 1 || w == 2) && value || w == 3 && !value;
            TextSettingsCell cell = row(labels[i], null, true,
                    v -> confirmPreview(labels[w], botPreview(b),
                            botPreview(cloneWith(b, fields[w], value)),
                            labels[w], danger,
                            () -> flag("admin_set_bot_flag", b.optString("id"),
                                    fields[w], value)));
            if (danger) cell.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        }
        officialToggleRow(b.optBoolean("is_official"), true,
                v -> confirmPreview("توثيق رسمي من ممثلي التطبيق",
                        botPreview(b),
                        botPreview(cloneWith(b, "is_official",
                                !b.optBoolean("is_official"))),
                        "توثيق رسمي من ممثلي التطبيق", false,
                        () -> flag("admin_set_bot_flag", b.optString("id"),
                                "is_official", !b.optBoolean("is_official"))));
        row("تعليق مؤقت 24 ساعة", null, true, v -> confirmPreview(
                "تعليق البوت", botPreview(b),
                botPreview(cloneWith(b, "is_active", false)),
                "تعليق 24 ساعة", true,
                () -> rpcDone("admin_suspend_bot", obj("p_bot", b.optString("id"),
                        "p_hours", 24, "p_reason", "admin"))));
        row("رفع التعليق المؤقت", null, true, v -> confirmPreview(
                "رفع التعليق", botPreview(b),
                botPreview(cloneWith(b, "is_active", true)),
                "رفع التعليق", false,
                () -> rpcDone("admin_suspend_bot", obj("p_bot", b.optString("id"),
                        "p_hours", 0, "p_reason", JSONObject.NULL))));
        row("تجميد البوت", null, true,
                v -> freezeForm("bot", b.optString("id"),
                        b.optString("display_name", "")));
        row("حالة تجميد البوت والعدّاد", null, true,
                v -> freezeStatus("bot", b.optString("id"),
                        b.optString("display_name", "")));
        TextSettingsCell revoke = row("إلغاء توكن البوت فورًا", null, false,
                v -> confirmPreview("إلغاء التوكن", botPreview(b), null,
                        "إلغاء التوكن فورًا", true,
                        () -> rpcDone("admin_revoke_bot_token",
                                obj("p_bot", b.optString("id")))));
        revoke.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        shadow();
    }

    // ---------- gifts: thumbnail rows + live preview like the app catalog ----------
    private String giftImage(JSONObject g) {
        // Detail/create preview: the animated artwork itself (RLottie).
        String url = g.optString("animation_url", "");
        if (url.isEmpty() || "null".equals(url)) url = g.optString("preview_url", "");
        if (url.isEmpty() || "null".equals(url)) url = g.optString("media_url", "");
        return "null".equals(url) ? "" : url;
    }

    private String giftThumb(JSONObject g) {
        // List rows: static preview image.
        String url = g.optString("preview_url", "");
        if (url.isEmpty() || "null".equals(url)) url = g.optString("media_url", "");
        if (url.isEmpty() || "null".equals(url)) url = g.optString("animation_url", "");
        return "null".equals(url) ? "" : url;
    }

    private LinearLayout giftPreview(JSONObject g) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        box.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        box.setPadding(0, AndroidUtilities.dp(16), 0, AndroidUtilities.dp(16));
        String url = giftImage(g);
        LinearLayout mediaWrap = new LinearLayout(this);
        mediaWrap.setGravity(Gravity.CENTER_HORIZONTAL);
        if (url.endsWith(".tgs") || url.endsWith(".json")) {
            // Animated gift artwork, same RLottie component as the app.
            // Gift-artwork fix (2026-12-22): paint the catalog PNG
            // immediately (never a blank preview while the .tgs
            // downloads), validate the download, retry once, and
            // keep the PNG if the animation cannot load.
            android.widget.FrameLayout frame =
                    new android.widget.FrameLayout(this);
            BackupImageView still = new BackupImageView(this);
            String stillUrl = giftThumb(g);
            if (stillUrl.startsWith("http")
                    && !stillUrl.endsWith(".tgs")) {
                AvatarDrawable fallback = new AvatarDrawable();
                fallback.setInfo(peerId(g.optString("id",
                        g.optString("slug"))),
                        g.optString("name", "هدية"), null);
                still.setImage(stillUrl, "140_140", fallback);
            }
            frame.addView(still, LayoutHelper.createFrame(140, 140));
            RLottieImageView anim = new RLottieImageView(this);
            anim.setAutoRepeat(true);
            frame.addView(anim, LayoutHelper.createFrame(140, 140));
            mediaWrap.addView(frame,
                    LayoutHelper.createLinear(140, 140));
            pool.execute(() -> {
                java.io.File file = new java.io.File(getCacheDir(),
                        "gift-" + Math.abs(url.hashCode()) + ".tgs");
                for (int attempt = 0; attempt < 2; attempt++) {
                    try {
                        if (!file.exists() || file.length() == 0) {
                            HttpURLConnection conn = (HttpURLConnection)
                                    new URL(url).openConnection();
                            conn.setConnectTimeout(6000);
                            conn.setRequestProperty("Connection", "keep-alive");
                            // No Accept-Encoding: artwork bytes are
                            // written to file verbatim.
                            conn.setReadTimeout(30000);
                            java.io.File tmp = new java.io.File(
                                    getCacheDir(), file.getName() + ".tmp");
                            try (InputStream in = conn.getInputStream();
                                 java.io.FileOutputStream out =
                                         new java.io.FileOutputStream(tmp)) {
                                byte[] buf = new byte[8192];
                                int n;
                                while ((n = in.read(buf)) > 0) {
                                    out.write(buf, 0, n);
                                }
                            }
                            // A truncated download must not poison
                            // the cache forever: only publish a
                            // complete gzip (.tgs) / JSON payload.
                            byte[] head = new byte[2];
                            try (java.io.FileInputStream in =
                                         new java.io.FileInputStream(tmp)) {
                                if (in.read(head) != 2) {
                                    throw new java.io.IOException("short");
                                }
                            }
                            boolean gzip = (head[0] & 0xFF) == 0x1F
                                    && (head[1] & 0xFF) == 0x8B;
                            if (!gzip && head[0] != '{') {
                                tmp.delete();
                                throw new java.io.IOException("bad gift art");
                            }
                            if (!tmp.renameTo(file)) {
                                tmp.delete();
                                throw new java.io.IOException("cache");
                            }
                        }
                        ui(() -> {
                            try {
                                anim.setAnimation(
                                        new org.telegram.ui.Components.RLottieDrawable(
                                                file, null,
                                                AndroidUtilities.dp(140),
                                                AndroidUtilities.dp(140),
                                                null, true, null, 0, false));
                                anim.playAnimation();
                                still.setVisibility(View.GONE);
                            } catch (Exception ignored) {
                                // PNG preview stays visible.
                            }
                        });
                        return;
                    } catch (Exception e) {
                        if (file.exists() && file.length() == 0) {
                            file.delete();
                        }
                    }
                }
            });
        } else {
            BackupImageView image = new BackupImageView(this);
            image.setRoundRadius(AndroidUtilities.dp(16));
            AvatarDrawable fallback = new AvatarDrawable();
            fallback.setInfo(peerId(g.optString("id", g.optString("slug"))),
                    g.optString("name", "هدية"), null);
            if (url.startsWith("asset://")) {
                try (java.io.InputStream in = getAssets().open(
                        url.substring("asset://".length()))) {
                    image.setImageDrawable(new android.graphics.drawable
                            .BitmapDrawable(getResources(),
                                    android.graphics.BitmapFactory
                                            .decodeStream(in)));
                } catch (Exception e) {
                    image.setImageDrawable(fallback);
                }
            } else if (url.startsWith("http")) {
                image.setImage(url, "140_140", fallback);
            } else image.setImageDrawable(fallback);
            mediaWrap.addView(image, LayoutHelper.createLinear(140, 140));
        }
        box.addView(mediaWrap, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        SimpleTextView name = new SimpleTextView(this);
        name.setTextSize(18);
        name.setTypeface(AndroidUtilities.bold());
        name.setGravity(Gravity.CENTER);
        name.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        name.setText(g.optString("name", ""));
        box.addView(name, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL, 16, 10, 16, 0));
        SimpleTextView price = new SimpleTextView(this);
        price.setTextSize(15);
        price.setGravity(Gravity.CENTER);
        price.setTextColor(Theme.getColor(Theme.key_chats_verifiedBackground));
        price.setText(g.optLong("stars_price") + " نجمة");
        price.setLeftDrawable(premiumStar());
        box.addView(price, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL, 16, 4, 16, 0));
        TextView meta = new TextView(this);
        meta.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        meta.setGravity(Gravity.CENTER);
        meta.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText6));
        String desc = g.optString("description", "");
        meta.setText("الندرة: " + g.optString("rarity", "common")
                + (g.isNull("supply_total") ? " • غير محدودة"
                        : " • الكمية: " + g.optLong("supply_total"))
                + (g.optBoolean("is_active") ? " • منشورة للبيع" : " • مسودة")
                + (g.isNull("convert_stars") ? ""
                        : "\nالتحويل إلى نجوم: " + g.optLong("convert_stars"))
                + (g.isNull("upgrade_stars") ? ""
                        : " • ترقية لقابلة للجمع: " + g.optLong("upgrade_stars"))
                + (desc.isEmpty() || "null".equals(desc) ? "" : "\n" + desc));
        box.addView(meta, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL, 16, 4, 16, 0));
        return box;
    }

    private void showGifts() {
        screen("الهدايا", true);
        iconRow("إنشاء هدية جديدة", R.drawable.msg_gift_premium, true,
                v -> createGift(null));
        iconRow("الهدايا المصنوعة Craft والوصفات",
                R.drawable.msg_gift_premium, false, v -> showCraft());
        shadow();
        header("الكتالوج الحالي — كما يظهر للمستخدمين");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        select("gifts_catalog", "select=id,slug,name,description,stars_price,supply_total,supply_minted,rarity,media_url,animation_url,animation_type,preview_url,convert_stars,upgrade_stars,is_active,is_craft_only,craft_chance_permille&order=stars_price.asc&limit=100",
                (rows, error) -> ui(() -> {
                    box.removeAllViews();
                    if (rows == null || rows.length() == 0) {
                        TextInfoPrivacyCell empty = new TextInfoPrivacyCell(this);
                        empty.setText(error != null ? "تعذّر التحميل" : "لا توجد هدايا بعد");
                        addTo(box, empty);
                        return;
                    }
                    LinearLayout saved = root;
                    root = box;
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject g = rows.optJSONObject(i);
                        if (g == null) continue;
                        final JSONObject gift = g;
                        String stock = gift.isNull("supply_total")
                                ? " • غير محدودة"
                                : " • متبقي " + Math.max(0,
                                        gift.optLong("supply_total")
                                        - gift.optLong("supply_minted"))
                                        + " من "
                                        + gift.optLong("supply_total");
                        thumbRow(giftThumb(gift), gift.optString("id"),
                                gift.optString("name", ""),
                                gift.optLong("stars_price") + " نجمة • "
                                        + gift.optString("rarity", "common")
                                        + stock
                                        + (gift.optBoolean("is_active")
                                                ? " • منشورة" : " • مسودة") + (gift.optBoolean("is_craft_only") ? " • Crafted فقط (لا تُباع)" : "") + (gift.optInt("craft_chance_permille") > 0 ? " • Craft +" + (gift.optInt("craft_chance_permille") / 10.0) + "%/نسخة" : ""),
                                i < rows.length() - 1, v -> giftDetail(gift));
                    }
                    root = saved;
                }));
    }

    private void giftDetail(JSONObject gift) {
        screen(gift.optString("name", ""), true);
        header("معاينة كما تظهر في كتالوج الهدايا");
        addTo(root, giftPreview(gift));
        shadow();
        header("المخزون والإيرادات");
        LinearLayout statsBox = new LinearLayout(this);
        statsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(statsBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        detailRowInto(statsBox, "المخزون",
                gift.isNull("supply_total") ? "غير محدود"
                        : "متبقي " + Math.max(0,
                                gift.optLong("supply_total")
                                - gift.optLong("supply_minted"))
                                + " • مصكوك "
                                + gift.optLong("supply_minted")
                                + " من " + gift.optLong("supply_total"),
                true);
        rpc("admin_gift_stats", obj("p_gift", gift.optString("id")),
                (rows, error) -> ui(() -> {
                    JSONObject st = rows != null && rows.length() > 0
                            ? rows.optJSONObject(0) : null;
                    if (st == null) return;
                    detailRowInto(statsBox, "مملوكة الآن",
                            st.optLong("owned_now") + " • قابلة للجمع "
                                    + st.optLong("collectibles")
                                    + " • معروضة لإعادة البيع "
                                    + st.optLong("listed_for_resale"),
                            true);
                    detailRowInto(statsBox, "إيرادات النجوم",
                            st.optLong("revenue_stars") + " نجمة"
                                    + " • حجم إعادة البيع "
                                    + st.optLong("resale_volume_stars")
                                    + " نجمة", true);
                    JSONArray audit = st.optJSONArray("recent_audit");
                    if (audit != null) {
                        for (int i = 0; i < audit.length(); i++) {
                            JSONObject a = audit.optJSONObject(i);
                            if (a == null) continue;
                            detailRowInto(statsBox,
                                    "تدقيق: " + a.optString("action", ""),
                                    a.optString("created_at", ""),
                                    i < audit.length() - 1);
                        }
                    }
                }));
        shadow();
        header("إجراءات");
        boolean active = gift.optBoolean("is_active");
        row(active ? "إلغاء النشر" : "نشر الهدية للبيع", null, true,
                v -> confirmPreview(active ? "إلغاء النشر" : "نشر الهدية",
                        giftPreview(gift),
                        giftPreview(cloneWith(gift, "is_active", !active)),
                        active ? "إلغاء النشر" : "نشر للبيع", active,
                        () -> rpcDone("admin_publish_gift",
                                obj("p_gift", gift.optString("id"),
                                        "p_publish", !active))));
        row("تعديل الهدية (السعر/الكمية/الأنيميشن)", null, true,
                v -> createGift(gift));
        row("اختبار: منح نسخة تجريبية لمستخدم", null, true,
                v -> pickUserForGift(gift, true));
        row("منح هدية لمستخدم", null, false, v -> pickUserForGift(gift, false));
        shadow();
    }

    // ---------- crafted gifts / craft recipes (admin control) ----------
    // User flow stays in the original gift sheet (Craft button on a
    // unique gift). Here the owner controls recipes/models/chances,
    // grants crafted copies and audits every attempt.
    private void showCraft() {
        screen("الهدايا المصنوعة Craft", true);
        header("كيف يعمل النظام للمستخدم");
        info("المستخدم يرقّي هدية عادية إلى قابلة للجمع برقم تسلسلي، ثم من شاشة الهدية الأصلية يضغط Craft ويختار حتى 4 نسخ فريدة من نفس المجموعة. كل نسخة تضيف نسبة نجاح الوصفة، والمجموع هو احتمال النجاح. عند الفشل تُستهلك النسخ المختارة كما تنص الشاشة الأصلية، وعند النجاح تُصك هدية Crafted برقم تسلسلي وموديل وخلفية ونمط وندرة وقيمة، وتظهر حول صورة البروفايل وفي تبويب الهدايا، ويمكن تثبيتها وإخفاؤها ونقلها وبيعها مثل أي هدية فريدة.");
        shadow();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        rpc("admin_craft_stats", obj(), (rows, error) -> ui(() -> {
            JSONObject st = rows != null && rows.length() > 0
                    ? rows.optJSONObject(0) : null;
            LinearLayout saved = root;
            root = box;
            if (st == null) {
                info(error == null ? "لا توجد بيانات Craft بعد"
                        : friendlyError(error));
                root = saved;
                return;
            }
            header("إحصائيات");
            row("محاولات Craft", st.optLong("attempts_total")
                    + " • ناجحة " + st.optLong("attempts_success"), true, null);
            row("هدايا Crafted مملوكة الآن",
                    String.valueOf(st.optLong("crafted_owned")), false, null);
            shadow();
            header("الوصفات — اضغط للتعديل");
            JSONArray recipes = st.optJSONArray("recipes");
            if (recipes != null) {
                for (int i = 0; i < recipes.length(); i++) {
                    JSONObject r = recipes.optJSONObject(i);
                    if (r == null) continue;
                    final JSONObject recipe = r;
                    int chance = r.optInt("chance_permille_per_input");
                    row(r.optString("source_name") + " ← "
                                    + r.optString("result_name"),
                            (r.optBoolean("is_active") ? "مفعّلة" : "موقوفة")
                                    + " • كل نسخة +" + (chance / 10.0) + "%"
                                    + " • " + r.optInt("min_inputs")
                                    + "-" + r.optInt("max_inputs") + " نسخ"
                                    + " • مصكوك " + r.optLong("result_minted")
                                    + (r.isNull("result_supply") ? ""
                                            : " من " + r.optLong("result_supply")),
                            i < recipes.length() - 1,
                            v -> craftRecipeForm(recipe, st));
                }
            }
            shadow();
            row("وصفة Craft جديدة", null, true, v -> craftRecipeForm(null, st));
            row("منح هدية Crafted لمستخدم", null, false,
                    v -> pickCraftedGift(st));
            shadow();
            header("آخر محاولات Craft (تدقيق)");
            JSONArray attempts = st.optJSONArray("recent_attempts");
            if (attempts != null && attempts.length() > 0) {
                for (int i = 0; i < attempts.length(); i++) {
                    JSONObject a = attempts.optJSONObject(i);
                    if (a == null) continue;
                    row(a.optBoolean("success") ? "نجحت" : "فشلت",
                            "الاحتمال " + (a.optInt("chance_permille") / 10.0)
                                    + "% • " + a.optString("created_at"),
                            i < attempts.length() - 1, null);
                }
            } else {
                info("لا توجد محاولات بعد.");
            }
            shadow();
            root = saved;
        }));
    }

    private void craftRecipeForm(JSONObject recipe, JSONObject stats) {
        screen(recipe == null ? "وصفة Craft جديدة" : "تعديل وصفة Craft", true);
        header("المجموعة المصدر ← الهدية المصنوعة");
        info("اكتب المعرّف الإنجليزي slug للهديتين كما في الكتالوج. مثال جاهز: flash_pony ← flash_stallion. الهدية المصنوعة لا تُباع في المتجر؛ تُصك فقط بالدمج أو بمنحك من هنا.");
        EditTextBoldCursor source = field("slug المصدر (مثال: flash_pony)", false);
        EditTextBoldCursor result = field("slug النتيجة (مثال: flash_stallion)", false);
        EditTextBoldCursor chance = field("نسبة نجاح كل نسخة % (25 = أربع نسخ تضمن 100%)", false);
        chance.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditTextBoldCursor min = field("أقل عدد نسخ (1-4)", false);
        min.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor max = field("أكبر عدد نسخ (1-4)", false);
        max.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor cooldown = field("ساعات الانتظار بعد الترقية قبل Craft (0 = فورًا)", false);
        cooldown.setInputType(InputType.TYPE_CLASS_NUMBER);
        if (recipe != null) {
            source.setText(recipe.optString("source_slug"));
            result.setText(recipe.optString("result_slug"));
            chance.setText(String.valueOf(
                    recipe.optInt("chance_permille_per_input") / 10.0));
            min.setText(String.valueOf(recipe.optInt("min_inputs", 1)));
            max.setText(String.valueOf(recipe.optInt("max_inputs", 4)));
            cooldown.setText(String.valueOf(
                    recipe.optLong("cooldown_seconds") / 3600));
        } else {
            chance.setText("25"); min.setText("1");
            max.setText("4"); cooldown.setText("0");
        }
        shadow();
        row("حفظ وتفعيل الوصفة", null, true,
                v -> saveCraftRecipe(source, result, chance, min, max,
                        cooldown, true));
        row("حفظ وإيقاف الوصفة", null, false,
                v -> saveCraftRecipe(source, result, chance, min, max,
                        cooldown, false));
        shadow();
        if (recipe != null) {
            header("موديلات هذه الوصفة — الندرة والوزن والخلفية");
            JSONArray models = stats == null ? null
                    : stats.optJSONArray("models");
            if (models != null) {
                for (int i = 0; i < models.length(); i++) {
                    JSONObject m = models.optJSONObject(i);
                    if (m == null || !recipe.optString("id")
                            .equals(m.optString("recipe_id"))) continue;
                    final JSONObject model = m;
                    row(m.optString("name"),
                            m.optString("rarity") + " • وزن "
                                    + (m.optInt("weight_permille") / 10.0) + "%"
                                    + (m.optBoolean("is_active")
                                            ? " • مفعّل" : " • موقوف"),
                            true, v -> craftModelForm(recipe, model));
                }
            }
            row("موديل Crafted جديد", null, false,
                    v -> craftModelForm(recipe, null));
            shadow();
        }
        info("إيقاف الوصفة يخفي زر Craft فورًا من كل النسخ المؤهلة، ولا يمس الهدايا المصنوعة الموجودة. تغيير النسبة يحدّث نسبة كل نسخة معروضة للمستخدم.");
    }

    private void saveCraftRecipe(EditTextBoldCursor source,
                                 EditTextBoldCursor result,
                                 EditTextBoldCursor chance,
                                 EditTextBoldCursor min,
                                 EditTextBoldCursor max,
                                 EditTextBoldCursor cooldown,
                                 boolean active) {
        String src = source.getText().toString().trim().toLowerCase();
        String dst = result.getText().toString().trim().toLowerCase();
        if (src.isEmpty() || dst.isEmpty()) {
            toast("اكتب slug المصدر والنتيجة"); return;
        }
        final int permille; final int minV; final int maxV; final long cool;
        try {
            permille = (int) Math.round(Double.parseDouble(
                    chance.getText().toString().trim()) * 10);
            minV = Integer.parseInt(min.getText().toString().trim());
            maxV = Integer.parseInt(max.getText().toString().trim());
            cool = Long.parseLong(cooldown.getText().toString().trim()) * 3600;
        } catch (Exception e) {
            toast("راجع النسبة والأعداد"); return;
        }
        if (permille < 1 || permille > 1000 || minV < 1 || maxV > 4
                || maxV < minV || cool < 0) {
            toast("النسبة 0.1-100% والنسخ 1-4"); return;
        }
        select("gifts_catalog",
                "slug=in.(" + src + "," + dst + ")&select=id,slug",
                (rows, error) -> ui(() -> {
                    String srcId = null, dstId = null;
                    if (rows != null) {
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject g = rows.optJSONObject(i);
                            if (g == null) continue;
                            if (src.equals(g.optString("slug"))) {
                                srcId = g.optString("id");
                            }
                            if (dst.equals(g.optString("slug"))) {
                                dstId = g.optString("id");
                            }
                        }
                    }
                    if (srcId == null || dstId == null) {
                        toast("لم أجد الهديتين في الكتالوج — أنشئهما أولًا من الهدايا");
                        return;
                    }
                    rpc("admin_upsert_craft_recipe", obj(
                            "p_source", srcId, "p_result", dstId,
                            "p_chance_permille", permille,
                            "p_min_inputs", minV, "p_max_inputs", maxV,
                            "p_cooldown_seconds", cool,
                            "p_active", active),
                            (r2, e2) -> ui(() -> {
                                toast(e2 == null
                                        ? (active ? "تم تفعيل وصفة Craft"
                                                : "تم إيقاف وصفة Craft")
                                        : friendlyError(e2));
                                if (e2 == null) showCraft();
                            }));
                }));
    }

    private void craftModelForm(JSONObject recipe, JSONObject model) {
        screen(model == null ? "موديل Crafted جديد" : "تعديل موديل", true);
        header("الموديل الذي قد يحصل عليه المستخدم عند نجاح الدمج");
        info("الوزن نسبة اختيار هذا الموديل من مجموع أوزان الموديلات المفعّلة. الخلفية ألوان ARGB بصيغة #RRGGBB وتظهر حول الهدية وحول صورة البروفايل عند ارتدائها.");
        EditTextBoldCursor name = field("اسم الموديل (مثال: Golden Mane)", false);
        EditTextBoldCursor rarity = field("الندرة: uncommon / rare / epic / legendary", false);
        EditTextBoldCursor weight = field("الوزن % من مجموع الموديلات", false);
        weight.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditTextBoldCursor pattern = field("اسم النمط/الرمز حول الهدية", false);
        EditTextBoldCursor center = field("لون مركز الخلفية #RRGGBB", false);
        EditTextBoldCursor edge = field("لون حافة الخلفية #RRGGBB", false);
        if (model != null) {
            name.setText(model.optString("name"));
            rarity.setText(model.optString("rarity", "rare"));
            weight.setText(String.valueOf(
                    model.optInt("weight_permille") / 10.0));
            pattern.setText(model.optString("pattern_name", ""));
            JSONObject bg = model.optJSONObject("backdrop");
            if (bg != null) {
                center.setText(String.format("#%06X",
                        bg.optInt("center_color") & 0xFFFFFF));
                edge.setText(String.format("#%06X",
                        bg.optInt("edge_color") & 0xFFFFFF));
            }
        } else {
            rarity.setText("rare"); weight.setText("25");
            center.setText("#7C4DFF"); edge.setText("#311B92");
        }
        shadow();
        row("حفظ وتفعيل الموديل", null, true,
                v -> saveCraftModel(recipe, model, name, rarity, weight,
                        pattern, center, edge, true));
        row("حفظ وإيقاف الموديل", null, false,
                v -> saveCraftModel(recipe, model, name, rarity, weight,
                        pattern, center, edge, false));
        shadow();
    }

    private int parseColor(String text, int fallback) {
        try {
            String t = text.trim().replace("#", "");
            return (int) (0xFF000000L | Long.parseLong(t, 16));
        } catch (Exception e) {
            return fallback;
        }
    }

    private void saveCraftModel(JSONObject recipe, JSONObject model,
                                EditTextBoldCursor name,
                                EditTextBoldCursor rarity,
                                EditTextBoldCursor weight,
                                EditTextBoldCursor pattern,
                                EditTextBoldCursor center,
                                EditTextBoldCursor edge, boolean active) {
        String nameV = name.getText().toString().trim();
        String rarityV = rarity.getText().toString().trim().toLowerCase();
        if (nameV.isEmpty()
                || !rarityV.matches("uncommon|rare|epic|legendary")) {
            toast("اكتب الاسم والندرة صحيحة"); return;
        }
        final int weightPermille;
        try {
            weightPermille = (int) Math.round(Double.parseDouble(
                    weight.getText().toString().trim()) * 10);
        } catch (Exception e) {
            toast("راجع الوزن"); return;
        }
        if (weightPermille < 1 || weightPermille > 1000) {
            toast("الوزن 0.1-100"); return;
        }
        JSONObject backdrop = obj(
                "name", nameV,
                "center_color", parseColor(center.getText().toString(),
                        0xFF7C4DFF),
                "edge_color", parseColor(edge.getText().toString(),
                        0xFF311B92),
                "pattern_color", 0xFF000000,
                "text_color", 0xFFFFFFFF);
        JSONObject args = obj(
                "p_recipe", recipe.optString("id"),
                "p_name", nameV, "p_rarity", rarityV,
                "p_weight", weightPermille, "p_backdrop", backdrop,
                "p_pattern_name", pattern.getText().toString().trim(),
                "p_animation_url", JSONObject.NULL,
                "p_preview_url", JSONObject.NULL,
                "p_active", active);
        try {
            args.put("p_model", model == null ? JSONObject.NULL
                    : model.optString("id"));
        } catch (Exception ignored) {}
        rpc("admin_upsert_craft_model", args, (rows, error) -> ui(() -> {
            toast(error == null ? "تم حفظ الموديل" : friendlyError(error));
            if (error == null) showCraft();
        }));
    }

    private void pickCraftedGift(JSONObject stats) {
        screen("منح هدية Crafted", true);
        header("اختر الهدية المصنوعة");
        JSONArray recipes = stats == null ? null
                : stats.optJSONArray("recipes");
        if (recipes == null || recipes.length() == 0) {
            info("لا توجد وصفات بعد — أنشئ وصفة أولًا.");
            return;
        }
        for (int i = 0; i < recipes.length(); i++) {
            JSONObject r = recipes.optJSONObject(i);
            if (r == null) continue;
            final JSONObject recipe = r;
            row(r.optString("result_name"),
                    "مصكوك " + r.optLong("result_minted")
                            + (r.isNull("result_supply") ? ""
                                    : " من " + r.optLong("result_supply")),
                    i < recipes.length() - 1,
                    v -> pickUserForCrafted(recipe));
        }
        shadow();
        info("المنح يصك نسخة Crafted جديدة برقم تسلسلي تالٍ ويخصم من الكمية، ويُسجَّل في التدقيق.");
    }

    private void pickUserForCrafted(JSONObject recipe) {
        final String idempotencyKey = java.util.UUID.randomUUID().toString();
        screen("منح " + recipe.optString("result_name"), true);
        header("اختر المستخدم — سيؤكد قبل التنفيذ");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        select("profiles", "select=id,username,display_name,avatar_url,"
                        + "is_verified,is_official,is_premium,is_scam,"
                        + "is_fake,is_banned,role"
                        + "&order=created_at.desc&limit=50",
                (rows, error) -> ui(() -> {
                    if (rows == null) return;
                    LinearLayout saved = root;
                    root = box;
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject u = rows.optJSONObject(i);
                        if (u == null) continue;
                        final JSONObject user = u;
                        addPeerRow(box, tlUser(user, false),
                                user.optString("display_name", ""),
                                userStatus(user), i < rows.length() - 1,
                                v -> confirmPreview("منح هدية Crafted",
                                        userPreview(user), null,
                                        "منح " + recipe.optString("result_name")
                                                + " إلى "
                                                + user.optString("display_name", ""),
                                        false,
                                        () -> rpcDone("admin_grant_crafted",
                                                obj("p_gift", recipe.optString(
                                                                "result_gift_id"),
                                                        "p_user", user.optString("id"),
                                                        "p_idempotency_key",
                                                        idempotencyKey))));
                    }
                    root = saved;
                }));
    }

    private void createGift(JSONObject existing) {
        screen(existing == null ? "إنشاء هدية" : "تعديل هدية", true);
        header("معاينة حية — كما ستظهر في الكتالوج");
        LinearLayout previewBox = new LinearLayout(this);
        previewBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(previewBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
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
        EditTextBoldCursor convert = field("نجوم التحويل عند إرجاع الهدية (فارغ = بدون)", false);
        convert.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor upgrade = field("نجوم الترقية لقابلة للجمع (فارغ = غير قابلة)", false);
        upgrade.setInputType(InputType.TYPE_CLASS_NUMBER);
        if (existing != null) {
            slug.setText(existing.optString("slug", ""));
            slug.setEnabled(false);
            name.setText(existing.optString("name", ""));
            desc.setText(existing.optString("description", ""));
            price.setText(String.valueOf(existing.optLong("stars_price")));
            if (!existing.isNull("supply_total")) {
                supply.setText(String.valueOf(existing.optLong("supply_total")));
            }
            rarity.setText(existing.optString("rarity", "common"));
            String animUrl = existing.optString("animation_url", "");
            animation.setText("null".equals(animUrl) ? "" : animUrl);
            String animType = existing.optString("animation_type", "");
            animationType.setText("null".equals(animType) ? "" : animType);
            if (!existing.isNull("convert_stars")) {
                convert.setText(String.valueOf(existing.optLong("convert_stars")));
            }
            if (!existing.isNull("upgrade_stars")) {
                upgrade.setText(String.valueOf(existing.optLong("upgrade_stars")));
            }
        }
        Runnable refreshPreview = () -> {
            previewBox.removeAllViews();
            long priceValue = 0;
            try {
                priceValue = Long.parseLong(price.getText().toString().trim());
            } catch (Exception ignored) {}
            JSONObject draft = obj(
                    "id", slug.getText().toString().trim(),
                    "slug", slug.getText().toString().trim(),
                    "name", name.getText().toString().trim().isEmpty()
                            ? "اسم الهدية" : name.getText().toString().trim(),
                    "description", desc.getText().toString().trim(),
                    "stars_price", priceValue,
                    "rarity", rarity.getText().toString().trim().isEmpty()
                            ? "common" : rarity.getText().toString().trim(),
                    "animation_url", animation.getText().toString().trim(),
                    "is_active", false);
            String s = supply.getText().toString().trim();
            try {
                draft.put("supply_total", s.isEmpty() ? JSONObject.NULL
                        : Long.parseLong(s));
            } catch (Exception ignored) {}
            addTo(previewBox, giftPreview(draft));
        };
        android.text.TextWatcher watcher = new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                refreshPreview.run();
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        };
        name.addTextChangedListener(watcher);
        desc.addTextChangedListener(watcher);
        price.addTextChangedListener(watcher);
        supply.addTextChangedListener(watcher);
        rarity.addTextChangedListener(watcher);
        animation.addTextChangedListener(watcher);
        refreshPreview.run();
        row("رفع ملف أنيميشن من الجهاز", null, true,
                v -> uploadContent("gifts", url -> ui(() -> {
                    animation.setText(url);
                    toast("تم الرفع — عاين الهدية في الأعلى ثم احفظ");
                })));
        shadow();
        row("حفظ كمسودة (غير مفعّلة)", null, true,
                v -> saveGift(slug, name, desc, price, supply, rarity, animation, animationType, convert, upgrade, false));
        row("حفظ ونشر للبيع", null, false,
                v -> saveGift(slug, name, desc, price, supply, rarity, animation, animationType, convert, upgrade, true));
        shadow();
        info("جرّب الهدية أولًا بمنحها لنفسك من قائمة الهدايا قبل تفعيل البيع.");
    }

    private void saveGift(EditTextBoldCursor slug, EditTextBoldCursor name,
                          EditTextBoldCursor desc, EditTextBoldCursor price,
                          EditTextBoldCursor supply, EditTextBoldCursor rarity,
                          EditTextBoldCursor animation, EditTextBoldCursor animationType,
                          EditTextBoldCursor convert, EditTextBoldCursor upgrade,
                          boolean active) {
        try {
            String slugValue = slug.getText().toString().trim().toLowerCase();
            if (!slugValue.matches("^[a-z][a-z0-9_]{2,63}$")) {
                toast("المعرّف الإنجليزي يبدأ بحرف صغير وبعده حروف صغيرة أو أرقام أو شرطة سفلية");
                return;
            }
            if (name.getText().toString().trim().isEmpty()) {
                toast("اكتب اسم الهدية أولًا"); return;
            }
            String rarityValue = rarity.getText().toString().trim().isEmpty()
                    ? "common" : rarity.getText().toString().trim().toLowerCase();
            if (!rarityValue.matches("common|rare|epic|legendary")) {
                toast("الندرة: common أو rare أو epic أو legendary"); return;
            }
            String anim = animation.getText().toString().trim();
            if (active && anim.isEmpty()) {
                toast("الهدية تحتاج أنيميشن قبل النشر للبيع"); return;
            }
            String animTypeValue = animationType.getText().toString().trim().toLowerCase();
            if (!anim.isEmpty() && !animTypeValue.isEmpty()
                    && !animTypeValue.matches("tgs|lottie|webm|gif|png")) {
                toast("نوع الأنيميشن: tgs أو lottie أو webm أو gif أو png"); return;
            }
            JSONObject args = obj(
                    "p_slug", slugValue,
                    "p_name", name.getText().toString().trim(),
                    "p_description", desc.getText().toString().trim(),
                    "p_price", Long.parseLong(price.getText().toString().trim()),
"p_rarity", rarityValue,
                    "p_media_url", JSONObject.NULL,
                    "p_animation_url", anim.isEmpty() ? JSONObject.NULL : anim,
                    "p_animation_type", anim.isEmpty() ? JSONObject.NULL
                            : animationType.getText().toString().trim().isEmpty()
                            ? "tgs" : animationType.getText().toString().trim(),
                    "p_preview_url", anim.isEmpty() ? JSONObject.NULL
                            : anim.endsWith(".tgs")
                            ? anim.substring(0, anim.length() - 4) + ".png" : anim,
                    "p_active", active);
            String cv = convert.getText().toString().trim();
            args.put("p_convert_stars", cv.isEmpty() ? JSONObject.NULL
                    : Long.parseLong(cv));
            String up = upgrade.getText().toString().trim();
            args.put("p_upgrade_stars", up.isEmpty() ? JSONObject.NULL
                    : Long.parseLong(up));
            String s = supply.getText().toString().trim();
            args.put("p_supply", s.isEmpty() ? JSONObject.NULL : Integer.parseInt(s));
            if (Long.parseLong(price.getText().toString().trim()) <= 0) {
                toast("سعر الهدية يجب أن يكون أكبر من صفر"); return;
            }
            if (!s.isEmpty() && Integer.parseInt(s) <= 0) {
                toast("الكمية يجب أن تكون أكبر من صفر أو تُترك فارغة"); return;
            }
            if (!cv.isEmpty() && Long.parseLong(cv) < 0) {
                toast("نجوم التحويل لا يمكن أن تكون سالبة"); return;
            }
            if (!up.isEmpty() && Long.parseLong(up) <= 0) {
                toast("نجوم الترقية يجب أن تكون أكبر من صفر أو تُترك فارغة"); return;
            }
            JSONObject draft = obj(
                    "id", slug.getText().toString().trim(),
                    "name", name.getText().toString().trim(),
                    "description", desc.getText().toString().trim(),
                    "stars_price", Long.parseLong(price.getText().toString().trim()),
                    "rarity", rarity.getText().toString().trim().isEmpty()
                            ? "common" : rarity.getText().toString().trim(),
                    "animation_url", anim, "is_active", active);
            confirmPreview(active ? "حفظ ونشر الهدية" : "حفظ الهدية كمسودة",
                    null, giftPreview(draft),
                    active ? "حفظ ونشر للبيع" : "حفظ كمسودة", false,
                    () -> rpc("admin_upsert_gift_v4", args, (rows, error) -> {
                        if (error != null
                                && error.contains("admin_upsert_gift_v4")) {
                            rpc("admin_upsert_gift_v3", args,
                                    (rows2, error2) -> ui(() -> {
                                        toast(error2 == null
                                                ? "تم حفظ الهدية"
                                                : friendlyError(error2));
                                        if (error2 == null) showGifts();
                                    }));
                            return;
                        }
                        ui(() -> {
                            toast(error == null ? "تم حفظ الهدية"
                                    : friendlyError(error));
                            if (error == null) showGifts();
                        });
                    }));
        } catch (Exception e) {
            toast("راجع السعر والكمية");
        }
    }

    private void pickUserForGift(JSONObject gift, boolean test) {
        final String idempotencyKey =
                java.util.UUID.randomUUID().toString();
        screen((test ? "اختبار هدية: " : "منح هدية: ") + gift.optString("name"), true);
        header("معاينة الهدية");
        addTo(root, giftPreview(gift));
        shadow();
        header("اختر المستخدم — سيؤكد قبل التنفيذ");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        select("profiles", "select=id,username,display_name,avatar_url,is_verified,"
                        + "is_official,is_premium,is_scam,is_fake,is_banned,role"
                        + "&order=created_at.desc&limit=50",
                (rows, error) -> ui(() -> {
                    box.removeAllViews();
                    if (rows == null) return;
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject u = rows.optJSONObject(i);
                        if (u == null) continue;
                        final JSONObject user = u;
                        addPeerRow(box, tlUser(user, false),
                                user.optString("display_name", ""), userStatus(user),
                                i < rows.length() - 1,
                                v -> confirmPreview(
                                        test ? "منح نسخة تجريبية" : "منح هدية",
                                        userPreview(user), giftPreview(gift),
                                        (test ? "منح تجريبي إلى " : "منح إلى ")
                                                + user.optString("display_name", ""),
                                        false,
                                        () -> rpcDone(test
                                                        ? "admin_test_gift_v2"
                                                        : "admin_grant_gift_v2",
                                                obj("p_gift", gift.optString("id"),
                                                        "p_user", user.optString("id"),
                                                        "p_idempotency_key",
                                                        idempotencyKey))));
                    }
                }));
    }

    // ---------- usernames / announce / flags / audit ----------
    private LinearLayout usernamePreview(String username, long price, String status) {
        JSONObject draft = obj("id", username, "display_name", "@" + username,
                "username", username, "is_verified", true, "is_premium", true,
                "is_official", false, "is_scam", false, "is_fake", false,
                "role", "user", "avatar_url", "");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        addTo(box, userPreview(draft));
        TextDetailSettingsCell cell = new TextDetailSettingsCell(this);
        cell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        cell.setTextAndValue("السعر بالنجوم", price + " نجمة • " + status, false);
        addTo(box, cell);
        return box;
    }

    private void showUsernames() {
        screen("اليوزرات المميزة", true);
        EditTextBoldCursor username = field("اليوزرنيم (بدون @)", false);
        EditTextBoldCursor price = field("السعر بالنجوم", false);
        price.setInputType(InputType.TYPE_CLASS_NUMBER);
        header("معاينة حية — كما يظهر اليوزرنيم على البروفايل");
        LinearLayout previewBox = new LinearLayout(this);
        previewBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(previewBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        Runnable refresh = () -> {
            previewBox.removeAllViews();
            long value = 0;
            try {
                value = Long.parseLong(price.getText().toString().trim());
            } catch (Exception ignored) {}
            String name = username.getText().toString().trim().toLowerCase();
            addTo(previewBox, usernamePreview(
                    name.isEmpty() ? "username" : name, value, "محجوز للبيع"));
        };
        android.text.TextWatcher watcher = new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                refresh.run();
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        };
        username.addTextChangedListener(watcher);
        price.addTextChangedListener(watcher);
        refresh.run();
        shadow();
        row("حجز / تسعير", null, false, v -> {
            try {
                String name = username.getText().toString().trim().toLowerCase()
                        .replace("@", "");
                if (!checkUsername(name)) return;
                long value = Long.parseLong(price.getText().toString().trim());
                if (value <= 0) { toast("السعر يجب أن يكون أكبر من صفر"); return; }
                confirmPreview("حجز يوزرنيم مميز", null,
                        usernamePreview(name, value, "محجوز للبيع"),
                        "حجز @" + name, false,
                        () -> rpcDone("admin_reserve_username", obj(
                                "p_username", name, "p_kind", "premium",
                                "p_price", value)));
            } catch (Exception e) { toast("راجع السعر"); }
        });
        row("تعديل سعر يوزر موجود", null, false, v -> {
            try {
                String name = username.getText().toString().trim().toLowerCase()
                        .replace("@", "");
                if (!checkUsername(name)) return;
                long value = Long.parseLong(price.getText().toString().trim());
                if (value < 0) { toast("راجع السعر"); return; }
                confirmPreview("تعديل سعر يوزرنيم مميز", null,
                        usernamePreview(name, value,
                                value == 0 ? "سيُحذف السعر" : "سعر جديد"),
                        "تعديل سعر @" + name, false,
                        () -> rpcDone("admin_set_username_price", obj(
                                "p_username", name, "p_price", value,
                                "p_for_sale", null)));
            } catch (Exception e) { toast("راجع السعر"); }
        });
        shadow();
        header("المحجوزة حاليًا");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        select("premium_usernames", "select=username,kind,status,price_stars,created_at,acquired_at,updated_at,owner_id,is_active,is_editable,display_order,profiles!premium_usernames_owner_id_fkey(username,display_name)&order=updated_at.desc&limit=100",
                (rows, error) -> ui(() -> {
                    box.removeAllViews();
                    if (rows == null || rows.length() == 0) {
                        TextInfoPrivacyCell empty = new TextInfoPrivacyCell(this);
                        empty.setText(error != null ? "تعذّر التحميل" : "لا توجد يوزرات محجوزة");
                        addTo(box, empty);
                        return;
                    }
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject u = rows.optJSONObject(i);
                        if (u == null) continue;
                        final JSONObject item = u;
                        TextDetailSettingsCell cell = new TextDetailSettingsCell(this);
                        cell.setBackgroundColor(
                                Theme.getColor(Theme.key_windowBackgroundWhite));
                        JSONObject ownerProfile =
                                item.optJSONObject("profiles");
                        String ownerLabel = ownerProfile == null ? ""
                                : " • @" + ownerProfile.optString("username");
                        String when = item.optString("acquired_at", "");
                        if (when.isEmpty() || "null".equals(when)) {
                            when = item.optString("created_at", "");
                        }
                        if (when.length() > 16) when = when.substring(0, 16);
                        cell.setTextAndValue("@" + item.optString("username"),
                                item.optString("status") + " — "
                                        + item.optLong("price_stars") + " نجمة"
                                        + ownerLabel
                                        + (when.isEmpty() ? ""
                                                : " • " + when),
                                i < rows.length() - 1);
                        boolean owned = "owned".equals(item.optString("status"))
                                && !item.optString("owner_id", "").isEmpty()
                                && !"null".equals(item.optString("owner_id"));
                        boolean forSale = "available".equals(
                                item.optString("status"));
                        cell.setOnClickListener(v -> sheet(
                                "@" + item.optString("username"),
                                owned ? new String[]{
                                        "منح كيوزر إضافي لمستخدم آخر (المالك فقط)",
                                        "سحب اليوزر الإضافي من مالكه (المالك فقط)"}
                                      : new String[]{
                                        "منح كيوزر إضافي لمستخدم (المالك فقط)",
                                        forSale ? "إيقاف البيع (يعود محجوزًا)"
                                                : "جعله متاحًا للشراء بالسعر الحالي"},
                                (d, which) -> {
                                    if (which == 0) {
                                        transferUsername(
                                                item.optString("username"));
                                    } else if (!owned) {
                                        confirmPreview(
                                                forSale ? "إيقاف بيع يوزرنيم"
                                                        : "إتاحة يوزرنيم للشراء",
                                                null,
                                                usernamePreview(
                                                        item.optString("username"),
                                                        item.optLong("price_stars"),
                                                        forSale ? "سيعود محجوزًا"
                                                                : "متاح للشراء"),
                                                (forSale ? "إيقاف بيع @"
                                                        : "إتاحة @")
                                                        + item.optString("username"),
                                                false,
                                                () -> rpcDone(
                                                        "admin_set_username_price",
                                                        obj("p_username",
                                                            item.optString("username"),
                                                            "p_price", null,
                                                            "p_for_sale", !forSale)));
                                    } else {
                                        confirmPreview(
                                                "سحب @" + item.optString("username"),
                                                null,
                                                usernamePreview(
                                                        item.optString("username"),
                                                        0, "سيُسحب ويعود محجوزًا"),
                                                "سحب اليوزر الإضافي", true,
                                                () -> rpcDone(
                                                        "admin_revoke_username",
                                                        obj("p_username",
                                                            item.optString("username"))));
                                    }
                                }));
                        cell.setBackground(Theme.getSelectorDrawable(false));
                        addTo(box, cell);
                    }
                }));
    }

    private LinearLayout announcePreview(String title, String body) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        box.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        JSONObject official = obj("id", "flash-official", "display_name", "Flash",
                "username", "flash", "is_verified", true, "is_official", true,
                "is_premium", false, "is_scam", false, "is_fake", false,
                "role", "owner", "avatar_url", "");
        addPeerRow(box, tlUser(official, false), "Flash",
                "حساب رسمي • @flash", true, null);
        TextDetailSettingsCell cell = new TextDetailSettingsCell(this);
        cell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        cell.setTextAndValue(title.isEmpty() ? "عنوان الإعلان" : title,
                body.isEmpty() ? "نص الإعلان" : body, false);
        addTo(box, cell);
        ChatActionCell banner = new ChatActionCell(this);
        banner.setCustomText("إعلان رسمي من إدارة Flash X");
        box.addView(banner, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 8, 16, 12));
        return box;
    }

    private void showAnnounce() {
        screen("إعلان رسمي", true);
        EditTextBoldCursor title = field("العنوان", false);
        EditTextBoldCursor body = field("نص الإعلان", false);
        body.setMaxLines(6);
        header("معاينة حية — كما يصل الإعلان للمستخدمين");
        LinearLayout previewBox = new LinearLayout(this);
        previewBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(previewBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        Runnable refresh = () -> {
            previewBox.removeAllViews();
            addTo(previewBox, announcePreview(title.getText().toString().trim(),
                    body.getText().toString().trim()));
        };
        android.text.TextWatcher watcher = new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                refresh.run();
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        };
        title.addTextChangedListener(watcher);
        body.addTextChangedListener(watcher);
        refresh.run();
        shadow();
        row("نشر الإعلان", null, false, v -> {
            if (title.getText().toString().trim().isEmpty()
                    || body.getText().toString().trim().isEmpty()) {
                toast("اكتب عنوان الإعلان ونصه أولًا"); return;
            }
            confirmPreview("نشر إعلان رسمي",
                null, announcePreview(title.getText().toString().trim(),
                        body.getText().toString().trim()),
                "نشر الإعلان لكل المستخدمين", false,
                () -> rpcDone("admin_announce",
                        obj("p_title", title.getText().toString().trim(),
                                "p_body", body.getText().toString().trim())));
        });
        shadow();
    }

    // ---------- feature picker: ready-made selectable list ----------
    // No manually typed feature key: the catalog (Arabic title,
    // description, variant scope) lives on the server in
    // feature_flags.title_ar/description_ar/scope_ar, so a feature
    // added server-side appears here by name automatically. Tapping
    // a feature opens its own screen with an on/off switch, a
    // rollout-percent picker and an audience picker; saving calls
    // admin_set_flag (admin-asserted + audited server-side) and the
    // change reaches the matching app variants realtime through the
    // feature_flags publication, no restart and no new APK.
    private String flagTitle(JSONObject f) {
        String title = f.optString("title_ar", "").trim();
        return title.isEmpty() || "null".equals(title)
                ? f.optString("key") : title;
    }

    private String audienceLabel(String audience) {
        if ("beta".equals(audience)) return "المختارون للبيتا فقط";
        if ("premium".equals(audience)) return "المشتركون في بريميوم فقط";
        if ("admins".equals(audience)) return "المالك والمسؤولون فقط";
        return "كل المستخدمين";
    }

    private void showFlags() {
        screen("مفاتيح الميزات والتوزيع", true);
        info("اختر الميزة من القائمة، ثم شغّلها أو أوقفها وحدّد نسبة "
                + "التوزيع والجمهور. لا حاجة لكتابة مفتاح الميزة. "
                + "الحفظ يصل لحظيًا إلى النسخ المذكورة بجانب كل ميزة "
                + "دون إعادة تشغيل التطبيق.");
        header("اختر ميزة");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        select("feature_flags",
                "select=key,title_ar,description_ar,scope_ar,is_enabled,"
                        + "rollout_percent,audience&order=title_ar",
                (rows, error) -> ui(() -> {
                    box.removeAllViews();
                    if (rows == null || rows.length() == 0) {
                        TextInfoPrivacyCell empty =
                                new TextInfoPrivacyCell(this);
                        empty.setText(error != null
                                ? "تعذّر تحميل قائمة الميزات: "
                                        + friendlyError(error)
                                : "لا توجد ميزات في القائمة بعد");
                        addTo(box, empty);
                        return;
                    }
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject f = rows.optJSONObject(i);
                        if (f == null) continue;
                        String scope = f.optString("scope_ar", "").trim();
                        TextDetailSettingsCell cell =
                                new TextDetailSettingsCell(this);
                        cell.setBackgroundColor(Theme.getColor(
                                Theme.key_windowBackgroundWhite));
                        cell.setTextAndValue(flagTitle(f),
                                (f.optBoolean("is_enabled")
                                        ? "مفعّلة" : "متوقفة")
                                        + " — توزيع "
                                        + f.optInt("rollout_percent") + "%"
                                        + " — " + audienceLabel(
                                                f.optString("audience",
                                                        "all"))
                                        + (scope.isEmpty()
                                                || "null".equals(scope)
                                                ? "" : "\n" + scope),
                                i < rows.length() - 1);
                        cell.setBackground(
                                Theme.getSelectorDrawable(false));
                        cell.setOnClickListener(
                                v -> showFlagDetail(f));
                        addTo(box, cell);
                    }
                }));
    }

    private void showFlagDetail(JSONObject f) {
        String key = f.optString("key");
        String title = flagTitle(f);
        String description = f.optString("description_ar", "").trim();
        String scope = f.optString("scope_ar", "").trim();
        final boolean[] enabled = {f.optBoolean("is_enabled")};
        final int[] rollout = {f.optInt("rollout_percent")};
        final String[] audience = {
                f.optString("audience", "all").isEmpty()
                        ? "all" : f.optString("audience", "all")};
        screen(title, true);
        if (!description.isEmpty() && !"null".equals(description)) {
            info(description);
        }
        header("الحالة والتوزيع");
        final TextCheckCell toggle = new TextCheckCell(this);
        toggle.setBackgroundColor(
                Theme.getColor(Theme.key_windowBackgroundWhite));
        toggle.setBackground(Theme.getSelectorDrawable(false));
        root.addView(toggle, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        final TextSettingsCell[] rolloutRow = new TextSettingsCell[1];
        final TextSettingsCell[] audienceRow = new TextSettingsCell[1];
        Runnable[] refresh = new Runnable[1];
        refresh[0] = () -> {
            toggle.setTextAndCheck(enabled[0]
                    ? "الميزة مفعّلة" : "الميزة متوقفة",
                    enabled[0], true);
            if (rolloutRow[0] != null) {
                rolloutRow[0].setTextAndValue("نسبة التوزيع",
                        rollout[0] + "%", true);
            }
            if (audienceRow[0] != null) {
                audienceRow[0].setTextAndValue("الجمهور",
                        audienceLabel(audience[0]), false);
            }
        };
        toggle.setOnClickListener(v -> {
            enabled[0] = !enabled[0];
            refresh[0].run();
        });
        rolloutRow[0] = row("نسبة التوزيع", rollout[0] + "%", true, v -> {
            final int[] percents = {0, 10, 25, 50, 75, 90, 100};
            String[] items = new String[percents.length];
            for (int i = 0; i < percents.length; i++) {
                items[i] = percents[i] + "%"
                        + (percents[i] == rollout[0] ? " — الحالية" : "")
                        + (percents[i] == 0 ? " (لا أحد)" : "")
                        + (percents[i] == 100 ? " (الجميع)" : "");
            }
            sheet("اختر نسبة التوزيع", items, (dialog, which) -> {
                rollout[0] = percents[which];
                refresh[0].run();
            });
        });
        audienceRow[0] = row("الجمهور", audienceLabel(audience[0]),
                false, v -> {
            final String[] values = {"all", "premium", "beta", "admins"};
            String[] items = new String[values.length];
            for (int i = 0; i < values.length; i++) {
                items[i] = audienceLabel(values[i])
                        + (values[i].equals(audience[0])
                                ? " — الحالي" : "");
            }
            sheet("اختر الجمهور", items, (dialog, which) -> {
                audience[0] = values[which];
                refresh[0].run();
            });
        });
        refresh[0].run();
        shadow();
        info("نسبة التوزيع تُحسب لكل مستخدم بثبات: من دخل في النسبة "
                + "يبقى داخلها، ورفع النسبة يضيف مستخدمين جددًا دون "
                + "إخراج من سبق. إيقاف الميزة أو جعل النسبة 0% يوقفها "
                + "عن الجميع. التغيير يصل لحظيًا"
                + (scope.isEmpty() || "null".equals(scope)
                        ? " إلى التطبيق."
                        : " إلى: " + scope + "."));
        row("حفظ وتطبيق لحظيًا", null, true, v ->
                confirmSummary(enabled[0] ? "تفعيل ميزة" : "إيقاف ميزة",
                        new String[]{"الميزة", "الحالة", "نسبة التوزيع",
                                "الجمهور", "النسخ"},
                        new String[]{title,
                                enabled[0] ? "مفعّلة" : "متوقفة",
                                rollout[0] + "%",
                                audienceLabel(audience[0]),
                                scope.isEmpty() || "null".equals(scope)
                                        ? "كل النسخ" : scope},
                        "حفظ", !enabled[0], () ->
                                rpc("admin_set_flag", obj(
                                        "p_key", key,
                                        "p_enabled", enabled[0],
                                        "p_rollout", rollout[0],
                                        "p_audience", audience[0]),
                                        (rows, error) -> ui(() -> {
                                            if (error == null) {
                                                toast("تم الحفظ ووصل "
                                                        + "لحظيًا وسُجِّل "
                                                        + "في التدقيق");
                                                showFlags();
                                            } else {
                                                toast(friendlyError(
                                                        error));
                                            }
                                        }))));
        row("رجوع إلى قائمة الميزات", null, false, v -> showFlags());
        shadow();
    }

    // ---------- auto-delete (history TTL) platform control ----------
    // Server-enforced: admin_set_auto_delete_config writes app_config
    // (realtime + publicly readable, so main apps pick it up live)
    // and an admin_audit_log entry with old/new values. Disabling
    // stops new defaults/overrides and new expiry stamps; messages
    // already stamped still expire on schedule.
    private void showAutoDelete() {
        screen("الحذف التلقائي", true);
        info("جارٍ التحميل…");
        rpc("admin_auto_delete_overview", new JSONObject(), (rows, error) ->
                ui(() -> {
                    JSONObject overview = rows != null && rows.length() > 0
                            ? rows.optJSONObject(0) : null;
                    screen("الحذف التلقائي", true);
                    if (overview == null) {
                        info(friendlyError(error));
                        shadow();
                        return;
                    }
                    JSONObject config = overview.optJSONObject("config");
                    if (config == null) config = new JSONObject();
                    final boolean[] enabled = {
                            config.optBoolean("enabled", true)};
                    final boolean[] allowCustom = {
                            config.optBoolean("allow_custom", true)};
                    org.json.JSONArray allowed =
                            config.optJSONArray("allowed_periods");
                    final int[] periods = {86400, 604800, 2678400};
                    final String[] labels = {
                            "بعد يوم واحد", "بعد أسبوع واحد",
                            "بعد شهر واحد"};
                    final boolean[] periodOn = new boolean[periods.length];
                    if (allowed != null) {
                        for (int i = 0; i < allowed.length(); i++) {
                            for (int j = 0; j < periods.length; j++) {
                                if (allowed.optInt(i) == periods[j]) {
                                    periodOn[j] = true;
                                }
                            }
                        }
                    }
                    info("المدة الافتراضية يضبطها كل مستخدم مرة واحدة من "
                            + "الخصوصية والأمان في التطبيق الأساسي، وتُطبَّق "
                            + "تلقائيًا على كل محادثة جديدة يبدأها، مع إمكانية "
                            + "تجاوزها أو إيقافها لكل محادثة. الانتهاء مفروض "
                            + "على السيرفر من وقت الإرسال للطرفين، والحذف "
                            + "فعلي من التاريخ والمعاينة والبحث والوسائط. "
                            + "إيقاف الميزة يمنع مددًا جديدة، والرسائل "
                            + "المجدولة للحذف أصلًا تُحذف في موعدها. "
                            + "التعديل يصل لحظيًا ويُسجَّل في التدقيق.");
                    header("الحالة الحالية");
                    row("مستخدمون لديهم مدة افتراضية",
                            String.valueOf(overview.optLong(
                                    "users_with_default")), true, null);
                    row("محادثات عليها مؤقّت حذف",
                            String.valueOf(overview.optLong(
                                    "chats_with_timer")), true, null);
                    row("رسائل مجدولة للحذف",
                            String.valueOf(overview.optLong(
                                    "messages_pending_expiry")), false, null);
                    shadow();
                    header("التحكم");
                    final TextCheckCell[] cells =
                            new TextCheckCell[2 + periods.length];
                    Runnable[] refresh = new Runnable[1];
                    refresh[0] = () -> {
                        cells[0].setTextAndCheck("تفعيل الحذف التلقائي",
                                enabled[0], true);
                        for (int j = 0; j < periods.length; j++) {
                            cells[1 + j].setTextAndCheck(
                                    "السماح بمدة: " + labels[j],
                                    periodOn[j], true);
                        }
                        cells[1 + periods.length].setTextAndCheck(
                                "السماح بوقت مخصص من منتقي التطبيق الأصلي",
                                allowCustom[0], false);
                    };
                    for (int i = 0; i < cells.length; i++) {
                        final int index = i;
                        TextCheckCell cell = new TextCheckCell(this);
                        cell.setBackgroundColor(Theme.getColor(
                                Theme.key_windowBackgroundWhite));
                        cell.setOnClickListener(v -> {
                            if (index == 0) {
                                enabled[0] = !enabled[0];
                            } else if (index <= periods.length) {
                                periodOn[index - 1] =
                                        !periodOn[index - 1];
                            } else {
                                allowCustom[0] = !allowCustom[0];
                            }
                            refresh[0].run();
                        });
                        cell.setBackground(
                                Theme.getSelectorDrawable(false));
                        root.addView(cell, LayoutHelper.createLinear(
                                LayoutHelper.MATCH_PARENT,
                                LayoutHelper.WRAP_CONTENT));
                        cells[i] = cell;
                    }
                    refresh[0].run();
                    shadow();
                    row("حفظ إعدادات الحذف التلقائي", null, false, v -> {
                        org.json.JSONArray chosen =
                                new org.json.JSONArray();
                        StringBuilder chosenLabels = new StringBuilder();
                        for (int j = 0; j < periods.length; j++) {
                            if (periodOn[j]) {
                                chosen.put(periods[j]);
                                if (chosenLabels.length() > 0) {
                                    chosenLabels.append("، ");
                                }
                                chosenLabels.append(labels[j]);
                            }
                        }
                        if (chosen.length() == 0 && !allowCustom[0]
                                && enabled[0]) {
                            toast("اختر مدة مسموحة واحدة على الأقل "
                                    + "أو فعّل الوقت المخصص");
                            return;
                        }
                        confirmSummary("حفظ الحذف التلقائي",
                                new String[]{"الميزة", "المدد المسموحة",
                                        "وقت مخصص"},
                                new String[]{enabled[0] ? "مفعّلة"
                                                : "متوقفة",
                                        chosenLabels.length() == 0
                                                ? "لا شيء"
                                                : chosenLabels.toString(),
                                        allowCustom[0] ? "مسموح"
                                                : "غير مسموح"},
                                "حفظ", !enabled[0], () -> {
                                    try {
                                        JSONObject args = new JSONObject()
                                                .put("p_enabled", enabled[0])
                                                .put("p_allowed_periods",
                                                        chosen)
                                                .put("p_allow_custom",
                                                        allowCustom[0]);
                                        rpc("admin_set_auto_delete_config",
                                                args, (r2, e2) -> ui(() -> {
                                                    toast(e2 == null
                                                            ? "تم الحفظ ووصل لحظيًا وسُجِّل في التدقيق"
                                                            : friendlyError(e2));
                                                    if (e2 == null) {
                                                        showAutoDelete();
                                                    }
                                                }));
                                    } catch (Exception e) {
                                        toast("تعذّر الحفظ");
                                    }
                                });
                    });
                    shadow();
                }));
    }

    private void editBotFather() {
        screen("تعديل BotFather", true);
        info("للمالك فقط. الاسم والصورة والوصف واليوزرنيم تُعدَّل من بروفايل BotFather في التطبيق الأساسي بالقلم، و@botfather محفوظ دائمًا كاسم بديل. هنا النصوص والأوامر والخصوصية والصيانة. التعديلات تصل للمستخدمين لحظيًا وتُسجَّل في التدقيق.");
        EditTextBoldCursor name = field("الاسم", false);
        EditTextBoldCursor desc = field("النبذة / الوصف", false);
        EditTextBoldCursor welcome = field("رسالة الترحيب / البدء", false);
        welcome.setMaxLines(6);
        EditTextBoldCursor commands = field("قائمة الأوامر ونصوصها", false);
        commands.setMaxLines(6);
        EditTextBoldCursor photo = field("رابط الصورة", false);
        EditTextBoldCursor maintenance = field("رسالة الصيانة عند الإيقاف", false);
        EditTextBoldCursor privacy = field("نص الخصوصية (/privacy)", false);
        privacy.setMaxLines(6);
        final String[] bfUsername = {"botfather"};
        // is_system is BotFather's stable identity (v41); fall back to
        // the username before the migration is applied.
        select("bots", "select=id,username,display_name,description,photo_url,welcome_message,commands_text,maintenance_message,privacy_text,is_active,is_verified,is_official&is_system=eq.true", (rows, error) -> {
            if (error != null || rows == null || rows.length() == 0) {
                select("bots", "select=id,username,display_name,description,photo_url,welcome_message,commands_text,maintenance_message,is_active,is_verified,is_official&username=eq.botfather", (rows2, error2) ->
                        ui(() -> fillBotFather(rows2, name, desc, welcome,
                                commands, photo, maintenance, privacy,
                                bfUsername)));
                return;
            }
            ui(() -> fillBotFather(rows, name, desc, welcome, commands,
                    photo, maintenance, privacy, bfUsername));
        });
        header("معاينة BotFather كما يظهر للمستخدمين");
        LinearLayout previewBox = new LinearLayout(this);
        previewBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(previewBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        Runnable refreshBotFather = () -> {
            previewBox.removeAllViews();
            addTo(previewBox, botPreview(obj(
                    "id", "botfather",
                    "display_name", name.getText().toString().trim().isEmpty()
                            ? "BotFather" : name.getText().toString().trim(),
                    "username", bfUsername[0],
                    "description", desc.getText().toString().trim(),
                    "photo_url", photo.getText().toString().trim(),
                    "is_verified", true, "is_official", true,
                    "is_active", true, "is_scam", false, "is_fake", false)));
        };
        android.text.TextWatcher bfWatcher = new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                refreshBotFather.run();
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        };
        name.addTextChangedListener(bfWatcher);
        desc.addTextChangedListener(bfWatcher);
        photo.addTextChangedListener(bfWatcher);
        refreshBotFather.run();
        shadow();
        row("حفظ وتفعيل (موثّق + رسمي)", null, true, v -> confirmPreview(
                "حفظ BotFather", null, botPreview(obj(
                        "id", "botfather",
                        "display_name", name.getText().toString().trim(),
                        "username", bfUsername[0],
                        "description", desc.getText().toString().trim(),
                        "photo_url", photo.getText().toString().trim(),
                        "is_verified", true, "is_official", true,
                        "is_active", true, "is_scam", false, "is_fake", false)),
                "حفظ وتفعيل", false,
                () -> saveBotFather(name, desc, welcome, commands, photo,
                        maintenance, privacy, true)));
        row("حفظ وإيقاف مع رسالة الصيانة", null, false, v -> confirmPreview(
                "إيقاف BotFather", null, botPreview(obj(
                        "id", "botfather",
                        "display_name", name.getText().toString().trim(),
                        "username", bfUsername[0],
                        "description", maintenance.getText().toString().trim(),
                        "photo_url", photo.getText().toString().trim(),
                        "is_verified", true, "is_official", true,
                        "is_active", false, "is_scam", false, "is_fake", false)),
                "حفظ وإيقاف", true,
                () -> saveBotFather(name, desc, welcome, commands, photo,
                        maintenance, privacy, false)));
        shadow();
    }

    private void fillBotFather(org.json.JSONArray rows,
            EditTextBoldCursor name, EditTextBoldCursor desc,
            EditTextBoldCursor welcome, EditTextBoldCursor commands,
            EditTextBoldCursor photo, EditTextBoldCursor maintenance,
            EditTextBoldCursor privacy, String[] bfUsername) {
        JSONObject b = rows != null && rows.length() > 0
                ? rows.optJSONObject(0) : null;
        if (b == null) return;
        bfUsername[0] = b.optString("username", "botfather");
        name.setText(b.optString("display_name"));
        desc.setText(b.optString("description"));
        welcome.setText(b.optString("welcome_message"));
        commands.setText(b.optString("commands_text"));
        photo.setText(b.optString("photo_url", ""));
        maintenance.setText(b.optString("maintenance_message"));
        privacy.setText(b.optString("privacy_text", ""));
    }

    private void saveBotFather(EditTextBoldCursor name, EditTextBoldCursor desc,
            EditTextBoldCursor welcome, EditTextBoldCursor commands,
            EditTextBoldCursor photo, EditTextBoldCursor maintenance,
            EditTextBoldCursor privacy, boolean active) {
        if (name.getText().toString().trim().isEmpty()) {
            toast("اسم BotFather لا يمكن أن يكون فارغًا"); return;
        }
        String photoUrl = photo.getText().toString().trim();
        // https link, or an avatars-bucket path set from the main app
        // pencil screen; anything else is rejected server-side too.
        if (!photoUrl.isEmpty() && !photoUrl.startsWith("https://")
                && photoUrl.contains("://")) {
            toast("رابط الصورة يجب أن يبدأ بـ https://"); return;
        }
        rpc("admin_edit_botfather", obj(
                "p_name", name.getText().toString().trim(),
                "p_description", desc.getText().toString().trim(),
                "p_welcome", welcome.getText().toString().trim(),
                "p_commands", commands.getText().toString().trim(),
                "p_photo_url", photo.getText().toString().trim(),
                "p_verified", true, "p_official", true,
                "p_active", active,
                "p_maintenance", maintenance.getText().toString().trim(),
                "p_privacy", privacy.getText().toString().trim()),
                (rows, error) -> toast(error == null
                        ? "تم حفظ BotFather ووصل لحظيًا"
                        : friendlyError(error)));
    }

    // ---------- saved story albums: list / removal / privacy ----------
    // On/off lives in the feature-flag picker (saved_story_albums)
    // and the counts in app_limits (story_albums_count /
    // story_album_stories_count); removal and privacy here are
    // server-enforced and audited.
    private String albumPrivacyAr(String privacy) {
        switch (privacy == null ? "" : privacy) {
            case "contacts": return "جهات الاتصال";
            case "close_friends": return "الأصدقاء المقربون";
            case "selected": return "مستخدمون محددون";
            case "nobody": return "لا أحد (خاص)";
            default: return "الجميع";
        }
    }

    private void showStoryAlbums() {
        screen("ألبومات القصص المحفوظة", true);
        info("ألبومات القصص على الملفات الشخصية. الإيقاف من «مفاتيح الميزات والتوزيع» (ألبومات القصص المحفوظة)، والحدود من «حدود التطبيق» (story_albums_count وstory_album_stories_count). الإزالة هنا تخفي الألبوم عن صاحبه والزوار فورًا وتُسجَّل في سجل التدقيق، والقصص نفسها لا تُحذف.");
        header("الألبومات");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        rpc("admin_story_albums", obj("p_limit", 200), (rows, error) -> ui(() -> {
            box.removeAllViews();
            if (rows == null || rows.length() == 0) {
                TextInfoPrivacyCell empty = new TextInfoPrivacyCell(this);
                empty.setText(error != null ? "تعذّر التحميل" : "لا توجد ألبومات بعد");
                addTo(box, empty);
                return;
            }
            for (int i = 0; i < rows.length(); i++) {
                JSONObject a = rows.optJSONObject(i);
                if (a == null) continue;
                final JSONObject album = a;
                String owner = album.optString("chat_title", "");
                if (owner.isEmpty() || "null".equals(owner)) {
                    owner = album.optString("owner_name", "");
                    String username = album.optString("owner_username", "");
                    if (!username.isEmpty() && !"null".equals(username)) {
                        owner = owner + " (@" + username + ")";
                    }
                }
                TextDetailSettingsCell cell = new TextDetailSettingsCell(this);
                cell.setBackgroundColor(
                        Theme.getColor(Theme.key_windowBackgroundWhite));
                cell.setTextAndValue(
                        album.optString("title", "ألبوم")
                                + (album.optBoolean("is_removed", false)
                                        ? " — مُزال" : ""),
                        owner + " • " + album.optLong("story_count", 0)
                                + " قصة • الخصوصية: "
                                + albumPrivacyAr(album.optString("privacy", "")),
                        i < rows.length() - 1);
                cell.setOnClickListener(v -> showStoryAlbumDetail(album));
                cell.setBackground(Theme.getSelectorDrawable(false));
                addTo(box, cell);
            }
        }));
    }

    private void showStoryAlbumDetail(JSONObject album) {
        screen(album.optString("title", "ألبوم"), true);
        header("الألبوم");
        detailRow("العنوان", album.optString("title", ""), true, null);
        detailRow("القصص المرئية", String.valueOf(album.optLong("story_count", 0)), true, null);
        detailRow("الخصوصية", albumPrivacyAr(album.optString("privacy", "")), true, null);
        detailRow("الحالة", album.optBoolean("is_removed", false)
                ? "مُزال من الإدارة" : "ظاهر حسب الخصوصية", false, null);
        shadow();
        header("إجراءات الإدارة");
        String[] privacyKeys = {"everyone", "contacts", "close_friends", "nobody"};
        for (String key : privacyKeys) {
            if (key.equals(album.optString("privacy", ""))) continue;
            row("تعيين الخصوصية: " + albumPrivacyAr(key), null, true, v ->
                    confirmSummary("خصوصية الألبوم",
                            new String[]{"الألبوم", "الخصوصية الجديدة"},
                            new String[]{album.optString("title", ""),
                                    albumPrivacyAr(key)},
                            "حفظ الخصوصية", false, () ->
                                    rpc("admin_story_album_privacy",
                                            obj("p_album", album.optString("id"),
                                                    "p_privacy", key),
                                            (rows, error) -> ui(() -> {
                                                toast(error == null
                                                        ? "تم حفظ الخصوصية ووصلت لحظيًا"
                                                        : friendlyError(error));
                                                if (error == null) showStoryAlbums();
                                            }))));
        }
        boolean removed = album.optBoolean("is_removed", false);
        row(removed ? "استعادة الألبوم" : "إزالة الألبوم", null, false, v ->
                confirmSummary(removed ? "استعادة الألبوم" : "إزالة الألبوم",
                        new String[]{"الألبوم", "الإجراء"},
                        new String[]{album.optString("title", ""),
                                removed ? "يعود للظهور حسب خصوصيته"
                                        : "يختفي عن صاحبه والزوار فورًا، والقصص تبقى"},
                        removed ? "استعادة" : "إزالة", !removed, () ->
                                rpc("admin_story_album_remove",
                                        obj("p_album", album.optString("id"),
                                                "p_removed", !removed,
                                                "p_reason", "من تطبيق الإدارة"),
                                        (rows, error) -> ui(() -> {
                                            toast(error == null
                                                    ? (removed ? "تمت الاستعادة"
                                                            : "تمت الإزالة")
                                                    : friendlyError(error));
                                            if (error == null) showStoryAlbums();
                                        }))));
        shadow();
    }

    private void showLimits() {
        screen("حدود التطبيق", true);
        header("الحدود — عادي / بريميوم");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        select("app_limits", "select=key,free_value,premium_value&order=key",
                (rows, error) -> ui(() -> {
                    box.removeAllViews();
                    if (rows == null || rows.length() == 0) {
                        TextInfoPrivacyCell empty = new TextInfoPrivacyCell(this);
                        empty.setText(error != null ? "تعذّر التحميل" : "لا توجد حدود");
                        addTo(box, empty);
                        return;
                    }
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject l = rows.optJSONObject(i);
                        if (l == null) continue;
                        final JSONObject limit = l;
                        TextDetailSettingsCell cell = new TextDetailSettingsCell(this);
                        cell.setBackgroundColor(
                                Theme.getColor(Theme.key_windowBackgroundWhite));
                        cell.setTextAndValue(limit.optString("key"),
                                "عادي: " + (limit.isNull("free_value") ? "غير محدود"
                                        : limit.optLong("free_value"))
                                        + " • بريميوم: "
                                        + (limit.isNull("premium_value") ? "غير محدود"
                                                : limit.optLong("premium_value")),
                                i < rows.length() - 1);
                        cell.setOnClickListener(v -> editLimit(limit));
                        cell.setBackground(Theme.getSelectorDrawable(false));
                        addTo(box, cell);
                    }
                }));
    }

    private void editLimit(JSONObject l) {
        screen(l.optString("key"), true);
        info("القيم الافتراضية الأصلية. التعديل للمالك فقط، ويصل للتطبيقات لحظيًا عبر Realtime ويُسجَّل في سجل التدقيق. اترك القيمة فارغة لغير محدود.");
        EditTextBoldCursor free = field("العادي", false);
        free.setInputType(InputType.TYPE_CLASS_NUMBER);
        if (!l.isNull("free_value")) free.setText(String.valueOf(l.optLong("free_value")));
        EditTextBoldCursor premium = field("بريميوم", false);
        premium.setInputType(InputType.TYPE_CLASS_NUMBER);
        if (!l.isNull("premium_value")) premium.setText(String.valueOf(l.optLong("premium_value")));
        header("معاينة الحد كما يصل للتطبيق");
        LinearLayout previewBox = new LinearLayout(this);
        previewBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(previewBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        Runnable refresh = () -> {
            previewBox.removeAllViews();
            TextDetailSettingsCell cell = new TextDetailSettingsCell(this);
            cell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            cell.setTextAndValue(l.optString("key"),
                    "عادي: " + (free.getText().toString().trim().isEmpty()
                            ? "غير محدود" : free.getText().toString().trim())
                            + " • بريميوم: "
                            + (premium.getText().toString().trim().isEmpty()
                                    ? "غير محدود" : premium.getText().toString().trim()),
                    false);
            addTo(previewBox, cell);
        };
        android.text.TextWatcher watcher = new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                refresh.run();
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        };
        free.addTextChangedListener(watcher);
        premium.addTextChangedListener(watcher);
        refresh.run();
        shadow();
        row("حفظ الحد", null, false, v -> confirmSummary("حفظ الحد",
                new String[]{"الحد", "العادي", "بريميوم"},
                new String[]{l.optString("key"),
                        free.getText().toString().trim().isEmpty()
                                ? "غير محدود" : free.getText().toString().trim(),
                        premium.getText().toString().trim().isEmpty()
                                ? "غير محدود" : premium.getText().toString().trim()},
                "حفظ الحد", false, () -> {
                    try {
                        JSONObject args = obj("p_key", l.optString("key"));
                        String f = free.getText().toString().trim();
                        String pr = premium.getText().toString().trim();
                        args.put("p_free", f.isEmpty() ? JSONObject.NULL
                                : Long.parseLong(f));
                        args.put("p_premium", pr.isEmpty() ? JSONObject.NULL
                                : Long.parseLong(pr));
                        if ((!f.isEmpty() && Long.parseLong(f) < 0)
                                || (!pr.isEmpty() && Long.parseLong(pr) < 0)) {
                            toast("الحد لا يمكن أن يكون سالبًا"); return;
                        }
                        rpc("admin_set_limit", args, (rows, error) ->
                                ui(() -> {
                                    toast(error == null
                                            ? "تم حفظ الحد ووصل لحظيًا"
                                            : friendlyError(error));
                                    if (error == null) showLimits();
                                }));
                    } catch (Exception e) { toast("راجع الأرقام"); }
                }));
        shadow();
    }


    // ---------- payments: prices/plans/providers (owner only, v22) ----------
    private void showPayments() {
        screen("الدفع والأسعار", true);
        info("جارٍ التحميل…");
        rpc("admin_payment_overview", new JSONObject(), (rows, error) ->
                ui(() -> {
                    JSONObject root = rows != null && rows.length() > 0
                            ? rows.optJSONObject(0) : null;
                    screen("الدفع والأسعار", true);
                    if (root == null) {
                        info(friendlyError(error));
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
                    header("فودافون كاش اليدوي");
                    boolean walletSet = status != null
                            && status.optBoolean("wallet_set", false);
                    row("رقم محفظة فودافون كاش",
                            walletSet ? "مضبوط — يظهر للمشتري عند الشراء"
                                    : "غير مضبوط — الشراء اليدوي متوقف حتى إدخاله",
                            false, v -> showManualWallet(providers));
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
                        row(o.optString("sku") + " — "
                                        + ("pending_review".equals(
                                                o.optString("status"))
                                                ? "قيد المراجعة"
                                                : o.optString("status")),
                                (o.optLong("amount_minor") / 100.0) + " "
                                        + o.optString("currency", "EGP")
                                        + " عبر " + o.optString("provider")
                                        + (o.optString("buyer_username")
                                                .isEmpty() ? ""
                                                : " — @" + o.optString(
                                                        "buyer_username")),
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
                                (rows, error) -> ui(() -> {
                                    toast(error == null ? "تم الحفظ"
                                            : friendlyError(error));
                                    if (error == null) showPayments();
                                }));
                    } catch (Exception e) { toast("تعذّر الحفظ"); }
                });
                shadow();
                return;
            }
            boolean enabled = which != 2;
            String mode = which == 1 ? "live" : "test";
            confirmSummary("مزود الدفع: " + provider,
                    new String[]{"المزود", "الحالة بعد التنفيذ", "الوضع"},
                    new String[]{provider, enabled ? "مفعّل" : "متوقف",
                            "live".equals(mode) ? "حقيقي" : "اختبار"},
                    enabled ? "تفعيل المزود" : "إيقاف المزود", !enabled,
                    () -> rpc("admin_set_payment_provider", obj(
                    "p_provider", provider, "p_enabled", enabled,
                    "p_mode", mode, "p_public_config", JSONObject.NULL),
                    (rows, error) -> ui(() -> {
                        toast(error == null ? "تم التنفيذ على السيرفر"
                                : friendlyError(error));
                        if (error == null) showPayments();
                    })));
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
            if (!sku.getText().toString().trim().toLowerCase()
                    .matches("^[a-z][a-z0-9_]{2,63}$")) {
                toast("رمز الخطة يبدأ بحرف صغير وبعده حروف صغيرة أو أرقام أو شرطة سفلية");
                return;
            }
            if (!kindValue.matches("stars|premium|gift|username")) {
                toast("النوع: stars أو premium أو gift أو username"); return;
            }
            if (title.getText().toString().trim().isEmpty()) {
                toast("اكتب عنوان الخطة أولًا"); return;
            }
            if (Double.parseDouble(amount.getText().toString().trim()) <= 0) {
                toast("السعر يجب أن يكون أكبر من صفر"); return;
            }
            if ("username".equals(kindValue) && !checkUsername(
                    username.getText().toString().trim().toLowerCase().replace("@", ""))) return;
            if ("gift".equals(kindValue) && !giftId.getText().toString().trim()
                    .matches("^[0-9a-fA-F-]{36}$")) {
                toast("معرّف الهدية غير صحيح"); return;
            }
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
            confirmSummary(active ? "حفظ وتفعيل خطة الدفع" : "حفظ وإيقاف خطة الدفع",
                    new String[]{"الخطة", "النوع", "السعر", "الحالة"},
                    new String[]{title.getText().toString().trim(), kindValue,
                            amount.getText().toString().trim() + " جنيه",
                            active ? "نشطة — تظهر للمشترين" : "متوقفة"},
                    active ? "حفظ وتفعيل" : "حفظ وإيقاف", !active,
                    () -> rpc("admin_upsert_payment_plan", args, (rows, error) ->
                            ui(() -> {
                                toast(error == null ? "تم حفظ الخطة"
                                        : friendlyError(error));
                                if (error == null) showPayments();
                            })));
        } catch (Exception e) {
            toast("راجع الحقول والأرقام");
        }
    }

    private void showManualWallet(JSONArray providers) {
        JSONObject manual = null;
        if (providers != null) for (int i = 0; i < providers.length(); i++) {
            JSONObject c = providers.optJSONObject(i);
            if (c != null && "manual".equals(c.optString("provider"))) {
                manual = c;
            }
        }
        JSONObject pub = manual == null ? null
                : manual.optJSONObject("public_config");
        screen("محفظة فودافون كاش", true);
        info("هذا الرقم يظهر للمشتري في شاشة الدفع الأصلية مع المبلغ. "
                + "يُحفظ على السيرفر فقط، ويمكن تغييره هنا في أي وقت. "
                + "لا يُفعَّل أي طلب إلا بعد اعتمادك إثبات التحويل.");
        EditTextBoldCursor number = field("رقم المحفظة (11 رقمًا يبدأ بـ01)", false);
        number.setInputType(InputType.TYPE_CLASS_PHONE);
        if (pub != null) number.setText(pub.optString("wallet_number", ""));
        EditTextBoldCursor name = field("اسم صاحب المحفظة (اختياري)", false);
        if (pub != null) name.setText(pub.optString("wallet_name", ""));
        EditTextBoldCursor instructions = field("تعليمات إضافية للمشتري (اختياري)", false);
        if (pub != null) instructions.setText(pub.optString("instructions", ""));
        row("حفظ رقم المحفظة", null, false, v -> {
            String value = number.getText().toString()
                    .replaceAll("[^0-9]", "");
            if (!value.matches("^01[0125][0-9]{8}$")) {
                toast("رقم المحفظة يجب أن يكون 11 رقمًا يبدأ بـ010 أو 011 أو 012 أو 015");
                return;
            }
            confirmSummary("حفظ محفظة فودافون كاش",
                    new String[]{"المحفظة", "الأثر"},
                    new String[]{"01*******" + value.substring(9),
                            "يظهر الرقم للمشترين عند الشراء اليدوي"},
                    "حفظ", false,
                    () -> rpc("admin_set_manual_wallet", obj(
                            "p_wallet_number", value,
                            "p_wallet_name", name.getText().toString().trim(),
                            "p_instructions",
                            instructions.getText().toString().trim()),
                            (rows, error) -> ui(() -> {
                                toast(error == null ? "تم حفظ المحفظة"
                                        : friendlyError(error));
                                if (error == null) showPayments();
                            })));
        });
        shadow();
    }

    private void orderReview(JSONObject o) {
        String id = o.optString("id");
        screen("مراجعة طلب الدفع", true);
        info("الطلب: " + o.optString("sku")
                + "\nالمبلغ: " + (o.optLong("amount_minor") / 100.0)
                + " " + o.optString("currency", "EGP")
                + "\nالمشتري: " + o.optString("buyer_name", "")
                + (o.optString("buyer_username").isEmpty() ? ""
                        : " (@" + o.optString("buyer_username") + ")")
                + "\nالحالة: " + o.optString("status")
                + (o.optString("manual_txn_id").isEmpty()
                        || o.isNull("manual_txn_id") ? ""
                        : "\nرقم العملية: " + o.optString("manual_txn_id"))
                + (o.optString("review_note").isEmpty()
                        || o.isNull("review_note") ? ""
                        : "\nملاحظة المراجعة: " + o.optString("review_note")));
        String proofPath = o.isNull("proof_path") ? ""
                : o.optString("proof_path", "");
        if (!proofPath.isEmpty()) {
            header("إثبات التحويل (للإدارة فقط)");
            BackupImageView proof = new BackupImageView(this);
            proof.setRoundRadius(AndroidUtilities.dp(12));
            proof.setBackgroundColor(Theme.getColor(
                    Theme.key_windowBackgroundWhite));
            root.addView(proof, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, 320));
            new Thread(() -> {
                try {
                    HttpURLConnection conn = (HttpURLConnection) new URL(
                            BASE + "/storage/v1/object/payment-proofs/"
                                    + proofPath).openConnection();
                    conn.setRequestProperty("apikey", KEY);
                    conn.setRequestProperty("Authorization",
                            "Bearer " + token);
                    try (java.io.InputStream in = conn.getInputStream()) {
                        android.graphics.Bitmap bmp = android.graphics
                                .BitmapFactory.decodeStream(in);
                        ui(() -> {
                            if (bmp != null) {
                                proof.setImageDrawable(
                                        new android.graphics.drawable
                                                .BitmapDrawable(
                                                        getResources(), bmp));
                            } else {
                                toast("تعذّر عرض صورة الإثبات");
                            }
                        });
                    }
                } catch (Exception e) {
                    ui(() -> toast("تعذّر تحميل صورة الإثبات"));
                }
            }).start();
            shadow();
        }
        boolean reviewable = "manual".equals(o.optString("provider"))
                && ("pending_review".equals(o.optString("status"))
                        || "awaiting_payment".equals(o.optString("status"))
                        || "pending".equals(o.optString("status")));
        if (reviewable) {
            row("اعتماد التحويل وتفعيل الطلب", null, true, v ->
                    confirmSummary("اعتماد دفعة فودافون كاش",
                            new String[]{"الطلب", "المبلغ", "الأثر"},
                            new String[]{o.optString("sku"),
                                    (o.optLong("amount_minor") / 100.0) + " "
                                            + o.optString("currency", "EGP"),
                                    "تفعيل فوري وإشعار المشتري"},
                            "اعتماد وتفعيل", false,
                            () -> rpc("admin_confirm_manual_payment", obj(
                                    "p_order", id, "p_note",
                                    "vodafone cash transfer approved"),
                                    (rows, error) -> ui(() -> {
                                        toast(error == null
                                                ? "تم الاعتماد والتفعيل"
                                                : friendlyError(error));
                                        if (error == null) showPayments();
                                    }))));
            EditTextBoldCursor reason = field("سبب الرفض (يصل للمشتري)", false);
            row("رفض الطلب", null, false, v -> {
                String value = reason.getText().toString().trim();
                if (value.length() < 3) {
                    toast("اكتب سبب الرفض أولًا");
                    return;
                }
                confirmSummary("رفض طلب الدفع",
                        new String[]{"الطلب", "السبب", "الأثر"},
                        new String[]{o.optString("sku"), value,
                                "إشعار المشتري بالسبب دون تفعيل"},
                        "رفض الطلب", true,
                        () -> rpc("admin_reject_manual_payment", obj(
                                "p_order", id, "p_note", value),
                                (rows, error) -> ui(() -> {
                                    toast(error == null ? "تم رفض الطلب"
                                            : friendlyError(error));
                                    if (error == null) showPayments();
                                })));
            });
        }
        shadow();
    }

    private void orderSheet(JSONObject o) {
        if ("manual".equals(o.optString("provider"))) {
            orderReview(o);
            return;
        }
        String id = o.optString("id");
        boolean manualPending = false;
        String[] items = manualPending
                ? new String[]{"تأكيد استلام التحويل وتفعيل الطلب",
                        "رفض الطلب", "تسجيل استرداد وإلغاء التفعيل"}
                : new String[]{"تسجيل استرداد وإلغاء التفعيل"};
        sheet(o.optString("sku") + " — " + o.optString("status"), items,
                (dialog, which) -> confirmSummary(items[which],
                        new String[]{"الطلب", "الحالة", "المبلغ", "الإجراء"},
                        new String[]{o.optString("sku"), o.optString("status"),
                                (o.optLong("amount_minor") / 100.0) + " "
                                        + o.optString("currency", "EGP"),
                                items[which]},
                        items[which], which != 0, () -> {
                            if (manualPending && which == 0) {
                                rpcDone("admin_confirm_manual_payment", obj(
                                        "p_order", id, "p_note",
                                        "manual transfer confirmed"));
                            } else if (manualPending && which == 1) {
                                rpcDone("admin_reject_manual_payment", obj(
                                        "p_order", id, "p_note",
                                        "manual transfer not received"));
                            } else {
                                rpcDone("admin_refund_payment_order", obj(
                                        "p_order", id, "p_note",
                                        "owner recorded refund"));
                            }
                        }));
    }

    // ---------- internal marketplace (fixed price, Stars only) ----------
    // Owner sets commission/open-close; appointed admins can view and
    // stop a listing. Every write is confirmed and audited server-side.
    private void showMarketplace() {
        screen("السوق والعمولة", true);
        info("سوق داخلي بالنجوم للهدايا المطوّرة واليوزرات المميزة بسعر ثابت. لا توجد مزادات أو عروض أو TON. العمولة تُطبق على الإعلانات الجديدة فقط وتذهب إلى رصيد المالك، وتغيير الإعدادات للمالك فقط.");
        header("الإحصائيات");
        LinearLayout statsBox = new LinearLayout(this);
        statsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(statsBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        detailRowInto(statsBox, "الحالة", "…", false);
        shadow();
        header("الإعدادات (المالك فقط)");
        final boolean[] enabled = {true};
        final TextCheckCell toggle = new TextCheckCell(this);
        toggle.setBackgroundColor(
                Theme.getColor(Theme.key_windowBackgroundWhite));
        toggle.setBackground(Theme.getSelectorDrawable(false));
        toggle.setTextAndCheck("السوق مفتوح", true, true);
        toggle.setOnClickListener(v -> {
            enabled[0] = !enabled[0];
            toggle.setTextAndCheck(enabled[0]
                    ? "السوق مفتوح" : "السوق مغلق", enabled[0], true);
        });
        root.addView(toggle, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        EditTextBoldCursor commission = field("العمولة ٪ (من 0 إلى 30)", false);
        commission.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditTextBoldCursor minPrice = field("أدنى سعر بالنجوم", false);
        minPrice.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor maxPrice = field("أقصى سعر بالنجوم", false);
        maxPrice.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor maxListings = field("أقصى إعلانات نشطة للمستخدم", false);
        maxListings.setInputType(InputType.TYPE_CLASS_NUMBER);
        final JSONObject[] currentConfig = {new JSONObject()};
        row("حفظ إعدادات السوق", null, false, v -> {
            try {
                double pct = Double.parseDouble(
                        commission.getText().toString().trim());
                long bps = Math.round(pct * 100);
                if (bps < 0 || bps > 3000 || bps % 10 != 0) {
                    toast("العمولة من 0 إلى 30٪ بخطوة 0.1٪");
                    return;
                }
                long min = Long.parseLong(minPrice.getText().toString().trim());
                long max = Long.parseLong(maxPrice.getText().toString().trim());
                long cap = Long.parseLong(maxListings.getText().toString().trim());
                if (min < 1 || max < min || cap < 1 || cap > 1000) {
                    toast("راجع حدود السعر وعدد الإعلانات");
                    return;
                }
                JSONObject merged = new JSONObject(
                        currentConfig[0].toString());
                merged.put("marketplace_enabled", enabled[0]);
                merged.put("marketplace_commission_bps", bps);
                merged.put("marketplace_min_price_stars", min);
                merged.put("marketplace_max_price_stars", max);
                merged.put("marketplace_max_active_listings", cap);
                confirmSummary("حفظ إعدادات السوق",
                        new String[]{"الحالة", "العمولة", "حدود السعر",
                                "أقصى إعلانات"},
                        new String[]{enabled[0] ? "مفتوح" : "مغلق",
                                pct + "٪",
                                min + " – " + max + " نجمة",
                                String.valueOf(cap)},
                        "حفظ", false, () -> rpc(
                                "admin_set_extra_features_config",
                                obj("p_config", merged),
                                (rows, error) -> ui(() -> {
                                    if (error != null) {
                                        toast(friendlyError(error));
                                        return;
                                    }
                                    rpcDone("admin_set_flag", obj(
                                            "p_key", "internal_marketplace",
                                            "p_enabled", enabled[0],
                                            "p_rollout", 100,
                                            "p_audience", "beta"));
                                    showMarketplace();
                                })));
            } catch (Exception e) {
                toast("راجع الأرقام");
            }
        });
        shadow();
        header("الإعلانات النشطة");
        LinearLayout listingsBox = new LinearLayout(this);
        listingsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(listingsBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        header("تدقيق السوق");
        LinearLayout auditBox = new LinearLayout(this);
        auditBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(auditBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        rpc("admin_marketplace_stats", new JSONObject(),
                (rows, error) -> ui(() -> {
                    statsBox.removeAllViews();
                    JSONObject st = rows != null && rows.length() > 0
                            ? rows.optJSONObject(0) : null;
                    if (st == null) {
                        detailRowInto(statsBox, "الإحصائيات",
                                "غير متاحة الآن", false);
                        return;
                    }
                    JSONObject cfg = st.optJSONObject("config");
                    if (cfg != null) {
                        currentConfig[0] = cfg;
                        enabled[0] = cfg.optBoolean(
                                "marketplace_enabled", true);
                        toggle.setTextAndCheck(enabled[0]
                                ? "السوق مفتوح" : "السوق مغلق",
                                enabled[0], true);
                        commission.setText(String.valueOf(
                                cfg.optLong("marketplace_commission_bps", 0)
                                        / 100.0));
                        minPrice.setText(String.valueOf(cfg.optLong(
                                "marketplace_min_price_stars", 10)));
                        maxPrice.setText(String.valueOf(cfg.optLong(
                                "marketplace_max_price_stars", 1000000)));
                        maxListings.setText(String.valueOf(cfg.optLong(
                                "marketplace_max_active_listings", 20)));
                    }
                    detailRowInto(statsBox, "إعلانات نشطة",
                            String.valueOf(st.optLong("listings_active")), true);
                    detailRowInto(statsBox, "مبيعات مكتملة",
                            String.valueOf(st.optLong("listings_sold")), true);
                    detailRowInto(statsBox, "حجم المبيعات",
                            st.optLong("volume_stars") + " نجمة", true);
                    detailRowInto(statsBox, "عمولة محصلة",
                            st.optLong("commission_stars") + " نجمة", false);
                }));
        rpc("admin_marketplace_listings",
                obj("p_status", "active", "p_limit", 50),
                (rows, error) -> ui(() -> {
                    listingsBox.removeAllViews();
                    JSONArray list = rows != null && rows.length() > 0
                            && rows.optJSONArray(0) != null
                            ? rows.optJSONArray(0) : rows;
                    if (list == null || list.length() == 0) {
                        TextInfoPrivacyCell empty =
                                new TextInfoPrivacyCell(this);
                        empty.setText(error != null
                                ? "تعذّر التحميل" : "لا توجد إعلانات نشطة");
                        addTo(listingsBox, empty);
                        return;
                    }
                    for (int i = 0; i < list.length(); i++) {
                        JSONObject l = list.optJSONObject(i);
                        if (l == null) continue;
                        final JSONObject listing = l;
                        JSONObject gift = l.optJSONObject("gift");
                        JSONObject seller = l.optJSONObject("seller");
                        String title = "username".equals(
                                l.optString("item_type"))
                                ? "@" + l.optString("username")
                                : (gift == null ? "هدية"
                                        : gift.optString("slug") + " #"
                                                + gift.optLong(
                                                        "serial_number"));
                        String value = l.optLong("price_stars") + " نجمة"
                                + " • عمولة "
                                + (l.optLong("commission_bps") / 100.0) + "٪"
                                + (seller == null ? ""
                                        : " • @" + seller.optString(
                                                "username"));
                        TextDetailSettingsCell cell =
                                new TextDetailSettingsCell(this);
                        cell.setBackgroundColor(Theme.getColor(
                                Theme.key_windowBackgroundWhite));
                        cell.setTextAndValue(title, value,
                                i < list.length() - 1);
                        cell.setBackground(Theme.getSelectorDrawable(false));
                        cell.setOnClickListener(v -> confirmSummary(
                                "إيقاف هذا الإعلان",
                                new String[]{"الإعلان", "السعر", "الإجراء"},
                                new String[]{title,
                                        listing.optLong("price_stars")
                                                + " نجمة",
                                        "إلغاء الإعلان فورًا وتسجيله في التدقيق"},
                                "إيقاف الإعلان", true,
                                () -> rpc("flash_marketplace_cancel_listing",
                                        obj("p_listing",
                                                listing.optString("id"),
                                                "p_reason",
                                                "admin_stop"),
                                        (r2, e2) -> ui(() -> {
                                            toast(e2 == null
                                                    ? "تم إيقاف الإعلان"
                                                    : friendlyError(e2));
                                            if (e2 == null) {
                                                showMarketplace();
                                            }
                                        }))));
                        addTo(listingsBox, cell);
                    }
                }));
        select("flash_economy_events",
                "select=action,target_id,details,created_at"
                        + "&action=like.marketplace%25"
                        + "&order=created_at.desc&limit=50",
                (rows, error) -> ui(() -> {
                    auditBox.removeAllViews();
                    if (rows == null || rows.length() == 0) {
                        TextInfoPrivacyCell empty =
                                new TextInfoPrivacyCell(this);
                        empty.setText(error != null
                                ? "تعذّر تحميل التدقيق"
                                : "لا توجد عمليات سوق بعد");
                        addTo(auditBox, empty);
                        return;
                    }
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject a = rows.optJSONObject(i);
                        if (a == null) continue;
                        TextDetailSettingsCell cell =
                                new TextDetailSettingsCell(this);
                        cell.setBackgroundColor(Theme.getColor(
                                Theme.key_windowBackgroundWhite));
                        cell.setTextAndValue(a.optString("action"),
                                a.optString("created_at"),
                                i < rows.length() - 1);
                        addTo(auditBox, cell);
                    }
                }));
    }

    // ---------- channel giveaways (Premium prizes, Stars escrow) ----------
    // Owner controls global cap/enable; appointed admins can inspect
    // participants/winners, stop a giveaway (full escrow refund) and
    // switch one channel off. Revoking unredeemed prizes is owner-only
    // on the server. Every write is confirmed here and audited there.
    private String giveawayStatusLabel(String status) {
        if ("active".equals(status)) return "نشط";
        if ("drawing".equals(status)) return "جارٍ السحب";
        if ("completed".equals(status)) return "مكتمل";
        if ("cancelled".equals(status)) return "ملغى";
        return status == null ? "" : status;
    }

    private String giveawayParticipantLabel(String status) {
        if ("entered".equals(status)) return "مشارك";
        if ("withdrawn".equals(status)) return "انسحب";
        if ("won".equals(status)) return "فائز";
        if ("lost".equals(status)) return "لم يفز";
        if ("disqualified".equals(status)) return "مستبعد";
        return status == null ? "" : status;
    }

    private String giveawayPrizeLabel(String status) {
        if ("issued".equals(status)) return "صادرة";
        if ("code_issued".equals(status)) return "صدر لها كود";
        if ("redeemed".equals(status)) return "مستبدلة";
        if ("expired".equals(status)) return "منتهية";
        if ("revoked".equals(status)) return "ملغاة";
        return status == null ? "" : status;
    }

    private String giveawayDate(String value) {
        if (value == null || value.isEmpty() || "null".equals(value)) {
            return "—";
        }
        return value.length() > 16
                ? value.substring(0, 10) + " " + value.substring(11, 16)
                : value;
    }

    private JSONObject giveawayObject(JSONArray rows) {
        if (rows == null || rows.length() == 0) return null;
        JSONObject first = rows.optJSONObject(0);
        if (first == null) return null;
        if (first.has("config") || first.has("id")
                || first.has("giveaway_id")) {
            return first;
        }
        java.util.Iterator<String> keys = first.keys();
        while (keys.hasNext()) {
            JSONObject inner = first.optJSONObject(keys.next());
            if (inner != null) return inner;
        }
        return first;
    }

    private JSONArray giveawayArray(JSONArray rows) {
        if (rows != null && rows.length() > 0
                && rows.optJSONArray(0) != null) {
            return rows.optJSONArray(0);
        }
        return rows;
    }

    private void showGiveaways() {
        showGiveaways(null);
    }

    private void showGiveaways(String statusFilter) {
        screen("سحوبات القنوات", true);
        info("جوائز Premium فقط لقناة واحدة. يدفع مسؤول القناة النجوم مقدمًا وتُحجز على السيرفر، ثم يُسحب الفائزون عشوائيًا عند انتهاء المدة وفتح معلومات السحب. المشتركون يشاركون تلقائيًا، وإلغاء الاشتراك ينسحب به المشارك، والمحظور أو المجمّد مستبعد. لا جوائز نجوم ولا قنوات إضافية ولا دول ولا سحوبات مدفوعة مسبقًا في هذا الإصدار.");
        header("الإحصائيات");
        LinearLayout statsBox = new LinearLayout(this);
        statsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(statsBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        detailRowInto(statsBox, "الحالة", "…", false);
        shadow();
        header("الإعدادات (المالك فقط)");
        final boolean[] enabled = {true};
        final TextCheckCell toggle = new TextCheckCell(this);
        toggle.setBackgroundColor(
                Theme.getColor(Theme.key_windowBackgroundWhite));
        toggle.setBackground(Theme.getSelectorDrawable(false));
        toggle.setTextAndCheck("السحوبات مفعّلة", true, true);
        toggle.setOnClickListener(v -> {
            enabled[0] = !enabled[0];
            toggle.setTextAndCheck(enabled[0]
                    ? "السحوبات مفعّلة" : "السحوبات موقوفة",
                    enabled[0], true);
        });
        root.addView(toggle, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        EditTextBoldCursor maxWinners = field(
                "أقصى عدد فائزين في السحب", false);
        maxWinners.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor maxDays = field(
                "أقصى مدة قبل الانتهاء (أيام)", false);
        maxDays.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor prizeExpiry = field(
                "صلاحية جائزة الفائز (أيام)", false);
        prizeExpiry.setInputType(InputType.TYPE_CLASS_NUMBER);
        final JSONObject[] currentConfig = {new JSONObject()};
        row("حفظ إعدادات السحوبات", null, false, v -> {
            try {
                long winners = Long.parseLong(
                        maxWinners.getText().toString().trim());
                long days = Long.parseLong(
                        maxDays.getText().toString().trim());
                long expiry = Long.parseLong(
                        prizeExpiry.getText().toString().trim());
                if (winners < 1 || winners > 1000
                        || days < 1 || days > 365
                        || expiry < 1 || expiry > 3650) {
                    toast("راجع الحدود: الفائزون 1–1000، المدة 1–365 يومًا، الصلاحية 1–3650 يومًا");
                    return;
                }
                JSONObject merged = new JSONObject(
                        currentConfig[0].toString());
                merged.put("giveaways_enabled", enabled[0]);
                merged.put("giveaway_max_winners", winners);
                merged.put("giveaway_max_days_ahead", days);
                merged.put("giveaway_prize_expiry_days", expiry);
                confirmSummary("حفظ إعدادات السحوبات",
                        new String[]{"الحالة", "أقصى فائزين",
                                "أقصى مدة", "صلاحية الجائزة"},
                        new String[]{enabled[0] ? "مفعّلة" : "موقوفة",
                                String.valueOf(winners),
                                days + " يومًا", expiry + " يومًا"},
                        "حفظ", !enabled[0], () -> rpc(
                                "admin_set_extra_features_config",
                                obj("p_config", merged),
                                (rows, error) -> ui(() -> {
                                    toast(error == null
                                            ? "حُفظت إعدادات السحوبات"
                                            : friendlyError(error));
                                    if (error == null) {
                                        showGiveaways(statusFilter);
                                    }
                                })));
            } catch (Exception e) {
                toast("راجع الأرقام");
            }
        });
        shadow();
        header("السحوبات");
        row("الكل", statusFilter == null ? "الحالي" : null, true,
                v -> showGiveaways(null));
        row("نشطة", "active".equals(statusFilter) ? "الحالي" : null,
                true, v -> showGiveaways("active"));
        row("مكتملة", "completed".equals(statusFilter) ? "الحالي" : null,
                true, v -> showGiveaways("completed"));
        row("ملغاة", "cancelled".equals(statusFilter) ? "الحالي" : null,
                true, v -> showGiveaways("cancelled"));
        row("تدقيق السحوبات", null, false, v -> showGiveawayAudit());
        shadow();
        LinearLayout listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(listBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        rpc("admin_giveaway_stats", new JSONObject(),
                (rows, error) -> ui(() -> {
                    statsBox.removeAllViews();
                    JSONObject st = giveawayObject(rows);
                    if (st == null) {
                        detailRowInto(statsBox, "الإحصائيات",
                                error == null ? "غير متاحة الآن"
                                        : friendlyError(error), false);
                        return;
                    }
                    JSONObject cfg = st.optJSONObject("config");
                    if (cfg != null) {
                        currentConfig[0] = cfg;
                        enabled[0] = cfg.optBoolean(
                                "giveaways_enabled", false);
                        toggle.setTextAndCheck(enabled[0]
                                ? "السحوبات مفعّلة" : "السحوبات موقوفة",
                                enabled[0], true);
                        maxWinners.setText(String.valueOf(cfg.optLong(
                                "giveaway_max_winners", 100)));
                        maxDays.setText(String.valueOf(cfg.optLong(
                                "giveaway_max_days_ahead", 30)));
                        prizeExpiry.setText(String.valueOf(cfg.optLong(
                                "giveaway_prize_expiry_days", 90)));
                    }
                    detailRowInto(statsBox, "نشطة / مكتملة / ملغاة",
                            st.optLong("giveaways_active") + " / "
                                    + st.optLong("giveaways_completed")
                                    + " / "
                                    + st.optLong("giveaways_cancelled"),
                            true);
                    detailRowInto(statsBox, "مشاركون حاليون",
                            String.valueOf(st.optLong(
                                    "participants_entered")), true);
                    detailRowInto(statsBox, "جوائز صادرة / مستبدلة",
                            st.optLong("prizes_issued") + " / "
                                    + st.optLong("prizes_redeemed"),
                            true);
                    detailRowInto(statsBox, "نجوم محجوزة الآن",
                            st.optLong("giveaway_escrow_held_stars")
                                    + " نجمة", false);
                }));
        rpc("admin_giveaways_list",
                obj("p_status", statusFilter == null
                                ? JSONObject.NULL : statusFilter,
                        "p_limit", 100),
                (rows, error) -> ui(() -> {
                    listBox.removeAllViews();
                    JSONArray list = giveawayArray(rows);
                    if (list == null || list.length() == 0) {
                        TextInfoPrivacyCell empty =
                                new TextInfoPrivacyCell(this);
                        empty.setText(error != null
                                ? "تعذّر تحميل السحوبات: "
                                        + friendlyError(error)
                                : "لا توجد سحوبات في هذا التصنيف");
                        addTo(listBox, empty);
                        return;
                    }
                    for (int i = 0; i < list.length(); i++) {
                        JSONObject g = list.optJSONObject(i);
                        if (g == null) continue;
                        final JSONObject giveaway = g;
                        String chat = g.optString("chat_title", "قناة");
                        String username = g.optString("chat_username", "");
                        if (!username.isEmpty()
                                && !"null".equals(username)) {
                            chat += " (@" + username + ")";
                        }
                        String title = chat + " — "
                                + giveawayStatusLabel(
                                        g.optString("status"));
                        String value = g.optLong("winners_count")
                                + " فائز × " + g.optLong("premium_days")
                                + " يوم Premium • مشاركون "
                                + g.optLong("participants_count")
                                + "\nينتهي: "
                                + giveawayDate(g.optString("ends_at"))
                                + (g.optBoolean("channel_enabled", true)
                                        ? "" : " • القناة موقوفة");
                        TextDetailSettingsCell cell =
                                new TextDetailSettingsCell(this);
                        cell.setBackgroundColor(Theme.getColor(
                                Theme.key_windowBackgroundWhite));
                        cell.setTextAndValue(title, value,
                                i < list.length() - 1);
                        cell.setBackground(
                                Theme.getSelectorDrawable(false));
                        cell.setOnClickListener(v -> giveawayDetail(
                                giveaway.optString("id")));
                        addTo(listBox, cell);
                    }
                }));
    }

    private void showGiveawayAudit() {
        listScreen("تدقيق السحوبات", "flash_economy_events",
                "select=action,target_type,target_id,details,created_at"
                        + "&action=like.giveaway%25"
                        + "&order=created_at.desc&limit=100",
                a -> a.optString("action") + " | "
                        + giveawayDate(a.optString("created_at")),
                a -> new AlertDialog.Builder(this)
                        .setTitle(a.optString("action"))
                        .setMessage(a.optString("target_type") + " • "
                                + a.optString("target_id") + "\n"
                                + a.optString("created_at") + "\n"
                                + String.valueOf(
                                        a.optJSONObject("details")))
                        .setPositiveButton("حسنًا", null).show());
    }

    private void giveawayDetail(String giveawayId) {
        screen("تفاصيل السحب", true);
        header("السحب");
        LinearLayout detailBox = new LinearLayout(this);
        detailBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(detailBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        detailRowInto(detailBox, "الحالة", "جارٍ التحميل…", false);
        shadow();
        header("إجراءات");
        LinearLayout actionsBox = new LinearLayout(this);
        actionsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(actionsBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        header("المشاركون والفائزون");
        LinearLayout participantsBox = new LinearLayout(this);
        participantsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(participantsBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        header("الجوائز");
        LinearLayout prizesBox = new LinearLayout(this);
        prizesBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(prizesBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        header("التدقيق");
        LinearLayout eventsBox = new LinearLayout(this);
        eventsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(eventsBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        rpc("admin_giveaway_detail", obj("p_giveaway", giveawayId),
                (rows, error) -> ui(() -> {
                    JSONObject g = giveawayObject(rows);
                    detailBox.removeAllViews();
                    actionsBox.removeAllViews();
                    participantsBox.removeAllViews();
                    prizesBox.removeAllViews();
                    eventsBox.removeAllViews();
                    if (g == null) {
                        detailRowInto(detailBox, "التفاصيل",
                                error == null ? "غير متاحة الآن"
                                        : friendlyError(error), false);
                        return;
                    }
                    String chat = g.optString("chat_title", "قناة");
                    String chatUsername = g.optString(
                            "chat_username", "");
                    if (!chatUsername.isEmpty()
                            && !"null".equals(chatUsername)) {
                        chat += " (@" + chatUsername + ")";
                    }
                    final String chatLabel = chat;
                    String creator = g.optString("creator_username", "");
                    detailRowInto(detailBox, "القناة", chat, true);
                    detailRowInto(detailBox, "المنشئ",
                            creator.isEmpty() || "null".equals(creator)
                                    ? "—" : "@" + creator, true);
                    detailRowInto(detailBox, "الحالة",
                            giveawayStatusLabel(g.optString("status")),
                            true);
                    detailRowInto(detailBox, "الجائزة",
                            g.optLong("winners_count") + " فائز × "
                                    + g.optLong("premium_days")
                                    + " يوم Premium", true);
                    detailRowInto(detailBox, "المشتركون",
                            g.optBoolean("only_new_subscribers")
                                    ? "الجدد فقط" : "كل المشتركين",
                            true);
                    detailRowInto(detailBox, "إظهار الفائزين",
                            g.optBoolean("winners_are_visible", true)
                                    ? "ظاهرون" : "مخفيون", true);
                    String prize = g.optString("prize_description", "");
                    if (!prize.isEmpty() && !"null".equals(prize)) {
                        detailRowInto(detailBox, "جائزة إضافية",
                                prize, true);
                    }
                    detailRowInto(detailBox, "النجوم",
                            "الإجمالي " + g.optLong("stars_total")
                                    + " • المحجوز الآن "
                                    + g.optLong("stars_escrowed"), true);
                    detailRowInto(detailBox, "البداية / النهاية",
                            giveawayDate(g.optString("created_at"))
                                    + " ← "
                                    + giveawayDate(
                                            g.optString("ends_at")),
                            true);
                    if (!g.isNull("drawn_at")) {
                        detailRowInto(detailBox, "وقت السحب",
                                giveawayDate(g.optString("drawn_at"))
                                        + " • فائزون مسحوبون "
                                        + g.optLong("winners_drawn"),
                                true);
                    }
                    String cancelReason = g.optString(
                            "cancel_reason", "");
                    if (!cancelReason.isEmpty()
                            && !"null".equals(cancelReason)) {
                        detailRowInto(detailBox, "سبب الإلغاء",
                                cancelReason, true);
                    }
                    detailRowInto(detailBox, "سحوبات هذه القناة",
                            g.optBoolean("channel_enabled", true)
                                    ? "مفعّلة" : "موقوفة", false);

                    LinearLayout saved = root;
                    root = actionsBox;
                    final EditTextBoldCursor[] reason =
                            new EditTextBoldCursor[1];
                    if ("active".equals(g.optString("status"))) {
                        reason[0] = field("سبب الإيقاف (اختياري)",
                                false);
                        row("إيقاف السحب واسترداد الحجز كاملًا",
                                null, true, v -> confirmSummary(
                                        "إيقاف هذا السحب",
                                        new String[]{"القناة", "الحجز",
                                                "الأثر"},
                                        new String[]{chatLabel,
                                                g.optLong("stars_escrowed")
                                                        + " نجمة",
                                                "يُلغى السحب وتعود النجوم المحجوزة إلى المنشئ ويُسجَّل في التدقيق"},
                                        "إيقاف واسترداد", true,
                                        () -> rpc("flash_giveaway_cancel",
                                                obj("p_giveaway",
                                                        giveawayId,
                                                        "p_reason",
                                                        reason[0] == null
                                                                ? JSONObject.NULL
                                                                : reason[0].getText()
                                                                        .toString()
                                                                        .trim()),
                                                (r2, e2) -> ui(() -> {
                                                    toast(e2 == null
                                                            ? "أُوقف السحب واستُرد الحجز"
                                                            : friendlyError(e2));
                                                    if (e2 == null) {
                                                        giveawayDetail(
                                                                giveawayId);
                                                    }
                                                }))));
                    }
                    boolean channelEnabled = g.optBoolean(
                            "channel_enabled", true);
                    row(channelEnabled
                                    ? "إيقاف سحوبات هذه القناة"
                                    : "تفعيل سحوبات هذه القناة",
                            null, true, v -> confirmSummary(
                                    channelEnabled
                                            ? "إيقاف سحوبات القناة"
                                            : "تفعيل سحوبات القناة",
                                    new String[]{"القناة", "الأثر"},
                                    new String[]{chatLabel, channelEnabled
                                            ? "لن يستطيع مسؤولوها بدء سحب جديد حتى التفعيل"
                                            : "يستطيع مسؤولوها بدء السحوبات من جديد"},
                                    channelEnabled ? "إيقاف" : "تفعيل",
                                    channelEnabled,
                                    () -> rpc(
                                            "admin_giveaway_set_channel_enabled",
                                            obj("p_chat",
                                                    g.optString("chat_id"),
                                                    "p_enabled",
                                                    !channelEnabled),
                                            (r2, e2) -> ui(() -> {
                                                toast(e2 == null
                                                        ? "حُفظ إعداد القناة"
                                                        : friendlyError(e2));
                                                if (e2 == null) {
                                                    giveawayDetail(
                                                            giveawayId);
                                                }
                                            }))));
                    if ("completed".equals(g.optString("status"))) {
                        row("إلغاء الجوائز غير المستبدلة (المالك فقط)",
                                null, false, v -> confirmSummary(
                                        "إلغاء الجوائز غير المستبدلة",
                                        new String[]{"القناة", "الأثر"},
                                        new String[]{chatLabel,
                                                "تصبح الجوائز الصادرة غير قابلة للاستبدال ويُسجَّل في التدقيق"},
                                        "إلغاء الجوائز", true,
                                        () -> rpc(
                                                "admin_giveaway_revoke_prizes",
                                                obj("p_giveaway",
                                                        giveawayId,
                                                        "p_reason",
                                                        "admin_revoke"),
                                                (r2, e2) -> ui(() -> {
                                                    toast(e2 == null
                                                            ? "أُلغيت الجوائز غير المستبدلة"
                                                            : friendlyError(e2));
                                                    if (e2 == null) {
                                                        giveawayDetail(
                                                                giveawayId);
                                                    }
                                                }))));
                    }
                    root = saved;

                    JSONArray participants = g.optJSONArray(
                            "participants");
                    if (participants == null
                            || participants.length() == 0) {
                        TextInfoPrivacyCell empty =
                                new TextInfoPrivacyCell(this);
                        empty.setText("لا يوجد مشاركون بعد");
                        addTo(participantsBox, empty);
                    } else {
                        for (int i = 0; i < participants.length(); i++) {
                            JSONObject p = participants.optJSONObject(i);
                            if (p == null) continue;
                            String username = p.optString("username", "");
                            String name = p.optString("display_name", "");
                            if (name.isEmpty() || "null".equals(name)) {
                                name = username.isEmpty()
                                        ? "مستخدم" : "@" + username;
                            } else if (!username.isEmpty()
                                    && !"null".equals(username)) {
                                name += " (@" + username + ")";
                            }
                            detailRowInto(participantsBox, name,
                                    giveawayParticipantLabel(
                                            p.optString("status"))
                                            + " • دخل "
                                            + giveawayDate(p.optString(
                                                    "entered_at")),
                                    i < participants.length() - 1);
                        }
                    }
                    JSONArray prizes = g.optJSONArray("prizes");
                    if (prizes == null || prizes.length() == 0) {
                        TextInfoPrivacyCell empty =
                                new TextInfoPrivacyCell(this);
                        empty.setText("لا توجد جوائز صادرة بعد");
                        addTo(prizesBox, empty);
                    } else {
                        for (int i = 0; i < prizes.length(); i++) {
                            JSONObject p = prizes.optJSONObject(i);
                            if (p == null) continue;
                            String winner = p.optString(
                                    "winner_username", "");
                            detailRowInto(prizesBox,
                                    winner.isEmpty()
                                            || "null".equals(winner)
                                            ? "فائز" : "@" + winner,
                                    p.optLong("premium_days")
                                            + " يوم Premium • "
                                            + giveawayPrizeLabel(
                                                    p.optString("status"))
                                            + "\nتنتهي: "
                                            + giveawayDate(p.optString(
                                                    "expires_at"))
                                            + (p.isNull("redeemed_at") ? ""
                                                    : " • استُبدلت: "
                                                            + giveawayDate(
                                                                    p.optString(
                                                                            "redeemed_at"))),
                                    i < prizes.length() - 1);
                        }
                    }
                    JSONArray events = g.optJSONArray("events");
                    if (events == null || events.length() == 0) {
                        TextInfoPrivacyCell empty =
                                new TextInfoPrivacyCell(this);
                        empty.setText("لا توجد أحداث تدقيق بعد");
                        addTo(eventsBox, empty);
                    } else {
                        for (int i = 0; i < events.length(); i++) {
                            JSONObject e = events.optJSONObject(i);
                            if (e == null) continue;
                            detailRowInto(eventsBox,
                                    e.optString("action"),
                                    giveawayDate(e.optString(
                                            "created_at")),
                                    i < events.length() - 1);
                        }
                    }
                }));
    }

    private void showAudit() {
        listScreen("سجل التدقيق", "admin_audit_log",
                "select=id,action,target_type,target_id,details,created_at&order=created_at.desc&limit=50",
                a -> a.optString("action") + " | " + a.optString("target_type")
                        + " | " + a.optString("created_at"),
                a -> new AlertDialog.Builder(this)
                        .setTitle(a.optString("action"))
                        .setMessage(a.optString("target_type") + " • "
                                + a.optString("target_id") + "\n"
                                + a.optString("created_at") + "\n"
                                + String.valueOf(a.optJSONObject("details")))
                        .setPositiveButton("حسنًا", null).show());
    }

    private void confirmConfig(String title, String detail, Runnable action) {
        confirmSummary(title,
                new String[]{"القسم", "التغيير"},
                new String[]{title, detail},
                "حفظ", false, action);
    }

    // ---------- calls / live / transcription / translation (v23) ----------
    // Original Telegram cells only. Provider API keys are NEVER entered
    // here or in chat: they go in Supabase Edge Function secrets. TURN
    // username/credential go to the private server table via the
    // owner-only RPC and are never shown back.
    private void showCallsAi() {
        screen("المكالمات واللايف والذكاء", true);
        TextDetailSettingsCell status = new TextDetailSettingsCell(this);
        status.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        status.setTextAndValue("الحالة", "…", false);
        root.addView(status, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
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
                    String url = u.trim();
                    if (url.isEmpty()) continue;
                    if (!url.startsWith("turn:") && !url.startsWith("turns:")) {
                        toast("رابط TURN يجب أن يبدأ بـ turn: أو turns:"); return;
                    }
                    urls.put(url);
                }
                if (urls.length() == 0) {
                    toast("أدخل رابط TURN واحدًا على الأقل"); return;
                }
                JSONObject p = new JSONObject().put("turn_urls", urls);
                String user = turnUser.getText().toString().trim();
                String pass = turnPass.getText().toString().trim();
                if (!user.isEmpty()) p.put("turn_username", user);
                if (!pass.isEmpty()) p.put("turn_credential", pass);
                confirmConfig("إعداد TURN",
                        "روابط TURN: " + turnUrls.getText().toString().trim(),
                        () -> rpcDone("admin_set_call_config", obj("p", p)));
                turnPass.setText("");
            } catch (Exception e) { toast("راجع القيم"); }
        });
        EditTextBoldCursor sfuUrl = field("رابط SFU (wss://…)", false);
        row("مزود SFU", null, true, v -> sheet("مزود SFU",
                new String[]{"بدون (مغلق)", "LiveKit", "mediasoup", "Cloudflare", "مخصص"},
                (d, w) -> {
                    String[] providers = {"none", "livekit", "mediasoup", "cloudflare", "custom"};
                    if (w != 0 && !sfuUrl.getText().toString().trim().startsWith("wss://")) {
                        toast("رابط SFU يجب أن يبدأ بـ wss://"); return;
                    }
                    try {
                        JSONObject p = new JSONObject()
                                .put("sfu_provider", providers[w])
                                .put("sfu_url", sfuUrl.getText().toString().trim());
                        confirmConfig("مزود SFU للمكالمات الجماعية واللايف",
                                providers[w] + " — " + sfuUrl.getText().toString().trim(),
                                () -> rpcDone("admin_set_call_config", obj("p", p)));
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
                        JSONObject p = new JSONObject().put("transcribe", t);
                        confirmConfig("التفريغ الصوتي",
                                w == 0 ? "تفعيل Groq Whisper" : "إيقاف التفريغ",
                                () -> rpcDone("admin_set_ai_config",
                                        obj("p", p)));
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
                        JSONObject p = new JSONObject().put("translate", t);
                        confirmConfig("الترجمة",
                                providers[w] + (w != 3 ? " — مفعّلة" : " — متوقفة"),
                                () -> rpcDone("admin_set_ai_config",
                                        obj("p", p)));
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
                confirmConfig("حصص التفريغ والترجمة اليومية",
                        "ستُحفظ الحصص المدخلة فقط دون تغيير المزوّد أو التفعيل",
                        () -> rpcDone("admin_set_ai_config", obj("p", p)));
            } catch (Exception e) { toast("راجع الأرقام"); }
        });
        shadow();
        rpc("admin_ai_usage", new JSONObject(), (rows, error) -> ui(() -> {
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
        rpc("get_call_config", new JSONObject(), (rows, error) -> ui(() -> {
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
        rpc("admin_status", new JSONObject(), (rows, error) -> ui(() -> {
            screen("حالة السيرفر والإيرادات والتخزين", true);
            if (rows == null || rows.length() == 0) {
                info(friendlyError(error));
                shadow();
                return;
            }
            JSONObject st = rows.optJSONObject(0);
            if (st == null) { info("لا توجد بيانات."); shadow(); return; }
            header("المستخدمون والمحتوى");
            detailRow("المستخدمون", String.valueOf(st.optLong("users")), true, null);
            detailRow("بريميوم / محظورون / مقيدون", st.optLong("premium_users") + " / "
                    + st.optLong("banned_users") + " / " + st.optLong("restricted_users"), true, null);
            detailRow("مجموعات / قنوات / رسائل", st.optLong("groups") + " / "
                    + st.optLong("channels") + " / " + st.optLong("messages"), true, null);
            detailRow("بلاغات مفتوحة", String.valueOf(st.optLong("open_reports")), false, null);
            shadow();
            header("البوتات");
            detailRow("بوتات / معلّقة", st.optLong("bots") + " / " + st.optLong("bots_suspended"), true, null);
            detailRow("تحديثات بوت معلّقة / فاشلة", st.optLong("bot_updates_pending")
                    + " / " + st.optLong("bot_updates_failed"), false, null);
            shadow();
            header("النجوم والهدايا (الإيرادات)");
            detailRow("نجوم متداولة لدى المستخدمين", String.valueOf(st.optLong("stars_outstanding")), true, null);
            detailRow("نجوم مشتراة (إيراد فعلي)", String.valueOf(st.optLong("stars_purchased_total")), true, null);
            detailRow("نجوم منحها الأدمن", String.valueOf(st.optLong("stars_admin_granted_total")), true, null);
            detailRow("هدايا منشورة / مصكوكة", st.optLong("gifts_published")
                    + " / " + st.optLong("gifts_minted"), true, null);
            detailRow("مزادات يوزرات نشطة", String.valueOf(st.optLong("auctions_active")), false, null);
            shadow();
            header("التخزين");
            detailRow("حجم قاعدة البيانات", (st.optLong("db_size_bytes") / 1048576) + " MB", true, null);
            JSONArray storage = st.optJSONArray("storage");
            if (storage != null) for (int i = 0; i < storage.length(); i++) {
                JSONObject b = storage.optJSONObject(i);
                if (b != null) detailRow("bucket: " + b.optString("bucket"),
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
                (rows, error) -> ui(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject c = rows.optJSONObject(i);
                        if (c == null) continue;
                        if ("premium_plans".equals(c.optString("key")))
                            premium.setText(c.optString("value"));
                        else if ("stars_packages".equals(c.optString("key")))
                            stars.setText(c.optString("value"));
                    }
                    shadow();
                }));
    }

    private void savePricing(String key, EditTextBoldCursor field) {
        try {
            JSONArray value = new JSONArray(field.getText().toString().trim());
            for (int i = 0; i < value.length(); i++) {
                JSONObject item = value.optJSONObject(i);
                boolean ok = item != null && ("premium_plans".equals(key)
                        ? item.optLong("days") > 0 && item.optLong("stars") > 0
                        : item.optLong("stars") > 0
                                && item.optDouble("price_egp") > 0);
                if (!ok) { toast("راجع الأسعار: كل القيم يجب أن تكون أرقامًا موجبة"); return; }
            }
            confirmSummary("حفظ الأسعار",
                    new String[]{"القسم", "عدد الخطط/الحزم", "المحتوى"},
                    new String[]{"premium_plans".equals(key)
                                    ? "خطط البريميوم" : "حزم النجوم",
                            String.valueOf(value.length()),
                            "ستحل محل الأسعار الحالية"},
                    "حفظ الأسعار", false,
                    () -> rpcDone("admin_set_pricing",
                            obj("p_key", key, "p_value", value)));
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
                String name = username.getText().toString().trim().toLowerCase()
                        .replace("@", "");
                if (!checkUsername(name)) return;
                long bid = Long.parseLong(minBid.getText().toString().trim());
                int h = Integer.parseInt(hours.getText().toString().trim());
                if (bid <= 0) { toast("أقل مزايدة يجب أن تكون أكبر من صفر"); return; }
                if (h < 1 || h > 720) { toast("المدة من ساعة إلى 720 ساعة"); return; }
                confirmPreview("بدء مزاد يوزرنيم", null,
                        usernamePreview(name, bid, "مزاد لمدة " + h + " ساعة"),
                        "بدء المزاد", false,
                        () -> rpcDone("admin_create_username_auction", obj(
                                "p_username", name, "p_min_bid", bid,
                                "p_hours", h)));
            } catch (Exception e) { toast("راجع الأرقام"); }
        });
        shadow();
        header("المزادات الحالية");
        select("username_auctions", "select=id,username,status,ends_at,min_bid_stars,current_bid_stars,created_at&order=created_at.desc&limit=50",
                (rows, error) -> ui(() -> {
                    if (rows != null) for (int i = 0; i < rows.length(); i++) {
                        JSONObject a = rows.optJSONObject(i);
                        if (a != null) row("@" + a.optString("username"),
                                a.optString("status") + " | الحالي "
                                        + a.optLong("current_bid_stars") + " نجمة",
                                i < rows.length() - 1,
                                v -> sheet("@" + a.optString("username"), new String[]{
                                                "إنهاء وتسليم للفائز (المالك فقط)",
                                                "إلغاء المزاد (المالك فقط)"},
                                        (d, w) -> confirmPreview(
                                                w == 0 ? "تسليم اليوزرنيم للفائز"
                                                        : "إلغاء المزاد",
                                                null,
                                                usernamePreview(a.optString("username"),
                                                        a.optLong("current_bid_stars"),
                                                        w == 0 ? "يُسلَّم للفائز"
                                                                : "يُلغى المزاد"),
                                                w == 0 ? "إنهاء وتسليم" : "إلغاء المزاد",
                                                w != 0,
                                                () -> rpcDone(w == 0
                                                                ? "admin_settle_username_auction"
                                                                : "admin_cancel_username_auction",
                                                        obj("p_auction",
                                                                a.optString("id"))))));
                    }
                    shadow();
                }));
    }

    private void transferUsername(String username) {
        screen("نقل @" + username, true);
        header("معاينة اليوزرنيم");
        addTo(root, usernamePreview(username, 0,
                "سيُمنح كيوزر إضافي — اليوزر الأساسي للمستخدم لن يتغيّر"));
        shadow();
        header("اختر المستخدم المستلم — سيؤكد قبل التنفيذ");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        select("profiles", "select=id,username,display_name,avatar_url,is_verified,"
                        + "is_official,is_premium,is_scam,is_fake,is_banned,role"
                        + "&order=created_at.desc&limit=50",
                (rows, error) -> ui(() -> {
                    box.removeAllViews();
                    if (rows == null) return;
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject u = rows.optJSONObject(i);
                        if (u == null) continue;
                        final JSONObject user = u;
                        addPeerRow(box, tlUser(user, false),
                                user.optString("display_name", ""), userStatus(user),
                                i < rows.length() - 1,
                                v -> confirmPreview("نقل اليوزرنيم",
                                        userPreview(user),
                                        userPreview(cloneWith(user,
                                                "username", username)),
                                        "منح @" + username + " كيوزر إضافي إلى "
                                                + user.optString("display_name", "")
                                                + " (الأساسي @" + user.optString("username", "")
                                                + " يبقى أولًا)",
                                        false,
                                        () -> rpcDone("admin_grant_username",
                                                obj("p_username", username,
                                                        "p_to_user",
                                                        user.optString("id")))));
                    }
                }));
    }

    private interface AmountCb { void run(long amount); }

    // ---------- star rating / level (v65): spender level badge on
    // the original profile header; points + thresholds Admin-owned.
    private void showUserRating(JSONObject u) {
        screen("تقييم النجوم", true);
        info("المستوى يرتفع بإنفاق النجوم على الهدايا (مباشرة 100٪، إعادة بيع 20٪)، وينخفض عند تحويل هدية لنجوم (-85٪) أو الاسترداد (-10 أضعاف). استلام هدية لا يرفع مستوى المستلم.");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        detailRowInto(box, "المستوى", "…", true);
        rpc("flash_star_rating", obj("p_user", u.optString("id")),
                (rows, error) -> ui(() -> {
                    box.removeAllViews();
                    JSONObject r = rows != null && rows.length() > 0
                            ? rows.optJSONObject(0) : null;
                    if (error != null || r == null) {
                        detailRowInto(box, "المستوى",
                                "تعذّر التحميل", false);
                        return;
                    }
                    detailRowInto(box, "المستوى",
                            String.valueOf(r.optInt("level")), true);
                    detailRowInto(box, "النقاط",
                            String.valueOf(r.optLong("stars")), true);
                    detailRowInto(box, "المستوى التالي عند",
                            r.isNull("next_level_stars") ? "-"
                                    : String.valueOf(
                                            r.optLong("next_level_stars")),
                            false);
                }));
        shadow();
        row("تعيين النقاط يدويًا", null, false, v -> customAmount(
                "نقاط التقييم (يمكن أن تكون سالبة)", points ->
                        confirmSummary("تعيين نقاط التقييم",
                            new String[]{"المستخدم", "النقاط"},
                            new String[]{u.optString("display_name", ""),
                                    String.valueOf(points)},
                            "تنفيذ", points < 0,
                            () -> rpcDone("admin_set_rating_points",
                                    obj("p_user", u.optString("id"),
                                        "p_points", points,
                                        "p_reason", "admin")))));
        shadow();
    }

    private void showRatingConfig() {
        screen("تقييم النجوم والمستويات", true);
        info("حدود المستويات بالنقاط مفصولة بفواصل، مثال: 1,5000,12000. التغيير يسري فورًا على كل البروفايلات.");
        EditTextBoldCursor thresholds =
                field("حدود المستويات", false);
        rpc("flash_rating_config", obj(), (rows, error) -> ui(() -> {
            JSONObject cfg = rows != null && rows.length() > 0
                    ? rows.optJSONObject(0) : null;
            JSONArray th = cfg == null ? null
                    : cfg.optJSONArray("thresholds");
            if (th != null) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < th.length(); i++) {
                    if (i > 0) sb.append(",");
                    sb.append(th.optLong(i));
                }
                thresholds.setText(sb.toString());
            }
        }));
        row("حفظ الحدود", null, false, v -> {
            try {
                JSONArray th = new JSONArray();
                long prev = -1;
                for (String part : thresholds.getText().toString()
                        .split(",")) {
                    long value = Long.parseLong(part.trim());
                    if (value <= prev) {
                        toast("الحدود يجب أن تكون متزايدة");
                        return;
                    }
                    prev = value;
                    th.put(value);
                }
                if (th.length() == 0) {
                    toast("أدخل حدًا واحدًا على الأقل");
                    return;
                }
                JSONObject cfg = obj("thresholds", th,
                        "step_after", 14000, "direct_pct", 100,
                        "resale_pct", 20, "paid_pct", 20,
                        "convert_pct", 85, "refund_mult", 10);
                rpcDone("admin_set_rating_config",
                        obj("p_config", cfg));
            } catch (Exception e) {
                toast("أدخل أرقامًا مفصولة بفواصل");
            }
        });
        shadow();
    }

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

    // ---------- freeze ban (v46): Admin-only controls, original cells.
    // Server enforces behind original main screens; no main-app screen
    // or design is added. Distinct from ban/restrict/SCAM/FAKE/closed.
    private String freezeScopeLabel(String scope) {
        switch (scope == null ? "" : scope) {
            case "account": return "تجميد الحساب";
            case "chat": return "تجميد المجموعة/القناة/المجتمع";
            case "bot": return "تجميد البوت";
            case "economy": return "تجميد الاقتصاد (نجوم وهدايا وسوق)";
            case "economy_global": return "تجميد الاقتصاد كله";
            default: return scope;
        }
    }

    private String freezeDurationLabel(int hours) {
        if (hours <= 0) return "دائم";
        if (hours < 24) return hours + " ساعة";
        if (hours % (24 * 30) == 0) return (hours / (24 * 30)) + " شهر";
        if (hours % (24 * 7) == 0) return (hours / (24 * 7)) + " أسبوع";
        if (hours % 24 == 0) return (hours / 24) + " يوم";
        return hours + " ساعة";
    }

    private String freezeCountdown(long seconds) {
        if (seconds < 0) return "دائم";
        long d = seconds / 86400, h = (seconds % 86400) / 3600,
                m = (seconds % 3600) / 60, sec = seconds % 60;
        return d + " يوم و" + h + " ساعة و" + m + " دقيقة و" + sec + " ثانية";
    }

    private void showFreezes() {
        screen("التجميد", true);
        header("الاقتصاد كله (المالك فقط)");
        row("تجميد الاقتصاد كله", null, true,
                v -> freezeForm("economy_global", null, "الاقتصاد كله"));
        row("حالة تجميد الاقتصاد كله والعدّاد", null, false,
                v -> freezeStatus("economy_global", null, "الاقتصاد كله"));
        shadow();
        header("التجميدات النشطة");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        root.addView(box, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        shadow();
        row("سجل التدقيق (يشمل التجميد وفكّه)", null, false,
                v -> showAudit());
        shadow();
        rpc("admin_list_freezes", obj("p_scope", JSONObject.NULL,
                "p_only_active", true), (rows, error) -> ui(() -> {
            box.removeAllViews();
            JSONArray list = rows != null && rows.length() > 0
                    && rows.optJSONArray(0) != null ? rows.optJSONArray(0)
                    : rows;
            if (list == null || list.length() == 0) {
                TextInfoPrivacyCell empty = new TextInfoPrivacyCell(this);
                empty.setText(error != null
                        ? "تعذّر التحميل — تأكد من تطبيق تحديث الخادم"
                        : "لا توجد تجميدات نشطة");
                addTo(box, empty);
                return;
            }
            for (int i = 0; i < list.length(); i++) {
                JSONObject f = list.optJSONObject(i);
                if (f == null) continue;
                final JSONObject freeze = f;
                String target = !f.isNull("target_user")
                        ? f.optString("target_user")
                        : !f.isNull("target_chat")
                        ? f.optString("target_chat")
                        : !f.isNull("target_bot")
                        ? f.optString("target_bot") : null;
                String label = freezeScopeLabel(f.optString("scope"))
                        + " • " + f.optString("target_label", "")
                        + " • " + (f.optBoolean("permanent") ? "دائم"
                        : "متبقٍ " + freezeCountdown(
                                f.optLong("remaining_seconds", -1)));
                TextDetailSettingsCell cell = new TextDetailSettingsCell(this);
                cell.setBackgroundColor(
                        Theme.getColor(Theme.key_windowBackgroundWhite));
                cell.setTextAndValue(label,
                        f.optString("reason", ""), i < list.length() - 1);
                cell.setOnClickListener(v -> freezeStatus(
                        freeze.optString("scope"), target,
                        freeze.optString("target_label", "")));
                cell.setBackground(Theme.getSelectorDrawable(false));
                addTo(box, cell);
            }
        }));
    }

    private void freezeForm(String scope, String targetId, String label) {
        screen(freezeScopeLabel(scope), true);
        header(label == null || label.isEmpty() ? freezeScopeLabel(scope)
                : label);
        info("التجميد منفصل عن الحظر والتقييد وSCAM/FAKE والإغلاق، "
                + "ولا يحذف أي بيانات. فكّ التجميد أو انتهاؤه يعيد "
                + "الحالة السابقة كما هي. لا يمكن تجميد المالك.");
        EditTextBoldCursor reason = field("سبب التجميد", false);
        int[] presets = {1, 24, 24 * 7, 24 * 30, 0};
        for (int i = 0; i < presets.length; i++) {
            final int hours = presets[i];
            TextSettingsCell cell = row("تجميد: "
                            + freezeDurationLabel(hours), null, true,
                    v -> confirmFreeze(scope, targetId, label, hours,
                            reason.getText().toString().trim()));
            if (hours == 0)
                cell.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        }
        EditTextBoldCursor custom = field("مدة مخصصة بالساعات", false);
        custom.setInputType(InputType.TYPE_CLASS_NUMBER);
        row("تجميد بالمدة المخصصة", null, false, v -> {
            try {
                int hours = Integer.parseInt(
                        custom.getText().toString().trim());
                if (hours < 1) { toast("راجع المدة بالساعات"); return; }
                confirmFreeze(scope, targetId, label, hours,
                        reason.getText().toString().trim());
            } catch (Exception e) { toast("راجع المدة بالساعات"); }
        });
        shadow();
    }

    private void confirmFreeze(String scope, String targetId, String label,
                               int hours, String reason) {
        confirmSummary(freezeScopeLabel(scope),
                new String[]{"الهدف", "النوع", "المدة", "السبب"},
                new String[]{label == null ? "" : label,
                        freezeScopeLabel(scope),
                        freezeDurationLabel(hours),
                        reason.isEmpty() ? "—" : reason},
                "تنفيذ التجميد", true,
                () -> rpc("admin_freeze", obj("p_scope", scope,
                        "p_target", targetId == null
                                ? JSONObject.NULL : targetId,
                        "p_hours", hours, "p_reason", reason),
                        (rows, error) -> ui(() -> {
                            if (error != null) toast(friendlyError(error));
                            else {
                                toast("تم التجميد على السيرفر");
                                freezeStatus(scope, targetId, label);
                            }
                        })));
    }

    private int freezeGen;

    private void freezeStatus(String scope, String targetId, String label) {
        screen("حالة التجميد", true);
        info("جارٍ التحميل…");
        final int gen = ++freezeGen;
        rpc("admin_freeze_status_for", obj("p_scope", scope,
                "p_target", targetId == null ? JSONObject.NULL : targetId),
                (rows, error) -> ui(() -> {
                    if (gen != freezeGen) return;
                    JSONObject f = rows != null && rows.length() > 0
                            ? rows.optJSONObject(0) : null;
                    screen("حالة التجميد", true);
                    header(label == null || label.isEmpty()
                            ? freezeScopeLabel(scope) : label);
                    if (f == null || !f.optBoolean("active")) {
                        info(error != null ? "تعذّر التحميل"
                                : "لا يوجد تجميد نشط على هذا الهدف.");
                        row(freezeScopeLabel(scope), null, false,
                                v -> freezeForm(scope, targetId, label));
                        shadow();
                        return;
                    }
                    final String freezeId = f.optString("id");
                    detailRow("النوع", freezeScopeLabel(scope), true, null);
                    detailRow("السبب", f.optString("reason", "—"), true,
                            null);
                    detailRow("البدء", f.optString("starts_at", ""), true,
                            null);
                    detailRow("الانتهاء", f.optBoolean("permanent")
                            ? "دائم" : f.optString("ends_at", ""), true,
                            null);
                    TextDetailSettingsCell countdown =
                            new TextDetailSettingsCell(this);
                    countdown.setBackgroundColor(Theme.getColor(
                            Theme.key_windowBackgroundWhite));
                    final long[] remaining = {f.optBoolean("permanent")
                            ? -1 : f.optLong("remaining_seconds", -1)};
                    countdown.setTextAndValue("المتبقي",
                            freezeCountdown(remaining[0]), false);
                    root.addView(countdown, LayoutHelper.createLinear(
                            LayoutHelper.MATCH_PARENT,
                            LayoutHelper.WRAP_CONTENT));
                    if (remaining[0] > 0) {
                        android.os.Handler handler =
                                new android.os.Handler(
                                        android.os.Looper.getMainLooper());
                        Runnable tick = new Runnable() {
                            @Override public void run() {
                                if (gen != freezeGen
                                        || countdown.getParent() == null)
                                    return;
                                remaining[0] = Math.max(0, remaining[0] - 1);
                                countdown.setTextAndValue("المتبقي",
                                        freezeCountdown(remaining[0]),
                                        false);
                                if (remaining[0] > 0)
                                    handler.postDelayed(this, 1000);
                            }
                        };
                        handler.postDelayed(tick, 1000);
                    }
                    shadow();
                    header("التمديد والتقصير");
                    row("تمديد يوم", null, true, v -> adjustFreeze(
                            freezeId, scope, targetId, label, 24, null,
                            false));
                    row("تمديد أسبوع", null, true, v -> adjustFreeze(
                            freezeId, scope, targetId, label, 24 * 7, null,
                            false));
                    row("تقصير يوم", null, true, v -> adjustFreeze(
                            freezeId, scope, targetId, label, -24, null,
                            false));
                    row("تعيين المتبقي (ساعات مخصصة)", null, true,
                            v -> customAmount("المتبقي بالساعات", hours -> {
                                if (hours < 1) {
                                    toast("راجع المدة بالساعات"); return;
                                }
                                adjustFreeze(freezeId, scope, targetId,
                                        label, null, (int) hours, false);
                            }));
                    row("جعله دائمًا", null, false, v -> adjustFreeze(
                            freezeId, scope, targetId, label, null, null,
                            true));
                    shadow();
                    TextSettingsCell unfreeze = row("فكّ التجميد", null,
                            false, v -> confirmSummary("فكّ التجميد",
                                    new String[]{"الهدف", "النوع"},
                                    new String[]{label == null ? "" : label,
                                            freezeScopeLabel(scope)},
                                    "فكّ التجميد", false,
                                    () -> rpc("admin_unfreeze",
                                            obj("p_freeze", freezeId,
                                                    "p_reason",
                                                    "admin unfreeze"),
                                            (r2, e2) -> ui(() -> {
                                                if (e2 != null)
                                                    toast(friendlyError(e2));
                                                else {
                                                    toast("تم فكّ التجميد");
                                                    freezeStatus(scope,
                                                            targetId, label);
                                                }
                                            }))));
                    unfreeze.setTextColor(
                            Theme.getColor(Theme.key_text_RedRegular));
                    shadow();
                    row("سجل التدقيق", null, false, v -> showAudit());
                    shadow();
                }));
    }

    private void adjustFreeze(String freezeId, String scope, String targetId,
                              String label, Integer deltaHours,
                              Integer setHours, boolean permanent) {
        confirmSummary("تعديل التجميد",
                new String[]{"الهدف", "التعديل"},
                new String[]{label == null ? "" : label,
                        permanent ? "دائم"
                                : setHours != null
                                ? "المتبقي " + freezeDurationLabel(setHours)
                                : (deltaHours > 0 ? "تمديد " : "تقصير ")
                                + freezeDurationLabel(Math.abs(deltaHours))},
                "تنفيذ", permanent,
                () -> rpc("admin_adjust_freeze", obj("p_freeze", freezeId,
                        "p_delta_hours", deltaHours == null
                                ? JSONObject.NULL : deltaHours,
                        "p_set_hours", setHours == null
                                ? JSONObject.NULL : setHours,
                        "p_make_permanent", permanent,
                        "p_reason", JSONObject.NULL),
                        (rows, error) -> ui(() -> {
                            if (error != null) toast(friendlyError(error));
                            else {
                                toast("تم تعديل التجميد");
                                freezeStatus(scope, targetId, label);
                            }
                        })));
    }

    private void freezePermissionForm(JSONObject u) {
        screen("صلاحيات التجميد", true);
        header(u.optString("display_name", ""));
        info("المالك فقط يمنحها. بلا منح صريح: المسؤول المعيّن يجمّد "
                + "حسابًا/مجموعة/بوتًا مؤقتًا حتى أسبوع فقط، ولا اقتصاد "
                + "ولا دائم. المنح الصريح هنا هو الحد الدقيق.");
        String[] labels = {
                "حساب + مجموعة/قناة/مجتمع + بوت — حتى أسبوع",
                "الكل عدا الاقتصاد العام — حتى شهر، بلا دائم",
                "الكل عدا الاقتصاد العام — مع الدائم",
                "إلغاء كل صلاحيات التجميد"};
        for (int i = 0; i < labels.length; i++) {
            final int w = i;
            row(labels[i], null, i < labels.length - 1,
                    v -> confirmSummary("صلاحيات التجميد",
                            new String[]{"المسؤول", "الصلاحية"},
                            new String[]{u.optString("display_name", ""),
                                    labels[w]},
                            "تنفيذ", w == 3,
                            () -> rpcDone("admin_set_freeze_permission",
                                    obj("p_user", u.optString("id"),
                                            "p_account", w != 3,
                                            "p_chat", w != 3,
                                            "p_bot", w != 3,
                                            "p_economy", w == 1 || w == 2,
                                            "p_permanent", w == 2,
                                            "p_max_hours", w == 0 ? 168
                                                    : w == 1 ? 720
                                                    : JSONObject.NULL))));
        }
        shadow();
    }


    private void restrictUser(JSONObject u) {
        screen("تقييد مؤقت: " + u.optString("display_name"), true);
        addTo(root, userPreview(u));
        shadow();
        EditTextBoldCursor hours = field("المدة بالساعات", false);
        hours.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditTextBoldCursor reason = field("السبب", false);
        row("تقييد: منع الإرسال والإنشاء", null, true,
                v -> confirmRestrict(u, hours, reason, false));
        row("تقييد: منع الإرسال فقط", null, false,
                v -> confirmRestrict(u, hours, reason, true));
        shadow();
    }

    private void confirmRestrict(JSONObject u, EditTextBoldCursor hours,
                                 EditTextBoldCursor reason, boolean canCreate) {
        try {
            int h = Integer.parseInt(hours.getText().toString().trim());
            if (h < 1 || h > 24 * 365) { toast("مدة التقييد من ساعة إلى سنة"); return; }
            confirmPreview("تقييد مؤقت", userPreview(u), null,
                    "تقييد " + h + " ساعة", true,
                    () -> rpcDone("admin_restrict_user", obj("p_user", u.optString("id"),
                            "p_hours", h,
                            "p_reason", reason.getText().toString().trim(),
                            "p_can_send", false, "p_can_create", canCreate)));
        } catch (Exception e) { toast("راجع المدة"); }
    }

    private void confirmDeleteAccount(JSONObject u) {
        screen("حذف الحساب نهائيًا", true);
        header("الحساب الذي سيُحذف — كما يظهر الآن");
        addTo(root, userPreview(u));
        shadow();
        info("سيُمحى الاسم واليوزرنيم والصورة والرقم، ويُحظر الدخول وتُقتل الجلسات. "
                + "الرسائل تبقى لدى الطرف الآخر. للمالك فقط ولا يمكن التراجع.");
        EditTextBoldCursor confirm = field("اكتب اليوزرنيم للتأكيد: @"
                + u.optString("username", ""), false);
        TextSettingsCell del = row("حذف الحساب الآن", null, false,
                v -> {
                    String typed = confirm.getText().toString().trim().replace("@", "");
                    String expected = u.optString("username", "");
                    if (!typed.equals(expected.isEmpty() ? u.optString("id") : expected)) {
                        toast("اكتب اليوزرنيم كما هو للتأكيد"); return;
                    }
                    confirmPreview("حذف الحساب نهائيًا", userPreview(u), null,
                        "حذف الحساب نهائيًا", true,
                        () -> rpcDone("admin_delete_account",
                                obj("p_user", u.optString("id"),
                                        "p_confirm", confirm.getText().toString()
                                                .trim().replace("@", ""))));
                });
        del.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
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

    /** Storage upload with the same expired-token contract as every
     *  other Admin request: refresh once, retry once, keep the session
     *  on transient failure. */
    private void uploadBytes(String path, byte[] bytes,
                             java.util.function.Consumer<String> done,
                             boolean retried) throws Exception {
        String sentToken = token;
        HttpURLConnection conn = (HttpURLConnection) new URL(
                BASE + "/storage/v1/object/content/" + path).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(60000);
        conn.setDoOutput(true);
        conn.setRequestProperty("apikey", KEY);
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("Content-Type", "application/octet-stream");
        conn.setRequestProperty("x-upsert", "true");
        try (OutputStream out = conn.getOutputStream()) { out.write(bytes); }
        int code = conn.getResponseCode();
        if (code >= 200 && code < 300) {
            done.accept(BASE + "/storage/v1/object/public/content/" + path);
        } else if (code == 401 && !retried && refreshToken != null) {
            int outcome = refreshSession(sentToken);
            if (outcome == REFRESH_OK) {
                uploadBytes(path, bytes, done, true);
            } else if (outcome == REFRESH_REJECTED) {
                ui(() -> endSession("انتهت الجلسة، سجّل الدخول من جديد"));
            } else {
                toast("فشل الرفع، حاول مرة أخرى");
            }
        } else {
            toast(code == 403 ? "ليست لديك صلاحية الرفع"
                    : "فشل الرفع، حاول مرة أخرى");
        }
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
                uploadBytes(path, bytes, done, false);
            } catch (Exception e) {
                toast(friendlyError(String.valueOf(e.getMessage())));
            }
        });
    }
}

















