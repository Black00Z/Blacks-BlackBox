package top.niunaijun.blackbox.core.system.pm;

import java.io.File;
import java.util.List;

/** Supplies the selected APK splits when package parsing omits their source paths. */
final class ApksSplitSourcePaths {
    private ApksSplitSourcePaths() {
    }

    static String[] resolve(List<File> selectedSplits, String[] parserSplitSourceDirs) {
        if (selectedSplits == null || selectedSplits.isEmpty()) {
            return parserSplitSourceDirs;
        }

        String[] sourceDirs = new String[selectedSplits.size()];
        for (int i = 0; i < selectedSplits.size(); i++) {
            File split = selectedSplits.get(i);
            if (split == null) {
                throw new IllegalArgumentException("Selected APK split is missing");
            }
            sourceDirs[i] = split.getAbsolutePath();
        }
        return sourceDirs;
    }
}
