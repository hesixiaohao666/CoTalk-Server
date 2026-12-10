package server;

import ai.AiImagePart;
import ai.AiImageResolver;
import ai.AiResponder;
import ai.AiResponderFactory;
import ai.pro.CoreMemoryStore;
import model.Announcement;
import model.Member;
import model.Room;
import protocol.Protocol;
import store.AnnouncementStore;
import store.AttachmentStore;
import store.AvatarStore;
import store.ConnectionLogStore;
import store.Database;
import store.MessageStore;
import store.RoomStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

/**
 * 不依赖 Swing 的服务端运行时，GUI 与终端模式共用。
 */
public final class ServerRuntime {

    private final ServerConfig config;
    private final ServerEvents uiEvents;
    private ServerEvents events;
    private final Path configPath;
    private ServerLogService logService;

    private Database database;
    private Room room;
    private RoomService roomService;
    private ChatServer chatServer;
    private AiResponder aiResponder;
    private ai.pro.AiProAdminService aiProAdminService;
    private IdentityService identityService;
    private AttachmentService attachmentService;

    public ServerRuntime(ServerConfig config, ServerEvents events) {
        this(config, events, ServerConfigStore.DEFAULT_PATH);
    }

    public ServerRuntime(ServerConfig config,
                         ServerEvents events,
                         Path configPath) {
        this.config = config;
        this.uiEvents = events;
        this.events = events;
        this.configPath = configPath == null
                ? ServerConfigStore.DEFAULT_PATH : configPath;
    }

    public synchronized void start() throws Exception {
        if (isRunning()) {
            return;
        }

        startLogService();
        database = new Database(config.dbPath);
        try {
            database.open();
        } catch (Exception e) {
            events.onError("数据库打开失败", e);
            stop();
            throw e;
        }
        try {
            try {
                aiProAdminService = new ai.pro.AiProAdminService(
                        database, config, events::onLog);
            } catch (Exception e) {
                events.onLog("AI 数据服务初始化失败：" + e.getMessage());
            }
            RoomStore roomStore = new RoomStore(database);
            room = roomStore.loadOrCreate(
                    config.roomName, config.roomAnnouncement);
            ConnectionLogStore logStore = new ConnectionLogStore(database);
            MessageStore messageStore = new MessageStore(database);
            MessageService messageService = new MessageService(messageStore);
            AvatarService avatarService = new AvatarService(
                    new AvatarStore(database), config.avatarMaxBytes);
            Path attachmentDir = Paths.get(StoragePolicy.ATTACHMENT_DIR);
            Files.createDirectories(attachmentDir);
            attachmentService = new AttachmentService(
                    new AttachmentStore(database), attachmentDir, events::onLog);
            try {
                attachmentService.cleanupExpired(System.currentTimeMillis());
            } catch (Exception e) {
                events.onLog("启动附件清理失败：" + e.getMessage());
            }
            roomService = new RoomService(room);
            chatServer = new ChatServer(
                    config, roomService, logStore, messageService,
                    avatarService, attachmentService, events);
            identityService = new IdentityService(
                    database, config, events::onLog);
            chatServer.setIdentityService(identityService);
            chatServer.setRoomStore(roomStore);
            chatServer.setAnnouncementStore(
                    new AnnouncementStore(database));
            chatServer.setConfigPath(configPath);

            Member aiMember = AiMemberService.prepare(
                    config, avatarService, events);
            if (aiMember != null) {
                roomService.setAiMember(aiMember);
            }
            int roomAvatarVersion = RoomAvatarService.prepare(
                    config, avatarService, events);
            chatServer.setRoomAvatarInfo(
                    RoomAvatarService.ROOM_AVATAR_ID, roomAvatarVersion);
            AiImageResolver imageResolver = fileId -> {
                AttachmentService.FileData file =
                        attachmentService.load(fileId);
                if (file == null || file.expired
                        || file.bytes == null) {
                    return null;
                }
                return new AiImagePart(
                        file.attachment.mime,
                        Base64.getEncoder().encodeToString(file.bytes));
            };
            AiResponder responder;
            if (AiResponderFactory.isConfigured(config)) {
                try {
                    CoreMemoryStore coreMemoryStore =
                            new CoreMemoryStore(database);
                    coreMemoryStore.initialize(
                            config.aiName,
                            config.aiPromptCustom,
                            config.aiPro.ownerNames());
                    responder = AiResponderFactory.create(
                            config, chatServer, imageResolver,
                            coreMemoryStore, database, messageService,
                            attachmentService);
                    events.onLog("AI 群友已启用");
                } catch (Exception e) {
                    // 单引擎：初始化失败时不回退旧引擎，直接保持 AI 不可用。
                    events.onLog("AI 初始化失败，AI 功能暂不可用："
                            + e.getMessage());
                    responder = new ai.NoopAiResponder();
                    roomService.setAiMember(null);
                }
            } else {
                responder = new ai.NoopAiResponder();
            }
            aiResponder = responder;
            if (aiProAdminService != null
                    && responder instanceof ai.pro.AiProResponder) {
                ai.pro.AiProResponder pro = (ai.pro.AiProResponder) responder;
                aiProAdminService.setIndexRebuilder(pro::rebuildMemoryIndex);
                aiProAdminService.setEmotionResetter(pro::resetEmotion);
                aiProAdminService.setEmojiService(pro.getEmojiService());
            }
            chatServer.setAiResponder(responder);
            chatServer.start();
            attachmentService.startMaintenance();
            events.onLog("服务已启动：版本 " + ServerVersion.VERSION_NAME
                    + "，端口 " + config.port
                    + "，房间 " + room.name
                    + "，数据库 " + config.dbPath);
        } catch (Exception e) {
            events.onError("服务启动失败", e);
            if (attachmentService != null) {
                attachmentService.shutdownMaintenance();
                attachmentService = null;
            }
            if (chatServer != null) {
                chatServer.stop();
                chatServer = null;
            }
            if (database != null) {
                database.close();
                database = null;
            }
            throw e;
        }
    }

