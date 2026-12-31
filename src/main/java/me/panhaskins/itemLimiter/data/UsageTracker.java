package me.panhaskins.itemLimiter.data;

import me.panhaskins.itemLimiter.utils.database.DatabaseManager;
import me.panhaskins.itemLimiter.utils.database.QueryBuilder;
import org.bukkit.plugin.Plugin;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

public class UsageTracker {
    public static final UUID GLOBAL_UUID = new UUID(0L, 0L);
    private static final long WRITE_DELAY_MILLIS = 500;
    private static final long RETRY_DELAY_MILLIS = 10_000;

    private final DatabaseManager database;
    private final Plugin plugin;
    private final Logger logger;
    private final ConcurrentHashMap<String, AtomicInteger> cache = new ConcurrentHashMap<>();
    /** Unsaved count deltas, writing totals would overwrite other servers. */
    private final ConcurrentHashMap<String, Integer> pending = new ConcurrentHashMap<>();
    private final AtomicBoolean writeQueued = new AtomicBoolean();

    public UsageTracker(Plugin plugin, DatabaseManager database, Logger logger) {
        this.plugin = plugin;
        this.database = database;
        this.logger = logger;
    }

    private String cacheKey(UUID uuid, String target, String action) {
        return uuid + ":" + target.toUpperCase(Locale.ROOT) + ":" + action;
    }

    public void loadCache() {
        List<Map<String, Object>> rows = QueryBuilder.create(database)
                .selectFrom("usage_stats")
                .columns("uuid", "target", "action", "count")
                .fetch();
        for (Map<String, Object> row : rows) {
            String uuid = (String) row.get("uuid");
            String target = (String) row.get("target");
            String action = (String) row.get("action");
            int count = ((Number) row.get("count")).intValue();
            String key = uuid + ":" + target + ":" + action;
            cache.put(key, new AtomicInteger(count));
        }
    }

    public int getPlayerUsage(UUID playerId, String itemKey, String limitType) {
        AtomicInteger val = cache.get(cacheKey(playerId, itemKey, limitType));
        return val != null ? val.get() : 0;
    }

    public int getGlobalUsage(String itemKey, String limitType) {
        return getPlayerUsage(GLOBAL_UUID, itemKey, limitType);
    }

    /**
     * Atomically adds {@code amount} uses if they fit under the limit.
     * Returns false if they do not fit.
     */
    public boolean tryIncrement(UUID playerId, String itemKey, String limitType, int limit, int amount) {
        if (limit <= 0) return false;
        String key = cacheKey(playerId, itemKey, limitType);
        AtomicInteger counter = cache.computeIfAbsent(key, k -> new AtomicInteger(0));
        int before = counter.getAndUpdate(current -> current + amount <= limit ? current + amount : current);
        if (before + amount > limit) return false;
        queueWrite(key, amount);
        return true;
    }

    public void decrement(UUID playerId, String itemKey, String limitType, int amount) {
        String key = cacheKey(playerId, itemKey, limitType);
        AtomicInteger counter = cache.get(key);
        if (counter == null) return;
        counter.addAndGet(-amount);
        queueWrite(key, -amount);
    }

    private void queueWrite(String key, int change) {
        pending.merge(key, change, Integer::sum);
        scheduleSave(WRITE_DELAY_MILLIS);
    }

    private void scheduleSave(long delayMillis) {
        if (!writeQueued.compareAndSet(false, true)) return;
        plugin.getServer().getAsyncScheduler().runDelayed(plugin, task -> {
            writeQueued.set(false);
            savePending();
        }, delayMillis, TimeUnit.MILLISECONDS);
    }

    public synchronized void savePending() {
        Map<String, Integer> changes = new HashMap<>();
        for (String key : pending.keySet()) {
            Integer change = pending.remove(key);
            if (change != null && change != 0) changes.put(key, change);
        }
        if (changes.isEmpty()) return;

        String sql = "INSERT INTO usage_stats (uuid,category,target,action,count,last_used) VALUES (?,?,?,?,?,?) "
                + ("SQLITE".equals(database.getType())
                ? "ON CONFLICT(uuid,category,target,action) DO UPDATE SET count=count+?, last_used=?"
                : "ON DUPLICATE KEY UPDATE count=count+?, last_used=?");
        Timestamp now = Timestamp.from(Instant.now());

        try (Connection conn = database.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            conn.setAutoCommit(false);
            for (Map.Entry<String, Integer> entry : changes.entrySet()) {
                String[] parts = entry.getKey().split(":", 3);
                ps.setString(1, parts[0]);
                ps.setString(2, "item");
                ps.setString(3, parts[1]);
                ps.setString(4, parts[2]);
                ps.setInt(5, entry.getValue());
                ps.setTimestamp(6, now);
                ps.setInt(7, entry.getValue());
                ps.setTimestamp(8, now);
                ps.addBatch();
            }
            ps.executeBatch();
            conn.commit();
        } catch (SQLException | DatabaseManager.DatabaseConnectionException e) {
            changes.forEach((key, change) -> pending.merge(key, change, Integer::sum));
            logger.log(Level.SEVERE, "Unable to save usage", e);
            if (plugin.isEnabled()) scheduleSave(RETRY_DELAY_MILLIS);
        }
    }
}
