package ai.pro;


import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 管理员“一键优化记忆”：单线程重算重要度、冗余度、TTL 与层级。
 */
public class MemoryOptimizationService {

    public static final class Progress {
        public final int processed;
        public final int total;
        public final String phase;

        public Progress(int processed, int total, String phase) {
            this.processed = processed;
            this.total = total;
            this.phase = phase;
        }
    }

    private static final long DAY_MS = 86_400_000L;

    private final MemoryStore store;
    private final AiProConfig config;
    private final Consumer<String> errorLogger;
    private final Runnable indexRebuilder;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ExecutorService executor =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable,
                        "cotalk-ai-memory-optimize");
                thread.setDaemon(true);
                return thread;
            });

    public MemoryOptimizationService(MemoryStore store,
                                     AiProConfig config,
                                     Consumer<String> errorLogger,
                                     Runnable indexRebuilder) {
        this.store = store;
        this.config = config;
        this.errorLogger = errorLogger;
        this.indexRebuilder = indexRebuilder;
    }

    public boolean isRunning() {
        return running.get();
    }

    public CompletableFuture<Void> start(Consumer<Progress> progress,
                                         Consumer<String> logger) {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("已有记忆优化任务在运行");
        }
        try {
            return CompletableFuture.runAsync(() -> {
                try {
                    runOptimize(progress, logger);
                } finally {
                    running.set(false);
                }
            }, executor);
        } catch (RuntimeException e) {
            running.set(false);
            throw e;
        }
    }

    public void shutdown() {
        executor.shutdownNow();
        try {
            executor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void runOptimize(Consumer<Progress> progress,
                             Consumer<String> logger) {
        long startedAt = System.currentTimeMillis();
        long now = startedAt;
        try {
            List<Memory> memories = store.activeMemories();
            if (memories.isEmpty()) {
                report(progress, 0, 0, "空");
                logger.accept("AI 记忆优化：没有活跃记忆");
                rebuildIndex();
                return;
            }
            List<Entry> entries = new ArrayList<>(memories.size());
            for (Memory memory : memories) {
                entries.add(new Entry(memory));
            }
            int total = entries.size();
            int changed = 0;
            for (int i = 0; i < total; i++) {
                Entry entry = entries.get(i);
                double maxSimilarity = 0.0;
                for (int j = 0; j < total; j++) {
                    if (i == j) {
                        continue;
                    }
                    Entry other = entries.get(j);
                    double similarity = 0.7 * MemoryText.dice(
                            entry.tokens, other.tokens)
                            + 0.3 * MemoryText.jaccard(
                            entry.keywords, other.keywords);
                    if (similarity > maxSimilarity) {
                        maxSimilarity = similarity;
                    }
                }
                Memory memory = entry.memory;
                MemoryLayer before = memory.layer;
                memory.redundancy = MemoryScoring.redundancy(maxSimilarity);
                memory.importance = MemoryScoring.importance(
                        memory, config, now);
                MemoryLayer target = targetLayer(memory, now);
                memory.layer = target;
                memory.expiresAt = target == MemoryLayer.CACHE
                        ? nextExpiry(memory, now) : null;
                memory.updatedAt = now;
                store.updateOptimized(memory);
                store.insertAudit(memory.memoryId, "optimize",
                        before, memory.layer, null, null,
                        "memory-optimizer",
                        "optimize v2", now);
                changed++;
                if (changed % 100 == 0 || i == total - 1) {
                    report(progress, changed, total, "处理中");
                }
            }
            rebuildIndex();
            logger.accept("AI 记忆优化完成：处理 " + total + " 条，耗时 "
                    + (System.currentTimeMillis() - startedAt) + "ms，"
                    + layerSummary(entries));
        } catch (Exception e) {
            errorLogger.accept("AI 记忆优化失败：" + e.getMessage());
            logger.accept("AI 记忆优化失败：" + e.getMessage());
            throw new IllegalStateException("记忆优化失败", e);
        }
    }

    private MemoryLayer targetLayer(Memory memory, long now) {
        double deepThreshold = config.getDouble(
                "ai.pro.shallowToDeep.importance");
        int stableDays = config.getInt(
                "ai.pro.shallowToDeep.stableDays");
        int deepHits = config.getInt("ai.pro.shallowToDeep.hits");
        long stableSince = memory.stableSince > 0
                ? memory.stableSince : memory.createdAt;
        boolean stable = now - stableSince >= stableDays * DAY_MS;
        boolean frequent = memory.accessCount >= deepHits;
        if (memory.importance >= deepThreshold && (stable || frequent)) {
            return MemoryLayer.DEEP;
        }
        double shallowThreshold = config.getDouble(
                "ai.pro.cacheToShallow.importance");
        int cacheHits = config.getInt("ai.pro.cacheToShallow.hits");
        if (memory.explicitImportant
                || (memory.importance >= shallowThreshold
                && memory.accessCount >= cacheHits)) {
            return MemoryLayer.SHALLOW;
        }
        return MemoryLayer.CACHE;
    }

    private Long nextExpiry(Memory memory, long now) {
        int ttlDays = memory.importance < 0.3
                && memory.accessCount == 0
                ? config.getInt("ai.pro.cache.ttlMinDays")
                : config.getInt("ai.pro.cache.ttlDays");
        return now + ttlDays * DAY_MS;
    }

    private void rebuildIndex() {
        if (indexRebuilder == null) {
            return;
        }
        try {
            indexRebuilder.run();
        } catch (Exception e) {
            errorLogger.accept("AI 记忆优化重建索引失败：" + e.getMessage());
        }
    }

    private static void report(Consumer<Progress> progress,
                               int processed,
                               int total,
                               String phase) {
        if (progress != null) {
            progress.accept(new Progress(processed, total, phase));
        }
    }

    private static String layerSummary(List<Entry> entries) {
        int deep = 0;
        int shallow = 0;
        int cache = 0;
        for (Entry entry : entries) {
            if (entry.memory.layer == MemoryLayer.DEEP) {
                deep++;
            } else if (entry.memory.layer == MemoryLayer.SHALLOW) {
                shallow++;
            } else {
                cache++;
            }
        }
        return "深层 " + deep + " / 浅层 " + shallow + " / 缓存 " + cache;
    }

    private static final class Entry {
        final Memory memory;
        final Set<String> tokens;
        final Set<String> keywords;

        Entry(Memory memory) {
            this.memory = memory;
            this.tokens = MemoryText.tokens(memory.content);
            this.keywords = MemoryText.listValues(memory.keywords);
        }
    }
}
