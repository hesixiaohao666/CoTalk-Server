package server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import model.IdentityAccount;
import model.Member;
import protocol.Protocol;

import java.util.function.Consumer;

import static server.ClientHandler.optString;

/** 每次请求使用连接当前成员，权限不在处理器内缓存。 */
final class ModerationHandler {
    private final ChatServer server;
    private final ServerConfig config;
    private final Consumer<JsonObject> reply;

    ModerationHandler(ChatServer server, ServerConfig config, Consumer<JsonObject> reply) {
        this.server = server;
        this.config = config;
        this.reply = reply;
    }

    void handleRoomAdminUpdate(Member member, JsonObject data, String reqId) {
        if (!config.adminEnabled) {
            reply.accept(Protocol.error(Protocol.ERR_ADMIN_DISABLED,
                    "服务端未启用管理员模式", reqId));
            return;
        }
        if (member == null || !member.admin) {
            reply.accept(Protocol.error(Protocol.ERR_ADMIN_FORBIDDEN,
                    "仅管理员可以修改房间信息", reqId));
            return;
        }
        ChatServer.RoomUpdateResult result = server.updateRoomInfo(
                member,
                optString(data, "name", ""),
                optString(data, "announcement", ""),
                optString(data, "avatar", "")
        );
        if (!result.success) {
            reply.accept(Protocol.error(result.errorCode, result.message, reqId));
        }
    }

    void handleAdminJoinRequests(Member member, String reqId) {
        if (!adminAllowed(member, reqId)) {
            return;
        }
        IdentityService service = server.getIdentityService();
        if (service == null) {
            reply.accept(Protocol.error(Protocol.ERR_ADMIN_REVIEW,
                    "身份服务未初始化", reqId));
            return;
        }
        try {
            JsonArray array = new JsonArray();
            for (IdentityAccount account : service.pending(200)) {
                JsonObject item = new JsonObject();
                item.addProperty("identityId", account.id);
                item.addProperty("username", account.username);
                item.addProperty("nickname", account.nickname);
                item.addProperty("admin", account.admin);
                item.addProperty("requestedAt", account.createdAt);
                array.add(item);
            }
            JsonObject data = new JsonObject();
            data.add("requests", array);
            reply.accept(Protocol.frame(
                    Protocol.ADMIN_JOIN_REQUESTS_RES, reqId, data));
        } catch (Exception e) {
            reply.accept(Protocol.error(Protocol.ERR_ADMIN_REVIEW,
                    "读取入群申请失败", reqId));
        }
    }

    void handleAdminJoinReview(Member member, JsonObject data, String reqId) {
        if (!adminAllowed(member, reqId)) {
            return;
        }
        String identityId = optString(data, "identityId", "");
        boolean approve = data.has("approve")
                && data.get("approve").getAsBoolean();
        if (identityId.isEmpty()) {
            reply.accept(Protocol.error(Protocol.ERR_INVALID_INPUT,
                    "缺少 identityId", reqId));
            return;
        }
        IdentityService service = server.getIdentityService();
        if (service == null) {
            reply.accept(Protocol.error(Protocol.ERR_ADMIN_REVIEW,
                    "身份服务未初始化", reqId));
            return;
        }
        try {
            IdentityAccount account = approve
                    ? service.approve(identityId, member.nickname)
                    : service.reject(identityId, member.nickname);
            if (approve && account != null) {
                server.notifyIdentityApproved(account);
            }
            JsonObject response = new JsonObject();
            response.addProperty("success", true);
            response.addProperty("message", approve ? "已通过" : "已拒绝");
            reply.accept(Protocol.frame(
                    Protocol.ADMIN_JOIN_REVIEW_RES, reqId, response));
        } catch (Exception e) {
            reply.accept(Protocol.error(Protocol.ERR_ADMIN_REVIEW,
                    e.getMessage() == null ? "审核失败" : e.getMessage(),
                    reqId));
        }
    }

    void handleAdminKick(Member member, JsonObject data, String reqId) {
        if (!adminAllowed(member, reqId)) {
            return;
        }
        String identityId = optString(data, "identityId", "");
        if (identityId.isEmpty()) {
            reply.accept(Protocol.error(Protocol.ERR_INVALID_INPUT,
                    "缺少 identityId", reqId));
            return;
        }
        try {
            IdentityAccount account = server.kickIdentity(
                    identityId, member.nickname);
            if (account == null) {
                reply.accept(Protocol.error(Protocol.ERR_ADMIN_REVIEW,
                        "用户不存在", reqId));
                return;
            }
            JsonObject response = new JsonObject();
            response.addProperty("success", true);
            response.addProperty("message", "已移出群聊");
            reply.accept(Protocol.frame(Protocol.ADMIN_KICK_RES, reqId, response));
        } catch (Exception e) {
            reply.accept(Protocol.error(Protocol.ERR_ADMIN_REVIEW,
                    "移除用户失败", reqId));
        }
    }

