package top.niunaijun.blackbox.core.system.pm.installer;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.pm.BPackageSettings;
import top.niunaijun.blackbox.entity.pm.InstallOption;
import top.niunaijun.blackbox.utils.BzFileUtils;


public class RemoveUserExecutor implements Executor {

    @Override
    public int exec(BPackageSettings ps, InstallOption option, int userId) {
        if (ps == null || ps.pkg == null || userId < 0) {
            return -1;
        }
        String packageName = ps.pkg.packageName;
        java.io.File dataDir = BEnvironment.getDataDir(packageName, userId);
        java.io.File deDataDir = BEnvironment.getDeDataDir(packageName, userId);
        java.io.File externalDataDir = BEnvironment.getExternalDataDir(packageName, userId);
        if (!isContainedWithoutSymlinks(BEnvironment.getVirtualRoot(), dataDir)
                || !isContainedWithoutSymlinks(BEnvironment.getVirtualRoot(), deDataDir)
                || !isContainedWithoutSymlinks(BEnvironment.getExternalVirtualRoot(), externalDataDir)) {
            return -1;
        }
        BzFileUtils.deleteDir(dataDir);
        BzFileUtils.deleteDir(deDataDir);
        BzFileUtils.deleteDir(externalDataDir);
        return BzFileUtils.existsOrIsSymlink(dataDir)
                || BzFileUtils.existsOrIsSymlink(deDataDir)
                || BzFileUtils.existsOrIsSymlink(externalDataDir)
                || !isContainedWithoutSymlinks(BEnvironment.getVirtualRoot(), dataDir)
                || !isContainedWithoutSymlinks(BEnvironment.getVirtualRoot(), deDataDir)
                || !isContainedWithoutSymlinks(BEnvironment.getExternalVirtualRoot(), externalDataDir)
                ? -1 : 0;
    }

    private static boolean isContainedWithoutSymlinks(java.io.File root, java.io.File target) {
        try {
            return BzFileUtils.isContainedWithoutSymlinks(root, target);
        } catch (java.io.IOException | SecurityException error) {
            return false;
        }
    }
}
