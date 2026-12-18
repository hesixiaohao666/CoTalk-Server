package ai.pro;

import ai.AiDisplayName;
import ai.AiImageResolver;
import ai.AiMessage;
import ai.AiPreprocessResult;
import ai.AiReplySink;
import ai.DeepSeekAiResponder;
import ai.DeepSeekClient;
import model.Member;
import model.Message;
import server.AttachmentService;
import server.MessageService;
import server.ServerConfig;
import store.Database;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AI群友Pro 回复引擎（阶段 C/D）：核心记忆 + 长期记忆检索 + 记忆轮次管线。
 */
public class AiProResponder extends DeepSeekAiResponder {

    private final CoreMemoryStore coreMemoryStore;
    private final MemoryStore memoryStore;
    private final MemoryIndexManager indexManager;
    private final MemoryRetriever retriever;
    private final MemoryPipeline pipeline;
    private final EmotionEngine emotionEngine;
    private final AiEmojiService emojiService;
    private final AiProSearchService searchService;
    private final MessageService messageService;
    private final AiImageResolver imageResolver;
    private final AiPreprocessService preprocessService;
    private static final Pattern EMOJI_TOKEN = Pattern.compile(
            "\\[\\[emoji:([A-Za-z0-9_-]+)]]");

    public AiProResponder(ServerConfig config,
                          DeepSeekClient client,
                          AiReplySink sink,
                          AiImageResolver imageResolver,
                          CoreMemoryStore coreMemoryStore) {
        this(config, client, sink, imageResolver, coreMemoryStore,
                null, null);
    }

    public AiProResponder(ServerConfig config,
                          DeepSeekClient client,
                          AiReplySink sink,
                          AiImageResolver imageResolver,
                          CoreMemoryStore coreMemoryStore,
                          Database database,
                          MessageService messageService) {
        this(config, client, sink, imageResolver, coreMemoryStore,
                database, messageService, null);
    }

    public AiProResponder(ServerConfig config,
                          DeepSeekClient client,
                          AiReplySink sink,
                          AiImageResolver imageResolver,
                          CoreMemoryStore coreMemoryStore,
                          Database database,
                          MessageService messageService,
                          AttachmentService attachmentService) {
        super(config, client, sink, imageResolver);
        this.coreMemoryStore = coreMemoryStore;
        this.messageService = messageService;
        this.imageResolver = imageResolver;
        if (database != null && messageService != null) {
            this.memoryStore = new MemoryStore(database);
            this.indexManager = new MemoryIndexManager(memoryStore);
            this.retriever = new MemoryRetriever();
            this.emotionEngine = new EmotionEngine(
                    config.aiPro, new EmotionStore(database), sink);
            this.emotionEngine.start();
            AiEmojiService emojis = null;
            if (attachmentService != null) {
                try {
                    AiEmojiStore emojiStore = new AiEmojiStore(
                            database, Paths.get("data", "ai-pro", "emoji"));
                    emojis = new AiEmojiService(
                            emojiStore, attachmentService, config, client,
                            sink);
                } catch (Exception e) {
                    sink.reportError("AI 表情库初始化失败：" + e.getMessage());
                }
            }
            this.emojiService = emojis;
            this.searchService = new AiProSearchService(
                    config, memoryStore, new AiProSearchClient(config),
                    sink::reportError);
            this.pipeline = new MemoryPipeline(
                    database, messageService, client,
                    config.aiPro, sink, memoryStore, indexManager,
                    emotionEngine, config.aiName);
            this.pipeline.start();
            this.preprocessService = new AiPreprocessService(
                    config.aiPro, sink, keywords, searchService,
                    retriever, indexManager, memoryStore, imageResolver);
        } else {
            this.memoryStore = null;
            this.indexManager = null;
            this.retriever = null;
            this.emotionEngine = null;
            this.emojiService = null;
            this.searchService = null;
            this.pipeline = null;
            this.preprocessService = null;
        }
    }

    @Override
    protected String buildSystemPrompt() {
        CoreMemory memory;
        try {
            memory = coreMemoryStore.load();
        } catch (Exception e) {
            sink.reportError("AI 读取核心记忆失败：" + e.getMessage());
            memory = AiProPrompts.defaultCore(
                    config.aiName,
                    config.aiPromptCustom,
                    config.aiPro.ownerNames());
        }
        String emotion = emotionEngine == null
                ? "" : emotionEngine.promptSection();
        String mood = emotionEngine == null
                ? "" : emotionEngine.getState().mood;
        String emoji = emojiService == null
                ? "" : emojiService.promptSection(mood);
        String time = AiProTime.promptSection(config.aiPro);
        String extra = time;
        if (!emotion.isEmpty()) {
            extra = extra.isEmpty() ? emotion : extra + "\n\n" + emotion;
        }
        if (!emoji.isEmpty()) {
            extra = extra.isEmpty() ? emoji : extra + "\n\n" + emoji;
        }
        return AiProPrompts.buildSystemPrompt(
                memory,
                config.aiMessageMaxChars,
                config.aiMaxMessages,
                extra);
    }

