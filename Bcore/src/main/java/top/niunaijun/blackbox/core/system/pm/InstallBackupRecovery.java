package top.niunaijun.blackbox.core.system.pm;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Recovers package directories left behind by an interrupted replacement install. */
public final class InstallBackupRecovery {
    private static final String BACKUP_PREFIX = "install_backup_";
    private static final String APP_ID_ROLLBACK_PREFIX = ".app-id-rollback-";
    private static final Pattern UUID_SUFFIX = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private static final FileOperations DEFAULT_FILE_OPERATIONS = new FileOperations() {
        @Override
        public boolean delete(File file) {
            return file.delete();
        }

        @Override
        public boolean rename(File source, File destination) {
            return source.renameTo(destination);
        }
    };

    private InstallBackupRecovery() {
    }

    /** Validates the persisted package settings and code files in a package directory. */
    public interface DirectoryValidator {
        boolean isUsable(String packageName, File directory);
    }

    /** File operations are injectable so failure paths can be tested without Android APIs. */
    public interface FileOperations {
        boolean delete(File file);

        boolean rename(File source, File destination);
    }

    public static final class RecoveryIssue {
        public final String packageName;
        public final String message;

        RecoveryIssue(String packageName, String message) {
            this.packageName = packageName;
            this.message = message;
        }
    }

    /**
     * Recovers every package represented by an exactly named install backup in {@code cacheDir}.
     * Backup candidates are considered newest-first by modification time, with a name tie-breaker.
     */
    public static List<RecoveryIssue> recover(File cacheDir, File appRootDir,
                                               DirectoryValidator validator) {
        return recover(cacheDir, appRootDir, null, validator, DEFAULT_FILE_OPERATIONS);
    }

    static List<RecoveryIssue> recover(File cacheDir, File appRootDir,
                                       DirectoryValidator validator, FileOperations fileOperations) {
        return recover(cacheDir, appRootDir, null, validator, fileOperations);
    }

    /** Recovers only the named package before an install replaces its package directory. */
    public static List<RecoveryIssue> recoverPackage(File cacheDir, File appRootDir,
                                                      String packageName,
                                                      DirectoryValidator validator) {
        return recover(cacheDir, appRootDir, packageName, validator, DEFAULT_FILE_OPERATIONS);
    }

    private static List<RecoveryIssue> recover(File cacheDir, File appRootDir,
                                                String packageName,
                                                DirectoryValidator validator,
                                                FileOperations fileOperations) {
        List<RecoveryIssue> issues = new ArrayList<>();
        if (cacheDir == null || appRootDir == null || validator == null || fileOperations == null) {
            return issues;
        }
        if (packageName != null && !isSafePackageName(packageName)) {
            issues.add(new RecoveryIssue(packageName, "Invalid package name; recovery was skipped."));
            return issues;
        }
        if (!isSafeRoot(cacheDir)) {
            issues.add(new RecoveryIssue("", "Install backup directory traverses a symbolic link; recovery was skipped."));
            return issues;
        }
        if (!isSafeRoot(appRootDir)) {
            issues.add(new RecoveryIssue("", "Package app root traverses a symbolic link; recovery was skipped."));
            return issues;
        }
        File[] entries = cacheDir.listFiles();
        if (entries == null) {
            if (cacheDir.exists()) {
                issues.add(new RecoveryIssue("", "Could not list install backup directory: "
                        + cacheDir.getAbsolutePath()));
            }
            return issues;
        }

        Map<String, List<File>> backupsByPackage = new HashMap<>();
        for (File entry : entries) {
            String backupPackageName = packageNameFromBackupName(entry.getName());
            if (backupPackageName == null
                    || (packageName != null && !packageName.equals(backupPackageName))) {
                continue;
            }
            List<File> backups = backupsByPackage.get(backupPackageName);
            if (backups == null) {
                backups = new ArrayList<>();
                backupsByPackage.put(backupPackageName, backups);
            }
            backups.add(entry);
        }

        for (Map.Entry<String, List<File>> entry : backupsByPackage.entrySet()) {
            String recoveredPackageName = entry.getKey();
            List<File> backups = entry.getValue();
            sortNewestFirst(backups);
            recoverPackage(recoveredPackageName, new File(appRootDir, recoveredPackageName), backups,
                    validator, fileOperations, issues);
        }
        return issues;
    }

