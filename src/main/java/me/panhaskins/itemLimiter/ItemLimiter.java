package me.panhaskins.itemLimiter;

import me.panhaskins.itemLimiter.cooldown.CooldownPacketListener;
import me.panhaskins.itemLimiter.listener.PotionEffectListener;
import me.panhaskins.itemLimiter.listener.SourceListener;
import me.panhaskins.itemLimiter.listener.TriggerListener;
import me.panhaskins.itemLimiter.listener.InventoryListener;
import me.panhaskins.itemLimiter.data.ConfigItems;
import me.panhaskins.itemLimiter.data.UsageTracker;
import me.panhaskins.itemLimiter.model.Sources;
import me.panhaskins.itemLimiter.utils.ConfigManager;
import me.panhaskins.itemLimiter.utils.database.DatabaseManager;
import me.panhaskins.itemLimiter.utils.database.QueryBuilder;
import me.panhaskins.itemLimiter.utils.item.ItemMaterialRegistry;
import me.panhaskins.itemLimiter.utils.item.materials.HeadDatabaseMaterial;
import me.panhaskins.itemLimiter.utils.item.materials.ItemsAdderMaterial;
import me.panhaskins.itemLimiter.utils.item.materials.MMOItemsMaterial;
import me.panhaskins.itemLimiter.utils.item.materials.NativeHeadMaterial;
import me.panhaskins.itemLimiter.utils.item.materials.NexoMaterial;
import me.panhaskins.itemLimiter.utils.item.materials.OraxenMaterial;
import me.panhaskins.itemLimiter.utils.item.materials.VanillaMaterial;

import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.logging.Level;

public final class ItemLimiter extends JavaPlugin {

    private ConfigManager configManager;
    private DatabaseManager databaseManager;
    private ConfigItems items;
    private UsageTracker usageTracker;
    private ItemMaterialRegistry materialRegistry;
    private CooldownPacketListener cooldownPackets;

    @Override
    public void onEnable() {
        configManager = new ConfigManager(this, "items.yml", "config.yml", "messages.yml", "examples.yml");
        databaseManager = new DatabaseManager(this, configManager.getConfig("config.yml").getConfigurationSection("database"));

        usageTracker = new UsageTracker(this, databaseManager, getLogger());
        try {
            QueryBuilder.create(databaseManager).createTable(
                    "usage_stats",
                    "uuid VARCHAR(36) NOT NULL",
                    "category VARCHAR(32) NOT NULL",
                    "target VARCHAR(64) NOT NULL",
                    "action VARCHAR(32) NOT NULL",
                    "count INT DEFAULT 0",
                    "last_used TIMESTAMP",
                    "PRIMARY KEY (uuid, category, target, action)"
            );
            usageTracker.loadCache();
        } catch (QueryBuilder.QueryExecutionException | DatabaseManager.DatabaseConnectionException e) {
            getLogger().log(Level.SEVERE, "Failed to open the database", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        materialRegistry = buildMaterialRegistry();
        items = new ConfigItems(this);

        PluginManager pluginManager = getServer().getPluginManager();
        boolean cooldowns = items.hasCooldowns();
        if (cooldowns && pluginManager.isPluginEnabled("packetevents")) {
            cooldownPackets = new CooldownPacketListener(this);
            cooldownPackets.rebuildCache(items.buildMaterialIndex());
        }

        pluginManager.registerEvents(new InventoryListener(this), this);
        if (cooldowns) {
            // Register before SourceListener so cooldown blocks don't count
            pluginManager.registerEvents(new TriggerListener(this), this);
        }
        SourceListener sources = new SourceListener(this);
        pluginManager.registerEvents(sources, this);
        if (!items.isRestricted(Sources.BLOCK_DROPS)) {
            BlockDropItemEvent.getHandlerList().unregister(sources);
            if (!items.isRestricted(Sources.FURNACE)) BlockBreakEvent.getHandlerList().unregister(sources);
        }
        if (items.isRestricted(Sources.FURNACE)) {
            pluginManager.registerEvent(InventoryMoveItemEvent.class, sources, EventPriority.HIGHEST,
                    (listener, event) -> sources.onFurnaceHopper((InventoryMoveItemEvent) event), this, true);
            pluginManager.registerEvent(EntityExplodeEvent.class, sources, EventPriority.MONITOR, (listener, event) -> {
                EntityExplodeEvent explosion = (EntityExplodeEvent) event;
                sources.onFurnaceExplode(explosion.blockList(), explosion.getExplosionResult());
            }, this, true);
            pluginManager.registerEvent(BlockExplodeEvent.class, sources, EventPriority.MONITOR, (listener, event) -> {
                BlockExplodeEvent explosion = (BlockExplodeEvent) event;
                sources.onFurnaceExplode(explosion.blockList(), explosion.getExplosionResult());
            }, this, true);
        }
        if (items.hasPotionLimits()) pluginManager.registerEvents(new PotionEffectListener(this), this);
    }

    @Override
    public void onDisable() {
        if (cooldownPackets != null) {
            cooldownPackets.close();
            cooldownPackets = null;
        }
        getServer().getAsyncScheduler().cancelTasks(this);
        if (usageTracker != null) usageTracker.savePending();
        if (databaseManager != null) databaseManager.close();
    }

    public ConfigManager getConfigManager() {
        return configManager;
    }

    public ConfigItems getItems() {
        return items;
    }

    public UsageTracker getUsageTracker() {
        return usageTracker;
    }

    public ItemMaterialRegistry getMaterialRegistry() {
        return materialRegistry;
    }

    public CooldownPacketListener getCooldownPackets() {
        return cooldownPackets;
    }

    private ItemMaterialRegistry buildMaterialRegistry() {
        ItemMaterialRegistry registry = new ItemMaterialRegistry();
        // Longest prefix wins via Registry sort
        registry.register(new NativeHeadMaterial.Factory());
        registry.register(new HeadDatabaseMaterial.Factory(this));
        registry.register(new ItemsAdderMaterial.Factory(this));
        registry.register(new OraxenMaterial.Factory(this));
        registry.register(new NexoMaterial.Factory(this));
        registry.register(new MMOItemsMaterial.Factory(this));
        // Fallback (must be last, prefix == "")
        registry.register(new VanillaMaterial.Factory(getLogger()));
        return registry;
    }
}
