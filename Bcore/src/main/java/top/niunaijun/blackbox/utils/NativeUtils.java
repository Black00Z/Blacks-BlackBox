package top.niunaijun.blackbox.utils;

import android.os.Build;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import top.niunaijun.blackbox.BlackBoxCore;


public class NativeUtils {
    public static final String TAG = "VirtualM";

    public static void copyNativeLib(File apk, File nativeLibDir) throws Exception {
        long startTime = System.currentTimeMillis();
        if (apk == null || !apk.isFile()) {
            throw new IOException("APK is missing: " + apk);
        }
        if (nativeLibDir == null) {
            throw new IOException("Native library directory is null");
        }
        if (!nativeLibDir.exists() && !nativeLibDir.mkdirs() && !nativeLibDir.isDirectory()) {
            throw new IOException("Could not create native library directory: " + nativeLibDir);
        }
        try (ZipFile zipfile = new ZipFile(apk.getAbsolutePath())) {
            if (!hasNativeLibraries(zipfile)) {
                return;
            }

            boolean is64Bit = BlackBoxCore.is64Bit();
            List<String> processAbis = getProcessAbis(is64Bit);
            boolean copied = false;
            for (String abi : processAbis) {
                if (findAndCopyNativeLib(zipfile, abi, nativeLibDir)) {
                    copied = true;
                    break;
                }
            }
            if (!copied && !is64Bit) {
                copied = findAndCopyNativeLib(zipfile, "armeabi", nativeLibDir);
            }
            if (!copied) {
                throw new IOException("APK contains native libraries but none match the current process ABI "
                        + processAbis + ": " + apk);
            }
        } finally {
            Log.d(TAG, "Done! +" + (System.currentTimeMillis() - startTime) + "ms");
        }
    }


    private static List<String> getProcessAbis(boolean is64Bit) {
        ArrayList<String> processAbis = new ArrayList<>();
        String[] supportedAbis = is64Bit ? Build.SUPPORTED_64_BIT_ABIS : Build.SUPPORTED_32_BIT_ABIS;
        if (supportedAbis != null) {
            for (String abi : supportedAbis) {
                if ("arm64-v8a".equals(abi)
                        || "armeabi-v7a".equals(abi)
                        || "armeabi".equals(abi)) {
                    processAbis.add(abi);
                }
            }
        }
        if (processAbis.isEmpty()) {
            String legacyAbi = Build.CPU_ABI;
            if (is64Bit && "arm64-v8a".equals(legacyAbi)) {
                processAbis.add(legacyAbi);
            } else if (!is64Bit && ("armeabi-v7a".equals(legacyAbi) || "armeabi".equals(legacyAbi))) {
                processAbis.add(legacyAbi);
            }
        }
        return processAbis;
    }


    private static boolean hasNativeLibraries(ZipFile zipfile) {
        Enumeration<? extends ZipEntry> entries = zipfile.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            String name = entry.getName();
            if (!entry.isDirectory() && name.startsWith("lib/") && name.endsWith(".so")) {
                return true;
            }
        }
        return false;
    }


    private static boolean findAndCopyNativeLib(ZipFile zipfile, String cpuArch, File nativeLibDir) throws Exception {
        Log.d(TAG, "Try to copy plugin's cup arch: " + cpuArch);
        boolean findSo = false;
        byte buffer[] = null;
        String libPrefix = "lib/" + cpuArch + "/";
        Enumeration<? extends ZipEntry> e = zipfile.entries();

        while (e.hasMoreElements()) {
            ZipEntry entry = e.nextElement();
            String entryName = entry.getName();
            if (entry.isDirectory() || !entryName.endsWith(".so") || !entryName.startsWith(libPrefix)) {
                continue;
            }

            if (buffer == null) {
                findSo = true;
                Log.d(TAG, "Found plugin's cup arch dir: " + cpuArch);
                buffer = new byte[8192];
            }

            String libName = entryName.substring(entryName.lastIndexOf('/') + 1);
            Log.d(TAG, "verify so " + libName);

            File libFile = new File(nativeLibDir, libName);
            File tempFile = File.createTempFile(libName + ".", ".tmp", nativeLibDir);
            try {
                try (InputStream input = zipfile.getInputStream(entry)) {
                    copySo(buffer, input, tempFile);
                }
                if (libFile.exists() && !libFile.delete()) {
                    throw new IOException("Could not replace native library: " + libFile);
                }
                if (!tempFile.renameTo(libFile)) {
                    throw new IOException("Could not install native library: " + libFile);
                }
                findSo = true;
            } finally {
                if (tempFile.exists()) {
                    tempFile.delete();
                }
            }
            Log.d(TAG, "copy so " + entry.getName() + " of " + cpuArch);
        }
        return findSo;
    }

    private static void copySo(byte[] buffer, InputStream input, File target) throws IOException {
        try (BufferedInputStream bufferedInput = new BufferedInputStream(input);
             BufferedOutputStream bufferedOutput = new BufferedOutputStream(new FileOutputStream(target))) {
            int count;
            while ((count = bufferedInput.read(buffer)) != -1) {
                bufferedOutput.write(buffer, 0, count);
            }
            bufferedOutput.flush();
        }
    }
}
