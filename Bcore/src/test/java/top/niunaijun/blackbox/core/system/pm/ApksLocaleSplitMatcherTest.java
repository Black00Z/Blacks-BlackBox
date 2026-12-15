package top.niunaijun.blackbox.core.system.pm;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ApksLocaleSplitMatcherTest {
    @Test
    public void matchesFullBcp47LocaleExactly() {
        assertTrue(ApksLocaleSplitMatcher.matches(
                "config.b+zh+Hans+CN.apk", "zh-Hans-CN"));
    }

    @Test
    public void matchesLikelyScriptForScriptlessRegionalLocale() {
        assertTrue(ApksLocaleSplitMatcher.matches(
                "config.b+zh+Hans+CN.apk", "zh-CN"));
        assertFalse(ApksLocaleSplitMatcher.matches(
                "config.b+zh+Hans+TW.apk", "zh-CN"));
    }

    @Test
    public void rejectsSiblingScriptAndRegionVariants() {
        assertFalse(ApksLocaleSplitMatcher.matches(
                "config.b+zh+Hant+TW.apk", "zh-Hans-CN"));
        assertFalse(ApksLocaleSplitMatcher.matches(
                "config.b+zh+Hans+TW.apk", "zh-Hans-CN"));
    }

    @Test
    public void genericLanguageSplitFallsBackForRegionalLocale() {
        assertTrue(ApksLocaleSplitMatcher.matches("config.zh.apk", "zh-Hans-CN"));
    }

    @Test
    public void rejectsUnrelatedLanguage() {
        assertFalse(ApksLocaleSplitMatcher.matches("config.en.apk", "zh-Hans-CN"));
    }

    @Test
    public void preservesLegacyAndGenericConfigNames() {
        assertTrue(ApksLocaleSplitMatcher.matches("config-en-rUS.apk", "en-US"));
        assertTrue(ApksLocaleSplitMatcher.matches("config.b+zh.apk", "zh-Hans-CN"));
        assertTrue(ApksLocaleSplitMatcher.matches("feature_video.apk", "zh-Hans-CN"));
        assertTrue(ApksLocaleSplitMatcher.matches("config.other_tcf.apk", "zh-Hans-CN"));
    }
}
