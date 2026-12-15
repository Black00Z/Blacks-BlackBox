package top.niunaijun.blackbox.core.system.pm.installer;

import java.io.File;
import java.io.IOException;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.pm.BPackageSettings;
import top.niunaijun.blackbox.entity.pm.InstallOption;
import top.niunaijun.blackbox.utils.BzFileUtils;


public class CreateUserExecutor implements Executor {

    @Override
    public int exec(BPackageSettings ps, InstallOption option, int userId) {
        if (ps == null || ps.pkg == null || userId < 0) {
            return -1;
        }
        String packageName = ps.pkg.packageName;
        File virtualRoot = BEnvironment.getVirtualRoot();
        File dataLibDir = BEnvironment.getDataLibDir(packageName, userId);
        File dataDir = BEnvironment.getDataDir(packageName, userId);
        File cacheDir = BEnvironment.getDataCacheDir(packageName, userId);
        File filesDir = BEnvironment.getDataFilesDir(packageName, userId);
        File databasesDir = BEnvironment.getDataDatabasesDir(packageName, userId);
        File deDataDir = BEnvironment.getDeDataDir(packageName, userId);
        if (!isContainedWithoutSymlinks(virtualRoot, dataLibDir)
                || !isContainedWithoutSymlinks(virtualRoot, dataDir)
                || !isContainedWithoutSymlinks(virtualRoot, cacheDir)
                || !isContainedWithoutSymlinks(virtualRoot, filesDir)
                || !isContainedWithoutSymlinks(virtualRoot, databasesDir)
                || !isContainedWithoutSymlinks(virtualRoot, deDataDir)) {
            return -1;
        }
        BzFileUtils.deleteDir(dataLibDir);
        if (BzFileUtils.existsOrIsSymlink(dataLibDir)) {
            return -1;
        }

        BzFileUtils.mkdirs(dataDir);
        BzFileUtils.mkdirs(cacheDir);
        BzFileUtils.mkdirs(filesDir);
        BzFileUtils.mkdirs(databasesDir);
        BzFileUtils.mkdirs(deDataDir);
        if (!isRealDirectory(virtualRoot, dataDir) || !isRealDirectory(virtualRoot, cacheDir)
                || !isRealDirectory(virtualRoot, filesDir)
                || !isRealDirectory(virtualRoot, databasesDir)
                || !isRealDirectory(virtualRoot, deDataDir)) {
            return -1;
        }








        return 0;
    }

    private static boolean isRealDirectory(File root, File directory) {
        try {
            return directory.isDirectory() && BzFileUtils.isContainedWithoutSymlinks(root, directory);
        } catch (IOException | SecurityException error) {
            return false;
        }
    }

    private static boolean isContainedWithoutSymlinks(File root, File target) {
        try {
            return BzFileUtils.isContainedWithoutSymlinks(root, target);
        } catch (IOException | SecurityException error) {
            return false;
        }
    }
}
