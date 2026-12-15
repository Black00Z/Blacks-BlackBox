package top.niunaijun.blackbox.core.system.pm;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PackageCodePathValidatorTest {
    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void acceptsExistingBaseApkWithoutSplits() throws Exception {
        File baseApk = temporaryFolder.newFile("base.apk");

        assertTrue(PackageCodePathValidator.areUsableCodeFiles(baseApk.getPath(), null));
    }

    @Test
    public void rejectsMissingBaseApk() throws Exception {
        File missingBaseApk = new File(temporaryFolder.getRoot(), "base.apk");

        assertFalse(PackageCodePathValidator.areUsableCodeFiles(missingBaseApk.getPath(), null));
    }

    @Test
    public void rejectsPackageWhenAnyPersistedSplitIsMissing() throws Exception {
        File baseApk = temporaryFolder.newFile("base.apk");
        File presentSplit = temporaryFolder.newFile("split_config.arm64_v8a.apk");
        File missingSplit = new File(temporaryFolder.getRoot(), "split_config.xxhdpi.apk");

        assertTrue(presentSplit.isFile());
        assertFalse(PackageCodePathValidator.areUsableCodeFiles(baseApk.getPath(),
                new String[]{presentSplit.getPath(), missingSplit.getPath()}));
    }

    @Test
    public void rejectsNullOrEmptySplitPath() throws Exception {
        File baseApk = temporaryFolder.newFile("base.apk");

        assertFalse(PackageCodePathValidator.areUsableCodeFiles(baseApk.getPath(),
                new String[]{null}));
        assertFalse(PackageCodePathValidator.areUsableCodeFiles(baseApk.getPath(),
                new String[]{""}));
    }
}