    public synchronized void stop() {
        if (chatServer != null) {
            chatServer.stop();
            chatServer = null;
        }
        aiResponder = null;
        ai.pro.AiProAdminService admin = aiProAdminService;
        aiProAdminService = null;
        if (admin != null) {
            admin.shutdown();
        }
        identityService = null;
        if (attachmentService != null) {
            attachmentService.shutdownMaintenance();
            attachmentService = null;
        }
        if (database != null) {
            database.close();
            database = null;
        }
        if (logService != null) {
            logService.log("INFO", "server", "服务运行结束");
            logService.close();
            logService = null;
        }
        events = uiEvents;
    }

    private void startLogService() {
        ServerLogService service = null;
        try {
            service = new ServerLogService(
                    config.logDir, config.logRetainDays);
            service.start();
        } catch (Exception e) {
            uiEvents.onLog("日志文件初始化失败：" + e.getMessage());
            if (service != null) {
                service.close();
            }
            service = null;
        }
        logService = service;
        events = new LoggingEvents(uiEvents, service);
    }

    public ServerLogService getLogService() {
        return logService;
    }

    /**
     * GUI/Headless 共用：所有事件先写文件，再交给界面或终端。
     */
    private static final class LoggingEvents implements ServerEvents {
        private final ServerEvents delegate;
        private final ServerLogService logService;

        LoggingEvents(ServerEvents delegate, ServerLogService logService) {
            this.delegate = delegate;
            this.logService = logService;
        }

        @Override
        public void onLog(String message) {
            if (logService != null) {
                logService.log("INFO", "server", message);
            }
            delegate.onLog(message);
        }

        @Override
        public void onError(String message, Throwable error) {
            if (logService != null) {
                logService.log("ERROR", "server", message, error);
            }
            delegate.onLog(error == null || error.getMessage() == null
                    ? message : message + "：" + error.getMessage());
        }

        @Override
        public void onMembersChanged(List<Member> members) {
            delegate.onMembersChanged(members);
        }

        @Override
        public void onStatusChanged(String status) {
            delegate.onStatusChanged(status);
        }

        @Override
        public void onServerAddress(String address) {
            delegate.onServerAddress(address);
        }
    }

    public boolean setMuteAll(boolean muteAll, String operator) {
        return chatServer != null
                && chatServer.setMuteAll(muteAll, operator);
    }