    @Override
    protected int contextMessageLimit() {
        return Math.max(1, config.aiPro.getInt(
                "ai.pro.prompt.contextMessages"));
    }

    @Override
    public void onMessage(model.Member sender,
                          Message message,
                          List<Message> recentContext) {
        if (!isActive()) return;
        if (emotionEngine != null) {
            emotionEngine.onMessage(sender, message,
                    isDirectMention(message.content));
        }
        if (pipeline != null) {
            pipeline.onMessage(message);
        }
        super.onMessage(sender, message, recentContext);
    }

    @Override
    public void onEmojiMessage(Member sender, Message message) {
        if (emojiService == null || sender == null || message == null
                || sender.ai) {
            return;
        }
        emojiService.importUserEmoji(message);
    }

    @Override
    protected boolean mediaTriggersEnabled() {
        return config.aiPro.getBoolean("ai.pro.trigger.images");
    }

    @Override
    protected boolean silentOnFailure() {
        return true;
    }

    @Override
    public void onSystemMessage(Message message) {
        if (message == null || message.content == null
                || message.content.trim().isEmpty()) {
            return;
        }
        if (!config.aiPro.getBoolean("ai.pro.trigger.systemMessages")) {
            return;
        }
        // 普通系统消息只按随机概率参与，不视为 @ 必回。
        if (!hit(scheduleChance())) {
            return;
        }
        enqueueTrigger("[系统] " + message.content.trim(), false,
                recentContext(), message.msgUuid);
    }

    @Override
    public void onPokeAi(Member sender, Member aiMember) {
        if (sender == null || sender.ai) {
            return;
        }
        // 拍一拍 AI 等价于一次 @AI，Pro 必回。
        enqueueTrigger("[拍一拍] " + AiDisplayName.of(sender)
                + " 拍了拍 AI", true, recentContext());
    }

    @Override
    public void onMessageRecalled(String msgUuid, long seq) {
        if (memoryStore == null || indexManager == null) {
            return;
        }
        try {
            int archived = memoryStore.archiveBySource(msgUuid, seq);
            if (archived > 0) {
                indexManager.rebuildQuietly();
                sink.reportError("AI 记忆隐私同步：撤回消息已归档 "
                        + archived + " 条关联记忆");
            }
        } catch (Exception e) {
            sink.reportError("AI 记忆撤回同步失败：" + e.getMessage());
        }
    }

    private List<Message> recentContext() {
        if (messageService == null) {
            return Collections.emptyList();
        }
        try {
            return messageService.recent(config.aiMaxContext);
        } catch (Exception e) {
            sink.reportError("AI 读取上下文失败：" + e.getMessage());
            return Collections.emptyList();
        }
    }

    @Override
    protected AiPreprocessResult preprocess(List<String> mergedMessages,
                                            List<Message> context,
                                            Set<String> selectedImageIds) {
        if (preprocessService == null) {
            return super.preprocess(
                    mergedMessages, context, selectedImageIds);
        }
        return preprocessService.preprocess(
                mergedMessages, context, selectedImageIds);
    }

    @Override
    protected boolean sendEmojiAction(String emojiId) throws Exception {
        return emojiService != null && emojiService.send(emojiId, null);
    }

    @Override
    protected void sendReplyMessage(String content) throws Exception {
        if (emojiService != null && content != null) {
            Matcher matcher = EMOJI_TOKEN.matcher(content);
            if (matcher.find()) {
                String emojiId = matcher.group(1);
                if (emojiService.send(emojiId, null)) {
                    return;
                }
                String remaining = matcher.replaceFirst("").trim();
                if (!remaining.isEmpty()) {
                    super.sendReplyMessage(remaining);
                }
                return;
            }
        }
        super.sendReplyMessage(content);
    }

    public void rebuildMemoryIndex() {
        if (indexManager != null) {
            indexManager.rebuildQuietly();
        }
    }

    public void resetEmotion() {
        if (emotionEngine != null) {
            emotionEngine.reset();
        }
    }

    public String getEmotionStatus() {
        return emotionEngine == null
                ? "未启用" : emotionEngine.statusText();
    }

    public AiEmojiService getEmojiService() {
        return emojiService;
    }

    /**
     * @/拍一拍等强制回复场景不再静默：普通恢复也失败时发送一条兜底回复。
     */
    @Override
    protected void handleMandatoryFailure(String detail) {
        if (!isActive()) return;
        sink.reportError(detail + "，发送兜底回复");
        try {
            sink.appendAiMessage(mandatoryFallbackText());
        } catch (Exception e) {
            sink.reportError("AI 兜底回复发送失败：" + e.getMessage());
        }
    }

    @Override
    public void beginShutdown() {
        super.beginShutdown();
        if (pipeline != null) pipeline.beginShutdown();
        if (emojiService != null) emojiService.beginShutdown();
    }

    @Override
    public void shutdown() {
        beginShutdown();
        if (pipeline != null) {
            pipeline.shutdown();
        }
        if (emojiService != null) {
            emojiService.shutdown();
        }
        if (preprocessService != null) {
            preprocessService.shutdown();
        }
        super.shutdown();
    }
}
