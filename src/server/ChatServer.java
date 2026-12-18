package server;

import ai.AiReplySink;
import ai.AiResponder;
import ai.NoopAiResponder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import model.Announcement;
import model.IdentityAccount;
import model.Member;
import model.Message;
import model.Room;
import protocol.Protocol;
import store.AnnouncementStore;
import store.ConnectionLogStore;
import store.RoomStore;
import util.JsonUtil;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * TCP 服务端：连接管理、成员广播、消息广播与 AI 钩子。
 */
public class ChatServer implements AiReplySink {

    private static final class PendingDisconnect {
        final Member member;
        final String clientTag;
        ScheduledFuture<?> task;

        PendingDisconnect(Member member, String clientTag) {
            this.member = member;
            this.clientTag = clientTag;
        }
    }

    private final ServerConfig config;
    private final RoomService roomService;
    private final ConnectionLogStore connectionLogStore;
    private final MessageService messageService;
    private final AvatarService avatarService;
    private final AttachmentService attachmentService;
    private final ServerEvents events;
    private final Object roomUpdateLock = new Object();
    private volatile AiResponder aiResponder = new NoopAiResponder();
    private volatile IdentityService identityService;
    private volatile String roomAvatarId = "";
    private volatile int roomAvatarVersion;
    private volatile RoomStore roomStore;
    private volatile AnnouncementStore announcementStore;
    private volatile Path configPath = ServerConfigStore.DEFAULT_PATH;

