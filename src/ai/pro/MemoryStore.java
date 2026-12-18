package ai.pro;

import store.Database;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * ai_memory / ai_memory_audit / ai_pro_meta / ai_round 的基础读写。
 */
public class MemoryStore {

    private final Database database;

    public MemoryStore(Database database) {
        this.database = database;
    }

    public void insert(Memory memory) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO ai_memory("
                            + "memory_id, layer, status, category, content, "
                            + "content_hash, keywords, tags, subject_id, "
                            + "subject_name, source_type, source_trust, "
                            + "explicit_important, access_count, last_access_at, "
                            + "created_at, updated_at, stable_since, "
                            + "task_relevance, emotional_salience, "
                            + "reconstructability, redundancy, importance, "
                            + "confidence, expires_at, merged_into, audit_note"
                            + ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                int i = 1;
                statement.setString(i++, memory.memoryId);
                statement.setString(i++, memory.layer.dbValue);
                statement.setString(i++, memory.status);
                statement.setString(i++, memory.category);
                statement.setString(i++, memory.content);
                statement.setString(i++, memory.contentHash);
                statement.setString(i++, memory.keywords);
                statement.setString(i++, memory.tags);
                statement.setString(i++, emptyToNull(memory.subjectId));
                statement.setString(i++, emptyToNull(memory.subjectName));
                statement.setString(i++, memory.source.dbValue);
                statement.setDouble(i++, memory.sourceTrust);
                statement.setInt(i++, memory.explicitImportant ? 1 : 0);
                statement.setInt(i++, memory.accessCount);
                statement.setLong(i++, memory.lastAccessAt);
                statement.setLong(i++, memory.createdAt);
                statement.setLong(i++, memory.updatedAt);
                statement.setLong(i++, memory.stableSince);
                statement.setDouble(i++, memory.taskRelevance);
                statement.setDouble(i++, memory.emotionalSalience);
                statement.setDouble(i++, memory.reconstructability);
                statement.setDouble(i++, memory.redundancy);
                statement.setDouble(i++, memory.importance);
                statement.setDouble(i++, memory.confidence);
                if (memory.expiresAt == null) {
                    statement.setNull(i++, Types.INTEGER);
                } else {
                    statement.setLong(i++, memory.expiresAt);
                }
                statement.setString(i++, emptyToNull(memory.mergedInto));
                statement.setString(i++, emptyToNull(memory.auditNote));
                statement.executeUpdate();
            }
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT id FROM ai_memory WHERE memory_id = ?")) {
                query.setString(1, memory.memoryId);
                try (ResultSet result = query.executeQuery()) {
                    if (result.next()) {
                        memory.id = result.getLong(1);
                    }
                }
            }
        }
    }

    public List<Memory> activeMemories() throws SQLException {
        List<Memory> result = new ArrayList<>();
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT * FROM ai_memory WHERE status = 'active' "
                            + "ORDER BY importance DESC, id ASC");
                 ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    result.add(map(resultSet));
                }
            }
        }
        return result;
    }

    public Memory findByHash(String hash) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT * FROM ai_memory WHERE content_hash = ? "
                            + "AND status = 'active' LIMIT 1")) {
                statement.setString(1, hash);
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? map(result) : null;
                }
            }
        }
    }

    public Memory findByHashAny(String hash) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT * FROM ai_memory WHERE content_hash = ? LIMIT 1")) {
                statement.setString(1, hash);
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? map(result) : null;
                }
            }
        }
    }

    public Memory findByMemoryId(String memoryId) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT * FROM ai_memory WHERE memory_id = ?")) {
                statement.setString(1, memoryId);
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? map(result) : null;
                }
            }
        }
    }

    public void updateMerge(Memory memory) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE ai_memory SET content = ?, content_hash = ?, "
                            + "keywords = ?, tags = ?, explicit_important = ?, "
                            + "source_type = ?, source_trust = ?, "
                            + "access_count = ?, last_access_at = ?, "
                            + "created_at = ?, updated_at = ?, "
                            + "task_relevance = ?, emotional_salience = ?, "
                            + "reconstructability = ?, redundancy = ?, "
                            + "importance = ?, confidence = ?, audit_note = ? "
                            + "WHERE id = ?")) {
                int i = 1;
                statement.setString(i++, memory.content);
                statement.setString(i++, memory.contentHash);
                statement.setString(i++, memory.keywords);
                statement.setString(i++, memory.tags);
                statement.setInt(i++, memory.explicitImportant ? 1 : 0);
                statement.setString(i++, memory.source.dbValue);
                statement.setDouble(i++, memory.sourceTrust);
                statement.setInt(i++, memory.accessCount);
                statement.setLong(i++, memory.lastAccessAt);
                statement.setLong(i++, memory.createdAt);
                statement.setLong(i++, memory.updatedAt);
                statement.setDouble(i++, memory.taskRelevance);
                statement.setDouble(i++, memory.emotionalSalience);
                statement.setDouble(i++, memory.reconstructability);
                statement.setDouble(i++, memory.redundancy);
                statement.setDouble(i++, memory.importance);
                statement.setDouble(i++, memory.confidence);
                statement.setString(i++, emptyToNull(memory.auditNote));
                statement.setLong(i, memory.id);
                statement.executeUpdate();
            }
        }
    }

    public void updateImportance(Memory memory) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE ai_memory SET importance = ?, updated_at = ?, "
                            + "last_access_at = ?, access_count = ? "
                            + "WHERE id = ?")) {
                statement.setDouble(1, memory.importance);
                statement.setLong(2, memory.updatedAt);
                statement.setLong(3, memory.lastAccessAt);
                statement.setInt(4, memory.accessCount);
                statement.setLong(5, memory.id);
                statement.executeUpdate();
            }
        }
    }

    /**
     * 一键优化：同时更新层、重要度、冗余度、TTL 与更新时间。
     */
    public void updateOptimized(Memory memory) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE ai_memory SET layer = ?, importance = ?, "
                            + "redundancy = ?, expires_at = ?, updated_at = ? "
                            + "WHERE memory_id = ?")) {
                statement.setString(1, memory.layer.dbValue);
                statement.setDouble(2, memory.importance);
                statement.setDouble(3, memory.redundancy);
                if (memory.expiresAt == null) {
                    statement.setNull(4, Types.INTEGER);
                } else {
                    statement.setLong(4, memory.expiresAt);
                }
                statement.setLong(5, memory.updatedAt);
                statement.setString(6, memory.memoryId);
                statement.executeUpdate();
            }
        }
    }

    public void linkSource(String memoryId,
                           long messageSeq,
                           String messageId,
                           long now) throws SQLException {
        if (memoryId == null || memoryId.isEmpty() || messageSeq <= 0) {
            return;
        }
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT OR IGNORE INTO ai_memory_source("
                            + "memory_id, message_seq, message_id, created_at"
                            + ") VALUES(?,?,?,?)")) {
                statement.setString(1, memoryId);
                statement.setLong(2, messageSeq);
                statement.setString(3, messageId);
                statement.setLong(4, now);
                statement.executeUpdate();
            }
        }
    }

    private static final String RECALLED_SOURCE =
            "EXISTS (SELECT 1 FROM message r WHERE r.recalled=1 "
                    + "AND (r.msg_uuid=s.message_id OR r.seq=s.message_seq))";

    @FunctionalInterface
    private interface Write {
        int run(Connection connection) throws SQLException;
    }

    private int transaction(Write write) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            if (!connection.getAutoCommit()) {
                throw new SQLException("记忆写入不能嵌套事务");
            }
            connection.setAutoCommit(false);
            try {
                int result = write.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        }
    }

    /** 仅在本地短事务内复核来源、写入候选及审计并建立关联。 */
    boolean saveCandidate(Memory memory, List<Long> sources, Map<Long, String> ids,
                          Runnable prepareMerge) throws SQLException {
        return transaction(connection -> {
            try (PreparedStatement check = connection.prepareStatement(
                    "SELECT recalled FROM message WHERE seq=? AND msg_uuid=?")) {
                for (long seq : sources) {
                    check.setLong(1, seq);
                    check.setString(2, ids.get(seq));
                    try (ResultSet row = check.executeQuery()) {
                        if (!row.next() || row.getInt(1) != 0) return 0;
                    }
                }
            }
            long now = System.currentTimeMillis();
            if (prepareMerge != null) {
                // 模型等待期间，索引中的合并目标也可能已被归档。
                if (!canMerge(connection, memory.memoryId)) return 0;
                prepareMerge.run();
                updateMerge(memory);
                insertAudit(memory.memoryId, "merge", memory.layer, memory.layer,
                        null, null, "system", "similarity-merge", now);
            } else {
                insert(memory);
                insertAudit(memory.memoryId, "create", null, memory.layer,
                        null, null, "system", "round-extract", now);
            }
            for (long seq : sources) {
                linkSource(memory.memoryId, seq, ids.get(seq), now);
            }
            return 1;
        }) == 1;
    }

    private boolean canMerge(Connection connection, String memoryId) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT 1 FROM ai_memory m WHERE m.memory_id=? AND m.status='active' "
                        + "AND NOT EXISTS (SELECT 1 FROM ai_memory_source s "
                        + "WHERE s.memory_id=m.memory_id AND " + RECALLED_SOURCE + ")")) {
            query.setString(1, memoryId);
            try (ResultSet result = query.executeQuery()) {
                return result.next();
            }
        }
    }

    /** 压缩时保留原关联，并把已有来源复制到保留项。 */
    boolean compressMerge(Memory primary, Memory extra, long now,
                          Runnable prepareMerge) throws SQLException {
        return transaction(connection -> {
            if (!canMerge(connection, primary.memoryId)
                    || !canMerge(connection, extra.memoryId)) return 0;
            prepareMerge.run();
            updateMerge(primary);
            try (PreparedStatement copy = connection.prepareStatement(
                    "INSERT OR IGNORE INTO ai_memory_source(memory_id,message_seq,message_id,created_at) "
                            + "SELECT ?,message_seq,message_id,created_at FROM ai_memory_source "
                            + "WHERE memory_id=?")) {
                copy.setString(1, primary.memoryId);
                copy.setString(2, extra.memoryId);
                copy.executeUpdate();
            }
            insertAudit(primary.memoryId, "merge", primary.layer, primary.layer,
                    null, null, "system", "compress", now);
            updateStatus(extra.memoryId, "archived", primary.memoryId, now);
            insertAudit(extra.memoryId, "archive", extra.layer, extra.layer,
                    null, null, "system", "compress-merge", now);
            return 1;
        }) == 1;
    }

    /** 启动时只处理有明确撤回记录的来源，不将缺失消息视为撤回。 */
    int archiveRecalledSources() throws SQLException {
        return transaction(connection -> archive(connection, null, 0L, true));
    }

    public int archiveBySource(String messageId, long messageSeq)
            throws SQLException {
        return transaction(connection -> archive(connection, messageId, messageSeq, false));
    }

    private int archive(Connection connection, String messageId, long messageSeq,
                        boolean startup) throws SQLException {
        String condition = startup
                ? RECALLED_SOURCE
                : "(s.message_id = ? OR s.message_seq = ?)";
        List<String> ids = new ArrayList<>();
        List<String> layers = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT DISTINCT m.memory_id, m.layer "
                        + "FROM ai_memory_source s "
                        + "JOIN ai_memory m ON m.memory_id = s.memory_id "
                        + "WHERE m.status = 'active' AND " + condition)) {
            if (!startup) {
                query.setString(1, messageId == null ? "" : messageId);
                query.setLong(2, messageSeq);
            }
            try (ResultSet result = query.executeQuery()) {
                while (result.next()) {
                    ids.add(result.getString(1));
                    layers.add(result.getString(2));
                }
            }
        }
        if (ids.isEmpty()) {
            return 0;
        }
        long now = System.currentTimeMillis();
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE ai_memory SET status = 'archived', "
                        + "audit_note = ?, updated_at = ? "
                        + "WHERE memory_id = ? AND status = 'active'")) {
            for (String id : ids) {
                update.setString(1, "source message recalled");
                update.setLong(2, now);
                update.setString(3, id);
                update.executeUpdate();
            }
        }
        try (PreparedStatement audit = connection.prepareStatement(
                "INSERT INTO ai_memory_audit("
                        + "memory_id, action, layer_before, layer_after, "
                        + "before_json, after_json, operator, note, created_at"
                        + ") VALUES(?,?,?,?,?,?,?,?,?)")) {
            for (int i = 0; i < ids.size(); i++) {
                audit.setString(1, ids.get(i));
                audit.setString(2, "recall_archive");
                audit.setString(3, layers.get(i));
                audit.setString(4, MemoryLayer.fromDb(layers.get(i)).dbValue);
                audit.setString(5, null);
                audit.setString(6, null);
                audit.setString(7, "message-recall");
                audit.setString(8, "source message recalled");
                audit.setLong(9, now);
                audit.addBatch();
            }
            audit.executeBatch();
        }
        return ids.size();
    }

    /**
     * 检索命中：同一批次同一 memory 只更新一次。
     */
    public void recordHits(Collection<String> memoryIds,
                           long now,
                           AiProConfig config) throws SQLException {
        if (memoryIds == null || memoryIds.isEmpty()) {
            return;
        }
        synchronized (database) {
            Connection connection = database.connection();
            for (String memoryId : memoryIds) {
                Memory memory = findByMemoryIdLocked(connection, memoryId);
                if (memory == null) {
                    continue;
                }
                int max = config.getInt("ai.pro.memory.maxAccessCount");
                memory.accessCount = Math.min(max, memory.accessCount + 1);
                memory.lastAccessAt = now;
                memory.importance = MemoryScoring.importance(memory, config, now);
                if (memory.layer == MemoryLayer.CACHE) {
                    memory.expiresAt = now
                            + config.getInt("ai.pro.cache.ttlDays") * 86_400_000L;
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        "UPDATE ai_memory SET access_count = ?, "
                                + "last_access_at = ?, "
                                + "importance = ?, expires_at = ? WHERE id = ?")) {
                    statement.setInt(1, memory.accessCount);
                    statement.setLong(2, memory.lastAccessAt);
                    statement.setDouble(3, memory.importance);
                    if (memory.expiresAt == null) {
                        statement.setNull(4, Types.INTEGER);
                    } else {
                        statement.setLong(4, memory.expiresAt);
                    }
                    statement.setLong(5, memory.id);
                    statement.executeUpdate();
                }
            }
        }
    }

    private Memory findByMemoryIdLocked(Connection connection, String memoryId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM ai_memory WHERE memory_id = ?")) {
            statement.setString(1, memoryId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? map(result) : null;
            }
        }
    }

    public void insertAudit(String memoryId,
                            String action,
                            MemoryLayer layerBefore,
                            MemoryLayer layerAfter,
                            String beforeJson,
                            String afterJson,
                            String operator,
                            String note,
                            long now) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO ai_memory_audit("
                            + "memory_id, action, layer_before, layer_after, "
                            + "before_json, after_json, operator, note, created_at"
                            + ") VALUES(?,?,?,?,?,?,?,?,?)")) {
                statement.setString(1, emptyToNull(memoryId));
                statement.setString(2, action);
                statement.setString(3, layerBefore == null
                        ? null : layerBefore.dbValue);
                statement.setString(4, layerAfter == null
                        ? null : layerAfter.dbValue);
                statement.setString(5, beforeJson);
                statement.setString(6, afterJson);
                statement.setString(7, operator);
                statement.setString(8, note);
                statement.setLong(9, now);
                statement.executeUpdate();
            }
        }
    }

    public String getMeta(String key, String fallback) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT value FROM ai_pro_meta WHERE \"key\" = ?")) {
                statement.setString(1, key);
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? result.getString(1) : fallback;
                }
            }
        }
    }

    public void setMeta(String key, String value) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO ai_pro_meta(\"key\", value, updated_at) "
                            + "VALUES(?,?,?) ON CONFLICT(\"key\") DO UPDATE SET "
                            + "value = excluded.value, "
                            + "updated_at = excluded.updated_at")) {
                statement.setString(1, key);
                statement.setString(2, value);
                statement.setLong(3, System.currentTimeMillis());
                statement.executeUpdate();
            }
        }
    }

    public void insertRound(long startedAt,
                            long finishedAt,
                            String triggerType,
                            long fromSeq,
                            long toSeq,
                            int messageCount,
                            int extracted,
                            int inserted,
                            int merged,
                            String status,
                            String error) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO ai_round("
                            + "started_at, finished_at, trigger_type, from_seq, "
                            + "to_seq, message_count, extracted_count, "
                            + "inserted_count, merged_count, status, error"
                            + ") VALUES(?,?,?,?,?,?,?,?,?,?,?)")) {
                statement.setLong(1, startedAt);
                statement.setLong(2, finishedAt);
                statement.setString(3, triggerType);
                statement.setLong(4, fromSeq);
                statement.setLong(5, toSeq);
                statement.setInt(6, messageCount);
                statement.setInt(7, extracted);
                statement.setInt(8, inserted);
                statement.setInt(9, merged);
                statement.setString(10, status);
                statement.setString(11, error);
                statement.executeUpdate();
            }
        }
    }

    public int countActive(MemoryLayer layer) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT COUNT(*) FROM ai_memory "
                            + "WHERE status = 'active' AND layer = ?")) {
                statement.setString(1, layer.dbValue);
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? result.getInt(1) : 0;
                }
            }
        }
    }

    public List<Memory> search(String query,
                               MemoryLayer layer,
                               String status,
                               int limit,
                               int offset) throws SQLException {
        List<Memory> result = new ArrayList<>();
        StringBuilder sql = new StringBuilder(
                "SELECT * FROM ai_memory WHERE 1=1");
        boolean hasQuery = query != null && !query.trim().isEmpty();
        if (hasQuery) {
            sql.append(" AND (content LIKE ? OR keywords LIKE ? "
                    + "OR tags LIKE ? OR memory_id LIKE ? "
                    + "OR subject_name LIKE ?)");
        }
        if (layer != null) {
            sql.append(" AND layer = ?");
        }
        if (status != null && !status.trim().isEmpty()) {
            sql.append(" AND status = ?");
        }
        sql.append(" ORDER BY updated_at DESC, id DESC LIMIT ? OFFSET ?");
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement =
                         connection.prepareStatement(sql.toString())) {
                int index = 1;
                if (hasQuery) {
                    String pattern = "%" + query.trim() + "%";
                    for (int i = 0; i < 5; i++) {
                        statement.setString(index++, pattern);
                    }
                }
                if (layer != null) {
                    statement.setString(index++, layer.dbValue);
                }
                if (status != null && !status.trim().isEmpty()) {
                    statement.setString(index++, status.trim());
                }
                statement.setInt(index++, Math.max(1, Math.min(limit, 100000)));
                statement.setInt(index, Math.max(0, offset));
                try (ResultSet resultSet = statement.executeQuery()) {
                    while (resultSet.next()) {
                        result.add(map(resultSet));
                    }
                }
            }
        }
        return result;
    }

    public List<Memory> allMemories() throws SQLException {
        return search("", null, "", 100000, 0);
    }

    public void updateAdmin(Memory memory) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE ai_memory SET content = ?, content_hash = ?, "
                            + "category = ?, keywords = ?, tags = ?, "
                            + "explicit_important = ?, status = ?, "
                            + "updated_at = ?, importance = ? WHERE id = ?")) {
                statement.setString(1, memory.content);
                statement.setString(2, memory.contentHash);
                statement.setString(3, memory.category);
                statement.setString(4, memory.keywords);
                statement.setString(5, memory.tags);
                statement.setInt(6, memory.explicitImportant ? 1 : 0);
                statement.setString(7, memory.status);
                statement.setLong(8, memory.updatedAt);
                statement.setDouble(9, memory.importance);
                statement.setLong(10, memory.id);
                statement.executeUpdate();
            }
        }
    }

    public int clearLayer(MemoryLayer layer) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM ai_memory WHERE layer = ?")) {
                statement.setString(1, layer.dbValue);
                return statement.executeUpdate();
            }
        }
    }

    public int clearAll() throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM ai_memory")) {
                return statement.executeUpdate();
            }
        }
    }

    public void deleteHard(String memoryId) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM ai_memory WHERE memory_id = ?")) {
                statement.setString(1, memoryId);
                statement.executeUpdate();
            }
        }
    }

    public long databaseBytes() throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            long pageCount = 0;
            long pageSize = 0;
            try (PreparedStatement statement = connection.prepareStatement(
                    "PRAGMA page_count");
                 ResultSet result = statement.executeQuery()) {
                if (result.next()) {
                    pageCount = result.getLong(1);
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "PRAGMA page_size");
                 ResultSet result = statement.executeQuery()) {
                if (result.next()) {
                    pageSize = result.getLong(1);
                }
            }
            return pageCount * pageSize;
        }
    }

    public List<Memory> activeByLayer(MemoryLayer layer) throws SQLException {
        List<Memory> result = new ArrayList<>();
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT * FROM ai_memory WHERE status = 'active' "
                            + "AND layer = ? "
                            + "ORDER BY importance DESC, last_access_at DESC, id ASC")) {
                statement.setString(1, layer.dbValue);
                try (ResultSet resultSet = statement.executeQuery()) {
                    while (resultSet.next()) {
                        result.add(map(resultSet));
                    }
                }
            }
        }
        return result;
    }

    public void updateLayer(Memory memory,
                            MemoryLayer layer,
                            long stableSince) throws SQLException {
        memory.layer = layer;
        memory.stableSince = stableSince;
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE ai_memory SET layer = ?, stable_since = ? "
                            + "WHERE id = ?")) {
                statement.setString(1, layer.dbValue);
                statement.setLong(2, stableSince);
                statement.setLong(3, memory.id);
                statement.executeUpdate();
            }
        }
    }

    public void updateStatus(String memoryId,
                             String status,
                             String mergedInto,
                             long updatedAt) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE ai_memory SET status = ?, merged_into = ?, "
                            + "updated_at = ? WHERE memory_id = ?")) {
                statement.setString(1, status);
                statement.setString(2, emptyToNull(mergedInto));
                statement.setLong(3, updatedAt);
                statement.setString(4, memoryId);
                statement.executeUpdate();
            }
        }
    }

    public void updateExpires(String memoryId, long expiresAt)
            throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE ai_memory SET expires_at = ? WHERE memory_id = ?")) {
                statement.setLong(1, expiresAt);
                statement.setString(2, memoryId);
                statement.executeUpdate();
            }
        }
    }

    public void deletePhysicalBefore(long cutoff) throws SQLException {
        synchronized (database) {
            Connection connection = database.connection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM ai_memory WHERE status = 'deleted' "
                            + "AND updated_at < ?")) {
                statement.setLong(1, cutoff);
                statement.executeUpdate();
            }
        }
    }

    private static Memory map(ResultSet result) throws SQLException {
        Memory memory = new Memory();
        memory.id = result.getLong("id");
        memory.memoryId = result.getString("memory_id");
        memory.layer = MemoryLayer.fromDb(result.getString("layer"));
        memory.status = result.getString("status");
        memory.category = result.getString("category");
        memory.content = result.getString("content");
        memory.contentHash = result.getString("content_hash");
        memory.keywords = result.getString("keywords");
        memory.tags = result.getString("tags");
        memory.subjectId = nullToEmpty(result.getString("subject_id"));
        memory.subjectName = nullToEmpty(result.getString("subject_name"));
        memory.source = MemorySource.fromDb(result.getString("source_type"));
        memory.sourceTrust = result.getDouble("source_trust");
        memory.explicitImportant = result.getInt("explicit_important") == 1;
        memory.accessCount = result.getInt("access_count");
        memory.lastAccessAt = result.getLong("last_access_at");
        memory.createdAt = result.getLong("created_at");
        memory.updatedAt = result.getLong("updated_at");
        memory.stableSince = result.getLong("stable_since");
        memory.taskRelevance = result.getDouble("task_relevance");
        memory.emotionalSalience = result.getDouble("emotional_salience");
        memory.reconstructability = result.getDouble("reconstructability");
        memory.redundancy = result.getDouble("redundancy");
        memory.importance = result.getDouble("importance");
        memory.confidence = result.getDouble("confidence");
        long expires = result.getLong("expires_at");
        memory.expiresAt = result.wasNull() ? null : expires;
        memory.mergedInto = nullToEmpty(result.getString("merged_into"));
        memory.auditNote = nullToEmpty(result.getString("audit_note"));
        return memory;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
