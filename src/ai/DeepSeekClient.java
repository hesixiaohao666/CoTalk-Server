package ai;

import java.util.List;

/**
 * DeepSeek 调用抽象。本期不实现 HTTP；未来由 JDK HttpClient + Gson 实现。
 */
public interface DeepSeekClient {

    String chatCompletion(List<AiMessage> messages) throws Exception;

    /**
     * 指定 max_tokens 的调用；默认实现忽略该参数，便于测试桩复用。
     */
    default String chatCompletion(List<AiMessage> messages, int maxTokens)
            throws Exception {
        return chatCompletion(messages);
    }

    /**
     * 指定 max_tokens 与 thinking 的调用；抽取任务强制关闭 thinking。
     */
    default String chatCompletion(List<AiMessage> messages,
                                  int maxTokens,
                                  boolean thinking) throws Exception {
        return chatCompletion(messages, maxTokens);
    }

    /**
     * 带 finish_reason/requestId 等元信息的调用；旧实现通过 content 自动包装。
     */
    default DeepSeekResult chatCompletionResult(List<AiMessage> messages)
            throws Exception {
        return DeepSeekResult.from(chatCompletion(messages));
    }

    default DeepSeekResult chatCompletionResult(List<AiMessage> messages,
                                                int maxTokens)
            throws Exception {
        return DeepSeekResult.from(chatCompletion(messages, maxTokens));
    }

    default DeepSeekResult chatCompletionResult(List<AiMessage> messages,
                                                int maxTokens,
                                                boolean thinking)
            throws Exception {
        return DeepSeekResult.from(
                chatCompletion(messages, maxTokens, thinking));
    }

    /**
     * 空响应恢复调用：不强制 JSON，只要求模型用一句自然语言回复。
     */
    default DeepSeekResult chatCompletionRecovery(List<AiMessage> messages)
            throws Exception {
        return chatCompletionResult(messages, 200, false);
    }

    /**
     * 当前是否会对请求设置 response_format。
     * 测试桩默认视为 JSON 模式。
     */
    default boolean isJsonModeActive() {
        return true;
    }

    /**
     * 结构化抽取的空响应重试：不设置 response_format，
     * 但仍由提示词要求返回 JSON。
     */
    default String chatCompletionWithoutJsonFormat(List<AiMessage> messages,
                                                   int maxTokens,
                                                   boolean thinking)
            throws Exception {
        return chatCompletion(messages, maxTokens, thinking);
    }
}
