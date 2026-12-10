package ai.pro;

import ai.AiDisplayName;
import ai.AiImagePart;
import ai.AiImageResolver;
import ai.AiMessage;
import ai.AiPreprocessResult;
import ai.AiReplySink;
import ai.DeepSeekAiResponder;
import model.Message;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * AI 回复前置处理：搜索、长期记忆、图片解析并行执行，超时降级。
 */
public class AiPreprocessService {

    private final AiProConfig config;
    private final AiReplySink sink;
    private final List<String> keywords;
    private final AiProSearchService searchService;
    private final MemoryRetriever retriever;
    private final MemoryIndexManager indexManager;
    private final MemoryStore memoryStore;
    private final AiImageResolver imageResolver;
    private final ThreadPoolExecutor pool;

    public AiPreprocessService(AiProConfig config,
                               AiReplySink sink,
                               List<String> keywords,
                               AiProSearchService searchService,
                               MemoryRetriever retriever,
                               MemoryIndexManager indexManager,
                               MemoryStore memoryStore,
                               AiImageResolver imageResolver) {
        this.config = config;
        this.sink = sink;
        this.keywords = keywords == null
                ? Collections.emptyList() : new ArrayList<>(keywords);
        this.searchService = searchService;
        this.retriever = retriever;
        this.indexManager = indexManager;
        this.memoryStore = memoryStore;
        this.imageResolver = imageResolver;
        AtomicInteger index = new AtomicInteger();
        this.pool = new ThreadPoolExecutor(
                4, 4, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(16),
                runnable -> {
                    Thread thread = new Thread(runnable,
                            "cotalk-ai-preprocess-"
                                    + index.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
        this.pool.allowCoreThreadTimeOut(true);
    }

    public AiPreprocessResult preprocess(List<String> mergedMessages,
                                         List<Message> context,
                                         Set<String> selectedImageIds) {
        String query = buildQuery(mergedMessages, context);
        if (query.trim().isEmpty()) {
            return AiPreprocessResult.empty();
        }
        String searchQuery = buildSearchQuery(mergedMessages, context);
        Set<String> tags = queryTags(query);
        long now = System.currentTimeMillis();
        int memoryTimeout = config.getInt(
                "ai.pro.prep.memoryTimeoutMs");
        int visionTimeout = config.getInt(
                "ai.pro.prep.visionTimeoutMs");
        int totalTimeout = config.getInt("ai.pro.prep.totalTimeoutMs");
        int searchTimeout = config.getInt("ai.pro.search.timeoutMs");
        int total = Math.max(1000, totalTimeout);

        CompletableFuture<MemoryOutcome> memory = future(
                () -> retrieveMemory(query, tags, now));
        CompletableFuture<SearchOutcome> search = future(
                () -> search(searchQuery, mergedMessages));
        CompletableFuture<Map<String, AiImagePart>> images = future(
                () -> resolveImages(selectedImageIds));

        memory = memory.orTimeout(memoryTimeout, TimeUnit.MILLISECONDS)
                .exceptionally(error -> {
                    reportTimeout("记忆", error);
                    return MemoryOutcome.empty();
                });
        search = search.orTimeout(Math.min(searchTimeout, total),
                        TimeUnit.MILLISECONDS)
                .exceptionally(error -> {
                    reportTimeout("搜索", error);
                    return SearchOutcome.empty();
                });
        images = images.orTimeout(visionTimeout, TimeUnit.MILLISECONDS)
                .exceptionally(error -> {
                    reportTimeout("图片", error);
                    return Collections.emptyMap();
                });

        try {
            CompletableFuture.allOf(memory, search, images)
                    .get(total, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            memory.cancel(true);
            search.cancel(true);
            images.cancel(true);
            sink.reportError("AI 前置处理达到总超时 "
                    + total + "ms，已丢弃未完成结果");
        } catch (Exception e) {
            sink.reportError("AI 前置处理异常：" + e.getMessage());
        }

        MemoryOutcome memoryOutcome = completed(memory,
                MemoryOutcome.empty());
        SearchOutcome searchOutcome = completed(search,
                SearchOutcome.empty());
        Map<String, AiImagePart> imageMap = completed(images,
                Collections.emptyMap());
        List<AiMessage> extra = new ArrayList<>();
        if (searchOutcome.hasInjection()) {
            extra.add(new AiMessage("user", searchOutcome.injection));
        }
        if (memoryOutcome.hasInjection()) {
            extra.add(new AiMessage("user", memoryOutcome.injection));
        }
        return new AiPreprocessResult(extra, imageMap,
                searchOutcome.notice);
    }

    public void shutdown() {
        pool.shutdownNow();
        try {
            pool.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private <T> CompletableFuture<T> future(Supplier<T> supplier) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return supplier.get();
                } catch (Exception e) {
                    sink.reportError("AI 前置任务失败：" + e.getMessage());
                    throw new CompletionException(e);
                }
            }, pool);
        } catch (Exception e) {
            sink.reportError("AI 前置任务提交失败：" + e.getMessage());
            return CompletableFuture.completedFuture(null);
        }
    }

    private MemoryOutcome retrieveMemory(String query,
                                         Set<String> tags,
                                         long now) {
        if (retriever == null || indexManager == null
                || memoryStore == null) {
            return MemoryOutcome.empty();
        }
        List<MemoryRetriever.Retrieved> retrieved = retriever.retrieve(
                query, tags, config, indexManager.get(), now);
        if (retrieved.isEmpty() && asksAboutMemory(query)) {
            retrieved = retriever.important(indexManager.get(), 3);
        }
        if (retrieved.isEmpty()) {
            return MemoryOutcome.empty();
        }
        Set<String> ids = new HashSet<>();
        for (MemoryRetriever.Retrieved item : retrieved) {
            ids.add(item.memory.memoryId);
        }
        try {
            memoryStore.recordHits(ids, now, config);
        } catch (Exception e) {
            sink.reportError("AI 更新记忆命中失败：" + e.getMessage());
        }
        String injection = MemoryRetriever.formatInjection(retrieved);
        return injection.isEmpty()
                ? MemoryOutcome.empty()
                : new MemoryOutcome(injection);
    }

    private SearchOutcome search(String searchQuery,
                                 List<String> mergedMessages) {
        if (searchService == null) {
            return SearchOutcome.empty();
        }
        String triggerText = mergedMessages == null
                ? "" : String.join("\n", mergedMessages);
        AiProSearchService.SearchOutcome outcome =
                searchService.searchIfNeeded(searchQuery, triggerText);
        if (outcome == null) {
            return SearchOutcome.empty();
        }
        return new SearchOutcome(outcome.injection, outcome.notice);
    }

    private Map<String, AiImagePart> resolveImages(Set<String> ids) {
        if (imageResolver == null || ids == null || ids.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, AiImagePart> result = new java.util.LinkedHashMap<>();
        for (String fileId : ids) {
            try {
                AiImagePart part = imageResolver.resolve(fileId);
                if (part != null) {
                    result.put(fileId, part);
                }
            } catch (Exception e) {
                sink.reportError("AI 读取图片失败：" + e.getMessage());
            }
        }
        return result;
    }

    private Set<String> queryTags(String query) {
        Set<String> tags = new HashSet<>();
        String lower = query.toLowerCase(Locale.ROOT);
        for (String keyword : keywords) {
            if (keyword != null && !keyword.trim().isEmpty()
                    && lower.contains(keyword.toLowerCase(Locale.ROOT))) {
                tags.add(MemoryText.normalize(keyword)
                        .toLowerCase(Locale.ROOT));
            }
        }
        return tags;
    }

    private String buildSearchQuery(List<String> mergedMessages,
                                    List<Message> context) {
        StringBuilder builder = new StringBuilder();
        if (mergedMessages != null) {
            for (String message : mergedMessages) {
                if (message != null && !message.trim().isEmpty()) {
                    builder.append(message.trim()).append('\n');
                }
            }
        }
        int limit = Math.max(1, config.getInt(
                "ai.pro.retrieve.queryContextMessages"));
        if (context != null) {
            int start = Math.max(0, context.size() - limit);
            for (int i = start; i < context.size(); i++) {
                Message message = context.get(i);
                if (message == null || "system".equals(message.type)
                        || AiDisplayName.isAi(message)) {
                    continue;
                }
                String content = message.content == null
                        ? "" : message.content.trim();
                if (!content.isEmpty() && !"voice".equals(message.type)) {
                    builder.append(content).append('\n');
                }
            }
        }
        return builder.toString();
    }

    private String buildQuery(List<String> mergedMessages,
                              List<Message> context) {
        StringBuilder builder = new StringBuilder();
        if (mergedMessages != null) {
            for (String message : mergedMessages) {
                builder.append(message).append('\n');
            }
        }
        int limit = Math.max(1, config.getInt(
                "ai.pro.retrieve.queryContextMessages"));
        if (context != null) {
            int start = Math.max(0, context.size() - limit);
            for (int i = start; i < context.size(); i++) {
                Message message = context.get(i);
                if (message == null || "system".equals(message.type)) {
                    continue;
                }
                String sender = AiDisplayName.of(message);
                String content = message.content == null
                        ? "" : message.content;
                if ("image".equals(message.type)
                        || "emoji".equals(message.type)) {
                    content = DeepSeekAiResponder.mediaLabel(message)
                            + " " + content;
                } else if ("voice".equals(message.type)) {
                    content = "[语音]";
                }
                builder.append(sender).append("：")
                        .append(AiDisplayName.replyTag(message))
                        .append(content).append('\n');
            }
        }
        return builder.toString();
    }

    private static boolean asksAboutMemory(String query) {
        if (query == null || query.trim().isEmpty()) {
            return false;
        }
        String value = query.toLowerCase(Locale.ROOT);
        String[] markers = {
                "记得", "还记得", "之前", "以前", "上次", "说过",
                "记忆", "认识我", "忘了", "忘了没"
        };
        for (String marker : markers) {
            if (value.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private void reportTimeout(String component, Throwable error) {
        Throwable cause = error;
        while (cause instanceof CompletionException
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        sink.reportError("AI 前置处理" + component + "超时/失败："
                + (cause == null ? "unknown" : cause.getMessage()));
    }

    private static <T> T completed(CompletableFuture<T> future,
                                   T fallback) {
        if (future == null || !future.isDone()
                || future.isCompletedExceptionally()
                || future.isCancelled()) {
            return fallback;
        }
        try {
            T value = future.join();
            return value == null ? fallback : value;
        } catch (Exception e) {
            return fallback;
        }
    }

    private interface Supplier<T> {
        T get() throws Exception;
    }

    private static final class MemoryOutcome {
        final String injection;

        MemoryOutcome(String injection) {
            this.injection = injection == null ? "" : injection;
        }

        static MemoryOutcome empty() {
            return new MemoryOutcome("");
        }

        boolean hasInjection() {
            return !injection.isEmpty();
        }
    }

    private static final class SearchOutcome {
        final String injection;
        final String notice;

        SearchOutcome(String injection, String notice) {
            this.injection = injection == null ? "" : injection;
            this.notice = notice == null ? "" : notice;
        }

        static SearchOutcome empty() {
            return new SearchOutcome("", "");
        }

        boolean hasInjection() {
            return !injection.isEmpty();
        }
    }
}
