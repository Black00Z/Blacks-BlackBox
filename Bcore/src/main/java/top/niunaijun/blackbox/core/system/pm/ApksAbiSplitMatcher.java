package top.niunaijun.blackbox.core.system.pm;

import java.util.Locale;

/** Chooses the first device-supported ABI that matches the process bitness. */
final class ApksAbiSplitMatcher {
    private static final String[] ABI_TOKENS = new String[]{
            "arm64_v8a", "armeabi_v7a", "armeabi", "x86_64", "x86", "mips64", "mips"
    };

    private ApksAbiSplitMatcher() {
    }

    static String selectTargetAbi(String[] supportedAbis, boolean is64Bit) {
        if (supportedAbis != null) {
            for (String supportedAbi : supportedAbis) {
                String token = normalizeAbi(supportedAbi);
                if (token != null && is64BitAbi(token) == is64Bit) {
                    return token;
                }
            }
        }
        return is64Bit ? "arm64_v8a" : "armeabi_v7a";
    }

    private static String normalizeAbi(String abi) {
        if (abi == null) {
            return null;
        }
        String normalized = abi.toLowerCase(Locale.ROOT).replace('-', '_').replace('.', '_');
        for (String token : ABI_TOKENS) {
            if (token.equals(normalized)) {
                return token;
            }
        }
        return null;
    }

    private static boolean is64BitAbi(String token) {
        return "arm64_v8a".equals(token) || "x86_64".equals(token) || "mips64".equals(token);
    }
}
