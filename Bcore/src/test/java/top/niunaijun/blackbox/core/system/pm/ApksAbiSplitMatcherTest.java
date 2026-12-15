package top.niunaijun.blackbox.core.system.pm;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class ApksAbiSplitMatcherTest {
    @Test
    public void selectsX86_64WhenItIsFirstSupported64BitAbi() {
        assertEquals("x86_64", ApksAbiSplitMatcher.selectTargetAbi(
                new String[]{"x86_64", "x86", "arm64-v8a"}, true));
    }

    @Test
    public void selectsX86For32BitProcessOnX86Device() {
        assertEquals("x86", ApksAbiSplitMatcher.selectTargetAbi(
                new String[]{"x86_64", "x86", "armeabi-v7a"}, false));
    }

    @Test
    public void skipsAbisWithDifferentBitnessAndPreservesDeviceOrder() {
        assertEquals("arm64_v8a", ApksAbiSplitMatcher.selectTargetAbi(
                new String[]{"armeabi-v7a", "arm64-v8a", "x86_64"}, true));
    }

    @Test
    public void usesExistingFallbackWhenNoSupportedAbiIsRecognized() {
        assertEquals("arm64_v8a", ApksAbiSplitMatcher.selectTargetAbi(
                new String[]{"unknown"}, true));
        assertEquals("armeabi_v7a", ApksAbiSplitMatcher.selectTargetAbi(
                null, false));
    }
}
