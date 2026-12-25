/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.messenger;

import org.telegram.messenger.flash.FlashMapsProvider;
import org.telegram.messenger.flash.FlashCrashDiag;
import org.telegram.messenger.flash.FlashStartupHeal;
import org.telegram.messenger.simbinding.SimBindController;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.res.Configuration;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.os.Build;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.telephony.TelephonyManager;
import android.view.ViewGroup;

import androidx.annotation.NonNull;

import com.google.android.gms.common.ConnectionResult;
import com.google.android.gms.common.GooglePlayServicesUtil;

import org.json.JSONObject;
import org.telegram.messenger.utils.Choreographer60FpsContent;
import org.telegram.messenger.voip.VideoCapturerDevice;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.ForegroundDetector;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.IUpdateLayout;
import org.telegram.ui.LauncherIconController;

import java.io.File;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

public class ApplicationLoader extends Application {

    public static ApplicationLoader applicationLoaderInstance;

    @SuppressLint("StaticFieldLeak")
    public static volatile Context applicationContext;
    public static volatile NetworkInfo currentNetworkInfo;
    public static volatile Handler applicationHandler;

    private static ConnectivityManager connectivityManager;
    private static volatile boolean applicationInited = false;
    private static final AtomicBoolean postInitInProgress = new AtomicBoolean(false);
    private static volatile boolean applicationInitStarted = false;
    private static volatile  ConnectivityManager.NetworkCallback networkCallback;
    private static long lastNetworkCheckTypeTime;
    private static int lastKnownNetworkType = -1;

    public static long startTime;

    public static volatile boolean isScreenOn = false;
    public static volatile boolean mainInterfacePaused = true;
    public static volatile boolean mainInterfaceStopped = true;
    public static volatile boolean externalInterfacePaused = true;
    public static volatile boolean mainInterfacePausedStageQueue = true;
    public static boolean canDrawOverlays;
    public static volatile long mainInterfacePausedStageQueueTime;

