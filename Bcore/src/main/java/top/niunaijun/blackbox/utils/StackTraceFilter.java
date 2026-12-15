package top.niunaijun.blackbox.utils;

public class StackTraceFilter {
    static {
        install();
    }

    public static void install() {
        try {
            Thread.UncaughtExceptionHandler previousHandler = Thread.getDefaultUncaughtExceptionHandler();
            if (previousHandler == null) {
                return;
            }
            Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
                try {
                    if (e != null) {
                        e.setStackTrace(filterStackTrace(e.getStackTrace()));
                    }
                } catch (Throwable ignored) {
                    // Keep the original crash handling if filtering itself fails.
                }
                previousHandler.uncaughtException(t, e);
            });
        } catch (Throwable ignored) {}
    }

    private static StackTraceElement[] filterStackTrace(StackTraceElement[] stack) {
        return java.util.Arrays.stream(stack)
            .filter(element -> !isSuspicious(element.getClassName()))
            .toArray(StackTraceElement[]::new);
    }

    private static boolean isSuspicious(String className) {
        return className.toLowerCase().contains("xposed") ||
               className.toLowerCase().contains("epic") ||
               className.toLowerCase().contains("virtual") ||
               className.toLowerCase().contains("blackbox") ||
               className.toLowerCase().contains("hook");
    }
}