    private final Set<ClientHandler> handlers = ConcurrentHashMap.newKeySet();
    private final ExecutorService clientPool;
    private final ExecutorService aiIoPool;
    private final AtomicInteger clientThreadIndex = new AtomicInteger();
    private final Map<String, PendingDisconnect> pendingDisconnects =
            new ConcurrentHashMap<>();
    private final ScheduledExecutorService pendingScheduler =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(
                        runnable, "cotalk-reconnect-grace");
                thread.setDaemon(true);
                return thread;
            });

    private volatile boolean running;
    private ServerSocket serverSocket;
    private Thread acceptThread;

    public ChatServer(ServerConfig config,
                      RoomService roomService,
                      ConnectionLogStore connectionLogStore,
                      MessageService messageService,
                      AvatarService avatarService,
                      AttachmentService attachmentService,
                      ServerEvents events) {
        this.config = config;
        this.roomService = roomService;
        this.connectionLogStore = connectionLogStore;
        this.messageService = messageService;
        this.avatarService = avatarService;
        this.attachmentService = attachmentService;
        this.events = events;
        int maxThreads = Math.max(8, config.maxClients + 8);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                maxThreads, maxThreads, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                runnable -> {
                    Thread thread = new Thread(runnable,
                            "cotalk-client-"
                                    + clientThreadIndex.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
        pool.allowCoreThreadTimeOut(true);
        this.clientPool = pool;
        this.aiIoPool = new ThreadPoolExecutor(
                1, 1, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(256),
                runnable -> {
                    Thread thread = new Thread(runnable, "cotalk-ai-io");
                    thread.setDaemon(true);
                    return thread;
                });
    }

    public void setIdentityService(IdentityService identityService) {
        this.identityService = identityService;
    }

    public IdentityService getIdentityService() {
        return identityService;
    }

    public void notifyIdentityApproved(IdentityAccount account) {
        if (account == null) {
            return;
        }
        for (ClientHandler handler : new ArrayList<>(handlers)) {
            handler.notifyIdentityApproved(account);
        }
    }

    public IdentityAccount setMuted(String identityId,
                                    boolean muted,
                                    String operator) throws Exception {
        IdentityService service = identityService;
        if (service == null) {
            return null;
        }
        IdentityAccount account = service.setMuted(identityId, muted, operator);
        if (account == null) {
            return null;
        }
        Member online = roomService.find(identityId);
        if (online != null && !online.ai) {
            online.muted = muted;
        }
        broadcastMemberList();
        return account;
    }

    public boolean setMuteAll(boolean muteAll, String operator) {
        if (!config.adminEnabled) {
            return false;
        }
        boolean changed = roomService.getRoom().muteAll != muteAll;
        roomService.getRoom().muteAll = muteAll;
        try {
            if (roomStore != null) {
                roomStore.updateMuteAll(muteAll);
            }
        } catch (Exception e) {
            events.onError("保存全员禁言失败", e);
        }
        events.onLog((muteAll ? "[全员禁言] 开启" : "[全员禁言] 关闭")
                + " 操作者=" + operator);
        if (changed) {
            broadcastSystemMessage(
                    muteAll ? "管理员开启了全员禁言" : "管理员关闭了全员禁言",
                    false);
        }
        broadcastRoomUpdate();
        broadcastMemberList();
        return true;
    }

    public IdentityAccount kickIdentity(String identityId,
                                        String operator) throws Exception {
        IdentityService service = identityService;
        if (service == null) {
            return null;
        }
        IdentityAccount account = service.kick(identityId, operator);
        if (account == null) {
            return null;
        }
        for (ClientHandler handler : new ArrayList<>(handlers)) {
            if (identityId.equals(handler.identityId())) {
                handler.notifyKicked();
            }
        }
        // 被移出的成员不能继续留在在线快照或重连宽限队列中。
        cancelPendingForMember(identityId);
        roomService.leave(identityId);
        events.onLog("[成员移出] " + memberLogLabel(account)
                + " ID=" + identityId + " 操作者=" + operator);
        broadcastSystemMessage(account.nickname + " 被管理员移出群聊", false);
        broadcastMemberList();
        return account;
    }

    /**
     * 用户主动退出群聊：删除身份、释放用户名、移除在线成员并关闭其他同身份连接。
     */
    public IdentityAccount exitIdentity(String identityId,
                                        String operator,
                                        ClientHandler requester)
            throws Exception {
        IdentityService service = identityService;
        if (service == null) {
            return null;
        }
        IdentityAccount account = service.exit(identityId, operator);
        if (account == null) {
            return null;
        }
        cancelPendingForMember(identityId);
        roomService.leave(identityId);
        for (ClientHandler handler : new ArrayList<>(handlers)) {
            if (identityId.equals(handler.identityId())
                    && handler != requester) {
                handler.notifyExited();
            }
        }
        events.onLog("[成员退出] " + memberLogLabel(account)
                + " ID=" + identityId + " 操作者=" + operator);
        broadcastSystemMessage(account.nickname + " 退出了群聊", false);
        broadcastMemberList();
        return account;
    }

    public void setAiResponder(AiResponder responder) {
        if (responder != null) {
            this.aiResponder = responder;
        }
    }

    public boolean isAiActive() {
        AiResponder responder = aiResponder;
        return responder != null && responder.isActive();
    }

    public void setRoomAvatarInfo(String avatarId, int avatarVersion) {
        this.roomAvatarId = avatarId == null ? "" : avatarId;
        this.roomAvatarVersion = Math.max(0, avatarVersion);
    }

    public void setRoomStore(RoomStore roomStore) {
        this.roomStore = roomStore;
    }

    public void setAnnouncementStore(AnnouncementStore announcementStore) {
        this.announcementStore = announcementStore;
    }

    /**
     * 发布公告：持久化最新公告并立即推送给所有在线成员。
     */
    public Announcement publishAnnouncement(String title,
                                            String content,
                                            String operator)
            throws Exception {
        AnnouncementStore store = announcementStore;
        if (store == null) {
            throw new IllegalStateException("公告服务未初始化");
        }
        Announcement announcement = store.insert(
                title, content, operator, System.currentTimeMillis());
        broadcastAnnouncement(announcement);
        events.onLog("[公告] 发布 #" + announcement.id
                + " 操作者=" + operator
                + " 标题=" + ServerLogService.preview(title,
                config.logMessagePreviewChars));
        return announcement;
    }

    public void sendPendingAnnouncement(ClientHandler handler,
                                        String identityId) {
        if (handler == null || identityId == null || identityId.isEmpty()) {
            return;
        }
        AnnouncementStore store = announcementStore;
        if (store == null) {
            return;
        }
        try {
            Announcement announcement = store.latest();
            if (announcement == null
                    || store.hasReceipt(identityId, announcement.id)) {
                return;
            }
            handler.send(announcementFrame(announcement));
        } catch (Exception e) {
            events.onLog("读取公告失败：" + e.getMessage());
        }
    }

    public void ackAnnouncement(String identityId, long announcementId) {
        AnnouncementStore store = announcementStore;
        if (store == null) {
            return;
        }
        try {
            store.markReceipt(identityId, announcementId,
                    System.currentTimeMillis());
        } catch (Exception e) {
            events.onLog("记录公告回执失败：" + e.getMessage());
        }
    }

    private void broadcastAnnouncement(Announcement announcement) {
        if (!running || announcement == null) {
            return;
        }
        String line = JsonUtil.stringify(announcementFrame(announcement));
        for (ClientHandler handler : new ArrayList<>(handlers)) {
            if (handler.isJoined()) {
                handler.sendLine(line);
            }
        }
    }

    private static JsonObject announcementFrame(Announcement announcement) {
        JsonObject data = new JsonObject();
        data.addProperty("id", announcement.id);
        data.addProperty("title", announcement.title);
        data.addProperty("content", announcement.content);
        data.addProperty("createdAt", announcement.createdAt);
        return Protocol.frame(Protocol.SERVER_ANNOUNCEMENT, null, data);
    }

    public void setConfigPath(Path configPath) {
        this.configPath = configPath == null
                ? ServerConfigStore.DEFAULT_PATH : configPath;
    }

    public static final class RoomUpdateResult {
        public final boolean success;
        public final int errorCode;
        public final String message;
        public final String name;
        public final String announcement;
        public final String avatarId;
        public final int avatarVersion;

        private RoomUpdateResult(boolean success,
                                 int errorCode,
                                 String message,
                                 String name,
                                 String announcement,
                                 String avatarId,
                                 int avatarVersion) {
            this.success = success;
            this.errorCode = errorCode;
            this.message = message;
            this.name = name;
            this.announcement = announcement;
            this.avatarId = avatarId;
            this.avatarVersion = avatarVersion;
        }

        static RoomUpdateResult failure(int code, String message) {
            return new RoomUpdateResult(
                    false, code, message, "", "", "", 0);
        }
    }

    /**
     * 管理员修改房间名称/公告/头像，持久化后向所有在线客户端广播 room_update。
     */
    public RoomUpdateResult updateRoomInfo(Member actor,
                                           String name,
                                           String announcement,
                                           String avatarData) {
        if (!config.adminEnabled) {
            return RoomUpdateResult.failure(
                    Protocol.ERR_ADMIN_DISABLED, "服务端未启用管理员模式");
        }
        if (actor == null || !actor.admin) {
            return RoomUpdateResult.failure(
                    Protocol.ERR_ADMIN_FORBIDDEN, "仅管理员可以修改房间信息");
        }
        String newName = name == null ? "" : name.trim();
        if (newName.isEmpty() || newName.length() > 32) {
            return RoomUpdateResult.failure(
                    Protocol.ERR_INVALID_INPUT, "房间名称需为 1–32 个字符");
        }
        String newAnnouncement = announcement == null
                ? "" : announcement.trim();
        if (newAnnouncement.length() > 200) {
            return RoomUpdateResult.failure(
                    Protocol.ERR_INVALID_INPUT, "房间公告不能超过 200 个字符");
        }
        if (roomStore == null) {
            return RoomUpdateResult.failure(
                    Protocol.ERR_ROOM_UPDATE, "房间存储尚未初始化");
        }

        AvatarService.AvatarData avatar = null;
        if (avatarData != null && !avatarData.trim().isEmpty()) {
            try {
                avatar = avatarService.decode(avatarData);
            } catch (IllegalArgumentException e) {
                return RoomUpdateResult.failure(
                        Protocol.ERR_ROOM_UPDATE, e.getMessage());
            }
        }

        synchronized (roomUpdateLock) {
            int newAvatarVersion = roomAvatarVersion;
            if (avatar != null) {
                try {
                    newAvatarVersion = avatarService.save(
                            RoomAvatarService.ROOM_AVATAR_ID, avatar);
                } catch (Exception e) {
                    events.onLog("保存房间头像失败：" + e.getMessage());
                    return RoomUpdateResult.failure(
                            Protocol.ERR_ROOM_UPDATE, "房间头像保存失败");
                }
            }

            try {
                roomStore.update(newName, newAnnouncement);
            } catch (Exception e) {
                events.onLog("写入房间信息失败：" + e.getMessage());
                return RoomUpdateResult.failure(
                        Protocol.ERR_ROOM_UPDATE, "房间信息保存失败");
            }

            String oldName = config.roomName;
            String oldAnnouncement = config.roomAnnouncement;
            config.roomName = newName;
            config.roomAnnouncement = newAnnouncement;
            try {
                ServerConfigStore.save(config, configPath);
            } catch (Exception e) {
                config.roomName = oldName;
                config.roomAnnouncement = oldAnnouncement;
                try {
                    roomStore.update(oldName, oldAnnouncement);
                } catch (Exception ignored) {
                    // 回滚失败时保留数据库最新值
                }
                events.onLog("写入房间配置失败：" + e.getMessage());
                return RoomUpdateResult.failure(
                        Protocol.ERR_ROOM_UPDATE, "房间配置保存失败");
            }

            Room room = roomService.getRoom();
            room.name = newName;
            room.announcement = newAnnouncement;
            if (avatar != null) {
                roomAvatarId = RoomAvatarService.ROOM_AVATAR_ID;
                roomAvatarVersion = newAvatarVersion;
            }

            broadcastRoomUpdate();
            events.onLog((actor.nickname == null ? "管理员" : actor.nickname)
                    + " 更新了房间信息");
            return new RoomUpdateResult(
                    true, 0, "",
                    newName, newAnnouncement,
                    roomAvatarId, roomAvatarVersion);
        }
    }

    public void broadcastRoomUpdate() {
        if (!running) {
            return;
        }
        Room room = roomService.getRoom();
        JsonObject data = new JsonObject();
        data.addProperty("name",
                room.name == null ? "" : room.name);
        data.addProperty("announcement",
                room.announcement == null ? "" : room.announcement);
        data.addProperty("avatarId", roomAvatarId);
        data.addProperty("avatarVersion", roomAvatarVersion);
        data.addProperty("muteAll", room.muteAll && config.adminEnabled);
        String line = JsonUtil.stringify(
                Protocol.frame(Protocol.ROOM_UPDATE, null, data));
        for (ClientHandler handler : new ArrayList<>(handlers)) {
            if (handler.isJoined()) {
                handler.sendLine(line);
            }
        }
    }

    public String getRoomAvatarId() {
        return roomAvatarId;
    }

    public int getRoomAvatarVersion() {
        return roomAvatarVersion;
    }

    public void start() throws IOException {
        if (running) {
            return;
        }
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(config.port));
        running = true;

        ServerSocket listener = serverSocket;
        acceptThread = new Thread(() -> acceptLoop(listener), "cotalk-accept");
        acceptThread.start();

        events.onStatusChanged("运行中");
    }

    private void acceptLoop(ServerSocket listener) {
        while (running) {
            Socket socket = null;
            try {
                socket = listener.accept();
                if (!running) {
                    break;
                }
                if (handlers.size() >= config.maxClients) {
                    events.onLog("拒绝连接：在线连接数已达上限 "
                            + config.maxClients);
                    continue;
                }
                socket.setTcpNoDelay(true);
                events.onServerAddress(socket.getLocalAddress().getHostAddress());
                ClientHandler handler = new ClientHandler(
                        socket, this, roomService, connectionLogStore,
                        messageService, avatarService, attachmentService, config);
                handlers.add(handler);
                try {
                    clientPool.execute(handler);
                    socket = null; // 由 ClientHandler 接管
                } catch (RejectedExecutionException e) {
                    handlers.remove(handler);
                    handler.close();
                    events.onLog("连接线程池已停止，拒绝新连接");
                }
            } catch (IOException e) {
                if (running) {
                    events.onError("接受连接失败", e);
                }
            } finally {
                if (socket != null) {
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                        // 未交给连接线程的套接字由监听线程关闭。
                    }
                }
            }
        }
    }

    public void stop() {
        if (!running && serverSocket == null) {
            return;
        }
        running = false;
        if (aiResponder != null) {
            aiResponder.beginShutdown();
        }
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (IOException ignored) {
            // 关闭时忽略
        }
        serverSocket = null;

        Thread accept = acceptThread;
        acceptThread = null;
        if (accept != null) {
            try {
                accept.join(2000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        for (ClientHandler handler : new ArrayList<>(handlers)) {
            handler.closeNow();
        }
        handlers.clear();
        aiIoPool.shutdownNow();
        try {
            aiIoPool.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        pendingScheduler.shutdownNow();
        try {
            pendingScheduler.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        pendingDisconnects.clear();
        clientPool.shutdownNow();
        try {
            clientPool.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (aiResponder != null) {
            aiResponder.shutdown();
        }

        events.onMembersChanged(Collections.emptyList());
        events.onStatusChanged("已停止");
        events.onLog("服务已停止");
    }

    /**
     * 断开后在配置的宽限时间内保留成员；同 clientTag 重连可复用原成员。
     */
    public void schedulePendingDisconnect(Member member, String clientTag) {
        if (member == null) {
            return;
        }
        String key = pendingKey(clientTag, member);
        PendingDisconnect pending = new PendingDisconnect(member, clientTag);
        synchronized (pendingDisconnects) {
            PendingDisconnect previous = pendingDisconnects.put(key, pending);
            if (previous != null && previous.task != null) {
                previous.task.cancel(false);
            }
            try {
                pending.task = pendingScheduler.schedule(
                        () -> expirePending(key, pending),
                        config.reconnectGraceMs, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                pendingDisconnects.remove(key, pending);
            }
        }
    }

    public boolean isMemberActive(String memberId) {
        if (memberId == null) {
            return false;
        }
        for (ClientHandler handler : handlers) {
            Member member = handler.getMember();
            if (member != null && memberId.equals(member.id)
                    && handler.isJoined()) {
                return true;
            }
        }
        return false;
    }

    public Member claimPendingMember(String clientTag) {
        return claimPendingMember(clientTag, null);
    }

    /**
     * 只有身份 ID 一致时才复用待重连成员，避免旧身份被新身份冒用。
     */
    public Member claimPendingMember(String clientTag, String expectedId) {
        if (clientTag == null || clientTag.isEmpty()) {
            return null;
        }
        PendingDisconnect pending =
                pendingDisconnects.remove("tag:" + clientTag);
        if (pending == null) {
            return null;
        }
        if (pending.task != null) {
            pending.task.cancel(false);
        }
        if (expectedId != null && !expectedId.isEmpty()
                && !expectedId.equals(pending.member.id)) {
            roomService.leave(pending.member.id);
            return null;
        }
        return roomService.isOnline(pending.member.id)
                ? pending.member : null;
    }

    /**
     * 取消某个成员的所有待离线任务，例如已被移出或已重新加入。
     */
    public void cancelPendingForMember(String memberId) {
        if (memberId == null || memberId.isEmpty()) {
            return;
        }
        java.util.List<String> keys = new java.util.ArrayList<>();
        synchronized (pendingDisconnects) {
            for (java.util.Map.Entry<String, PendingDisconnect> entry
                    : pendingDisconnects.entrySet()) {
                if (memberId.equals(entry.getValue().member.id)) {
                    keys.add(entry.getKey());
                }
            }
            for (String key : keys) {
                PendingDisconnect pending = pendingDisconnects.remove(key);
                if (pending != null && pending.task != null) {
                    pending.task.cancel(false);
                }
            }
        }
    }

    /**
     * 同名成员重新加入时清掉仍在宽限期内的旧连接，避免同时出现两个同名在线成员。
     */
    public void dropPendingNickname(String nickname, String keepId) {
        if (nickname == null || nickname.trim().isEmpty()) {
            return;
        }
        String value = nickname.trim();
        java.util.List<String> keys = new java.util.ArrayList<>();
        synchronized (pendingDisconnects) {
            for (java.util.Map.Entry<String, PendingDisconnect> entry
                    : pendingDisconnects.entrySet()) {
                PendingDisconnect pending = entry.getValue();
                if (keepId != null && keepId.equals(pending.member.id)) {
                    continue;
                }
                if (value.equals(pending.member.nickname)) {
                    keys.add(entry.getKey());
                }
            }
            for (String key : keys) {
                PendingDisconnect pending = pendingDisconnects.remove(key);
                if (pending == null) {
                    continue;
                }
                if (pending.task != null) {
                    pending.task.cancel(false);
                }
                roomService.leave(pending.member.id);
            }
        }
    }

    private void expirePending(String key, PendingDisconnect pending) {
        if (!pendingDisconnects.remove(key, pending)) {
            return;
        }
        if (!roomService.isOnline(pending.member.id)) {
            return;
        }
        // 同一身份已用新连接重新加入时，旧宽限任务不能移除新成员。
        if (isMemberActive(pending.member.id)) {
            return;
        }
        Member current = roomService.find(pending.member.id);
        if (current != pending.member) {
            return;
        }
        roomService.leave(pending.member.id);
        broadcastMemberList();
        broadcastSystemMessage(pending.member.nickname + " 离开了群聊");
        notifyMembersChanged();
        events.onLog("[成员离开] " + memberLogLabel(pending.member)
                + " ID=" + pending.member.id);
    }

    private static String pendingKey(String clientTag, Member member) {
        return clientTag == null || clientTag.isEmpty()
                ? "member:" + member.id
                : "tag:" + clientTag;
    }

    public boolean isRunning() {
        return running;
    }

    public ServerConfig getConfig() {
        return config;
    }

    public long getReconnectGraceMs() {
        return config.reconnectGraceMs;
    }

    public RoomService getRoomService() {
        return roomService;
    }

    public MessageService getMessageService() {
        return messageService;
    }

    public ServerEvents getEvents() {
        return events;
    }

    public void unregister(ClientHandler handler) {
        handlers.remove(handler);
    }

    public void notifyMembersChanged() {
        // 与客户端 member_list 保持同一份目录，包含离线身份成员。
        events.onMembersChanged(memberSnapshot());
    }

    /**
     * 在线人数只统计 online=true 的成员；离线身份成员仍保留在总成员快照中。
     */
    public static long onlineCount(List<Member> members) {
        if (members == null || members.isEmpty()) {
            return 0L;
        }
        long online = 0L;
        for (Member member : members) {
            if (member != null && member.online) {
                online++;
            }
        }
        return online;
    }

    public List<Member> memberSnapshot() {
        List<Member> members = new ArrayList<>(roomService.snapshot());
        IdentityService service = identityService;
        if (service != null) {
            try {
                java.util.Set<String> ids = new java.util.HashSet<>();
                for (Member member : members) {
                    ids.add(member.id);
                }
                for (model.IdentityAccount account :
                        service.approved(100000)) {
                    if (ids.contains(account.id)) {
                        continue;
                    }
                    Member offline = new Member(account.id,
                            account.nickname, "", 0, false, "",
                            account.lastSeenAt);
                    offline.username = account.username;
                    offline.admin = account.admin;
                    offline.muted = account.muted;
                    offline.online = false;
                    members.add(offline);
                }
            } catch (Exception e) {
                events.onLog("读取离线成员失败：" + e.getMessage());
            }
        }
        members.sort(java.util.Comparator
                .comparing((Member member) -> !member.online)
                .thenComparingLong(member -> member.connectedAt)
                .thenComparing(member -> member.id));
        return members;
    }

    public void broadcastMemberList() {
        if (!running) {
            return;
        }
        JsonArray members = new JsonArray();
        for (Member member : memberSnapshot()) {
            members.add(memberJson(member));
        }
        JsonObject data = new JsonObject();
        data.add("members", members);
        String line = JsonUtil.stringify(
                Protocol.frame(Protocol.MEMBER_LIST, null, data));

        for (ClientHandler handler : new ArrayList<>(handlers)) {
            if (handler.isJoined()) {
                handler.sendLine(line);
            }
        }
    }

    public void broadcastSystem(String content) {
        if (!running) {
            return;
        }
        JsonObject data = new JsonObject();
        data.addProperty("content", content);
        data.addProperty("ts", System.currentTimeMillis());
        String line = JsonUtil.stringify(
                Protocol.frame(Protocol.SYSTEM, null, data));

        for (ClientHandler handler : new ArrayList<>(handlers)) {
            if (handler.isJoined()) {
                handler.sendLine(line);
            }
        }
    }

    /**
     * 持久化的系统消息（加入/离开），走 message(type=system)。
     */
    public void broadcastSystemMessage(String content) {
        broadcastSystemMessage(content, true);
    }

    /**
     * @param triggerAi 是否允许普通系统消息概率触发 AI 回复。
     *                  拍一拍广播与 AI 失败提示必须传 false，避免重复或回环。
     */
    public void broadcastSystemMessage(String content, boolean triggerAi) {
        if (!running) {
            return;
        }
        Message message = null;
        try {
            message = messageService.appendSystem(content);
            events.onLog("[#" + message.seq + "] 系统: "
                    + ServerLogService.preview(
                    content, config.logMessagePreviewChars));
            broadcastMessage(message, null);
        } catch (Exception e) {
            events.onLog("写入系统消息失败：" + e.getMessage());
            broadcastSystem(content);
        }
        if (triggerAi && message != null) {
            onSystemMessage(message);
        }
    }

    public void onSystemMessage(Message message) {
        if (roomService.getRoom().muteAll) {
            return;
        }
        AiResponder responder = aiResponder;
        if (responder == null || !responder.isActive()) {
            return;
        }
        submitAiIo(() -> {
            if (!running || roomService.getRoom().muteAll
                    || !responder.isActive()) {
                return;
            }
            try {
                responder.onSystemMessage(message);
            } catch (Exception e) {
                events.onLog("AI 系统消息钩子异常：" + e.getMessage());
            }
        }, "系统消息");
    }

    public void onPokeAi(Member sender, Member target) {
        if (roomService.getRoom().muteAll) {
            return;
        }
        AiResponder responder = aiResponder;
        if (responder == null || !responder.isActive()) {
            return;
        }
        submitAiIo(() -> {
            if (!running || roomService.getRoom().muteAll
                    || !responder.isActive()) {
                return;
            }
            try {
                responder.onPokeAi(sender, target);
            } catch (Exception e) {
                events.onLog("AI 拍一拍钩子异常：" + e.getMessage());
            }
        }, "拍一拍");
    }

    public MessageService.RecallResult recallByMsgId(String msgId,
                                                     String clientTag) {
        MessageService.RecallResult result =
                messageService.recallByMsgId(msgId, clientTag);
        if (result.success) {
            broadcastRecall(result);
            notifyMessageRecalled(result.message);
        }
        return result;
    }

    public MessageService.RecallResult forceRecallBySeq(long seq) {
        MessageService.RecallResult result =
                messageService.forceRecallBySeq(seq);
        if (result.success) {
            broadcastRecall(result);
            notifyMessageRecalled(result.message);
        }
        return result;
    }

    /**
     * 管理员强制撤回任意消息，不受发送者与 2 分钟限制。
     */
    public MessageService.RecallResult forceRecallByMsgId(String msgId) {
        return forceRecallByMsgId(msgId, null);
    }

    public MessageService.RecallResult forceRecallByMsgId(
            String msgId, String requesterTag) {
        MessageService.RecallResult result =
                messageService.forceRecallByMsgId(msgId, requesterTag);
        if (result.success) {
            broadcastRecall(result);
            notifyMessageRecalled(result.message);
        }
        return result;
    }

    private void notifyMessageRecalled(Message message) {
        if (message == null) {
            return;
        }
        AiResponder responder = aiResponder;
        if (responder == null || !responder.isActive()) {
            return;
        }
        submitAiIo(() -> {
            try {
                responder.onMessageRecalled(
                        message.msgUuid, message.seq);
            } catch (Exception e) {
                events.onLog("AI 撤回记忆同步异常：" + e.getMessage());
            }
        }, "撤回记忆");
    }

    private void broadcastRecall(MessageService.RecallResult result) {
        if (!running || result.message == null) {
            return;
        }
        JsonObject data = new JsonObject();
        data.addProperty("msgId", result.message.msgUuid);
        data.addProperty("seq", result.message.seq);
        data.addProperty("notice", result.notice);
        data.addProperty("ts", result.message.createdAt);
        String line = JsonUtil.stringify(
                Protocol.frame(Protocol.MESSAGE_RECALL, null, data));
        for (ClientHandler handler : new ArrayList<>(handlers)) {
            if (handler.isJoined()) {
                handler.sendLine(line);
            }
        }
        events.onLog("[#" + result.message.seq + "] 撤回："
                + result.notice);
    }

    public void onChatMessage(Member sender, Message message) {
        if (roomService.getRoom().muteAll) {
            return;
        }
        AiResponder responder = aiResponder;
        if (responder == null || !responder.isActive()) {
            return;
        }
        submitAiIo(() -> {
            if (!running || roomService.getRoom().muteAll
                    || !responder.isActive()) {
                return;
            }
            try {
                responder.onMessage(
                        sender,
                        message,
                        messageService.recent(config.aiMaxContext));
            } catch (Exception e) {
                events.onLog("AI 消息钩子异常：" + e.getMessage());
            }
        }, "消息");
    }

    public void onEmojiMessage(Member sender, Message message) {
        AiResponder responder = aiResponder;
        if (responder == null || !responder.isActive()) {
            return;
        }
        submitAiIo(() -> {
            if (!running || !responder.isActive()) {
                return;
            }
            try {
                responder.onEmojiMessage(sender, message);
            } catch (Exception e) {
                events.onLog("AI 表情收集钩子异常：" + e.getMessage());
            }
        }, "表情收集");
    }

    private void submitAiIo(Runnable task, String reason) {
        if (!running || task == null) {
            return;
        }
        try {
            aiIoPool.execute(task);
        } catch (RejectedExecutionException e) {
            events.onLog("AI I/O 队列已满，丢弃" + reason + "事件");
        }
    }

    @Override
    public void appendAiMessage(String content) throws Exception {
        if (!running || roomService.getRoom().muteAll) {
            return;
        }
        Member aiMember = roomService.getAiMember();
        if (aiMember == null) {
            throw new IllegalStateException("AI 成员尚未初始化");
        }
        Message message = messageService.appendAiMessage(aiMember, content);
        broadcastMessage(message, null);
        events.onLog("[#" + message.seq + "] "
                + aiMember.nickname + ": "
                + ServerLogService.preview(
                content, config.logMessagePreviewChars));
    }

    @Override
    public void appendAiEmojiMessage(model.Attachment attachment,
                                     String content) throws Exception {
        if (!running || roomService.getRoom().muteAll) {
            return;
        }
        Member aiMember = roomService.getAiMember();
        if (aiMember == null) {
            throw new IllegalStateException("AI 成员尚未初始化");
        }
        Message message = messageService.appendAiEmojiMessage(
                aiMember, content, attachment);
        broadcastMessage(message, null);
        events.onLog("[#" + message.seq + "] "
                + aiMember.nickname + "：[表情]");
    }

    @Override
    public void reportFailure(String message) {
        if (!running || roomService.getRoom().muteAll) {
            return;
        }
        // AI 失败提示不应再次触发 AI，避免回环。
        broadcastSystemMessage(message, false);
    }

    @Override
    public void reportError(String detail) {
        events.onLog(detail);
    }

    public void onMemberJoined(Member member) {
        if (aiResponder == null) {
            return;
        }
        try {
            aiResponder.onMemberJoined(member);
        } catch (Exception e) {
            events.onLog("AI 成员钩子异常：" + e.getMessage());
        }
    }

    public void broadcastMessage(Message message, ClientHandler exclude) {
        if (!running) {
            return;
        }
        JsonObject data = messageJson(message, false, false);
        String normalLine = JsonUtil.stringify(
                Protocol.frame(Protocol.MESSAGE, null, data));

        String legacyLine = normalLine;
        if ("voice".equals(message.type)) {
            JsonObject legacy = messageJsonForClient(
                    message, false, false,
                    VersionPolicy.VOICE_MIN_CLIENT_VERSION_CODE - 1);
            legacyLine = JsonUtil.stringify(
                    Protocol.frame(Protocol.MESSAGE, null, legacy));
        }

        for (ClientHandler handler : new ArrayList<>(handlers)) {
            if (handler != exclude && handler.isJoined()) {
                handler.sendLine(handler.supportsVoice()
                        ? normalLine : legacyLine);
            }
        }
    }

    /**
     * 面向旧客户端时把语音降级为文字，避免旧端下载无法播放的音频。
     */
    public static JsonObject messageJsonForClient(Message message,
                                                  boolean includeSelf,
                                                  boolean self,
                                                  int clientVersionCode) {
        JsonObject json = messageJson(message, includeSelf, self);
        if ("voice".equals(message.type)
                && clientVersionCode < VersionPolicy.VOICE_MIN_CLIENT_VERSION_CODE) {
            json.addProperty("type", "text");
            json.addProperty("content", "[语音消息]");
            json.remove("fileId");
            json.remove("fileName");
            json.remove("fileMime");
            json.remove("fileSize");
            json.remove("fileExpired");
        }
        return json;
    }

    /**
     * 系统日志中的成员标识：昵称（@用户名）。
     */
    public static String memberLogLabel(IdentityAccount account) {
        if (account == null) {
            return "成员";
        }
        String nickname = account.nickname == null
                || account.nickname.trim().isEmpty()
                ? "成员" : account.nickname.trim();
        String username = account.username == null
                ? "" : account.username.trim();
        return username.isEmpty()
                ? nickname : nickname + "（@" + username + "）";
    }

    public static String memberLogLabel(Member member) {
        if (member == null) {
            return "成员";
        }
        String nickname = member.nickname == null
                || member.nickname.trim().isEmpty()
                ? "成员" : member.nickname.trim();
        String username = member.username == null
                ? "" : member.username.trim();
        return username.isEmpty()
                ? nickname : nickname + "（@" + username + "）";
    }

    public static JsonObject memberJson(Member member) {
        JsonObject json = new JsonObject();
        json.addProperty("id", member.id);
        json.addProperty("nickname", member.nickname);
        json.addProperty("username",
                member.username == null ? "" : member.username);
        json.addProperty("online", member.online);
        json.addProperty("signature",
                member.signature == null ? "" : member.signature);
        json.addProperty("avatarVersion", member.avatarVersion);
        json.addProperty("ai", member.ai);
        json.addProperty("admin", member.admin);
        json.addProperty("muted", member.muted);
        return json;
    }

    public static JsonObject messageJson(Message message,
                                         boolean includeSelf,
                                         boolean self) {
        JsonObject json = new JsonObject();
        json.addProperty("msgId", message.msgUuid);
        json.addProperty("seq", message.seq);
        json.addProperty("senderId", message.senderId);
        json.addProperty("senderName", message.senderName);
        json.addProperty("senderUsername",
                message.senderUsername == null ? "" : message.senderUsername);
        json.addProperty("senderAvatarVersion", message.senderAvatarVersion);
        json.addProperty("content", message.content);
        json.addProperty("type", message.type);
        json.addProperty("senderAdmin", message.senderAdmin);
        if (message.fileId != null && !message.fileId.isEmpty()) {
            json.addProperty("fileId", message.fileId);
            json.addProperty("fileName",
                    message.fileName == null ? "" : message.fileName);
            json.addProperty("fileMime",
                    message.fileMime == null ? "" : message.fileMime);
            json.addProperty("fileSize", message.fileSize);
            json.addProperty("fileExpired", message.fileExpired);
        }
        if (message.replyToMsgId != null
                && !message.replyToMsgId.isEmpty()) {
            JsonObject reply = new JsonObject();
            reply.addProperty("msgId", message.replyToMsgId);
            reply.addProperty("seq", message.replyToSeq);
            reply.addProperty("senderName",
                    message.replySenderName == null
                            ? "" : message.replySenderName);
            reply.addProperty("senderUsername",
                    message.replySenderUsername == null
                            ? "" : message.replySenderUsername);
            reply.addProperty("preview",
                    message.replyRecalled
                            ? "原消息已撤回"
                            : (message.replyPreview == null
                            ? "" : message.replyPreview));
            reply.addProperty("type",
                    message.replyType == null
                            ? "text" : message.replyType);
            reply.addProperty("recalled", message.replyRecalled);
            json.add("reply", reply);
        }
        json.addProperty("ts", message.createdAt);
        if (includeSelf) {
            json.addProperty("self", self);
        }
        return json;
    }

    public static boolean isSelf(Message message, String clientTag) {
        return message.senderTag != null
                && !message.senderTag.isEmpty()
                && message.senderTag.equals(clientTag);
    }
}
