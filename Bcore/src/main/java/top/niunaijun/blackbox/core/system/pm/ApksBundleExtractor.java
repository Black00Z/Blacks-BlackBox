package top.niunaijun.blackbox.core.system.pm;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import top.niunaijun.blackbox.utils.BzFileUtils;

/** Extracts a bounded APK set from a bundletool or SAI APKS archive. */
final class ApksBundleExtractor {
    private static final Limits DEFAULT_LIMITS = new Limits(
            10000,
            512,
            2L * 1024 * 1024 * 1024,
            4L * 1024 * 1024 * 1024,
            128L * 1024 * 1024);

    private ApksBundleExtractor() {
    }

    static final class Limits {
        final int maxArchiveEntries;
        final int maxApkEntries;
        final long maxEntryBytes;
        final long maxTotalBytes;
        final long minimumFreeBytes;

        Limits(int maxArchiveEntries, int maxApkEntries, long maxEntryBytes,
               long maxTotalBytes, long minimumFreeBytes) {
            if (maxArchiveEntries <= 0 || maxApkEntries <= 0 || maxEntryBytes < 0
                    || maxTotalBytes < 0 || minimumFreeBytes < 0) {
                throw new IllegalArgumentException("APKS extraction limits must be non-negative");
            }
            this.maxArchiveEntries = maxArchiveEntries;
            this.maxApkEntries = maxApkEntries;
            this.maxEntryBytes = maxEntryBytes;
            this.maxTotalBytes = maxTotalBytes;
            this.minimumFreeBytes = minimumFreeBytes;
        }
    }

    static boolean isBundle(File file) {
        if (file == null) {
            return false;
        }
        String name = file.getName();
        if (name != null && name.toLowerCase(Locale.ROOT).endsWith(".apks")) {
            return true;
        }
        try (ZipFile zipFile = new ZipFile(file)) {
            if (zipFile.size() > DEFAULT_LIMITS.maxArchiveEntries) {
                return false;
            }
            Enumeration<? extends ZipEntry> entries = zipFile.entries();
            int apkCount = 0;
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry != null && !entry.isDirectory()
                        && hasApkExtension(entry.getName())
                        && ++apkCount >= 2) {
                    return true;
                }
            }
        } catch (IOException ignored) {
            // Not a readable ZIP archive.
        }
        return false;
    }

    static List<File> extract(File apksFile, File outDir) throws IOException {
        return extract(apksFile, outDir, DEFAULT_LIMITS);
    }

    static List<File> extract(File apksFile, File outDir, Limits limits) throws IOException {
        if (apksFile == null || outDir == null || limits == null) {
            throw new IOException("APKS source, output directory, and limits are required");
        }
        if (!outDir.isDirectory()) {
            throw new IOException("Could not create APKS staging directory");
        }

        ArrayList<File> extracted = new ArrayList<>();
        try (ZipFile zipFile = new ZipFile(apksFile)) {
            if (zipFile.size() > limits.maxArchiveEntries) {
                throw new IOException("APKS archive contains too many entries");
            }
            boolean hasSplitSet = hasSplitSet(zipFile);
            int apkCount = 0;
            long totalBytes = 0;
            long availableBytes = Math.max(0, outDir.getUsableSpace() - limits.minimumFreeBytes);
            long totalLimit = Math.min(limits.maxTotalBytes, availableBytes);

            Enumeration<? extends ZipEntry> entries = zipFile.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry == null || entry.isDirectory() || !hasApkExtension(entry.getName())) {
                    continue;
                }
                if (hasSplitSet && !isApkInSplitSet(entry.getName())) {
                    // Bundletool archives may also contain universal or standalone APKs.
                    // Use the split set as a unit instead of mixing multiple base APKs.
                    continue;
                }
                if (++apkCount > limits.maxApkEntries) {
                    throw new IOException("APKS archive contains too many APK files");
                }

                String safeName = safeZipEntryFileName(entry.getName());
                if (safeName == null) {
                    continue;
                }
                long remainingTotalBytes = totalLimit - totalBytes;
                long entryLimit = Math.min(limits.maxEntryBytes, remainingTotalBytes);
                long declaredSize = entry.getSize();
                if (entryLimit < 0 || (declaredSize >= 0 && declaredSize > entryLimit)) {
                    throw new IOException("APKS expanded data exceeds the available staging limit");
                }

                File outFile = uniqueApkFile(outDir, safeName);
                try (InputStream inputStream = zipFile.getInputStream(entry)) {
                    if (inputStream == null) {
                        throw new IOException("Could not read APK entry: " + entry.getName());
                    }
                    long copiedBytes = BzFileUtils.copyFileOrThrow(inputStream, outFile, entryLimit);
                    if (declaredSize >= 0 && copiedBytes != declaredSize) {
                        throw new IOException("APKS entry size did not match its directory record");
                    }
                    totalBytes += copiedBytes;
                    extracted.add(outFile);
                }
            }
            return extracted;
        } catch (IOException | RuntimeException error) {
            BzFileUtils.deleteDir(outDir);
            throw error;
        }
    }

    private static boolean hasSplitSet(ZipFile zipFile) {
        Enumeration<? extends ZipEntry> entries = zipFile.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            if (entry != null && !entry.isDirectory() && isApkInSplitSet(entry.getName())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasApkExtension(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).endsWith(".apk");
    }

    private static boolean isApkInSplitSet(String entryName) {
        if (entryName == null) {
            return false;
        }
        String normalized = entryName.replace('\\', '/').toLowerCase(Locale.ROOT);
        return normalized.startsWith("splits/") && normalized.endsWith(".apk");
    }

    private static String safeZipEntryFileName(String entryName) {
        if (entryName == null) {
            return null;
        }
        String normalized = entryName.replace('\\', '/');
        int separator = normalized.lastIndexOf('/');
        String fileName = separator >= 0 ? normalized.substring(separator + 1) : normalized;
        if (fileName.isEmpty() || fileName.contains("..")
                || !hasApkExtension(fileName)) {
            return null;
        }
        return fileName;
    }

    private static File uniqueApkFile(File directory, String fileName) {
        File candidate = new File(directory, fileName);
        if (!candidate.exists()) {
            return candidate;
        }
        String base = stripApkExtension(fileName);
        for (int index = 1; index <= 1000; index++) {
            candidate = new File(directory, base + "_" + index + ".apk");
            if (!candidate.exists()) {
                return candidate;
            }
        }
        return new File(directory, UUID.randomUUID().toString() + ".apk");
    }

    private static String stripApkExtension(String name) {
        String lowerName = name.toLowerCase(Locale.ROOT);
        return lowerName.endsWith(".apk") ? name.substring(0, name.length() - 4) : name;
    }
}
