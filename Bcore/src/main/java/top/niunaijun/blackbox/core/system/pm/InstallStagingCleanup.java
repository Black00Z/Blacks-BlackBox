package top.niunaijun.blackbox.core.system.pm;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

import top.niunaijun.blackbox.utils.BzFileUtils;

/** Removes only UUID-named APK staging artifacts left by a process interrupted during install. */
final class InstallStagingCleanup {
    private static final String UUID =
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final Pattern STAGED_INPUT = Pattern.compile(
            UUID + "\\.apks?", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXTRACTED_BUNDLE = Pattern.compile(
            "apks_" + UUID, Pattern.CASE_INSENSITIVE);

    private InstallStagingCleanup() {
    }

    static final class Result {
        final boolean complete;
        final List<String> remainingPaths;

        private Result(List<String> remainingPaths) {
            this.remainingPaths = Collections.unmodifiableList(new ArrayList<>(remainingPaths));
            this.complete = remainingPaths.isEmpty();
        }
    }

    static Result cleanup(File cacheDir) {
        List<String> remainingPaths = new ArrayList<>();
        if (cacheDir == null || !InstallBackupRecovery.isSafeRoot(cacheDir)) {
            remainingPaths.add(cacheDir == null ? "<null cache directory>" : cacheDir.getAbsolutePath());
            return new Result(remainingPaths);
        }
        if (!cacheDir.exists()) {
            return new Result(remainingPaths);
        }
        if (!cacheDir.isDirectory()) {
            remainingPaths.add(cacheDir.getAbsolutePath());
            return new Result(remainingPaths);
        }

        File[] entries = cacheDir.listFiles();
        if (entries == null) {
            remainingPaths.add(cacheDir.getAbsolutePath());
            return new Result(remainingPaths);
        }
        for (File entry : entries) {
            String name = entry.getName();
            if (!STAGED_INPUT.matcher(name).matches()
                    && !EXTRACTED_BUNDLE.matcher(name).matches()) {
                continue;
            }
            int deleted;
            try {
                deleted = BzFileUtils.deleteDir(entry);
            } catch (Throwable deleteError) {
                deleted = 0;
            }
            if (deleted == 0 || entry.exists()) {
                remainingPaths.add(entry.getAbsolutePath());
            }
        }
        return new Result(remainingPaths);
    }
}