    private static PushListenerController.IPushListenerServiceProvider pushProvider;
    private static IMapsProvider mapsProvider;
    private static ILocationServiceProvider locationServiceProvider;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        // Earliest app code in every process (main + isolated
        // :widgets): crash handler first, before providers,
        // heal/native/post-init. Main also harvests previous
        // native/widget exits and starts the upload here.
        applicationLoaderInstance = this;
        applicationContext = base;
        try {
            FlashCrashDiag.install(base);
        } catch (Throwable ignore) {
        }
        // Native load at the earliest choke point, before
        // providers/gate/dialog/heal/post-init. Only heal and
        // post-init may be deferred by the crash gate, never
        // native: Telegram UI classes touch native symbols in
        // their static init (23:08 crash).
        if (!org.telegram.utils.twidget.WidgetEngineService.isEngineProcess()) {
            try {
                NativeLoader.initNativeLibs(base);
                if (NativeLoader.isVerified()) {
                    ConnectionsManager.native_setJava(false);
                }
            } catch (Throwable ignore) {
            }
        }
    }

    public static ILocationServiceProvider getLocationServiceProvider() {
        if (locationServiceProvider == null) {
            locationServiceProvider = applicationLoaderInstance.onCreateLocationServiceProvider();
            locationServiceProvider.init(applicationContext);
        }
        return locationServiceProvider;
    }

    protected ILocationServiceProvider onCreateLocationServiceProvider() {
        return new GoogleLocationProvider();
    }

    public static IMapsProvider getMapsProvider() {
        if (mapsProvider == null) {
            mapsProvider = applicationLoaderInstance.onCreateMapsProvider();
        }
        return mapsProvider;
    }

    protected IMapsProvider onCreateMapsProvider() {
        // No Google Maps API key ships in this build (no
        // com.google.android.geo.API_KEY meta-data), so the Google
        // provider rendered a permanently blank map in the Location
        // tab. Use the keyless OSM provider behind the same original
        // screens; if a real key is ever added to the manifest, the
        // original Google provider takes over again automatically.
        try {
            ApplicationInfo info = getPackageManager().getApplicationInfo(
                    getPackageName(),
                    android.content.pm.PackageManager.GET_META_DATA);
            String key = info.metaData == null ? null
                    : info.metaData.getString(
                            "com.google.android.geo.API_KEY");
            if (key != null && !key.trim().isEmpty()
                    && !key.contains("${")) {
                return new GoogleMapsProvider();
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return new FlashMapsProvider();
    }

    public static PushListenerController.IPushListenerServiceProvider getPushProvider() {
        if (pushProvider == null) {
            pushProvider = applicationLoaderInstance.onCreatePushProvider();
        }
        return pushProvider;
    }

    protected PushListenerController.IPushListenerServiceProvider onCreatePushProvider() {
        return PushListenerController.GooglePushListenerServiceProvider.INSTANCE;
    }

    public static String getApplicationId() {
        return applicationLoaderInstance.onGetApplicationId();
    }

    protected String onGetApplicationId() {
        return null;
    }

    public static boolean isHuaweiStoreBuild() {
        return applicationLoaderInstance.isHuaweiBuild();
    }

    public static boolean isStandaloneBuild() {
        return applicationLoaderInstance.isStandalone();
    }

    public static boolean isBetaBuild() {
        return applicationLoaderInstance.isBeta();
    }

    public static boolean isAndroidTestEnvironment() {
        return applicationLoaderInstance.isAndroidTestEnv();
    }

    protected boolean isHuaweiBuild() {
        return false;
    }

    protected boolean isStandalone() {
        return false;
    }

    protected boolean isBeta() {
        return false;
    }

    protected boolean isAndroidTestEnv() {
        return false;
    }

    public static File getFilesDirFixed() {
        for (int a = 0; a < 10 && ApplicationLoader.applicationContext != null; a++) {
            File path = ApplicationLoader.applicationContext.getFilesDir();
            if (path != null) {
                return path;
            }
        }
        try {
            ApplicationInfo info = applicationContext.getApplicationInfo();
            File path = new File(info.dataDir, "files");
            path.mkdirs();
            return path;
        } catch (Exception e) {
            FileLog.e(e);
        }
        return new File("/data/data/org.flash.messenger/files");
    }

    public static File getFilesDirFixed(String child) {
        try {
            File path = getFilesDirFixed();
            File dir = new File(path, child);
            dir.mkdirs();

            return dir;
        } catch (Exception e) {
            FileLog.e(e);
        }
        return null;
    }

    public static void postInitApplication() {
        if (applicationInited || applicationContext == null) {
            return;
        }
        // Exactly one thread runs post-init. Entry points race on
        // first open (LaunchActivity, push, widget/provider): the
        // old check-then-act let two of them register receivers and
        // construct controllers in parallel, contending on the same
        // singleton monitors. The loser returns at once instead of
        // queueing behind the winner (no ANR wait); everything it
        // might touch constructs lazily anyway. The guard is
        // released in finally, so a gated/unverified pass (which
        // leaves applicationInited false) can still be retried by
        // the next entry point.
        if (!postInitInProgress.compareAndSet(false, true)) {
            return;
        }
        try {
            postInitApplicationInternal();
        } finally {
            postInitInProgress.set(false);
        }
    }

    private static void postInitApplicationInternal() {
        // NOT applicationInited=true up front: if any subsystem below
        // threw, the flag stayed set for a half-initialised process and
        // a later LaunchActivity (Recents reopen in the same process)
        // skipped init entirely and crashed on null controllers. Each
        // subsystem is isolated below; the flag is set only at the end,
        // so a failed pass can be retried by the next entry point.
        if (FlashCrashDiag.gatePending()) {
            // Push/widget/provider entry while a crash report is
            // gated: native is already loaded in attachBaseContext;
            // do not run post-init/controllers behind the gate.
            FlashCrashDiag.stage("post_init_deferred_crash_gate");
            return;
        }
        FlashCrashDiag.stage("post_init_start");
        try {
            NativeLoader.initNativeLibs(ApplicationLoader.applicationContext);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        if (!NativeLoader.isVerified()) {
            // Fail closed: controllers/native calls below would
            // throw UnsatisfiedLinkError and poison classes.
            // Leave applicationInited=false so a later entry
            // (after self-heal restart) retries cleanly.
            FlashCrashDiag.stage("post_init_blocked_native_unverified");
            return;
        }

        try {
            LocaleController.getInstance(); //TODO improve
        } catch (Exception e) {
            e.printStackTrace();
        }

        try {
            connectivityManager = (ConnectivityManager) ApplicationLoader.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            BroadcastReceiver networkStateReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    try {
                        currentNetworkInfo = connectivityManager.getActiveNetworkInfo();
                    } catch (Throwable ignore) {

                    }

                    boolean isSlow = isConnectionSlow();
                    for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                        // Only accounts that already started: a
                        // connectivity broadcast must not construct
                        // ConnectionsManager/FileLoader for all four
                        // slots (deadlock/ANR surface on first open).
                        ConnectionsManager existing = ConnectionsManager.peekInstance(a);
                        if (existing == null) {
                            continue;
                        }
                        existing.checkConnection();
                        FileLoader.getInstance(a).onNetworkChanged(isSlow);
                    }
                }
            };
            IntentFilter filter = new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION);
            ApplicationLoader.applicationContext.registerReceiver(networkStateReceiver, filter);
        } catch (Exception e) {
            e.printStackTrace();
        }

        try {
            final IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            final BroadcastReceiver mReceiver = new ScreenReceiver();
            applicationContext.registerReceiver(mReceiver, filter);
        } catch (Exception e) {
            e.printStackTrace();
        }

        LiteMode.registerBatteryReceiver();

        try {
            PowerManager pm = (PowerManager) ApplicationLoader.applicationContext.getSystemService(Context.POWER_SERVICE);
            isScreenOn = pm.isScreenOn();
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d("screen state = " + isScreenOn);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }

        // Each cold-start subsystem is isolated: one corrupt account
        // cache / controller must not take the whole process (and the
        // signed-in session) down at splash on every reopen. Failures
        // are logged, never silent; the original screens still open
        // and the Flash layer rebuilds dialogs/self from the server.
        try {
            SharedConfig.loadConfig();
        } catch (Throwable e) {
            FileLog.e(e);
        }
        try {
            SharedPrefsHelper.init(applicationContext);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        // Selected account only on the cold-start path. The old loop
        // constructed MessagesController (DB open + dialog filters +
        // unread + pending tasks + ~75 pref reads) for ALL FOUR
        // account slots before first frame, although at most one is
        // signed in: that quadrupled startup work and let a corrupt
        // unused slot's cache burn time/crash surface on every open.
        // Other slots initialise lazily on first real use (account
        // switcher / getInstance callers), exactly as upstream
        // tolerates, and a deferred pass below warms any other
        // signed-in slot after first frame.
        final int selected = UserConfig.clampAccount(UserConfig.selectedAccount);
        try {
            UserConfig.getInstance(selected).loadConfig();
            MessagesController.getInstance(selected);
            SharedConfig.pushStringStatus = "__FIREBASE_GENERATING_SINCE_" + ConnectionsManager.getInstance(selected).getCurrentTime() + "__";
            TLRPC.User user = UserConfig.getInstance(selected).getCurrentUser();
            if (user != null) {
                MessagesController.getInstance(selected).putUser(user, true);
                SendMessagesHelper.getInstance(selected).checkUnsentMessages();
                FeedReports.resume(selected);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }

        try {
            ApplicationLoader app = (ApplicationLoader) ApplicationLoader.applicationContext;
            app.initPushServices();
        } catch (Throwable e) {
            FileLog.e(e);
        }
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("app initied");
        }

        // Non-essential controllers move off the first-frame path:
        // media/contacts/downloads/billing and any other signed-in
        // account slot warm up after the chat list is on screen.
        // Nothing here is needed to render cached dialogs.
        AndroidUtilities.runOnUIThread(() -> {
            try {
                MediaController.getInstance();
            } catch (Throwable e) {
                FileLog.e(e);
            }
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                try {
                    UserConfig config = UserConfig.getInstance(a);
                    if (a != selected) {
                        config.loadConfig();
                        if (config.getCurrentUser() == null) {
                            continue;
                        }
                        MessagesController.getInstance(a)
                                .putUser(config.getCurrentUser(), true);
                    }
                    ContactsController.getInstance(a).checkAppAccount();
                    DownloadController.getInstance(a);
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
            try {
                BillingController.getInstance().startConnection();
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }, 9000); // after stable: heavy warm-up must not kill cold start
        applicationInited = true;
        FlashCrashDiag.stage("post_init_done");
        // HTML widgets: the isolated engine's process up front, after the app's own start, so that a widget's first
        // frame does not wait for it.
        AndroidUtilities.runOnUIThread(() -> Utilities.globalQueue.postRunnable(() -> {
            org.telegram.utils.twidget.WidgetSandboxSession.prewarmEngine(applicationContext);
            org.telegram.ui.Dictation.DictationLid.ensureOnStartup(applicationContext);
        }), 10000);
    }

    public ApplicationLoader() {
        super();
    }

    @Override
    public void onCreate() {
        applicationLoaderInstance = this;
        try {
            applicationContext = getApplicationContext();
        } catch (Throwable ignore) {

        }

        super.onCreate();
        // Handler/exit-harvest/upload already ran in
        // attachBaseContext. If an unshown crash report is pending,
        // defer heal/native/push until LaunchActivity has shown it
        // in the original AlertDialog and the owner dismisses it:
        // crash-prone init must not kill this launch before the
        // error is visible (native SIGSEGV before_main_fragment).
        // Native FIRST, even when a crash report gates startup:
        // the report dialog (Telegram AlertDialog -> Theme ->
        // UserConfig -> ConnectionsManager.native_isTestBackend)
        // crashed with UnsatisfiedLinkError and poisoned Theme
        // for the whole process when native load was deferred
        // behind the gate (2026-12-22 23:08 report).
        FlashCrashDiag.stage("before_native_libs_gate");
        try {
            NativeLoader.initNativeLibs(ApplicationLoader.applicationContext);
            if (NativeLoader.isVerified()) {
                ConnectionsManager.native_setJava(false);
                FlashCrashDiag.stage("native_libs_ok_gate");
            } else {
                FlashCrashDiag.stage("native_libs_unverified_gate");
            }
        } catch (Throwable error) {
            FileLog.e(error);
            FlashCrashDiag.stage("native_libs_failed_gate: " + error);
        }
        if (FlashCrashDiag.gatePending()) {
            return;
        }
        initApplication();
    }

    /** Run deferred Application init after the crash dialog. */
    public static void runDeferredInitIfNeeded() {
        // Wrong/stale native library already mapped in this
        // process cannot be unloaded, and Theme/UserConfig
        // classes may already be poisoned. NativeLoader set
        // force_extract_next; restart ONCE per APK update so
        // the next process extracts the APK library first.
        // Guarded by lastUpdateTime: never a restart loop,
        // session/data untouched.
        if (!NativeLoader.isVerified() && applicationContext != null) {
            try {
                long updated = applicationContext.getPackageManager()
                        .getPackageInfo(applicationContext.getPackageName(), 0)
                        .lastUpdateTime;
                SharedPreferences prefs = applicationContext
                        .getSharedPreferences("native_loader", Context.MODE_PRIVATE);
                if (prefs.getBoolean("force_extract_next", false)
                        && prefs.getLong("restarted_for_update", 0) != updated) {
                    prefs.edit().putLong("restarted_for_update", updated).commit();
                    Intent intent = applicationContext.getPackageManager()
                            .getLaunchIntentForPackage(applicationContext.getPackageName());
                    if (intent != null) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                        PendingIntent pending = PendingIntent.getActivity(
                                applicationContext, 0, intent,
                                PendingIntent.FLAG_CANCEL_CURRENT
                                        | PendingIntent.FLAG_IMMUTABLE);
                        AlarmManager alarm = (AlarmManager) applicationContext
                                .getSystemService(Context.ALARM_SERVICE);
                        if (alarm != null) {
                            alarm.set(AlarmManager.RTC,
                                    System.currentTimeMillis() + 300, pending);
                            android.os.Process.killProcess(android.os.Process.myPid());
                            return;
                        }
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
        if (applicationLoaderInstance != null) {
            applicationLoaderInstance.initApplication();
        }
    }

    private void initApplication() {
        if (applicationInitStarted) {
            return;
        }
        applicationInitStarted = true;
        // The widget engine's isolated process has no files, network or accounts: none of the client starts there.
        if (org.telegram.utils.twidget.WidgetEngineService.isEngineProcess()) {
            return;
        }

        // AndroidUtilities must be initialized before FileLog
        final String helloWorld = AndroidUtilities.getHelloWorld();

        if (BuildVars.LOGS_ENABLED) {
            FileLog.d(helloWorld);
            FileLog.d("app start time = " + (startTime = SystemClock.elapsedRealtime()));
            try {
                final PackageInfo info = ApplicationLoader.applicationContext.getPackageManager().getPackageInfo(ApplicationLoader.applicationContext.getPackageName(), 0);
                final String abi;
                switch (info.versionCode % 10) {
                    case 1:
                    case 2:
                        abi = "store bundled " + Build.CPU_ABI + " " + Build.CPU_ABI2;
                        break;
                    default:
                    case 9:
                        if (ApplicationLoader.isStandaloneBuild()) {
                            abi = "direct " + Build.CPU_ABI + " " + Build.CPU_ABI2;
                        } else {
                            abi = "universal " + Build.CPU_ABI + " " + Build.CPU_ABI2;
                        }
                        break;
                }
                FileLog.d("buildVersion = " + String.format(Locale.US, "v%s (%d[%d]) %s", info.versionName, info.versionCode / 10, info.versionCode % 10, abi));
            } catch (Exception e) {
                FileLog.e(e);
            }
            FileLog.d("device = manufacturer=" + Build.MANUFACTURER + ", device=" + Build.DEVICE + ", model=" + Build.MODEL + ", product=" + Build.PRODUCT);
        }
        if (applicationContext == null) {
            applicationContext = getApplicationContext();
        }

        // Crash-loop evidence first, before any cached state is read:
        // if the previous two cold starts died before a stable chat
        // list, this posts a rebuildable-cache quarantine ahead of
        // the cached-dialogs read (session/chats/settings preserved).
        // Native load failure must not be an invisible splash->exit
        // loop: record the full error for the next-open report and
        // let the original screens open instead of throwing here.
        FlashCrashDiag.stage("before_native_libs");
        try {
            NativeLoader.initNativeLibs(ApplicationLoader.applicationContext);
            ConnectionsManager.native_setJava(false);
            FlashCrashDiag.stage("native_libs_ok");
        } catch (Throwable error) {
            FileLog.e(error);
            FlashCrashDiag.stage("native_libs_failed: " + error);
        }
        FlashCrashDiag.stage("before_heal");
        if (NativeLoader.isVerified()) {
            try {
                FlashStartupHeal.beginColdStart();
            } catch (Throwable e) {
                FileLog.e(e);
            }
        } else {
            FlashCrashDiag.stage("heal_skipped_native_unverified");
        }

        new ForegroundDetector(this) {
            @Override
            public void onActivityStarted(Activity activity) {
                boolean wasInBackground = isBackground();
                super.onActivityStarted(activity);
                if (wasInBackground) {
                    ensureCurrentNetworkGet(true);
                    SimBindController.onAppForeground();
                }
            }

            @Override
            public void onActivityStopped(Activity activity) {
                final boolean wasInBackground = isBackground();
                super.onActivityStopped(activity);
                if (!wasInBackground && isBackground()) {
                    SimBindController.onAppBackground();
                }
            }
        };
        if (BuildConfig.DEBUG_VERSION) {
            new ANRDetector(FileLog::dumpANR);
        }

        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("load libs time = " + (SystemClock.elapsedRealtime() - startTime));
        }

        applicationHandler = new Handler(applicationContext.getMainLooper());

        AndroidUtilities.runOnUIThread(ApplicationLoader::startPushService);

        // Optional startup fixups: a corrupt launcher-icon/proxy pref
        // must never kill Application.onCreate (splash -> exit loop).
        try {
            LauncherIconController.tryFixLauncherIconIfNeeded();
        } catch (Throwable e) {
            FileLog.e(e);
        }
        try {
            ProxyRotationController.init();
        } catch (Throwable e) {
            FileLog.e(e);
        }

        //if (BuildConfig.DEBUG_PRIVATE_VERSION) {
        //    Choreographer60FpsContent.getInstance().addFrameCallback(debugEverySecondChecks, 1);
        //}
    }

    private final Runnable debugEverySecondChecks = () -> AndroidUtilities.runOnUIThread(() -> {
        NotificationCenter.sanitize();
    });

    public static void startPushService() {
        boolean enabled;
        try {
            // Direct prefs read, same files as MessagesController:
            // checking the push service must not construct
            // MessagesController/MessagesStorage on the UI thread.
            SharedPreferences preferences = applicationContext
                    .getSharedPreferences("Notifications", Activity.MODE_PRIVATE);
            if (preferences.contains("pushService")) {
                try {
                    enabled = preferences.getBoolean("pushService", true);
                } catch (Exception e) {
                    FileLog.e(e);
                    preferences.edit().remove("pushService").apply();
                    enabled = true;
                }
            } else {
                try {
                    int selected = UserConfig.clampAccount(UserConfig.selectedAccount);
                    enabled = applicationContext.getSharedPreferences(
                            selected == 0 ? "mainconfig" : "mainconfig" + selected,
                            Activity.MODE_PRIVATE)
                            .getBoolean("keepAliveService", false);
                } catch (Exception e) {
                    FileLog.e(e);
                    enabled = false;
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
            return;
        }
        if (enabled) {
            try {
                applicationContext.startService(new Intent(applicationContext, NotificationsService.class));
            } catch (Throwable ignore) {

            }
        } else {
            applicationContext.stopService(new Intent(applicationContext, NotificationsService.class));
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // The widget engine's isolated process skips the client's start in onCreate, and so does every callback after it.
        if (org.telegram.utils.twidget.WidgetEngineService.isEngineProcess()) {
            return;
        }
        try {
            LocaleController.getInstance().onDeviceConfigurationChange(newConfig);
            AndroidUtilities.checkDisplaySize(applicationContext, newConfig);
            VideoCapturerDevice.checkScreenCapturerSize();
            AndroidUtilities.resetTabletFlag();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void initPushServices() {
        AndroidUtilities.runOnUIThread(() -> {
            if (getPushProvider().hasServices()) {
                getPushProvider().onRequestPushToken();
            } else {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("No valid " + getPushProvider().getLogTitle() + " APK found.");
                }
                SharedConfig.pushStringStatus = "__NO_GOOGLE_PLAY_SERVICES__";
                PushListenerController.sendRegistrationToServer(getPushProvider().getPushType(), null);
            }
        }, 1000);
    }

    private boolean checkPlayServices() {
        try {
            int resultCode = GooglePlayServicesUtil.isGooglePlayServicesAvailable(this);
            return resultCode == ConnectionResult.SUCCESS;
        } catch (Exception e) {
            FileLog.e(e);
        }
        return true;
    }

    private static long lastNetworkCheck = -1;
    private static void ensureCurrentNetworkGet() {
        final long now = System.currentTimeMillis();
        ensureCurrentNetworkGet(now - lastNetworkCheck > 5000);
        lastNetworkCheck = now;
    }

    private static void ensureCurrentNetworkGet(boolean force) {
        if (force || currentNetworkInfo == null) {
            try {
                if (connectivityManager == null) {
                    connectivityManager = (ConnectivityManager) ApplicationLoader.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE);
                }
                currentNetworkInfo = connectivityManager.getActiveNetworkInfo();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    if (networkCallback == null) {
                        networkCallback = new ConnectivityManager.NetworkCallback() {
                            @Override
                            public void onAvailable(@NonNull Network network) {
                                lastKnownNetworkType = -1;
                            }

                            @Override
                            public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities networkCapabilities) {
                                lastKnownNetworkType = -1;
                            }
                        };
                        connectivityManager.registerDefaultNetworkCallback(networkCallback);
                    }
                }
            } catch (Throwable ignore) {

            }
        }
    }

    public static boolean isRoaming() {
        try {
            ensureCurrentNetworkGet(false);
            return currentNetworkInfo != null && currentNetworkInfo.isRoaming();
        } catch (Exception e) {
            FileLog.e(e);
        }
        return false;
    }

    public static boolean isConnectedOrConnectingToWiFi() {
        try {
            ensureCurrentNetworkGet(false);
            if (currentNetworkInfo != null && (currentNetworkInfo.getType() == ConnectivityManager.TYPE_WIFI || currentNetworkInfo.getType() == ConnectivityManager.TYPE_ETHERNET)) {
                NetworkInfo.State state = currentNetworkInfo.getState();
                if (state == NetworkInfo.State.CONNECTED || state == NetworkInfo.State.CONNECTING || state == NetworkInfo.State.SUSPENDED) {
                    return true;
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return false;
    }

    public static boolean isConnectedToWiFi() {
        try {
            ensureCurrentNetworkGet(false);
            if (currentNetworkInfo != null && (currentNetworkInfo.getType() == ConnectivityManager.TYPE_WIFI || currentNetworkInfo.getType() == ConnectivityManager.TYPE_ETHERNET) && currentNetworkInfo.getState() == NetworkInfo.State.CONNECTED) {
                return true;
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return false;
    }

    public static boolean isConnectionSlow() {
        try {
            ensureCurrentNetworkGet(false);
            if (currentNetworkInfo != null && currentNetworkInfo.getType() == ConnectivityManager.TYPE_MOBILE) {
                switch (currentNetworkInfo.getSubtype()) {
                    case TelephonyManager.NETWORK_TYPE_1xRTT:
                    case TelephonyManager.NETWORK_TYPE_CDMA:
                    case TelephonyManager.NETWORK_TYPE_EDGE:
                    case TelephonyManager.NETWORK_TYPE_GPRS:
                    case TelephonyManager.NETWORK_TYPE_IDEN:
                        return true;
                }
            }
        } catch (Throwable ignore) {

        }
        return false;
    }

    public static int getAutodownloadNetworkType() {
        try {
            ensureCurrentNetworkGet(false);
            if (currentNetworkInfo == null) {
                return StatsController.TYPE_MOBILE;
            }
            if (currentNetworkInfo.getType() == ConnectivityManager.TYPE_WIFI || currentNetworkInfo.getType() == ConnectivityManager.TYPE_ETHERNET) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && (lastKnownNetworkType == StatsController.TYPE_MOBILE || lastKnownNetworkType == StatsController.TYPE_WIFI) && System.currentTimeMillis() - lastNetworkCheckTypeTime < 5000) {
                    return lastKnownNetworkType;
                }
                if (connectivityManager.isActiveNetworkMetered()) {
                    lastKnownNetworkType = StatsController.TYPE_MOBILE;
                } else {
                    lastKnownNetworkType = StatsController.TYPE_WIFI;
                }
                lastNetworkCheckTypeTime = System.currentTimeMillis();
                return lastKnownNetworkType;
            }
            if (currentNetworkInfo.isRoaming()) {
                return StatsController.TYPE_ROAMING;
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return StatsController.TYPE_MOBILE;
    }

    public static int getCurrentNetworkType() {
        if (isConnectedOrConnectingToWiFi()) {
            return StatsController.TYPE_WIFI;
        } else if (isRoaming()) {
            return StatsController.TYPE_ROAMING;
        } else {
            return StatsController.TYPE_MOBILE;
        }
    }

    public static boolean isNetworkOnlineFast() {
        try {
            ensureCurrentNetworkGet(false);
            if (currentNetworkInfo == null) {
                return true;
            }
            if (currentNetworkInfo.isConnectedOrConnecting() || currentNetworkInfo.isAvailable()) {
                return true;
            }

            NetworkInfo netInfo = connectivityManager.getNetworkInfo(ConnectivityManager.TYPE_MOBILE);
            if (netInfo != null && netInfo.isConnectedOrConnecting()) {
                return true;
            } else {
                netInfo = connectivityManager.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
                if (netInfo != null && netInfo.isConnectedOrConnecting()) {
                    return true;
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
            return true;
        }
        return false;
    }

    public static boolean isNetworkOnlineRealtime() {
        try {
            ConnectivityManager connectivityManager = (ConnectivityManager) ApplicationLoader.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkInfo netInfo = connectivityManager.getActiveNetworkInfo();
            if (netInfo != null && (netInfo.isConnectedOrConnecting() || netInfo.isAvailable())) {
                return true;
            }

            netInfo = connectivityManager.getNetworkInfo(ConnectivityManager.TYPE_MOBILE);

            if (netInfo != null && netInfo.isConnectedOrConnecting()) {
                return true;
            } else {
                netInfo = connectivityManager.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
                if (netInfo != null && netInfo.isConnectedOrConnecting()) {
                    return true;
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
            return true;
        }
        return false;
    }

    public static boolean isNetworkOnline() {
        boolean result = isNetworkOnlineRealtime();
        if (BuildVars.DEBUG_PRIVATE_VERSION) {
            boolean result2 = isNetworkOnlineFast();
            if (result != result2) {
                FileLog.d("network online mismatch");
            }
        }
        return result;
    }

    public static void startAppCenter(Activity context) {
        applicationLoaderInstance.startAppCenterInternal(context);
    }

    public static void checkForUpdates() {
        applicationLoaderInstance.checkForUpdatesInternal();
    }

    public static void appCenterLog(Throwable e) {
        applicationLoaderInstance.appCenterLogInternal(e);
    }

    protected void appCenterLogInternal(Throwable e) {

    }

    protected void checkForUpdatesInternal() {

    }

    protected void startAppCenterInternal(Activity context) {

    }

    public static void logDualCamera(boolean success, boolean vendor) {
        applicationLoaderInstance.logDualCameraInternal(success, vendor);
    }

    protected void logDualCameraInternal(boolean success, boolean vendor) {

    }

    public boolean checkApkInstallPermissions(final Context context) {
        // Flash: server-driven APK updates in every variant, so the
        // original install-permission flow must work in Release too
        // (upstream only wires it in standalone/beta modules).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !applicationContext.getPackageManager()
                        .canRequestPackageInstalls()) {
            org.telegram.ui.Components.AlertsCreator
                    .createApkRestrictedDialog(context, null).show();
            return false;
        }
        return true;
    }

    public boolean openApkInstall(Activity activity, TLRPC.Document document) {
        boolean exists = false;
        try {
            File f = FileLoader.getInstance(UserConfig.selectedAccount)
                    .getPathToAttach(document, true);
            if (exists = f.exists()) {
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                if (Build.VERSION.SDK_INT >= 24) {
                    intent.setDataAndType(
                            androidx.core.content.FileProvider
                                    .getUriForFile(activity,
                                            getApplicationId()
                                                    + ".provider", f),
                            "application/vnd.android.package-archive");
                } else {
                    intent.setDataAndType(android.net.Uri.fromFile(f),
                            "application/vnd.android.package-archive");
                }
                try {
                    activity.startActivityForResult(intent, 500);
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return exists;
    }

    public boolean showUpdateAppPopup(Context context, TLRPC.TL_help_appUpdate update, int account) {
        return false;
    }

    public boolean showCustomUpdateAppPopup(Context context, BetaUpdate update, int account) {
        return false;
    }

    public IUpdateLayout takeUpdateLayout(Activity activity, ViewGroup sideMenuContainer) {
        return null;
    }

    public TLRPC.Update parseTLUpdate(int constructor) {
        return null;
    }

    public void processUpdate(int currentAccount, TLRPC.Update update) {

    }

    public boolean onSuggestionFill(String suggestion, CharSequence[] output, boolean[] closeable) {
        return false;
    }

    public boolean onSuggestionClick(String suggestion) {
        return false;
    }

    public void addItemOptions(ItemOptions itemOptions) {

    }

    public boolean checkRequestPermissionResult(int requestCode, String[] permissions, int[] grantResults) {
        return false;
    }

    public boolean consumePush(int account, JSONObject json) {
        return false;
    }

    public void onResume() {

    }

    public boolean onPause() {
        return false;
    }

    public BaseFragment openSettings(int n) {
        return null;
    }

    public boolean isCustomUpdate() {
        return false;
    }
    public void downloadUpdate() {}
    public void cancelDownloadingUpdate() {}
    public boolean isDownloadingUpdate() {
        return false;
    }
    public float getDownloadingUpdateProgress() {
        return 0.0f;
    }
    public void checkUpdate(boolean force, Runnable whenDone) {}
    public BetaUpdate getUpdate() {
        return null;
    }
    public File getDownloadedUpdateFile() {
        return null;
    }
}








