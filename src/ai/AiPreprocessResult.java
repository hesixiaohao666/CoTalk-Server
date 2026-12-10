package ai;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 回复前置处理结果：搜索/记忆注入、搜索提示与已解析图片。
 */
public final class AiPreprocessResult {

    public final List<AiMessage> extraUserMessages;
    public final Map<String, AiImagePart> imagesByFileId;
    public final String searchNotice;

    public AiPreprocessResult(List<AiMessage> extraUserMessages,
                              Map<String, AiImagePart> imagesByFileId,
                              String searchNotice) {
        this.extraUserMessages = extraUserMessages == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(
                new java.util.ArrayList<>(extraUserMessages));
        this.imagesByFileId = imagesByFileId == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(
                new LinkedHashMap<>(imagesByFileId));
        this.searchNotice = searchNotice == null ? "" : searchNotice;
    }

    public static AiPreprocessResult empty() {
        return new AiPreprocessResult(
                Collections.emptyList(),
                Collections.emptyMap(), "");
    }
}