    public boolean isMuteAll() {
        return room != null && room.muteAll;
    }

    public boolean isRunning() {
        return chatServer != null && chatServer.isRunning();
    }

    public ServerConfig getConfig() {
        return config;
    }

    /**
     * 保存设置后即时应用管理员认证配置；密钥/开关变化时解除所有管理员绑定。
     * 其他配置仍需重启服务。
     */
    public boolean applyAdminConfig(ServerConfig saved) {
        if (saved == null) {
            return false;
        }
        boolean changed = config.adminEnabled != saved.adminEnabled
                || config.adminIterations != saved.adminIterations
                || differs(config.adminSalt, saved.adminSalt)
                || differs(config.adminVerifier, saved.adminVerifier);
        if (!changed) {
            return false;
        }
        config.adminEnabled = saved.adminEnabled;
        config.adminSalt = saved.adminSalt;
        config.adminIterations = saved.adminIterations;
        config.adminVerifier = saved.adminVerifier;
        events.onLog("管理员认证配置已即时更新");
        return true;
    }

    private static boolean differs(String left, String right) {
        return left == null ? right != null : !left.equals(right);
    }

    public Room getRoom() {
        return room;
    }

    public RoomService getRoomService() {
        return roomService;
    }

    public List<Member> getMembers() {
        if (chatServer != null) {
            return chatServer.memberSnapshot();
        }
        return roomService == null
                ? Collections.emptyList()
                : roomService.snapshot();
    }

    public void broadcast(String text) {
        if (chatServer != null && chatServer.isRunning()) {
            chatServer.broadcastSystemMessage(text);
            chatServer.broadcastSystem(text);
        }
    }

    public Announcement publishAnnouncement(String title,
                                            String content,
                                            String operator)
            throws Exception {
        if (chatServer == null || !chatServer.isRunning()) {
            throw new IllegalStateException("服务未启动");
        }
        String valueTitle = title == null ? "" : title.trim();
        String valueContent = content == null ? "" : content.trim();
        if (valueTitle.isEmpty()
                || valueTitle.length() > config.announcementMaxTitle) {
            throw new IllegalArgumentException("公告标题需为 1–"
                    + config.announcementMaxTitle + " 个字符");
        }
        if (valueContent.isEmpty()
                || valueContent.length() > config.announcementMaxContent) {
            throw new IllegalArgumentException("公告正文需为 1–"
                    + config.announcementMaxContent + " 个字符");
        }
        return chatServer.publishAnnouncement(
                valueTitle, valueContent, operator);
    }

    public MessageService.RecallResult forceRecall(long seq) {
        if (chatServer == null || !chatServer.isRunning()) {
            return MessageService.RecallResult.failure(
                    Protocol.ERR_INTERNAL, "服务未启动");
        }
        return chatServer.forceRecallBySeq(seq);
    }

    public ai.pro.AiProAdminService getAiProAdminService() {
        return aiProAdminService;
    }

    public IdentityService getIdentityService() {
        return identityService;
    }

    public void notifyIdentityApproved(model.IdentityAccount account) {
        if (chatServer != null) {
            chatServer.notifyIdentityApproved(account);
        }
    }

    public model.IdentityAccount kickIdentity(String identityId,
                                              String operator) throws Exception {
        return chatServer == null ? null
                : chatServer.kickIdentity(identityId, operator);
    }

    public boolean isAiActive() {
        return aiResponder != null && aiResponder.isActive();
    }

    public String getAiProEmotionStatus() {
        if (aiResponder instanceof ai.pro.AiProResponder) {
            return ((ai.pro.AiProResponder) aiResponder)
                    .getEmotionStatus();
        }
        return "未启用";
    }

    public String getAiStatus() {
        if (!config.aiEnabled) {
            return "未启用";
        }
        if (!AiResponderFactory.isConfigured(config)) {
            return "已开启但未配置 API Key";
        }
        if (!isRunning()) {
            return "已启用（服务未运行）";
        }
        if (!isAiActive()) {
            return "已开启但初始化失败";
        }
        return "已启用，模型 " + config.aiModel + "，成员 " + config.aiName;
    }
}
