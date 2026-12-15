package top.niunaijun.blackbox.core.system.pm;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class InstallBackupRecoveryTest {
    private static final String PACKAGE = "example.package_with_underscores";
    private static final String UUID_ONE = "00000000-0000-0000-0000-000000000001";
    private static final String UUID_TWO = "00000000-0000-0000-0000-000000000002";
    private static final String UUID_THREE = "00000000-0000-0000-0000-000000000003";

    @Rule
    public final TemporaryFolder temporaryFolder =
            new TemporaryFolder(canonicalTemporaryDirectory());

    private static File canonicalTemporaryDirectory() {
        try {
            return new File(System.getProperty("java.io.tmpdir")).getCanonicalFile();
        } catch (IOException error) {
            throw new IllegalStateException("Could not resolve the temporary test directory", error);
        }
    }

    @Test
    public void restoresBackupWhenCanonicalDirectoryIsAbsent() throws Exception {
        File cacheDir = temporaryFolder.newFolder("cache");
        File appRootDir = temporaryFolder.newFolder("apps");
        File backup = createBackup(cacheDir, PACKAGE, UUID_ONE, "old-package");

        List<InstallBackupRecovery.RecoveryIssue> issues = recover(cacheDir, appRootDir);

        File canonical = new File(appRootDir, PACKAGE);
        assertTrue(issues.isEmpty());
        assertTrue(new File(canonical, "usable.marker").isFile());
        assertFalse(backup.exists());
    }

    @Test
    public void packageRecoveryLeavesOtherPackagesForTheirOwnInstallOrStartupPass() throws Exception {
        File cacheDir = temporaryFolder.newFolder("package-recovery-cache");
        File appRootDir = temporaryFolder.newFolder("package-recovery-apps");
        File targetBackup = createBackup(cacheDir, PACKAGE, UUID_ONE, "target-package");
        File unrelatedBackup = createBackup(cacheDir, "other.package", UUID_TWO, "other-package");

        List<InstallBackupRecovery.RecoveryIssue> issues = InstallBackupRecovery.recoverPackage(
                cacheDir, appRootDir, PACKAGE, markerValidator());

        assertTrue(issues.isEmpty());
        assertTrue(new File(new File(appRootDir, PACKAGE), "usable.marker").isFile());
        assertFalse(targetBackup.exists());
        assertTrue(unrelatedBackup.exists());
        assertFalse(new File(appRootDir, "other.package").exists());
    }

    @Test
    public void packageRecoveryRejectsPathLikePackageNames() throws Exception {
        File cacheDir = temporaryFolder.newFolder("unsafe-package-cache");
        File appRootDir = temporaryFolder.newFolder("unsafe-package-apps");

        List<InstallBackupRecovery.RecoveryIssue> issues = InstallBackupRecovery.recoverPackage(
                cacheDir, appRootDir, "../outside", markerValidator());

        assertEquals(1, issues.size());
        assertFalse(new File(appRootDir.getParentFile(), "outside").exists());
    }

    @Test
    public void replacesPartialCanonicalDirectoryWithUsableBackup() throws Exception {
        File cacheDir = temporaryFolder.newFolder("cache");
        File appRootDir = temporaryFolder.newFolder("apps");
        File canonical = new File(appRootDir, PACKAGE);
        assertTrue(canonical.mkdir());
        write(new File(canonical, "partial.marker"), "partial");
        File backup = createBackup(cacheDir, PACKAGE, UUID_ONE, "old-package");

        List<InstallBackupRecovery.RecoveryIssue> issues = recover(cacheDir, appRootDir);

        assertTrue(issues.isEmpty());
        assertFalse(new File(canonical, "partial.marker").exists());
        assertTrue(new File(canonical, "usable.marker").isFile());
        assertFalse(backup.exists());
    }

    @Test
    public void retainsUsableCanonicalAndRetriesBackupCleanup() throws Exception {
        File cacheDir = temporaryFolder.newFolder("cache");
        File appRootDir = temporaryFolder.newFolder("apps");
        File canonical = new File(appRootDir, PACKAGE);
        assertTrue(canonical.mkdir());
        write(new File(canonical, "usable.marker"), "committed-package");
        File backup = createBackup(cacheDir, PACKAGE, UUID_ONE, "old-package");

        List<InstallBackupRecovery.RecoveryIssue> issues = InstallBackupRecovery.recover(
                cacheDir, appRootDir, markerValidator(), new InstallBackupRecovery.FileOperations() {
                    @Override
                    public boolean delete(File file) {
                        return isWithin(file, backup) ? false : file.delete();
                    }

                    @Override
                    public boolean rename(File source, File destination) {
                        return source.renameTo(destination);
                    }
                });

        assertEquals(1, issues.size());
        assertTrue(new File(canonical, "usable.marker").isFile());
        assertTrue(new File(canonical, "usable.marker").length() > 0);
        assertTrue(backup.exists());

        assertTrue(recover(cacheDir, appRootDir).isEmpty());
        assertTrue(new File(canonical, "usable.marker").isFile());
        assertFalse(backup.exists());
    }

    @Test
    public void ignoresMalformedBackupNames() throws Exception {
        File cacheDir = temporaryFolder.newFolder("cache");
        File appRootDir = temporaryFolder.newFolder("apps");
        File malformedUuid = new File(cacheDir, "install_backup_" + PACKAGE + "_not-a-uuid");
        File emptyPackage = new File(cacheDir,
                "install_backup__" + UUID_ONE);
        File incompleteUuid = new File(cacheDir,
                "install_backup_" + PACKAGE + "_00000000-0000-0000-0000-00000000000");
        assertTrue(malformedUuid.mkdir());
        assertTrue(emptyPackage.mkdir());
        assertTrue(incompleteUuid.mkdir());

        List<InstallBackupRecovery.RecoveryIssue> issues = recover(cacheDir, appRootDir);

        assertTrue(issues.isEmpty());
        assertTrue(malformedUuid.exists());
        assertTrue(emptyPackage.exists());
        assertTrue(incompleteUuid.exists());
        assertFalse(new File(appRootDir, PACKAGE).exists());
    }

    @Test
    public void selectsNewestBackupAndBreaksTimestampTiesByName() throws Exception {
        File cacheDir = temporaryFolder.newFolder("cache");
        File appRootDir = temporaryFolder.newFolder("apps");
        File older = createBackup(cacheDir, PACKAGE, UUID_ONE, "older");
        File newestByName = createBackup(cacheDir, PACKAGE, UUID_TWO, "newest-by-name");
        File newestOther = createBackup(cacheDir, PACKAGE, UUID_THREE, "newest-other");
        assertTrue(older.setLastModified(1_000L));
        assertTrue(newestByName.setLastModified(2_000L));
        assertTrue(newestOther.setLastModified(2_000L));

        List<InstallBackupRecovery.RecoveryIssue> issues = recover(cacheDir, appRootDir);

        File canonical = new File(appRootDir, PACKAGE);
        assertTrue(issues.isEmpty());
        assertEquals("newest-by-name", read(new File(canonical, "usable.marker")));
        assertFalse(older.exists());
        assertFalse(newestByName.exists());
        assertFalse(newestOther.exists());
    }

    @Test
    public void failedDeleteOrRenameKeepsBackupAvailable() throws Exception {
        File deleteCache = temporaryFolder.newFolder("delete-cache");
        File deleteApps = temporaryFolder.newFolder("delete-apps");
        File partialCanonical = new File(deleteApps, PACKAGE);
        assertTrue(partialCanonical.mkdir());
        write(new File(partialCanonical, "partial.marker"), "partial");
        File deleteBackup = createBackup(deleteCache, PACKAGE, UUID_ONE, "old-package");

        List<InstallBackupRecovery.RecoveryIssue> deleteIssues = InstallBackupRecovery.recover(
                deleteCache, deleteApps, markerValidator(), new InstallBackupRecovery.FileOperations() {
                    @Override
                    public boolean delete(File file) {
                        return file.equals(partialCanonical) ? false : file.delete();
                    }

                    @Override
                    public boolean rename(File source, File destination) {
                        return source.renameTo(destination);
                    }
                });

        assertFalse(deleteIssues.isEmpty());
        assertTrue(deleteBackup.exists());
        assertTrue(partialCanonical.exists());

        File renameCache = temporaryFolder.newFolder("rename-cache");
        File renameApps = temporaryFolder.newFolder("rename-apps");
        File renameBackup = createBackup(renameCache, PACKAGE, UUID_TWO, "old-package");
        List<InstallBackupRecovery.RecoveryIssue> renameIssues = InstallBackupRecovery.recover(
                renameCache, renameApps, markerValidator(), new InstallBackupRecovery.FileOperations() {
                    @Override
                    public boolean delete(File file) {
                        return file.delete();
                    }

                    @Override
                    public boolean rename(File source, File destination) {
                        return false;
                    }
                });

        assertFalse(renameIssues.isEmpty());
        assertTrue(renameBackup.exists());
        assertFalse(new File(renameApps, PACKAGE).exists());
    }

    @Test
    public void renameRetriesOnceAfterTransientFailure() throws Exception {
        File parent = temporaryFolder.newFolder("rename-retry");
        File backup = new File(parent, "backup");
        File canonical = new File(parent, "canonical");
        assertTrue(backup.mkdir());
        write(new File(backup, "marker"), "old-package");
        final int[] attempts = {0};

        boolean restored = InstallBackupRecovery.renameWithRetry(
                backup, canonical, new InstallBackupRecovery.FileOperations() {
                    @Override
                    public boolean delete(File file) {
                        return file.delete();
                    }

                    @Override
                    public boolean rename(File source, File destination) {
                        attempts[0]++;
                        return attempts[0] > 1 && source.renameTo(destination);
                    }
                });

        assertTrue(restored);
        assertEquals(2, attempts[0]);
        assertFalse(backup.exists());
        assertEquals("old-package", read(new File(canonical, "marker")));
    }

    @Test
    public void unchangedCanonicalPackageIsPreservedDuringJournalRecovery() throws Exception {
        File appRootDir = temporaryFolder.newFolder("unchanged-journal-apps");
        File cacheDir = temporaryFolder.newFolder("unchanged-journal-cache");
        File canonical = new File(appRootDir, PACKAGE);
        assertTrue(canonical.mkdir());
        File packageConf = new File(canonical, "package.conf");
        write(packageConf, "pre-transaction-settings");
        File backup = createBackup(cacheDir, PACKAGE, UUID_ONE, "old-package");

        boolean cleaned = InstallBackupRecovery.cleanupUncommittedCanonicalDirectory(
                appRootDir, PACKAGE, "same-fingerprint", "same-fingerprint");

        assertTrue(cleaned);
        assertTrue(packageConf.isFile());
        assertTrue(backup.exists());
    }

    @Test
    public void removesFilesCreatedByInterruptedFirstInstallWithoutChangingPackageConf() throws Exception {
        File appRootDir = temporaryFolder.newFolder("fresh-install-journal-apps");
        File canonical = new File(appRootDir, PACKAGE);
        assertTrue(canonical.mkdir());
        File partialApk = new File(canonical, "base.apk");
        write(partialApk, "partial-first-install");

        boolean cleaned = InstallBackupRecovery.cleanupUncommittedCanonicalDirectory(
                appRootDir, PACKAGE, null, null, false);

        assertTrue(cleaned);
        assertFalse(canonical.exists());
        assertFalse(partialApk.exists());
    }

    @Test
    public void changedCanonicalPackageIsRemovedWithoutTouchingInstallBackup() throws Exception {
        File appRootDir = temporaryFolder.newFolder("changed-journal-apps");
        File cacheDir = temporaryFolder.newFolder("changed-journal-cache");
        File canonical = new File(appRootDir, PACKAGE);
        assertTrue(canonical.mkdir());
        write(new File(canonical, "package.conf"), "uncommitted-settings");
        write(new File(canonical, "partial.apk"), "partial-install");
        File backup = createBackup(cacheDir, PACKAGE, UUID_ONE, "old-package");

        boolean cleaned = InstallBackupRecovery.cleanupUncommittedCanonicalDirectory(
                appRootDir, PACKAGE, "before-fingerprint", "after-fingerprint");

        assertTrue(cleaned);
        assertFalse(canonical.exists());
        assertTrue(backup.exists());
    }

    @Test
    public void failedCanonicalCleanupIsReportedAndLeavesBackupForRetry() throws Exception {
        File appRootDir = temporaryFolder.newFolder("failed-journal-apps");
        File cacheDir = temporaryFolder.newFolder("failed-journal-cache");
        final File canonical = new File(appRootDir, PACKAGE);
        assertTrue(canonical.mkdir());
        write(new File(canonical, "package.conf"), "uncommitted-settings");
        File backup = createBackup(cacheDir, PACKAGE, UUID_ONE, "old-package");

        boolean cleaned = InstallBackupRecovery.cleanupUncommittedCanonicalDirectory(
                appRootDir, PACKAGE, "before-fingerprint", "after-fingerprint",
                new InstallBackupRecovery.FileOperations() {
                    @Override
                    public boolean delete(File file) {
                        return file.getName().startsWith(".app-id-rollback-") ? false : file.delete();
                    }

                    @Override
                    public boolean rename(File source, File destination) {
                        return source.renameTo(destination);
                    }
                });

        assertFalse(cleaned);
        File cleanupDirectory = new File(appRootDir, ".app-id-rollback-" + PACKAGE);
        assertFalse(canonical.exists());
        assertTrue(cleanupDirectory.exists());
        assertTrue(backup.exists());

        assertTrue(InstallBackupRecovery.cleanupUncommittedCanonicalDirectory(
                appRootDir, PACKAGE, null, null));
        assertFalse(cleanupDirectory.exists());
        assertTrue(backup.exists());
    }

    @Test
    public void deletingCanonicalSymlinkDoesNotTouchItsTarget() throws Exception {
        File appRootDir = temporaryFolder.newFolder("journal-symlink-apps");
        File outsideDirectory = temporaryFolder.newFolder("journal-symlink-target");
        File outsideFile = new File(outsideDirectory, "keep.txt");
        write(outsideFile, "keep");
        File canonical = new File(appRootDir, PACKAGE);
        Files.createSymbolicLink(canonical.toPath(), outsideDirectory.toPath());

        boolean cleaned = InstallBackupRecovery.cleanupUncommittedCanonicalDirectory(
                appRootDir, PACKAGE, "before-fingerprint", "after-fingerprint");

        assertTrue(cleaned);
        assertFalse(Files.exists(canonical.toPath()));
        assertTrue(outsideFile.isFile());
        assertEquals("keep", read(outsideFile));
    }

    @Test
    public void cleanupRefusesSymlinkedAppRoot() throws Exception {
        File realAppRootDir = temporaryFolder.newFolder("journal-real-apps");
        File symlinkedAppRootDir = new File(temporaryFolder.getRoot(), "journal-apps-link");
        Files.createSymbolicLink(symlinkedAppRootDir.toPath(), realAppRootDir.toPath());
        File canonical = new File(realAppRootDir, PACKAGE);
        assertTrue(canonical.mkdir());
        File packageConf = new File(canonical, "package.conf");
        write(packageConf, "uncommitted-settings");

        boolean cleaned = InstallBackupRecovery.cleanupUncommittedCanonicalDirectory(
                symlinkedAppRootDir, PACKAGE, "before-fingerprint", "after-fingerprint");

        assertFalse(cleaned);
        assertTrue(packageConf.isFile());
    }

    @Test
    public void replacingSymlinkDoesNotDeleteItsTarget() throws Exception {
        File cacheDir = temporaryFolder.newFolder("symlink-cache");
        File appRootDir = temporaryFolder.newFolder("symlink-apps");
        File outsideDirectory = temporaryFolder.newFolder("outside-package-data");
        File outsideFile = new File(outsideDirectory, "keep.txt");
        write(outsideFile, "keep");
        File canonical = new File(appRootDir, PACKAGE);
        Files.createSymbolicLink(canonical.toPath(), outsideDirectory.toPath());
        File backup = createBackup(cacheDir, PACKAGE, UUID_ONE, "old-package");

        List<InstallBackupRecovery.RecoveryIssue> issues = recover(cacheDir, appRootDir);

        assertTrue(issues.isEmpty());
        assertTrue(outsideFile.isFile());
        assertEquals("keep", read(outsideFile));
        assertTrue(new File(canonical, "usable.marker").isFile());
        assertFalse(backup.exists());
    }

    @Test
    public void symlinkedAppRootLeavesOutsideFilesAndBackupUntouched() throws Exception {
        File cacheDir = temporaryFolder.newFolder("symlink-root-cache");
        File outsideAppRoot = temporaryFolder.newFolder("outside-app-root");
        File symlinkedAppRoot = new File(temporaryFolder.getRoot(), "app-root-link");
        Files.createSymbolicLink(symlinkedAppRoot.toPath(), outsideAppRoot.toPath());
        File partialCanonical = new File(outsideAppRoot, PACKAGE);
        assertTrue(partialCanonical.mkdir());
        File outsideFile = new File(partialCanonical, "keep.txt");
        write(outsideFile, "keep");
        File backup = createBackup(cacheDir, PACKAGE, UUID_ONE, "old-package");

        List<InstallBackupRecovery.RecoveryIssue> issues = recover(cacheDir, symlinkedAppRoot);

        assertFalse(issues.isEmpty());
        assertTrue(backup.exists());
        assertTrue(outsideFile.isFile());
        assertEquals("keep", read(outsideFile));
    }

    @Test
    public void symlinkedAppRootAncestorLeavesOutsideFilesAndBackupUntouched() throws Exception {
        File cacheDir = temporaryFolder.newFolder("symlink-ancestor-cache");
        File realParent = temporaryFolder.newFolder("real-app-parent");
        File realAppRoot = new File(realParent, "apps");
        assertTrue(realAppRoot.mkdir());
        File symlinkParent = new File(temporaryFolder.getRoot(), "app-parent-link");
        Files.createSymbolicLink(symlinkParent.toPath(), realParent.toPath());
        File symlinkedAppRoot = new File(symlinkParent, "apps");
        File partialCanonical = new File(realAppRoot, PACKAGE);
        assertTrue(partialCanonical.mkdir());
        File outsideFile = new File(partialCanonical, "keep.txt");
        write(outsideFile, "keep");
        File backup = createBackup(cacheDir, PACKAGE, UUID_ONE, "old-package");

        List<InstallBackupRecovery.RecoveryIssue> issues = recover(cacheDir, symlinkedAppRoot);

        assertFalse(issues.isEmpty());
        assertTrue(backup.exists());
        assertTrue(outsideFile.isFile());
        assertEquals("keep", read(outsideFile));
    }

    @Test
    public void symlinkedCacheRootAncestorLeavesBackupUntouched() throws Exception {
        File realParent = temporaryFolder.newFolder("real-cache-parent");
        File realCacheDir = new File(realParent, "cache");
        assertTrue(realCacheDir.mkdir());
        File symlinkParent = new File(temporaryFolder.getRoot(), "cache-parent-link");
        Files.createSymbolicLink(symlinkParent.toPath(), realParent.toPath());
        File symlinkedCacheDir = new File(symlinkParent, "cache");
        File appRootDir = temporaryFolder.newFolder("cache-symlink-apps");
        File backup = createBackup(realCacheDir, PACKAGE, UUID_ONE, "old-package");

        List<InstallBackupRecovery.RecoveryIssue> issues = recover(symlinkedCacheDir, appRootDir);

        assertFalse(issues.isEmpty());
        assertTrue(backup.exists());
        assertFalse(new File(appRootDir, PACKAGE).exists());
    }

    @Test
    public void trailingSeparatorDoesNotMakeAppRootLookLikeSymlink() throws Exception {
        File cacheDir = temporaryFolder.newFolder("trailing-separator-cache");
        File appRoot = temporaryFolder.newFolder("trailing-separator-apps");
        File backup = createBackup(cacheDir, PACKAGE, UUID_ONE, "old-package");
        File appRootWithTrailingSeparator = new File(appRoot.getAbsolutePath() + File.separator);

        List<InstallBackupRecovery.RecoveryIssue> issues = recover(cacheDir, appRootWithTrailingSeparator);

        assertTrue(issues.isEmpty());
        assertTrue(new File(new File(appRoot, PACKAGE), "usable.marker").isFile());
        assertFalse(backup.exists());
    }

    private List<InstallBackupRecovery.RecoveryIssue> recover(File cacheDir, File appRootDir) {
        return InstallBackupRecovery.recover(cacheDir, appRootDir, markerValidator());
    }

    private static InstallBackupRecovery.DirectoryValidator markerValidator() {
        return new InstallBackupRecovery.DirectoryValidator() {
            @Override
            public boolean isUsable(String packageName, File directory) {
                return new File(directory, "usable.marker").isFile();
            }
        };
    }

    private static File createBackup(File cacheDir, String packageName, String uuid,
                                     String markerContents) throws IOException {
        File backup = new File(cacheDir, "install_backup_" + packageName + "_" + uuid);
        assertTrue(backup.mkdir());
        write(new File(backup, "usable.marker"), markerContents);
        return backup;
    }

    private static void write(File file, String contents) throws IOException {
        FileWriter writer = new FileWriter(file);
        try {
            writer.write(contents);
        } finally {
            writer.close();
        }
    }

    private static String read(File file) throws IOException {
        java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.FileReader(file));
        try {
            return reader.readLine();
        } finally {
            reader.close();
        }
    }

    private static boolean isWithin(File file, File parent) {
        String parentPath = parent.getAbsolutePath() + File.separator;
        return file.getAbsolutePath().startsWith(parentPath) || file.equals(parent);
    }
}
