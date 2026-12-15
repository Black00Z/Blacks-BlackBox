package top.niunaijun.blackbox.core.system.pm;

import org.junit.Test;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

public class ApksSplitSourcePathsTest {
    @Test
    public void selectedBundleSplitsReplaceIncompleteParserPaths() {
        File abiSplit = new File("/tmp/selected/split_config.arm64_v8a.apk");
        File featureSplit = new File("/tmp/selected/feature_game.apk");

        assertArrayEquals(
                new String[]{abiSplit.getAbsolutePath(), featureSplit.getAbsolutePath()},
                ApksSplitSourcePaths.resolve(
                        Arrays.asList(abiSplit, featureSplit),
                        new String[]{"/tmp/parser/config.en.apk"}));
    }

    @Test
    public void absentBundleSelectionPreservesParserPaths() {
        String[] parserPaths = new String[]{"/tmp/parser/config.en.apk"};

        assertSame(parserPaths, ApksSplitSourcePaths.resolve(null, parserPaths));
        assertSame(parserPaths, ApksSplitSourcePaths.resolve(Collections.emptyList(), parserPaths));
    }

    @Test
    public void rejectsNullEntryInSelectedBundleSplits() {
        try {
            ApksSplitSourcePaths.resolve(Collections.singletonList(null), null);
            fail("Expected a null selected split to be rejected");
        } catch (IllegalArgumentException expected) {
            // A selected split must never disappear silently from native-library extraction.
        }
    }
}
