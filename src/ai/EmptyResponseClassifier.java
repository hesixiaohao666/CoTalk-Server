package ai;

/**
 * 模型 content 的空白/不可见字符分类。
 *
 * 仅用于空响应判定和诊断日志，不保存或输出正文。
 */
public final class EmptyResponseClassifier {

    public enum BlankKind {
        EMPTY,
        WHITESPACE,
        ZERO_WIDTH,
        CONTROL,
        NOT_BLANK
    }

    private EmptyResponseClassifier() {
    }

    public static BlankKind classify(String content) {
        if (content == null || content.isEmpty()) {
            return BlankKind.EMPTY;
        }
        boolean zeroWidth = false;
        boolean control = false;
        boolean whitespace = false;
        for (int i = 0; i < content.length(); ) {
            int codePoint = content.codePointAt(i);
            i += Character.charCount(codePoint);
            if (isZeroWidth(codePoint)) {
                zeroWidth = true;
                continue;
            }
            if (Character.isWhitespace(codePoint)
                    || Character.isSpaceChar(codePoint)) {
                whitespace = true;
                continue;
            }
            if (Character.isISOControl(codePoint)) {
                control = true;
                continue;
            }
            return BlankKind.NOT_BLANK;
        }
        if (zeroWidth) {
            return BlankKind.ZERO_WIDTH;
        }
        if (control) {
            return BlankKind.CONTROL;
        }
        return whitespace ? BlankKind.WHITESPACE : BlankKind.EMPTY;
    }

    public static boolean isBlank(String content) {
        return classify(content) != BlankKind.NOT_BLANK;
    }

    public static String label(String content) {
        return classify(content).name().toLowerCase();
    }

    private static boolean isZeroWidth(int codePoint) {
        return (codePoint >= 0x200B && codePoint <= 0x200F)
                || (codePoint >= 0x202A && codePoint <= 0x202E)
                || (codePoint >= 0x2060 && codePoint <= 0x206F)
                || codePoint == 0xFEFF
                || codePoint == 0x00AD;
    }
}
