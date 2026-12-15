package top.niunaijun.blackbox.utils;

import java.io.File;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import top.niunaijun.blackbox.BlackBoxCore;


public class AbiUtils {
    private final Set<String> mLibs = new HashSet<>();
    private boolean mHasNativeLibraries;
    private boolean mScanFailed;
    private static final int MAX_CACHED_APK_SCANS = 128;
    private static final Object sCacheLock = new Object();
    private static final Map<File, CacheEntry> sAbiUtilsMap = new LinkedHashMap<File, CacheEntry>(
            16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<File, CacheEntry> eldest) {
            return size() > MAX_CACHED_APK_SCANS;
        }
    };

    private static final class CacheEntry {
        final long length;
        final long lastModified;
        final AbiUtils scan;

        CacheEntry(long length, long lastModified, AbiUtils scan) {
            this.length = length;
            this.lastModified = lastModified;
            this.scan = scan;
        }

        boolean matches(File file) {
            return length == file.length() && lastModified == file.lastModified();
        }
    }

    public static boolean isSupport(File apkFile) {
        return isSupportPackage(apkFile, null, BlackBoxCore.is64Bit());
    }

    static boolean isSupport(File apkFile, boolean hostIs64Bit) {
        return isSupportPackage(apkFile, null, hostIs64Bit);
    }

    public static boolean isSupportPackage(File baseApk, String[] splitApkPaths) {
        return isSupportPackage(baseApk, splitApkPaths, BlackBoxCore.is64Bit());
    }

    static boolean isSupportPackage(File baseApk, String[] splitApkPaths,
                                    boolean hostIs64Bit) {
        if (baseApk == null) {
            return false;
        }

        Set<String> packageAbis = new HashSet<>();
        boolean hasNativeLibraries = false;
        AbiUtils baseScan = getCachedScan(baseApk);
        if (baseScan == null || baseScan.mScanFailed) {
            return false;
        }
        hasNativeLibraries |= baseScan.mHasNativeLibraries;
        packageAbis.addAll(baseScan.mLibs);

        if (splitApkPaths != null) {
            for (String splitApkPath : splitApkPaths) {
                if (splitApkPath == null || splitApkPath.trim().isEmpty()) {
                    continue;
                }
                AbiUtils splitScan = getCachedScan(new File(splitApkPath));
                if (splitScan == null || splitScan.mScanFailed) {
                    return false;
                }
                hasNativeLibraries |= splitScan.mHasNativeLibraries;
                packageAbis.addAll(splitScan.mLibs);
            }
        }

        if (!hasNativeLibraries) {
            return true;
        }
        return hostIs64Bit
                ? packageAbis.contains("arm64-v8a")
                : packageAbis.contains("armeabi") || packageAbis.contains("armeabi-v7a");
    }

    private static AbiUtils getCachedScan(File apkFile) {
        if (apkFile == null) {
            return null;
        }
        File cacheKey = apkFile.getAbsoluteFile();
        synchronized (sCacheLock) {
            CacheEntry cached = sAbiUtilsMap.get(cacheKey);
            if (cached != null && cached.matches(apkFile)) {
                return cached.scan;
            }

            long lengthBeforeScan = apkFile.length();
            long modifiedBeforeScan = apkFile.lastModified();
            AbiUtils scan = new AbiUtils(apkFile);
            if (lengthBeforeScan == apkFile.length()
                    && modifiedBeforeScan == apkFile.lastModified()) {
                sAbiUtilsMap.put(cacheKey,
                        new CacheEntry(apkFile.length(), apkFile.lastModified(), scan));
            } else {
                // The APK changed while it was inspected. Use this result once, but do not
                // let it become a stale cache entry for the new contents.
                sAbiUtilsMap.remove(cacheKey);
            }
            return scan;
        }
    }

    public AbiUtils(File apkFile) {
        ZipFile zipFile = null;
        try {
            zipFile = new ZipFile(apkFile);
            Enumeration<? extends ZipEntry> entries = zipFile.entries();
            while (entries.hasMoreElements()) {
                ZipEntry zipEntry = entries.nextElement();
                String name = zipEntry.getName();
                if (zipEntry.isDirectory() || !name.startsWith("lib/") || !name.endsWith(".so")) {
                    continue;
                }
                mHasNativeLibraries = true;
                if (name.startsWith("lib/arm64-v8a/")) {
                    mLibs.add("arm64-v8a");
                } else if (name.startsWith("lib/armeabi-v7a/")) {
                    mLibs.add("armeabi-v7a");
                } else if (name.startsWith("lib/armeabi/")) {
                    mLibs.add("armeabi");
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
            mScanFailed = true;
        } finally {
            CloseUtils.close(zipFile);
        }
    }

    public boolean is64Bit() {
        return mLibs.contains("arm64-v8a");
    }

    public boolean is32Bit() {
        return mLibs.contains("armeabi") || mLibs.contains("armeabi-v7a");
    }

    public boolean isEmptyAib() {
        return mLibs.isEmpty();
    }
}
