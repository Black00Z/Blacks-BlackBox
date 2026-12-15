package top.niunaijun.blackbox.core.system.pm;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class InstallStagingCleanupTest {
    private static final String UUID = "00000000-0000-0000-0000-000000000001";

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
    public void removesOnlyRecognizedInstallStagingArtifacts() throws Exception {
        File cacheDir = temporaryFolder.newFolder("cache");
        File stagedApk = new File(cacheDir, UUID + ".apk");
        File stagedApks = new File(cacheDir, UUID + ".apks");
        File extractedBundle = new File(cacheDir, "apks_" + UUID);
        assertTrue(stagedApk.createNewFile());
        assertTrue(stagedApks.createNewFile());
        assertTrue(extractedBundle.mkdir());
        write(new File(extractedBundle, "split.apk"));

        File unrelatedFile = new File(cacheDir, "keep.txt");
        File unrelatedDirectory = new File(cacheDir, "apks_not-a-uuid");
        File installBackup = new File(cacheDir,
                "install_backup_example.package_00000000-0000-0000-0000-000000000001");
        assertTrue(unrelatedFile.createNewFile());
        assertTrue(unrelatedDirectory.mkdir());
        assertTrue(installBackup.mkdir());

        InstallStagingCleanup.Result result = InstallStagingCleanup.cleanup(cacheDir);

        assertTrue(result.complete);
        assertFalse(stagedApk.exists());
        assertFalse(stagedApks.exists());
        assertFalse(extractedBundle.exists());
        assertTrue(unrelatedFile.exists());
        assertTrue(unrelatedDirectory.exists());
        assertTrue(installBackup.exists());
    }

    @Test
    public void refusesToCleanThroughSymlinkedCacheRoot() throws Exception {
        File realCache = temporaryFolder.newFolder("real-cache");
        File stagedApk = new File(realCache, UUID + ".apk");
        assertTrue(stagedApk.createNewFile());
        File symlinkedCache = new File(temporaryFolder.getRoot(), "cache-link");
        Files.createSymbolicLink(symlinkedCache.toPath(), realCache.toPath());

        InstallStagingCleanup.Result result = InstallStagingCleanup.cleanup(symlinkedCache);

        assertFalse(result.complete);
        assertTrue(stagedApk.exists());
    }

    private static void write(File file) throws Exception {
        try (FileWriter writer = new FileWriter(file)) {
            writer.write("staging");
        }
    }
}