    private boolean adminAllowed(Member member, String reqId) {
        if (!config.adminEnabled || member == null || !member.admin) {
            reply.accept(Protocol.error(Protocol.ERR_ADMIN_FORBIDDEN,
                    "当前不是管理员", reqId));
            return false;
        }
        return true;
    }

    void handleAdminMute(Member member, JsonObject data, String reqId) {
        if (!adminAllowed(member, reqId)) {
            return;
        }
        String identityId = optString(data, "identityId", "");
        boolean muted = data.has("muted")
                && data.get("muted").getAsBoolean();
        if (identityId.isEmpty()) {
            reply.accept(Protocol.error(Protocol.ERR_INVALID_INPUT,
                    "缺少 identityId", reqId));
            return;
        }
        if (member != null && identityId.equals(member.id)) {
            reply.accept(Protocol.error(Protocol.ERR_ADMIN_SELF,
                    "不能禁言自己", reqId));
            return;
        }
        try {
            IdentityAccount target = server.getIdentityService()
                    .findById(identityId);
            if (target != null && target.admin) {
                reply.accept(Protocol.error(Protocol.ERR_ADMIN_SELF,
                        "不能禁言管理员", reqId));
                return;
            }
            IdentityAccount account = server.setMuted(
                    identityId, muted, member.nickname);
            if (account == null) {
                reply.accept(Protocol.error(Protocol.ERR_ADMIN_REVIEW,
                        "用户不存在", reqId));
                return;
            }
            JsonObject response = new JsonObject();
            response.addProperty("success", true);
            response.addProperty("message", muted ? "已禁言" : "已解除禁言");
            reply.accept(Protocol.frame(Protocol.ADMIN_MUTE_RES, reqId, response));
        } catch (Exception e) {
            server.getEvents().onError("禁言操作失败", e);
            reply.accept(Protocol.error(Protocol.ERR_ADMIN_REVIEW,
                    "禁言操作失败", reqId));
        }
    }

    void handleRoomMuteAll(Member member, JsonObject data, String reqId) {
        if (!adminAllowed(member, reqId)) {
            return;
        }
        boolean muteAll = data.has("muteAll")
                && data.get("muteAll").getAsBoolean();
        if (!server.setMuteAll(muteAll, member.nickname)) {
            reply.accept(Protocol.error(Protocol.ERR_ADMIN_DISABLED,
                    "管理员模式未启用", reqId));
            return;
        }
        JsonObject response = new JsonObject();
        response.addProperty("success", true);
        response.addProperty("muteAll", muteAll);
        reply.accept(Protocol.frame(Protocol.ROOM_MUTE_ALL_RES, reqId, response));
    }

    void handleAdminAnnouncement(Member member, JsonObject data, String reqId) {
        if (!adminAllowed(member, reqId)) {
            return;
        }
        String title = optString(data, "title", "").trim();
        String content = optString(data, "content", "").trim();
        if (title.isEmpty()
                || title.length() > config.announcementMaxTitle) {
            reply.accept(Protocol.error(Protocol.ERR_ANNOUNCEMENT,
                    "公告标题需为 1–" + config.announcementMaxTitle
                            + " 个字符", reqId));
            return;
        }
        if (content.isEmpty()
                || content.length() > config.announcementMaxContent) {
            reply.accept(Protocol.error(Protocol.ERR_ANNOUNCEMENT,
                    "公告正文需为 1–" + config.announcementMaxContent
                            + " 个字符", reqId));
            return;
        }
        try {
            model.Announcement announcement = server.publishAnnouncement(
                    title, content, member.nickname);
            JsonObject response = new JsonObject();
            response.addProperty("success", true);
            response.addProperty("message", "公告已发布");
            response.addProperty("id", announcement.id);
            reply.accept(Protocol.frame(
                    Protocol.ADMIN_ANNOUNCEMENT_RES, reqId, response));
        } catch (Exception e) {
            server.getEvents().onError("发布公告失败", e);
            reply.accept(Protocol.error(Protocol.ERR_ANNOUNCEMENT,
                    "发布公告失败", reqId));
        }
    }
}
