package top.niunaijun.blackbox.core.system.pm;

import java.io.File;
import java.io.IOException;

/** Validates the APK files a persisted non-system package needs before publishing it. */
final class PackageCodePathValidator {
    private PackageCodePathValidator() {
    }

    static boolean areUsableCodeFiles(String baseCodePath, String[] splitSourceDirs) {
        if (!isRegularFileWithoutSymlinks(baseCodePath)) {
            return false;
        }
        if (splitSourceDirs == null) {
            return true;
        }
        for (String splitSourceDir : splitSourceDirs) {
            if (!isRegularFileWithoutSymlinks(splitSourceDir)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isRegularFileWithoutSymlinks(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        try {
            File absoluteFile = new File(path).getAbsoluteFile();
            File canonicalFile = absoluteFile.getCanonicalFile();
            File parent = absoluteFile.getParentFile();
            File canonicalParent = parent == null ? null : parent.getCanonicalFile();
            return absoluteFile.isFile() && canonicalFile.isFile()
                    && canonicalFile.getName().equals(absoluteFile.getName())
                    && canonicalParent != null
                    && canonicalParent.equals(canonicalFile.getParentFile());
        } catch (IOException | SecurityException invalidPath) {
            return false;
        }
    }
}
