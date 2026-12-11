package me.pacotaco.laby;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

public class DatabaseManager {

    public record DbConfig(String host, int port, String database, String username, String password, boolean useSsl) {}

    public record ActiveMute(UUID uuid, String targetName, String staffName, String reason, Instant expiry, String ipHash) {}

    public record MuteRecord(
            int id,
            String staffName,
            String reason,
            Instant expiry,
            Instant createdAt,
            String unmutedBy,
            String unmuteReason
    ) {}

    public record HistoryPage(String displayName, int total, List<MuteRecord> entries) {}

    public enum UnmuteStatus { UNMUTED, NOT_MUTED, ERROR }

    public record UnmuteResult(UnmuteStatus status, String displayName) {}

    public record SyncEvent(long id, String serverId, String message) {}

    private final Logger logger;
    private final Object poolLock = new Object();
    private final AtomicBoolean dbDownLogged = new AtomicBoolean(false);
    private volatile HikariDataSource dataSource;
    private volatile boolean closed;

    public DatabaseManager(LabyMutePlugin plugin) {
        this.logger = plugin.getLogger();
    }

    public boolean connect(DbConfig cfg) {
        if (!cfg.useSsl() && !isLocalOrPrivateHost(cfg.host())) {
            logger.warning("MySQL SSL is disabled for non-local host '" + cfg.host() + "'. Enable mysql.ssl in config.yml for encrypted traffic.");
        }

        HikariConfig config = new HikariConfig();
        // Force the shaded connector so older Spigot/FlamePaper built-in drivers aren't picked up (prevents tx_isolation errors)
        config.setDriverClassName("me.pacotaco.laby.libs.mysql.cj.jdbc.Driver");
        config.setJdbcUrl("jdbc:mysql://" + cfg.host() + ":" + cfg.port() + "/" + cfg.database()
                + "?createDatabaseIfNotExist=true"
                + "&useSSL=" + cfg.useSsl()
                + "&allowPublicKeyRetrieval=true"
                + "&characterEncoding=UTF-8"
                + "&connectionTimeZone=UTC"
                + "&forceConnectionTimeZoneToSession=true");
        config.setUsername(cfg.username());
        config.setPassword(cfg.password());
        config.setMaximumPoolSize(5);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(10_000);
        config.setIdleTimeout(600_000);
        config.setMaxLifetime(1_800_000);

        Logger.getLogger("me.pacotaco.laby.libs.hikari").setLevel(Level.WARNING);

        synchronized (poolLock) {
            if (closed) {
                return false;
            }
            HikariDataSource newPool = null;
            try {
                newPool = new HikariDataSource(config);
                initSchema(newPool);

                if (closed) {
                    newPool.close();
                    return false;
                }

                HikariDataSource oldPool = this.dataSource;
                this.dataSource = newPool;
                if (oldPool != null && !oldPool.isClosed()) {
                    oldPool.close();
                }
                dbDownLogged.set(false);
                logger.info("Connected to MySQL database.");
                return true;
            } catch (Exception e) {
                if (newPool != null && !newPool.isClosed()) {
                    newPool.close();
                }
                logger.severe("Could not connect to MySQL: " + e.getMessage());
                return false;
            }
        }
    }

