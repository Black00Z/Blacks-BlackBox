package top.niunaijun.blackbox.core.system.pm;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ApksBundleExtractorTest {
    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void extractsTheSplitSetInsteadOfMixingInUniversalApk() throws Exception {
        File archive = createArchive("bundle.apks",
                new ArchiveEntry("universal.apk", new byte[]{1}),
                new ArchiveEntry("splits/base-master.apk", new byte[]{2}),
                new ArchiveEntry("splits/split_config.x86_64.apk", new byte[]{3}));
        File output = temporaryFolder.newFolder("split-output");

        List<File> extracted = ApksBundleExtractor.extract(archive, output,
                testLimits(10, 10, 100));

        assertEquals(2, extracted.size());
        assertTrue(new File(output, "base-master.apk").isFile());
        assertTrue(new File(output, "split_config.x86_64.apk").isFile());
        assertFalse(new File(output, "universal.apk").exists());
    }

    @Test
    public void archivePathsAreFlattenedIntoStagingDirectory() throws Exception {
        File archive = createArchive("traversal.apks",
                new ArchiveEntry("../../outside.apk", new byte[]{1, 2, 3}));
        File output = temporaryFolder.newFolder("safe-output");

        List<File> extracted = ApksBundleExtractor.extract(archive, output,
                testLimits(10, 10, 100));

        assertEquals(1, extracted.size());
        assertEquals(output.getCanonicalFile(), extracted.get(0).getParentFile().getCanonicalFile());
        assertTrue(new File(output, "outside.apk").isFile());
        assertFalse(new File(temporaryFolder.getRoot(), "outside.apk").exists());
    }

    @Test
    public void rejectsExpandedEntryOverLimitAndCleansStagingDirectory() throws Exception {
        File archive = createArchive("large-entry.apks",
                new ArchiveEntry("base.apk", new byte[]{1, 2, 3, 4}));
        File output = temporaryFolder.newFolder("large-output");

        try {
            ApksBundleExtractor.extract(archive, output, testLimits(10, 10, 3));
            fail("Expected the entry size limit to reject the archive");
        } catch (IOException expected) {
            assertFalse(output.exists());
        }
    }

    @Test
    public void rejectsApkCountOverLimitAndCleansStagingDirectory() throws Exception {
        File archive = createArchive("many-apks.apks",
                new ArchiveEntry("base.apk", new byte[]{1}),
                new ArchiveEntry("split.apk", new byte[]{2}));
        File output = temporaryFolder.newFolder("many-output");

        try {
            ApksBundleExtractor.extract(archive, output,
                    new ApksBundleExtractor.Limits(10, 1, 100, 100, 0));
            fail("Expected the APK count limit to reject the archive");
        } catch (IOException expected) {
            assertFalse(output.exists());
        }
    }

    @Test
    public void rejectsTotalExpandedBytesOverLimitAndCleansStagingDirectory() throws Exception {
        File archive = createArchive("large-total.apks",
                new ArchiveEntry("base.apk", new byte[]{1, 2}),
                new ArchiveEntry("split.apk", new byte[]{3, 4}));
        File output = temporaryFolder.newFolder("large-total-output");

        try {
            ApksBundleExtractor.extract(archive, output,
                    new ApksBundleExtractor.Limits(10, 10, 10, 3, 0));
            fail("Expected the aggregate expanded-size limit to reject the archive");
        } catch (IOException expected) {
            assertFalse(output.exists());
        }
    }

    private ApksBundleExtractor.Limits testLimits(int maxApkCount, int maxArchiveEntries,
                                                   long maxBytes) {
        return new ApksBundleExtractor.Limits(
                maxArchiveEntries, maxApkCount, maxBytes, maxBytes, 0);
    }

    private File createArchive(String name, ArchiveEntry... entries) throws IOException {
        File archive = new File(temporaryFolder.getRoot(), name);
        try (ZipOutputStream output = new ZipOutputStream(new FileOutputStream(archive))) {
            for (ArchiveEntry entry : entries) {
                output.putNextEntry(new ZipEntry(entry.name));
                output.write(entry.contents);
                output.closeEntry();
            }
        }
        return archive;
    }

    private static final class ArchiveEntry {
        final String name;
        final byte[] contents;

        ArchiveEntry(String name, byte[] contents) {
            this.name = name;
            this.contents = contents;
        }
    }
}
