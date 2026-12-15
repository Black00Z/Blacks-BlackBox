package top.niunaijun.blackbox.core.system.pm.installer;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.pm.BPackageSettings;
import top.niunaijun.blackbox.entity.pm.InstallOption;
import top.niunaijun.blackbox.utils.BzFileUtils;


public class CreatePackageExecutor implements Executor {

    @Override
    public int exec(BPackageSettings ps, InstallOption option, int userId) {
        java.io.File appDir = BEnvironment.getAppDir(ps.pkg.packageName);
        BzFileUtils.deleteDir(appDir);
        if (appDir.exists()) {
            return -1;
        }

        java.io.File libDir = BEnvironment.getAppLibDir(ps.pkg.packageName);
        BzFileUtils.mkdirs(appDir);
        BzFileUtils.mkdirs(libDir);
        return appDir.isDirectory() && libDir.isDirectory() ? 0 : -1;
    }
}