    private void initSchema(HikariDataSource pool) throws SQLException {
        try (Connection conn = pool.getConnection(); Statement s = conn.createStatement()) {
            s.execute("""
                    CREATE TABLE IF NOT EXISTS mutes (
                        id INT AUTO_INCREMENT PRIMARY KEY,
                        uuid CHAR(36) NOT NULL,
                        target_name VARCHAR(16) NOT NULL,
                        staff_name VARCHAR(64) NOT NULL,
                        reason TEXT NOT NULL,
                        expiry DATETIME NOT NULL,
                        active TINYINT(1) NOT NULL DEFAULT 1,
                        created_at DATETIME NOT NULL,
                        unmuted_by VARCHAR(64) DEFAULT NULL,
                        unmute_reason TEXT DEFAULT NULL,
                        ip_hash CHAR(64) DEFAULT NULL,
                        INDEX idx_uuid_active_expiry (uuid, active, expiry),
                        INDEX idx_uuid_id (uuid, id),
                        INDEX idx_target_name (target_name),
                        INDEX idx_active_expiry (active, expiry),
                        INDEX idx_active_ip (active, ip_hash, expiry)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """);

            String catalog = conn.getCatalog();
            ensureColumn(conn, s, catalog, "unmute_reason", "TEXT DEFAULT NULL");
            ensureColumn(conn, s, catalog, "ip_hash", "CHAR(64) DEFAULT NULL");
            ensureIndex(conn, s, catalog, "idx_active_ip", "(active, ip_hash, expiry)");
            ensureIndex(conn, s, catalog, "idx_uuid_active_expiry", "(uuid, active, expiry)");

            s.execute("""
                    CREATE TABLE IF NOT EXISTS sync_events (
                        id BIGINT AUTO_INCREMENT PRIMARY KEY,
                        server_id CHAR(36) NOT NULL,
                        message TEXT NOT NULL,
                        created_at DATETIME NOT NULL,
                        INDEX idx_created_at (created_at)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """);
        }
    }

    private void ensureColumn(Connection conn, Statement s, String catalog, String column, String definition) throws SQLException {
        try (ResultSet rs = conn.getMetaData().getColumns(catalog, null, "mutes", column)) {
            if (!rs.next()) {
                s.execute("ALTER TABLE mutes ADD COLUMN " + column + " " + definition);
            }
        }
    }

    private void ensureIndex(Connection conn, Statement s, String catalog, String indexName, String columns) throws SQLException {
        try (ResultSet rs = conn.getMetaData().getIndexInfo(catalog, null, "mutes", false, false)) {
            while (rs.next()) {
                if (indexName.equalsIgnoreCase(rs.getString("INDEX_NAME"))) {
                    return;
                }
            }
        }
        s.execute("ALTER TABLE mutes ADD INDEX " + indexName + " " + columns);
    }

    public void close() {
        synchronized (poolLock) {
            closed = true;
            HikariDataSource pool = this.dataSource;
            this.dataSource = null;
            if (pool != null && !pool.isClosed()) {
                pool.close();
            }
        }
    }

    private Connection getConnection() throws SQLException {
        HikariDataSource pool = this.dataSource;
        if (pool == null) {
            throw new SQLException("Database is not connected.");
        }
        return pool.getConnection();
    }

    public ActiveMute getActiveMute(UUID uuid, String ipHash) {
        String byUuidSql = "SELECT uuid, target_name, staff_name, reason, expiry, ip_hash FROM mutes "
                + "WHERE uuid = ? AND active = 1 AND expiry > UTC_TIMESTAMP() ORDER BY id DESC LIMIT 1";
        try (Connection conn = getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(byUuidSql)) {
                ps.setString(1, uuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        ActiveMute mute = readActiveMute(rs);
                        if (mute.ipHash() == null && ipHash != null) {
                            stampIpHash(conn, uuid, ipHash);
                        }
                        return mute;
                    }
                }
            }