    private static boolean isSafePackageName(String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return false;
        }
        boolean segmentHasCharacter = false;
        for (int i = 0; i < packageName.length(); i++) {
            char value = packageName.charAt(i);
            if (value == '.') {
                if (!segmentHasCharacter) {
                    return false;
                }
                segmentHasCharacter = false;
            } else if ((value >= 'a' && value <= 'z') || (value >= 'A' && value <= 'Z')
                    || (value >= '0' && value <= '9') || value == '_') {
                segmentHasCharacter = true;
            } else {
                return false;
            }
        }
        return segmentHasCharacter;
    }

    static boolean isSafeRoot(File directory) {
        return directory != null && !hasSymlinkParent(directory) && !isSymlink(directory);
    }

    static boolean renameWithRetry(File source, File destination, FileOperations fileOperations) {
        if (source == null || destination == null || fileOperations == null) {
            return false;
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            if (!pathExists(source)) {
                return pathExists(destination);
            }
            if (pathExists(destination)) {
                return false;
            }
            try {
                fileOperations.rename(source, destination);
            } catch (Throwable ignored) {
                // Verify the paths after each attempt; rename may fail after taking effect.
            }
            if (!pathExists(source) && pathExists(destination)) {
                return true;
            }
        }
        return !pathExists(source) && pathExists(destination);
    }

    static boolean renameWithRetry(File source, File destination) {
        return renameWithRetry(source, destination, DEFAULT_FILE_OPERATIONS);
    }

    /** Removes canonical files written by an uncommitted install, but never an unchanged prior package. */
    static boolean cleanupUncommittedCanonicalDirectory(File appRootDir, String packageName,
                                                         String beforePackageConfFingerprint,
                                                         String currentPackageConfFingerprint) {
        return cleanupUncommittedCanonicalDirectory(appRootDir, packageName,
                beforePackageConfFingerprint, currentPackageConfFingerprint, true,
                DEFAULT_FILE_OPERATIONS);
    }

    static boolean cleanupUncommittedCanonicalDirectory(File appRootDir, String packageName,
                                                         String beforePackageConfFingerprint,
                                                         String currentPackageConfFingerprint,
                                                         boolean canonicalDirectoryExistedBefore) {
        return cleanupUncommittedCanonicalDirectory(appRootDir, packageName,
                beforePackageConfFingerprint, currentPackageConfFingerprint,
                canonicalDirectoryExistedBefore, DEFAULT_FILE_OPERATIONS);
    }

    static boolean cleanupUncommittedCanonicalDirectory(File appRootDir, String packageName,
                                                         String beforePackageConfFingerprint,
                                                         String currentPackageConfFingerprint,
                                                         FileOperations fileOperations) {
        return cleanupUncommittedCanonicalDirectory(appRootDir, packageName,
                beforePackageConfFingerprint, currentPackageConfFingerprint, true, fileOperations);
    }

    static boolean cleanupUncommittedCanonicalDirectory(File appRootDir, String packageName,
                                                         String beforePackageConfFingerprint,
                                                         String currentPackageConfFingerprint,
                                                         boolean canonicalDirectoryExistedBefore,
                                                         FileOperations fileOperations) {
        boolean packageConfChanged = AppIdRegistryRecovery.hasPackageConfChanged(
                beforePackageConfFingerprint, currentPackageConfFingerprint);
        if (appRootDir == null || !isSafePackageName(packageName)
                || fileOperations == null || !isSafeRoot(appRootDir)) {
            return false;
        }

        File canonicalDirectory = new File(appRootDir, packageName);
        File cleanupDirectory = new File(appRootDir, APP_ID_ROLLBACK_PREFIX + packageName);
        if (!isDirectChildOf(canonicalDirectory, appRootDir)
                || !isDirectChildOf(cleanupDirectory, appRootDir)) {
            return false;
        }
        if (pathExists(cleanupDirectory)
                && (!deleteTree(cleanupDirectory, fileOperations) || pathExists(cleanupDirectory))) {
            return false;
        }
        boolean canonicalDirectoryWasCreatedByTransaction = !canonicalDirectoryExistedBefore;
        if ((!packageConfChanged && !canonicalDirectoryWasCreatedByTransaction)
                || !pathExists(canonicalDirectory)) {
            return true;
        }
        if (!renameWithRetry(canonicalDirectory, cleanupDirectory, fileOperations)) {
            return false;
        }
        return deleteTree(cleanupDirectory, fileOperations) && !pathExists(cleanupDirectory);
    }

    private static void recoverPackage(String packageName, File canonicalDirectory,
                                       List<File> backups, DirectoryValidator validator,
                                       FileOperations fileOperations, List<RecoveryIssue> issues) {
        if (isUsable(validator, packageName, canonicalDirectory)) {
            deleteBackups(packageName, backups, fileOperations, issues);
            return;
        }

        File newestUsableBackup = null;
        for (File backup : backups) {
            if (isUsable(validator, packageName, backup)) {
                newestUsableBackup = backup;
                break;
            }
        }
        if (newestUsableBackup == null) {
            issues.add(new RecoveryIssue(packageName,
                    "No usable package directory or install backup was found; existing data was left untouched."));
            return;
        }

        if (pathExists(canonicalDirectory) && !deleteTree(canonicalDirectory, fileOperations)) {
            issues.add(new RecoveryIssue(packageName,
                    "Could not remove the partial canonical package directory; backup was retained at "
                            + newestUsableBackup.getAbsolutePath()));
            return;
        }
        if (pathExists(canonicalDirectory)) {
            issues.add(new RecoveryIssue(packageName,
                    "The partial canonical package directory still exists; backup was retained at "
                            + newestUsableBackup.getAbsolutePath()));
            return;
        }
        File parent = canonicalDirectory.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            parent.mkdirs();
            if (!parent.isDirectory()) {
                issues.add(new RecoveryIssue(packageName,
                        "Could not create the canonical package parent; backup was retained at "
                                + newestUsableBackup.getAbsolutePath()));
                return;
            }
        }

        if (!renameWithRetry(newestUsableBackup, canonicalDirectory, fileOperations)) {
            issues.add(new RecoveryIssue(packageName,
                    "Could not restore install backup; backup was retained at "
                            + newestUsableBackup.getAbsolutePath()));
            return;
        }
        if (!isUsable(validator, packageName, canonicalDirectory)) {
            try {
                if (!pathExists(newestUsableBackup)) {
                    fileOperations.rename(canonicalDirectory, newestUsableBackup);
                }
            } catch (Throwable ignored) {
                // Keep reporting the incomplete restore below.
            }
            issues.add(new RecoveryIssue(packageName,
                    "Restored package directory failed validation; install backup recovery is incomplete at "
                            + (pathExists(newestUsableBackup)
                            ? newestUsableBackup.getAbsolutePath() : canonicalDirectory.getAbsolutePath())));
            return;
        }

        deleteBackups(packageName, backups, fileOperations, issues);
    }

    private static boolean isUsable(DirectoryValidator validator, String packageName, File directory) {
        try {
            return pathExists(directory) && !hasSymlinkParent(directory) && !isSymlink(directory)
                    && validator.isUsable(packageName, directory);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void deleteBackups(String packageName, List<File> backups,
                                      FileOperations fileOperations, List<RecoveryIssue> issues) {
        for (File backup : backups) {
            if (pathExists(backup) && !deleteTree(backup, fileOperations)) {
                issues.add(new RecoveryIssue(packageName,
                        "Could not remove install backup; it was retained for retry at "
                                + backup.getAbsolutePath()));
            }
        }
    }

    private static boolean deleteTree(File file, FileOperations fileOperations) {
        if (hasSymlinkParent(file)) {
            return false;
        }
        boolean symbolicLink = isSymlink(file);
        if (!pathExists(file)) {
            return true;
        }
        if (file.isDirectory() && !symbolicLink) {
            File[] children = file.listFiles();
            if (children == null) {
                return false;
            }
            for (File child : children) {
                if (!deleteTree(child, fileOperations)) {
                    return false;
                }
            }
        }
        try {
            fileOperations.delete(file);
        } catch (Throwable ignored) {
            // Check the path itself below; an operation can fail after completing its work.
        }
        return !pathExists(file);
    }

    private static boolean pathExists(File file) {
        return file.exists() || isSymlink(file);
    }

    private static boolean isDirectChildOf(File child, File parent) {
        try {
            File childParent = child.getAbsoluteFile().getParentFile();
            return childParent != null
                    && childParent.getCanonicalFile().equals(parent.getCanonicalFile());
        } catch (IOException unsafePath) {
            return false;
        }
    }

    private static boolean isSymlink(File file) {
        if (file == null) {
            return false;
        }
        try {
            File absoluteFile = file.getAbsoluteFile();
            return !absoluteFile.getCanonicalPath().equals(normalizedAbsolutePath(absoluteFile));
        } catch (IOException ignored) {
            // Fail closed: don't traverse a directory if its link status is unknown.
            return true;
        }
    }

    private static boolean hasSymlinkParent(File file) {
        if (file == null) {
            return true;
        }
        try {
            File parent = file.getAbsoluteFile().getParentFile();
            return parent != null
                    && !parent.getCanonicalPath().equals(normalizedAbsolutePath(parent));
        } catch (IOException ignored) {
            return true;
        }
    }

    private static String normalizedAbsolutePath(File file) {
        String path = file.getAbsolutePath();
        while (path.length() > 1 && path.endsWith(File.separator)) {
            path = path.substring(0, path.length() - File.separator.length());
        }
        return path;
    }

    private static void sortNewestFirst(List<File> backups) {
        Collections.sort(backups, new Comparator<File>() {
            @Override
            public int compare(File first, File second) {
                int byModifiedTime = Long.compare(second.lastModified(), first.lastModified());
                return byModifiedTime != 0 ? byModifiedTime : first.getName().compareTo(second.getName());
            }
        });
    }

    private static String packageNameFromBackupName(String name) {
        if (name == null || !name.startsWith(BACKUP_PREFIX)) {
            return null;
        }
        int uuidSeparator = name.lastIndexOf('_');
        if (uuidSeparator <= BACKUP_PREFIX.length()) {
            return null;
        }
        String packageName = name.substring(BACKUP_PREFIX.length(), uuidSeparator);
        if (".".equals(packageName) || "..".equals(packageName)
                || packageName.indexOf('/') >= 0 || packageName.indexOf('\\') >= 0) {
            return null;
        }
        String uuid = name.substring(uuidSeparator + 1);
        Matcher matcher = UUID_SUFFIX.matcher(uuid);
        if (!matcher.matches()) {
            return null;
        }
        return packageName;
    }
}
