package top.niunaijun.blackbox.core.system.pm;

import android.icu.util.ULocale;
import android.os.Build;

import java.util.Locale;

/** Locale-aware matching for locale-targeted APK splits. */
final class ApksLocaleSplitMatcher {
    private ApksLocaleSplitMatcher() {
    }

    static boolean matches(String splitName, String targetLocaleTag) {
        String targetingSuffix = getTargetingSuffix(splitName);
        String[] tokens = targetingSuffix.split("[-_]");
        String normalizedTarget = normalize(expandLikelySubtags(targetLocaleTag));
        String targetLanguage = languageOf(normalizedTarget);

        for (int i = 0; i < tokens.length; i++) {
            String token = tokens[i];
            if (token.startsWith("b+")) {
                String[] subtags = token.substring(2).split("\\+");
                if (subtags.length > 0 && subtags[0].matches("[a-z]{2,3}")) {
                    if (subtags.length == 1) {
                        return subtags[0].equals(targetLanguage);
                    }
                    return matchesBcp47Locale(
                            token.substring(2).replace('+', '-'), normalizedTarget);
                }
            }
            // Keep Bundletool's other_tcf and country_set_* suffix markers out of
            // language detection, as in the existing APKS selector.
            if ((i > 0 && "tcf".equals(token) && "other".equals(tokens[i - 1]))
                    || (i > 1 && "set".equals(tokens[i - 1])
                    && "country".equals(tokens[i - 2]))) {
                continue;
            }
            if (token.matches("[a-z]{2,3}")) {
                return token.equals(targetLanguage);
            }
        }
        return true;
    }

    private static String getTargetingSuffix(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            return "";
        }
        String normalized = fileName.replace('\\', '/');
        int pathSeparator = normalized.lastIndexOf('/');
        if (pathSeparator >= 0) {
            normalized = normalized.substring(pathSeparator + 1);
        }
        normalized = normalized.toLowerCase(Locale.ROOT);
        if (normalized.endsWith(".apk")) {
            normalized = normalized.substring(0, normalized.length() - 4);
        }

        int marker = normalized.indexOf("config.");
        if (marker < 0) {
            marker = normalized.indexOf("config-");
        }
        if (marker >= 0) {
            return normalized.substring(marker + 7);
        }
        int suffixStart = normalized.indexOf('-');
        return suffixStart >= 0 ? normalized.substring(suffixStart + 1) : normalized;
    }

    private static String expandLikelySubtags(String localeTag) {
        if (localeTag == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return localeTag;
        }
        return ULocale.addLikelySubtags(ULocale.forLanguageTag(localeTag)).toLanguageTag();
    }

    private static boolean matchesBcp47Locale(String splitTag, String targetTag) {
        LocaleQualifiers split = LocaleQualifiers.parse(splitTag);
        LocaleQualifiers target = LocaleQualifiers.parse(targetTag);
        if (!split.language.equals(target.language)) {
            return false;
        }
        if (target.script != null && split.script != null
                && !target.script.equals(split.script)) {
            return false;
        }
        return target.region == null || split.region == null
                || target.region.equals(split.region);
    }

    private static final class LocaleQualifiers {
        final String language;
        final String script;
        final String region;

        private LocaleQualifiers(String language, String script, String region) {
            this.language = language;
            this.script = script;
            this.region = region;
        }

        static LocaleQualifiers parse(String localeTag) {
            String[] subtags = normalize(localeTag).split("-");
            String language = subtags.length == 0 ? "" : subtags[0];
            String script = null;
            String region = null;
            for (int i = 1; i < subtags.length; i++) {
                String subtag = subtags[i];
                if (script == null && subtag.matches("[a-z]{4}")) {
                    script = subtag;
                } else if (region == null
                        && (subtag.matches("[a-z]{2}") || subtag.matches("[0-9]{3}"))) {
                    region = subtag;
                }
            }
            return new LocaleQualifiers(language, script, region);
        }
    }

    private static String normalize(String localeTag) {
        return localeTag == null ? "" : localeTag.replace('_', '-').toLowerCase(Locale.ROOT);
    }

    private static String languageOf(String localeTag) {
        int separator = localeTag.indexOf('-');
        return separator >= 0 ? localeTag.substring(0, separator) : localeTag;
    }
}