            if (ipHash != null) {
                String byIpSql = "SELECT uuid, target_name, staff_name, reason, expiry, ip_hash FROM mutes "
                        + "WHERE active = 1 AND ip_hash = ? AND expiry > UTC_TIMESTAMP() ORDER BY expiry DESC, id DESC LIMIT 1";
                try (PreparedStatement ps = conn.prepareStatement(byIpSql)) {
                    ps.setString(1, ipHash);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            return readActiveMute(rs);
                        }
                    }
                }
            }
        } catch (SQLException e) {
            logger.severe("Failed to query active mute for " + uuid + ": " + e.getMessage());
        }
        return null;
    }

    public ActiveMute getActiveMuteByIpHash(String ipHash, UUID excludeUuid) {
        if (ipHash == null) {
            return null;
        }
        String sql = "SELECT uuid, target_name, staff_name, reason, expiry, ip_hash FROM mutes "
                + "WHERE active = 1 AND ip_hash = ? AND uuid != ? AND expiry > UTC_TIMESTAMP() ORDER BY expiry DESC, id DESC LIMIT 1";
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, ipHash);
            ps.setString(2, excludeUuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return readActiveMute(rs);
                }
            }
        } catch (SQLException e) {
            logger.severe("Failed to check active IP-linked mute: " + e.getMessage());
        }
        return null;
    }

    /** Returns null on DB error so callers fail closed instead of unmuting everyone. */
    public List<ActiveMute> getActiveMutesForOnline(Collection<UUID> uuids, Collection<String> ipHashes) {
        if (uuids.isEmpty()) {
            return Collections.emptyList();
        }

        StringBuilder sql = new StringBuilder(
                "SELECT uuid, target_name, staff_name, reason, expiry, ip_hash FROM mutes "
                        + "WHERE active = 1 AND expiry > UTC_TIMESTAMP() AND (uuid IN (");
        sql.append(String.join(",", Collections.nCopies(uuids.size(), "?"))).append(")");

        if (!ipHashes.isEmpty()) {
            sql.append(" OR ip_hash IN (")
               .append(String.join(",", Collections.nCopies(ipHashes.size(), "?")))
               .append(")");
        }
        sql.append(") ORDER BY id ASC");

        List<ActiveMute> list = new ArrayList<>();
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int idx = 1;
            for (UUID uuid : uuids) {
                ps.setString(idx++, uuid.toString());
            }
            for (String ipHash : ipHashes) {
                ps.setString(idx++, ipHash);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(readActiveMute(rs));
                }
            }
            dbDownLogged.set(false);
            return list;
        } catch (SQLException e) {
            if (dbDownLogged.compareAndSet(false, true)) {
                logger.severe("Failed to poll active mutes (suppressing repeat errors until reconnect): " + e.getMessage());
            }
            return null;
        }
    }

    public void stampIpHash(UUID uuid, String ipHash) {
        if (ipHash == null) {
            return;
        }
        try (Connection conn = getConnection()) {
            stampIpHash(conn, uuid, ipHash);
        } catch (SQLException e) {
            logger.severe("Failed to stamp IP hash for " + uuid + ": " + e.getMessage());
        }
    }

    private void stampIpHash(Connection conn, UUID uuid, String ipHash) throws SQLException {
        String sql = "UPDATE mutes SET ip_hash = ? WHERE uuid = ? AND active = 1 AND ip_hash IS NULL AND expiry > UTC_TIMESTAMP()";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, ipHash);
            ps.setString(2, uuid.toString());
            ps.executeUpdate();
        }
    }

    public boolean createMute(UUID uuid, String targetName, String staffName, String reason,
                              Instant expiry, Instant createdAt, String ipHash) {
        String deactivateSql = "UPDATE mutes SET active = 0, unmuted_by = ?, ip_hash = NULL WHERE uuid = ? AND active = 1 AND expiry > UTC_TIMESTAMP()";
        String insertSql = "INSERT INTO mutes (uuid, target_name, staff_name, reason, expiry, active, created_at, ip_hash) "
                + "VALUES (?, ?, ?, ?, ?, 1, ?, ?)";

        try (Connection conn = getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement deactivate = conn.prepareStatement(deactivateSql);
                 PreparedStatement insert = conn.prepareStatement(insertSql)) {
                deactivate.setString(1, "Overwritten by " + staffName);
                deactivate.setString(2, uuid.toString());
                deactivate.executeUpdate();

                insert.setString(1, uuid.toString());
                insert.setString(2, targetName);
                insert.setString(3, staffName);
                insert.setString(4, reason);
                insert.setTimestamp(5, Timestamp.from(expiry));
                insert.setTimestamp(6, Timestamp.from(createdAt));
                insert.setString(7, ipHash);
                insert.executeUpdate();

                conn.commit();
                return true;
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException e) {
            logger.severe("Failed to save mute for " + targetName + ": " + e.getMessage());
            return false;
        }
    }

    public UnmuteResult unmute(UUID resolvedUuid, String targetName, String staffName, String reason) {
        String updateSql = resolvedUuid != null
                ? "UPDATE mutes SET active = 0, unmuted_by = ?, unmute_reason = ?, ip_hash = NULL WHERE uuid = ? AND active = 1 AND expiry > UTC_TIMESTAMP()"
                : "UPDATE mutes SET active = 0, unmuted_by = ?, unmute_reason = ?, ip_hash = NULL WHERE target_name = ? AND active = 1 AND expiry > UTC_TIMESTAMP()";
        String key = resolvedUuid != null ? resolvedUuid.toString() : targetName;

        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(updateSql)) {
            ps.setString(1, staffName);
            ps.setString(2, reason);
            ps.setString(3, key);
            int affected = ps.executeUpdate();
            if (affected == 0) {
                return new UnmuteResult(UnmuteStatus.NOT_MUTED, targetName);
            }
            String canonical = findLatestName(conn, resolvedUuid, targetName);
            return new UnmuteResult(UnmuteStatus.UNMUTED, canonical != null ? canonical : targetName);
        } catch (SQLException e) {
            logger.severe("Failed to unmute " + targetName + ": " + e.getMessage());
            return new UnmuteResult(UnmuteStatus.ERROR, targetName);
        }
    }

    public UUID findKnownUuid(String targetName) {
        String sql = "SELECT uuid FROM mutes WHERE target_name = ? ORDER BY id DESC LIMIT 1";
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, targetName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return UUID.fromString(rs.getString("uuid"));
                }
            }
        } catch (SQLException e) {
            logger.severe("Failed to resolve UUID for " + targetName + ": " + e.getMessage());
        }
        return null;
    }

    public String findKnownName(UUID uuid) {
        String sql = "SELECT target_name FROM mutes WHERE uuid = ? ORDER BY id DESC LIMIT 1";
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString("target_name");
                }
            }
        } catch (SQLException e) {
            logger.severe("Failed to resolve name for " + uuid + ": " + e.getMessage());
        }
        return null;
    }

    public HistoryPage getHistory(String nameOrUuid, int page, int pageSize) {
        try (Connection conn = getConnection()) {
            String resolvedUuid = null;
            String displayName = nameOrUuid;

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT uuid, target_name FROM mutes WHERE uuid = ? OR target_name = ? ORDER BY id DESC LIMIT 1")) {
                ps.setString(1, nameOrUuid);
                ps.setString(2, nameOrUuid);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        resolvedUuid = rs.getString("uuid");
                        displayName = rs.getString("target_name");
                    }
                }
            }

            if (resolvedUuid == null) {
                return new HistoryPage(nameOrUuid, 0, Collections.emptyList());
            }

            int total = 0;
            try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM mutes WHERE uuid = ?")) {
                ps.setString(1, resolvedUuid);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        total = rs.getInt(1);
                    }
                }
            }

            long offset = (long) (page - 1) * pageSize;
            if (offset < 0 || offset >= total) {
                return new HistoryPage(displayName, total, Collections.emptyList());
            }

            List<MuteRecord> entries = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, staff_name, reason, expiry, created_at, unmuted_by, unmute_reason "
                            + "FROM mutes WHERE uuid = ? ORDER BY id DESC LIMIT ? OFFSET ?")) {
                ps.setString(1, resolvedUuid);
                ps.setInt(2, pageSize);
                ps.setInt(3, (int) offset);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        entries.add(new MuteRecord(
                                rs.getInt("id"),
                                rs.getString("staff_name"),
                                rs.getString("reason"),
                                toInstant(rs.getTimestamp("expiry"), TimeUtil.PERMANENT_EXPIRY),
                                toInstant(rs.getTimestamp("created_at"), Instant.EPOCH),
                                rs.getString("unmuted_by"),
                                rs.getString("unmute_reason")
                        ));
                    }
                }
            }

            return new HistoryPage(displayName, total, entries);
        } catch (SQLException e) {
            logger.severe("Failed to load history for " + nameOrUuid + ": " + e.getMessage());
            return null;
        }
    }

    public long getLatestSyncEventId() {
        String sql = "SELECT COALESCE(MAX(id), 0) FROM sync_events";
        try (Connection conn = getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0L;
        } catch (SQLException e) {
            return -1L;
        }
    }

    public void publishSyncEvent(String serverId, String message) {
        String sql = "INSERT INTO sync_events (server_id, message, created_at) VALUES (?, ?, UTC_TIMESTAMP())";
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, serverId);
            ps.setString(2, message);
            ps.executeUpdate();
        } catch (SQLException e) {
            logger.warning("Failed to publish sync event: " + e.getMessage());
        }
    }

    /** Returns null on DB error so callers do not advance the cursor. */
    public List<SyncEvent> pollSyncEvents(long afterId) {
        String sql = "SELECT id, server_id, message FROM sync_events WHERE id > ? ORDER BY id ASC LIMIT 50";
        List<SyncEvent> events = new ArrayList<>();
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, afterId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    events.add(new SyncEvent(
                            rs.getLong("id"),
                            rs.getString("server_id"),
                            rs.getString("message")
                    ));
                }
            }
            dbDownLogged.set(false);
            return events;
        } catch (SQLException e) {
            if (dbDownLogged.compareAndSet(false, true)) {
                logger.severe("Failed to poll sync events (suppressing repeat errors until reconnect): " + e.getMessage());
            }
            return null;
        }
    }

    public void expireFinishedMutes() {
        String expireSql = "UPDATE mutes SET active = 0, ip_hash = NULL WHERE active = 1 AND expiry <= UTC_TIMESTAMP()";
        String cleanupEventsSql = "DELETE FROM sync_events WHERE created_at < ? "
                + "AND id < (SELECT max_id FROM (SELECT COALESCE(MAX(id), 0) AS max_id FROM sync_events) t)";
        try (Connection conn = getConnection();
             Statement s = conn.createStatement();
             PreparedStatement cleanup = conn.prepareStatement(cleanupEventsSql)) {
            s.executeUpdate(expireSql);
            cleanup.setTimestamp(1, Timestamp.from(Instant.now().minusSeconds(300)));
            cleanup.executeUpdate();
        } catch (SQLException e) {
            if (dbDownLogged.compareAndSet(false, true)) {
                logger.severe("Failed to run periodic DB cleanup: " + e.getMessage());
            }
        }
    }

    /** Returns 1 if deleted, 0 if not found, or -1 on DB error. */
    public int pruneEntry(int id, String nameOrUuid) {
        String sql = "DELETE FROM mutes WHERE id = ? AND (uuid = ? OR target_name = ?)";
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, id);
            ps.setString(2, nameOrUuid);
            ps.setString(3, nameOrUuid);
            return ps.executeUpdate() > 0 ? 1 : 0;
        } catch (SQLException e) {
            logger.severe("Failed to prune entry #" + id + ": " + e.getMessage());
            return -1;
        }
    }

    private String findLatestName(Connection conn, UUID uuid, String name) throws SQLException {
        String sql = uuid != null
                ? "SELECT target_name FROM mutes WHERE uuid = ? ORDER BY id DESC LIMIT 1"
                : "SELECT target_name FROM mutes WHERE target_name = ? ORDER BY id DESC LIMIT 1";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, uuid != null ? uuid.toString() : name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString("target_name") : null;
            }
        }
    }

    private static ActiveMute readActiveMute(ResultSet rs) throws SQLException {
        return new ActiveMute(
                UUID.fromString(rs.getString("uuid")),
                rs.getString("target_name"),
                rs.getString("staff_name"),
                rs.getString("reason"),
                toInstant(rs.getTimestamp("expiry"), TimeUtil.PERMANENT_EXPIRY),
                rs.getString("ip_hash")
        );
    }

    private static Instant toInstant(Timestamp ts, Instant fallback) {
        return ts != null ? ts.toInstant() : fallback;
    }

    private static boolean isLocalOrPrivateHost(String host) {
        if (host == null) {
            return false;
        }
        String h = host.toLowerCase();
        return h.equals("localhost") || h.equals("127.0.0.1") || h.equals("::1")
                || h.startsWith("10.") || h.startsWith("192.168.")
                || h.matches("^172\\.(1[6-9]|2\\d|3[0-1])\\..*");
    }
}
