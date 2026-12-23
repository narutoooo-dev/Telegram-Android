/*
 * This is the source code of Telegram for Android v. 1.3.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.messenger;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.CRC32;
import java.util.zip.ZipFile;

import org.telegram.tgnet.ConnectionsManager;

public class NativeLoader {

    private final static int LIB_VERSION = 49;
    private final static String LIB_NAME = "tmessages." + LIB_VERSION;
    private final static String LIB_SO_NAME = "lib" + LIB_NAME + ".so";
    private final static String LOCALE_LIB_SO_NAME = "lib" + LIB_NAME + "loc.so";

    private static volatile boolean nativeLoaded = false;
    private static volatile boolean nativeVerified = false;

    // CRC results cached for this process, keyed by the APK's
    // lastUpdateTime: an in-place update changes that key, so a
    // stale result can never bless a new library, while repeat
    // initNativeLibs calls in one process (attachBaseContext,
    // onCreate, post-init, retries) stop re-reading the whole .so
    // and re-opening the APK zip on the startup path.
    private static volatile long crcCacheUpdateTime = -1;
    private static volatile String crcCacheFolder;
    private static volatile long crcCacheApkCrc = -2;
    private static volatile String crcCacheFilePath;
    private static volatile long crcCacheFileModified = -1;
    private static volatile long crcCacheFileLength = -1;
    private static volatile long crcCacheFileCrc = -2;

    private static long lastUpdateTime(Context context) {
        try {
            return context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).lastUpdateTime;
        } catch (Throwable ignore) {
            return -1;
        }
    }

    private static long apkLibEntryCrcCached(Context context, String folder, long updateTime) {
        if (updateTime >= 0 && updateTime == crcCacheUpdateTime
                && folder != null && folder.equals(crcCacheFolder)) {
            return crcCacheApkCrc;
        }
        long crc = apkLibEntryCrc(context, folder);
        if (updateTime >= 0) {
            crcCacheUpdateTime = updateTime;
            crcCacheFolder = folder;
            crcCacheApkCrc = crc;
        }
        return crc;
    }

    private static long fileCrcCached(File file, long updateTime) {
        String path = file.getAbsolutePath();
        long modified = file.lastModified();
        long length = file.length();
        if (updateTime >= 0 && updateTime == crcCacheUpdateTime
                && path.equals(crcCacheFilePath)
                && modified == crcCacheFileModified
                && length == crcCacheFileLength) {
            return crcCacheFileCrc;
        }
        long crc = fileCrc(file);
        if (updateTime >= 0) {
            crcCacheFilePath = path;
            crcCacheFileModified = modified;
            crcCacheFileLength = length;
            crcCacheFileCrc = crc;
        }
        return crc;
    }

    /** Symbol proof: loading a stale/wrong .so succeeds silently
     *  until the first native call. native_isTestBackend is the
     *  exact symbol whose absence crashed LaunchActivity via
     *  Theme -> UserConfig (2026-12-22 23:08 report). */
    private static boolean verifyNativeSymbols() {
        try {
            ConnectionsManager.native_isTestBackend(0);
            nativeVerified = true;
            return true;
        } catch (Throwable e) {
            nativeVerified = false;
            FileLog.e(e);
            log.append("symbol verify failed: ").append(e).append("\n");
            return false;
        }
    }

    public static boolean isVerified() {
        return nativeLoaded && nativeVerified;
    }
    public static StringBuilder log = new StringBuilder();

    private static File getNativeLibraryDir(Context context) {
        File f = null;
        if (context != null) {
            try {
                f = new File((String)ApplicationInfo.class.getField("nativeLibraryDir").get(context.getApplicationInfo()));
            } catch (Throwable th) {
                th.printStackTrace();
            }
        }
        if (f == null) {
            f = new File(context.getApplicationInfo().dataDir, "lib");
        }
        if (f.isDirectory()) {
            return f;
        }
        return null;
    }

    private static long apkLibEntrySize(Context context, String folder) {
        ZipFile zipFile = null;
        try {
            zipFile = new ZipFile(context.getApplicationInfo().sourceDir);
            ZipEntry entry = zipFile.getEntry("lib/" + folder + "/" + LIB_SO_NAME);
            return entry == null ? -1 : entry.getSize();
        } catch (Throwable e) {
            FileLog.e(e);
            return -1;
        } finally {
            if (zipFile != null) {
                try { zipFile.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static long apkLibEntryCrc(Context context, String folder) {
        ZipFile zipFile = null;
        try {
            zipFile = new ZipFile(context.getApplicationInfo().sourceDir);
            ZipEntry entry = zipFile.getEntry("lib/" + folder + "/" + LIB_SO_NAME);
            return entry == null ? -1 : entry.getCrc();
        } catch (Throwable e) {
            return -1;
        } finally {
            if (zipFile != null) {
                try { zipFile.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static long fileCrc(File file) {
        CRC32 crc = new CRC32();
        InputStream in = null;
        try {
            in = new FileInputStream(file);
            byte[] buf = new byte[16384];
            int len;
            while ((len = in.read(buf)) > 0) {
                crc.update(buf, 0, len);
            }
            return crc.getValue();
        } catch (Throwable e) {
            return -1;
        } finally {
            if (in != null) {
                try { in.close(); } catch (Exception ignored) {}
            }
        }
    }

    @SuppressLint({"UnsafeDynamicallyLoadedCode", "SetWorldReadable"})
    private static boolean loadFromZip(Context context, File destDir, File destLocalFile, String folder) {
        try {
            for (File file : destDir.listFiles()) {
                file.delete();
            }
        } catch (Exception e) {
            FileLog.e(e);
        }

        ZipFile zipFile = null;
        InputStream stream = null;
        try {
            zipFile = new ZipFile(context.getApplicationInfo().sourceDir);
            ZipEntry entry = zipFile.getEntry("lib/" + folder + "/" + LIB_SO_NAME);
            if (entry == null) {
                throw new Exception("Unable to find file in apk:" + "lib/" + folder + "/" + LIB_NAME);
            }
            stream = zipFile.getInputStream(entry);

            File tmpFile = new File(destDir, LOCALE_LIB_SO_NAME + ".tmp");
            OutputStream out = new FileOutputStream(tmpFile);
            byte[] buf = new byte[4096];
            int len;
            while ((len = stream.read(buf)) > 0) {
                Thread.yield();
                out.write(buf, 0, len);
            }
            out.close();

            tmpFile.setReadable(true, false);
            tmpFile.setExecutable(true, false);
            tmpFile.setWritable(true);
            if (tmpFile.length() != entry.getSize()
                    || (destLocalFile.exists() && !destLocalFile.delete())
                    || !tmpFile.renameTo(destLocalFile)) {
                tmpFile.delete();
                throw new Exception("Unable to extract native library");
            }

            try {
                System.load(destLocalFile.getAbsolutePath());
                nativeLoaded = true;
                return verifyNativeSymbols();
            } catch (Error e) {
                FileLog.e(e);
                log.append(e).append("\n");
            }
            return false;
        } catch (Exception e) {
            FileLog.e(e);
        } finally {
            if (stream != null) {
                try {
                    stream.close();
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
            if (zipFile != null) {
                try {
                    zipFile.close();
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
        }
        return false;
    }

    @SuppressLint("UnsafeDynamicallyLoadedCode")
    public static void initNativeLibs(Context context) {
        // Fast path outside the monitor: after a verified load this
        // is called again from attachBaseContext/onCreate/post-init
        // and must never queue behind a thread doing CRC/extraction.
        if (nativeLoaded && nativeVerified) {
            return;
        }
        synchronized (NativeLoader.class) {
            initNativeLibsLocked(context);
        }
    }

    private static void initNativeLibsLocked(Context context) {
        if (nativeLoaded) {
            if (!nativeVerified) {
                // Loaded but symbol verification failed: a mapped
                // library cannot be unloaded and re-running the
                // extract path here would only repeat the same
                // failure expensively on the startup thread (the
                // force_extract_next restart is already armed by
                // the first pass). Retry only the cheap symbol
                // check, in case the first failure was transient;
                // fail-closed behaviour is unchanged.
                verifyNativeSymbols();
            }
            return;
        }
        final long updateTime = lastUpdateTime(context);

        boolean forceExtract = false;
        try {
            forceExtract = context.getSharedPreferences("native_loader", Context.MODE_PRIVATE)
                    .getBoolean("force_extract_next", false);
        } catch (Throwable ignore) {
        }
        // Pre-load identity check: never dlopen a stale/wrong
        // installer-extracted .so (it cannot be unloaded after).
        if (!forceExtract) {
            try {
                File sysDir = getNativeLibraryDir(context);
                File sysLib = sysDir != null ? new File(sysDir, LIB_SO_NAME) : null;
                long crc = apkLibEntryCrcCached(context, getAbiFolder(), updateTime);
                if (sysLib != null && sysLib.exists() && crc >= 0
                        && fileCrcCached(sysLib, updateTime) != crc) {
                    FileLog.e("System native library CRC mismatch vs APK, forcing extract");
                    forceExtract = true;
                }
            } catch (Throwable ignore) {
            }
        }
        try {
            if (!forceExtract) {
                try {
                    System.loadLibrary(LIB_NAME);
                    nativeLoaded = true;
                    if (verifyNativeSymbols()) {
                        if (BuildVars.LOGS_ENABLED) {
                            FileLog.d("loaded normal lib");
                        }
                        return;
                    }
                    // Wrong/stale library already mapped in this
                    // process: it cannot be unloaded. Force a fresh
                    // APK extraction first thing next launch, and
                    // still try the extracted copy below now.
                    try {
                        context.getSharedPreferences("native_loader", Context.MODE_PRIVATE)
                                .edit().putBoolean("force_extract_next", true).commit();
                    } catch (Throwable ignore) {
                    }
                } catch (Error e) {
                    FileLog.e(e);
                    log.append("128: ").append(e).append("\n");
                }
            }

            String folder = getAbiFolder();

            /*File destFile = getNativeLibraryDir(context);
            if (destFile != null) {
                destFile = new File(destFile, LIB_SO_NAME);
                if (destFile.exists()) {
                    try {
                        System.loadLibrary(LIB_NAME);
                        nativeLoaded = true;
                        return;
                    } catch (Error e) {
                        FileLog.e(e);
                    }
                }
            }*/

            File destDir = new File(context.getFilesDir(), "lib");
            destDir.mkdirs();

            File destLocalFile = new File(destDir, LOCALE_LIB_SO_NAME);
            // Stale extracted lib from a previous in-place update:
            // LIB_VERSION never changes across fork builds, so an
            // old .so is indistinguishable and survives every update
            // (only uninstall removed it). If the APK is newer than
            // the extracted copy, drop it and re-extract fresh.
            try {
                long apkUpdated = updateTime >= 0 ? updateTime
                        : context.getPackageManager()
                                .getPackageInfo(context.getPackageName(), 0).lastUpdateTime;
                if (destLocalFile.exists()
                        && destLocalFile.lastModified() < apkUpdated) {
                    destLocalFile.delete();
                }
            } catch (Throwable ignore) {
            }
            long apkLibSize = apkLibEntrySize(context, folder);
            if (destLocalFile.exists() && apkLibSize >= 0
                    && destLocalFile.length() != apkLibSize) {
                FileLog.e("Local native library size " + destLocalFile.length()
                        + " != APK " + apkLibSize + ", re-extracting");
                destLocalFile.delete();
            }
            long apkLibCrc = apkLibEntryCrcCached(context, folder, updateTime);
            if (destLocalFile.exists() && apkLibCrc >= 0
                    && fileCrcCached(destLocalFile, updateTime) != apkLibCrc) {
                FileLog.e("Local native library CRC mismatch vs APK, re-extracting");
                destLocalFile.delete();
            }
            if (forceExtract && destLocalFile.exists()) {
                destLocalFile.delete();
            }
            if (destLocalFile.exists()) {
                try {
                    if (BuildVars.LOGS_ENABLED) {
                        FileLog.d("Load local lib");
                    }
                    System.load(destLocalFile.getAbsolutePath());
                    nativeLoaded = true;
                    if (verifyNativeSymbols()) {
                        return;
                    }
                } catch (Error e) {
                    log.append(e).append("\n");
                    FileLog.e(e);
                }
                destLocalFile.delete();
            }

            if (BuildVars.LOGS_ENABLED) {
                FileLog.e("Library not found, arch = " + folder);
                log.append("Library not found, arch = " + folder).append("\n");
            }

            if (loadFromZip(context, destDir, destLocalFile, folder)) {
                try {
                    context.getSharedPreferences("native_loader", Context.MODE_PRIVATE)
                            .edit().remove("force_extract_next").commit();
                } catch (Throwable ignore) {
                }
                return;
            }
        } catch (Throwable e) {
            e.printStackTrace();
            log.append("176: ").append(e).append("\n");
        }

        try {
            System.loadLibrary(LIB_NAME);
            nativeLoaded = true;
            verifyNativeSymbols();
        } catch (Error e) {
            FileLog.e(e);
            log.append("184: ").append(e).append("\n");
        }
    }

    public static String getAbiFolder() {
        String folder;
        try {
            String str = Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : Build.CPU_ABI;
            if (str.equalsIgnoreCase("x86_64")) {
                folder = "x86_64";
            } else if (str.equalsIgnoreCase("arm64-v8a")) {
                folder = "arm64-v8a";
            } else if (str.equalsIgnoreCase("armeabi-v7a")) {
                folder = "armeabi-v7a";
            } else if (str.equalsIgnoreCase("armeabi")) {
                folder = "armeabi";
            } else if (str.equalsIgnoreCase("x86")) {
                folder = "x86";
            } else if (str.equalsIgnoreCase("mips")) {
                folder = "mips";
            } else {
                folder = "armeabi";
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e("Unsupported arch: " + Build.CPU_ABI);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
            folder = "armeabi";
        }

        String javaArch = System.getProperty("os.arch");
        if (javaArch != null && javaArch.contains("686")) {
            folder = "x86";
        }
        return folder;
    }

    public static boolean loaded() {
        return nativeLoaded && nativeVerified;
    }
    //public static native void crash();
}



