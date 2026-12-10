package ai;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 关键词与 @ 提及匹配。
 *
 * ASCII 关键词使用词边界，避免 AI 命中 email/wait/again；
 * 中文关键词继续使用子串匹配。
 */
public final class AiTextMatcher {

    private AiTextMatcher() {
    }

    public static boolean containsKeyword(String content, String keyword) {
        String value = keyword == null ? "" : keyword.trim();
        if (content == null || content.isEmpty() || value.isEmpty()) {
            return false;
        }
        if (isAsciiWord(value)) {
            return asciiBoundary(value).matcher(content).find();
        }
        return content.toLowerCase(Locale.ROOT)
                .contains(value.toLowerCase(Locale.ROOT));
    }

    public static boolean containsMention(String content, String mention) {
        String value = mention == null ? "" : mention.trim();
        if (content == null || content.isEmpty()
                || value.length() <= 1 || !value.startsWith("@")) {
            return false;
        }
        return asciiBoundary(value).matcher(content).find();
    }

    public static boolean containsAnyKeyword(String content,
                                             List<String> keywords) {
        if (keywords == null) {
            return false;
        }
        for (String keyword : keywords) {
            if (containsKeyword(content, keyword)) {
                return true;
            }
        }
        return false;
    }

    public static boolean containsAnyMention(String content,
                                             List<String> mentions) {
        if (mentions == null) {
            return false;
        }
        for (String mention : mentions) {
            if (containsMention(content, mention)) {
                return true;
            }
        }
        return false;
    }

    private static Pattern asciiBoundary(String value) {
        return Pattern.compile(
                "(?<![A-Za-z0-9_])" + Pattern.quote(value)
                        + "(?![A-Za-z0-9_])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    private static boolean isAsciiWord(String value) {
        boolean hasLetterOrDigit = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z'
                    || c >= '0' && c <= '9' || c == '_') {
                if (c != '_') {
                    hasLetterOrDigit = true;
                }
                continue;
            }
            return false;
        }
        return hasLetterOrDigit;
    }
}
