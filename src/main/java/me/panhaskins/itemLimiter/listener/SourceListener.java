package me.panhaskins.itemLimiter.listener;

import me.panhaskins.itemLimiter.ItemLimiter;
import me.panhaskins.itemLimiter.data.ConfigItems;
import me.panhaskins.itemLimiter.data.UsageTracker;
import me.panhaskins.itemLimiter.model.Sources;
import me.panhaskins.itemLimiter.utils.Messager;
import me.panhaskins.itemLimiter.model.PotionRestriction;
import org.bukkit.Bukkit;
import org.bukkit.ExplosionResult;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Furnace;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Piglin;
import org.bukkit.inventory.AnvilInventory;
import org.bukkit.inventory.BrewerInventory;
import org.bukkit.inventory.FurnaceInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockShearEntityEvent;
import org.bukkit.event.block.CrafterCraftEvent;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityDropItemEvent;
import org.bukkit.event.entity.PiglinBarterEvent;
import org.bukkit.event.inventory.*;
import org.bukkit.event.enchantment.PrepareItemEnchantEvent;
import org.bukkit.event.enchantment.EnchantItemEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerShearEntityEvent;
import org.bukkit.event.world.LootGenerateEvent;
import io.papermc.paper.entity.Shearable;
import io.papermc.paper.event.player.PlayerTradeEvent;
import org.bukkit.event.inventory.TradeSelectEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Merchant;
import org.bukkit.inventory.MerchantRecipe;
import org.bukkit.inventory.meta.PotionMeta;
import me.panhaskins.itemLimiter.utils.ItemUtils;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.enchantments.EnchantmentOffer;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.potion.PotionType;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import me.panhaskins.itemLimiter.model.ItemRule;

import java.util.Locale;

/**
 * Handles all item acquisition sources and removes blocked items.
 */
public class SourceListener implements Listener {

    private final ItemLimiter plugin;
    private final ConfigItems items;
    private final UsageTracker usage;
    private final String blockedMsg;
    private final String craftingBlockedMsg;
    private final String craftingLimitMsg;
    private final String craftingWorldMsg;
    private final String craftingWarningMsg;
    private final String anvilBlockedMsg;
    private final String brewingBlockedMsg;
    private final String brewingPartialMsg;
    private final String inventoryLimitMsg;
    private final Map<Integer, String> notifyMessages;
    private final String alwaysMessage;
    private final Map<UUID, List<ItemStack>> brokenContainers = new ConcurrentHashMap<>();
    private final Map<UUID, Long> blockedMessageTimes = new ConcurrentHashMap<>();

    public SourceListener(ItemLimiter plugin) {
        this.plugin = plugin;
        this.items = plugin.getItems();
        this.usage = plugin.getUsageTracker();
        FileConfiguration cfg = plugin.getConfigManager().getConfig("config.yml");
        FileConfiguration msgs = plugin.getConfigManager().getConfig("messages.yml");
        this.blockedMsg = msgs.getString("loot.blocked", "Loot blocked");
        this.craftingBlockedMsg = msgs.getString("crafting.blocked", "");
        this.craftingLimitMsg = msgs.getString("crafting.limit_reached", "");
        this.craftingWorldMsg = msgs.getString("crafting.world_restricted", "");
        this.craftingWarningMsg = msgs.getString("crafting.limit_warning", "");
        this.anvilBlockedMsg = msgs.getString("anvil.blocked", "");
        this.brewingBlockedMsg = msgs.getString("brewing.blocked", "");
        this.brewingPartialMsg = msgs.getString("brewing.partial", "");
        this.inventoryLimitMsg = msgs.getString("inventory.limit_reached", "Restricted item removed");
        ConfigurationSection notifySection = cfg.getConfigurationSection("notification.sources");
        Map<Integer, String> map = new HashMap<>(notifySection != null ? notifySection.getKeys(false).size() : 0);
        String always = null;
        if (notifySection != null) {
            for (String k : notifySection.getKeys(false)) {
                if (k.equalsIgnoreCase("always")) {
                    always = notifySection.getString(k);
                } else {
                    try {
                        int t = Integer.parseInt(k);
                        String m = notifySection.getString(k);
                        if (m != null) map.put(t, m);
                    } catch (NumberFormatException ignored) { }
                }
            }
        }
        this.notifyMessages = map;
        this.alwaysMessage = always;
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        brokenContainers.remove(event.getPlayer().getUniqueId());
        blockedMessageTimes.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(ignoreCancelled = true)
    public void onFish(PlayerFishEvent event) {
        if (event.getState() != PlayerFishEvent.State.CAUGHT_FISH) return;
        if (event.getCaught() instanceof Item item
                && processLoot(item.getItemStack(), Sources.FISHING, event.getPlayer(), event.getPlayer().getWorld())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBarter(PiglinBarterEvent event) {
        event.getOutcome().removeIf(stack -> processLoot(stack, Sources.BARTERING, null, event.getEntity().getWorld()));
    }

    @EventHandler(ignoreCancelled = true)
    public void onBrew(BrewEvent event) {
        BrewerInventory inventory = event.getContents();
        Block standBlock = event.getBlock();
        List<ItemStack> results = event.getResults();
        int brewed = 0;
        int blocked = 0;

        for (int i = 0; i < results.size(); i++) {
            ItemStack original = inventory.getItem(i);
            ItemStack result = results.get(i);
            if (original == null || result == null || result.getType().isAir()) continue;
            if (result.equals(original)) continue;
            brewed++;
            if (processItem(result, Sources.BREWING, null, standBlock.getWorld(), 1, standBlock)) {
                results.set(i, original.clone());
                blocked++;
            }
        }

        if (blocked == 0) return;
        String message = blocked < brewed ? brewingPartialMsg : brewingBlockedMsg;
        for (HumanEntity viewer : inventory.getViewers()) {
            if (viewer instanceof Player player) Messager.sendMessage(player, message);
        }
        if (blocked < brewed) return;

        event.setCancelled(true);
        ItemStack ingredient = inventory.getIngredient();
        if (ingredient == null) return;
        ingredient = ingredient.clone();
        inventory.setIngredient(null);
        standBlock.getWorld().dropItemNaturally(standBlock.getLocation().add(0.5, 1, 0.5), ingredient);
    }

    @EventHandler(ignoreCancelled = true)
    public void onLootGenerate(LootGenerateEvent event) {
        Player player = event.getEntity() instanceof Player p ? p : null;
        event.getLoot().removeIf(stack -> processLoot(stack, Sources.TREASURE, player, event.getWorld()));
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockDrops(BlockDropItemEvent event) {
        List<ItemStack> stored = brokenContainers.remove(event.getPlayer().getUniqueId());
        event.getItems().removeIf(item -> !isStored(stored, item.getItemStack())
                && processLoot(item.getItemStack(), Sources.BLOCK_DROPS, event.getPlayer(), event.getPlayer().getWorld()));
    }

    /** Snapshots contents because BlockDropItemEvent mixes them with block drops. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onContainerBreak(BlockBreakEvent event) {
        Player player = event.getPlayer();
        if (!(event.getBlock().getState(false) instanceof InventoryHolder container)) {
            brokenContainers.remove(player.getUniqueId());
            return;
        }
        if (container.getInventory() instanceof FurnaceInventory furnace) removeBlockedResult(furnace, player, player.getWorld());
        brokenContainers.put(player.getUniqueId(), copyContents(container.getInventory()));
    }

    /** Registered by ItemLimiter, only when FURNACE is restricted. */
    public void onFurnaceExplode(List<Block> blocks, ExplosionResult result) {
        // A wind charge lists blocks it does not destroy
        if (result != ExplosionResult.DESTROY && result != ExplosionResult.DESTROY_WITH_DECAY) return;
        for (Block block : blocks) {
            if (block.getState(false) instanceof Furnace furnace) removeBlockedResult(furnace.getInventory(), null, block.getWorld());
        }
    }

    private void removeBlockedResult(FurnaceInventory furnace, Player player, World world) {
        ItemStack result = furnace.getResult();
        if (result != null && processItem(result.clone(), Sources.FURNACE, player, world)) furnace.setResult(null);
    }

    private static List<ItemStack> copyContents(Inventory inventory) {
        return Arrays.stream(inventory.getContents()).filter(Objects::nonNull).map(ItemStack::clone).toList();
    }

    private static boolean isStored(List<ItemStack> contents, ItemStack stack) {
        return contents != null && contents.stream().anyMatch(stack::isSimilar);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlayerShear(PlayerShearEntityEvent event) {
        List<ItemStack> drops = new ArrayList<>(event.getDrops());
        if (drops.removeIf(stack -> processItem(stack, Sources.SHEARING, event.getPlayer()))) {
            event.setDrops(drops);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockShear(BlockShearEntityEvent event) {
        List<ItemStack> drops = new ArrayList<>(event.getDrops());
        if (drops.removeIf(stack -> processItem(stack, Sources.SHEARING, null, event.getBlock().getWorld()))) {
            event.setDrops(drops);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onMobDeath(EntityDeathEvent event) {
        if (!(event.getEntity() instanceof Mob mob)) return;
        List<ItemStack> stored = mob instanceof InventoryHolder holder ? copyContents(holder.getInventory()) : null;
        event.getDrops().removeIf(stack -> !isStored(stored, stack)
                && processLoot(stack, Sources.MOB_DROPS, mob.getKiller(), mob.getWorld()));
    }

    @EventHandler(ignoreCancelled = true)
    public void onMobDrops(EntityDropItemEvent event) {
        if (!(event.getEntity() instanceof Mob mob)) return;
        // Bartering and shearing are handled by their own listeners
        if (mob instanceof Piglin || mob instanceof Shearable) return;
        if (processLoot(event.getItemDrop().getItemStack(), Sources.MOB_DROPS, mob.getKiller(), mob.getWorld())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onFurnaceResult(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!(event.getInventory() instanceof FurnaceInventory furnace)) return;
        ItemStack result = furnace.getResult();
        if (result == null || result.getType().isAir() || takesNothing(event)) return;
        if (event.isShiftClick() && freeSpace(player.getInventory(), result) == 0) return;
        boolean takesResult = event.getAction() == InventoryAction.COLLECT_TO_CURSOR
                ? result.isSimilar(event.getCursor())
                : event.getSlotType() == InventoryType.SlotType.RESULT;
        if (takesResult && processItem(result.clone(), Sources.FURNACE, player)) {
            event.setCancelled(true);
        }
    }

    /** Registered by ItemLimiter, only when FURNACE is restricted. */
    public void onFurnaceHopper(InventoryMoveItemEvent event) {
        if (!(event.getSource() instanceof FurnaceInventory)) return;
        // Ignore fuel buckets, they aren't smelted output
        Material type = event.getItem().getType();
        if (type == Material.BUCKET || type == Material.WATER_BUCKET) return;
        if (freeSpace(event.getDestination(), event.getItem()) == 0) return;
        Location location = event.getSource().getLocation();
        World world = location != null ? location.getWorld() : null;
        if (processItem(event.getItem(), Sources.FURNACE, null, world)) event.setCancelled(true);
    }

    @EventHandler
    public void onPrepareSmith(PrepareSmithingEvent event) {
        ItemStack result = event.getResult();
        Player player = event.getView().getPlayer() instanceof Player p ? p : null;
        if (processItem(result, Sources.SMITHING, player, false)) {
            event.setResult(null);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSmith(SmithItemEvent event) {
        if (takesNothing(event)) return;
        ItemStack result = event.getInventory().getResult();
        Player player = event.getWhoClicked() instanceof Player p ? p : null;
        if (processItem(result, Sources.SMITHING, player)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onVillagerTrade(PlayerTradeEvent event) {
        ItemStack result = event.getTrade().getResult().clone();
        Player player = event.getPlayer();

        if (ItemUtils.hasOverLimitEnchant(result, items, player)) {
            event.setCancelled(true);
            return;
        }
        if (exceedsInventoryLimit(player, result)) {
            event.setCancelled(true);
            Messager.sendMessage(player, inventoryLimitMsg);
            return;
        }
        if (addsBlockedEnchant(null, result, Sources.TRADING, player, false) || processItem(result, Sources.TRADING, player)) {
            event.setCancelled(true);
            return;
        }
        addsBlockedEnchant(null, result, Sources.TRADING, player, true);
    }

    private boolean exceedsInventoryLimit(Player player, ItemStack incoming) {
        return items.getInventoryRules(incoming, player).stream().anyMatch(rule -> {
            int limit = rule.limit().inInventory();
            return ItemUtils.countItems(player, rule, items, limit) + incoming.getAmount() > limit;
        });
    }

    @EventHandler(ignoreCancelled = true)
    public void onTradeSelect(TradeSelectEvent event) {
        Merchant merchant = event.getMerchant();
        int index = event.getIndex();
        if (index < 0 || index >= merchant.getRecipeCount()) return;
        MerchantRecipe recipe = merchant.getRecipe(index);
        ItemStack result = recipe.getResult().clone();
        Player player = event.getView().getPlayer() instanceof Player p ? p : null;

        if (ItemUtils.hasOverLimitEnchant(result, items, player)) {
            event.setCancelled(true);
            return;
        }
        if (processItem(result, Sources.TRADING, player, false) || addsBlockedEnchant(null, result, Sources.TRADING, player, false)) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onPrepareAnvil(PrepareAnvilEvent event) {
        ItemStack result = event.getResult();
        Player player = event.getView().getPlayer() instanceof Player p ? p : null;
        if (processItem(result, Sources.ANVIL, player, false) || addsBlockedEnchant(event.getInventory().getFirstItem(), result, Sources.ANVIL, player, false)) {
            event.setResult(null);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAnvilResult(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!(event.getInventory() instanceof AnvilInventory anvil)) return;
        if (event.getSlotType() != InventoryType.SlotType.RESULT || takesNothing(event)) return;
        ItemStack result = event.getCurrentItem();
        if (result == null || result.getType().isAir()) return;
        ItemStack first = anvil.getFirstItem();
        if (addsBlockedEnchant(first, result, Sources.ANVIL, player, false) || processItem(result, Sources.ANVIL, player)) {
            event.setCancelled(true);
            return;
        }
        addsBlockedEnchant(first, result, Sources.ANVIL, player, true);
    }

    private boolean addsBlockedEnchant(ItemStack first, ItemStack result, Sources source, Player player, boolean recordUsage) {
        if (result == null) return false;
        World world = player != null ? player.getWorld() : null;
        boolean blocked = false;
        Map<Enchantment, Integer> own = first != null ? ItemUtils.getEnchants(first) : Map.of();
        for (Map.Entry<Enchantment, Integer> entry : ItemUtils.getEnchants(result).entrySet()) {
            if (own.getOrDefault(entry.getKey(), 0) >= entry.getValue()) continue;
            blocked |= isEnchantBlocked(entry.getKey(), result, source, player, world, recordUsage ? 1 : 0);
        }
        if (blocked) sendBlocked(player, source, null);
        return blocked;
    }

    private boolean isEnchantBlocked(Enchantment enchant, ItemStack stack, Sources source, Player player, World world, int uses) {
        ItemRule rule = items.getItem(enchantKey(enchant)).orElse(null);
        return rule != null && isBlocked(stack, rule, source, player, world, uses, null);
    }

    @EventHandler
    public void onPrepareEnchant(PrepareItemEnchantEvent event) {
        Player enchanter = event.getEnchanter();
        if (processItem(event.getItem(), Sources.ENCHANTING, enchanter, false)) {
            event.setCancelled(true);
            return;
        }
        ItemStack target = event.getItem();
        for (EnchantmentOffer offer : event.getOffers()) {
            if (offer == null) continue;
            if (isBannedFromTable(enchanter, offer.getEnchantment(), target)) {
                offer.setCost(999);
            } else {
                offer.setEnchantmentLevel(capLevel(enchanter, offer.getEnchantment(), offer.getEnchantmentLevel(), target));
            }
        }
    }

    private static String enchantKey(Enchantment enchant) {
        return enchant.getKey().getKey().toUpperCase(Locale.ROOT) + "_ENCHANT";
    }

    private boolean isBannedFromTable(Player player, Enchantment enchant, ItemStack target) {
        String key = enchantKey(enchant);
        if (hasEnchantBypass(player, key, target)) return false;
        boolean banned = items.getEnchantRestriction(key).map(restriction -> restriction.maxLevel() == 0).orElse(false);
        return banned || isEnchantLimitReached(player, key);
    }

    private int capLevel(Player player, Enchantment enchant, int level, ItemStack target) {
        String key = enchantKey(enchant);
        if (hasEnchantBypass(player, key, target)) return level;
        return items.getEnchantRestriction(key).map(restriction -> Math.min(level, restriction.maxLevel())).orElse(level);
    }

    /** Returns true when the {@code _ENCHANT} rule has a bypass that matches the world, player or stack. */
    private boolean hasEnchantBypass(Player player, String enchantKey, ItemStack stack) {
        return items.getItem(enchantKey)
                .map(rule -> rule.isBypassed(player.getWorld(), player, stack))
                .orElse(false);
    }

    private boolean isEnchantLimitReached(Player player, String enchantKey) {
        ItemRule rule = items.getItem(enchantKey).orElse(null);
        return rule != null
                && rule.isSourceBlocked(Sources.ENCHANTING)
                && !rule.isBypassed(player.getWorld(), player, null)
                && isAllowanceUsedUp(rule, player);
    }

    private boolean isAllowanceUsedUp(ItemRule rule, Player player) {
        int playerLimit = rule.limit().perPlayer();
        int globalLimit = rule.limit().global();
        if (playerLimit == 0 || globalLimit == 0) return true;
        // Prevent crafters and hoppers from bypassing per_player limits
        if (player == null && playerLimit > 0 && globalLimit < 0) return true;
        if (globalLimit > 0 && usage.getGlobalUsage(rule.key(), "sources") >= globalLimit) return true;
        return player != null && playerLimit > 0
                && usage.getPlayerUsage(player.getUniqueId(), rule.key(), "sources") >= playerLimit;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEnchant(EnchantItemEvent event) {
        Player player = event.getEnchanter();
        if (processItem(event.getItem(), Sources.ENCHANTING, player, false)) {
            event.setCancelled(true);
            return;
        }

        ItemStack target = event.getItem();
        if (isBannedFromTable(player, event.getEnchantmentHint(), target)) {
            event.setCancelled(true);
            return;
        }

        Map<Enchantment, Integer> toAdd = event.getEnchantsToAdd();
        toAdd.keySet().removeIf(enchant -> isBannedFromTable(player, enchant, target));
        toAdd.replaceAll((enchant, level) -> capLevel(player, enchant, level, target));
        if (toAdd.isEmpty()) {
            event.setCancelled(true);
            return;
        }

        for (Enchantment enchant : toAdd.keySet()) {
            isEnchantBlocked(enchant, target, Sources.ENCHANTING, player, player.getWorld(), 1);
        }

        processItem(event.getItem(), Sources.ENCHANTING, player);
    }

    @EventHandler
    public void onPrepareCraft(PrepareItemCraftEvent event) {
        ItemStack result = event.getInventory().getResult();
        if (result == null || result.getType().isAir()) return;
        Player player = event.getView().getPlayer() instanceof Player p ? p : null;
        if (processItem(result.clone(), Sources.CRAFTING, player, false)) {
            event.getInventory().setResult(null);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCraft(CraftItemEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (takesNothing(event)) return;
        ItemStack result = event.getInventory().getResult();
        if (result == null || result.getType().isAir()) return;
        int crafts = countCrafts(event, result);
        if (crafts == 0 || !processItem(result.clone(), Sources.CRAFTING, player, player.getWorld(), crafts, null)) return;
        event.setCancelled(true);
        if (crafts > 1) sendRemainingCrafts(player, items.getItem(result).orElse(null));
    }

    private static boolean takesNothing(InventoryClickEvent event) {
        boolean drop = event.getClick() == ClickType.DROP || event.getClick() == ClickType.CONTROL_DROP;
        return event.getAction() == InventoryAction.NOTHING || (drop && !event.getCursor().isEmpty());
    }

    private static int countCrafts(CraftItemEvent event, ItemStack result) {
        if (!event.isShiftClick() && event.getClick() != ClickType.CONTROL_DROP) return 1;
        ItemStack[] grid = new ItemStack[9];
        ItemStack[] matrix = event.getInventory().getMatrix();
        for (int i = 0; i < matrix.length; i++) {
            if (matrix[i] != null && !matrix[i].isEmpty()) grid[matrix.length == 4 ? i + i / 2 : i] = matrix[i].clone();
        }

        int crafts = 0;
        ItemStack next = result;
        // A rocket recipe goes on with the rest when one of its gunpowder stacks runs out
        while (next.getType() == result.getType()) {
            int batch = Arrays.stream(grid).filter(Objects::nonNull).mapToInt(ItemStack::getAmount).min().orElse(0);
            if (batch == 0) break;
            if (event.isShiftClick()) {
                // Round up because a partial last craft still runs and drops excess
                int fits = Math.ceilDiv(freeSpace(event.getWhoClicked().getInventory(), next), next.getAmount());
                if (fits <= batch) return crafts + fits;
            }
            crafts += batch;
            for (int i = 0; i < grid.length; i++) {
                if (grid[i] != null) grid[i] = grid[i].getAmount() > batch ? grid[i].asQuantity(grid[i].getAmount() - batch) : null;
            }
            next = Bukkit.craftItem(grid, event.getWhoClicked().getWorld());
        }
        return crafts;
    }

    private static int freeSpace(Inventory inventory, ItemStack item) {
        int space = 0;
        for (ItemStack slot : inventory.getStorageContents()) {
            if (slot == null || slot.isEmpty()) space += item.getMaxStackSize();
            else if (slot.isSimilar(item)) space += item.getMaxStackSize() - slot.getAmount();
        }
        return space;
    }

    @EventHandler(ignoreCancelled = true)
    public void onCrafterCraft(CrafterCraftEvent event) {
        ItemStack result = event.getResult();
        if (result.getType().isAir()) return;
        if (processItem(result.clone(), Sources.CRAFTING, null, event.getBlock().getWorld(), 1, event.getBlock())) event.setCancelled(true);
    }

    private boolean processItem(ItemStack stack, Sources source, Player player) {
        return processItem(stack, source, player, true);
    }

    private boolean processItem(ItemStack stack, Sources source, Player player, boolean recordUsage) {
        return processItem(stack, source, player, player != null ? player.getWorld() : null, recordUsage ? 1 : 0, null);
    }

    private boolean processItem(ItemStack stack, Sources source, Player player, World world) {
        return processItem(stack, source, player, world, 1, null);
    }

    /** Returns true if the whole item is blocked, otherwise only blocked enchants are taken off. */
    private boolean processLoot(ItemStack stack, Sources source, Player player, World world) {
        boolean book = stack.getType() == Material.ENCHANTED_BOOK && !ItemUtils.getEnchants(stack).isEmpty();
        if (processItem(stack, source, player, world)) return true;
        for (Enchantment enchant : ItemUtils.getEnchants(stack).keySet()) {
            if (isEnchantBlocked(enchant, stack, source, player, world, 1)) ItemUtils.removeEnchant(stack, enchant);
        }
        if (!book || !ItemUtils.getEnchants(stack).isEmpty()) return false;
        sendBlocked(player, source, null);
        return true;
    }

    /**
     * Validates and optionally records acquisition of an item from a given source.
     * <p>
     * blacklist_sources define the baseline ban. When an item source is blacklisted,
     * the per-player and global values in {@code limit.sources} act as allowances
     * that can override the blacklist up to the specified amounts.
     * A value of {@code 0} means no acquisitions are allowed, a negative value
     * indicates unlimited allowance. If the item is not blacklisted the source
     * limits are ignored.
     *
     * @param uses acquisitions to record, or {@code 0} to only check
     */
    private boolean processItem(ItemStack stack, Sources source, Player player, World world, int uses, Block crafterBlock) {
        if (stack == null) {
            return false;
        }

        // Enchant rules are checked one by one in isEnchantBlocked
        ItemRule rule = items.getItem(stack).filter(found -> found.enchantment() == null).orElse(null);
        boolean blocked = isBlocked(stack, rule, source, player, world, uses, crafterBlock);
        if (blocked) sendBlocked(player, source, rule);
        return blocked;
    }

    private void sendBlocked(Player player, Sources source, ItemRule rule) {
        if (player != null) InventoryListener.sendThrottled(player, blockedMessageTimes, blockedMessage(source, rule));
    }

    private String blockedMessage(Sources source, ItemRule rule) {
        if (source == Sources.ANVIL) return anvilBlockedMsg;
        if (source != Sources.CRAFTING) return blockedMsg;
        if (rule == null) return craftingBlockedMsg;
        if (rule.limit().perPlayer() > 0 || rule.limit().global() > 0) return craftingLimitMsg;
        return rule.worlds().list().isEmpty() ? craftingBlockedMsg : craftingWorldMsg;
    }

    private boolean isBlocked(ItemStack stack, ItemRule rule, Sources source, Player player, World world, int uses, Block crafterBlock) {
        if (rule != null && world != null && !rule.worlds().appliesIn(world.getName())) {
            rule = null;
        }

        // Enchant caps come from _ENCHANT rules and have their own per-enchant exception logic.
        // Run them before the parent rule's bypass so a "DIAMOND_SWORD" bypass doesn't also waive
        // an unrelated SHARPNESS_ENCHANT cap.
        ItemUtils.capEnchantments(stack, items, player, world);

        if (rule != null && rule.exception().appliesTo(player, stack)) {
            return false;
        }

        boolean blockedByConfig = rule != null && rule.isSourceBlocked(source);
        if (stack.getType().name().contains("POTION") && stack.getItemMeta() instanceof PotionMeta meta) {
            if (isPotionOverLimit(meta, stack, player, world)) return true;

            for (PotionEffect e : meta.getCustomEffects()) {
                capPotionEffect(meta, e, stack, player, world);
            }
            stack.setItemMeta(meta);
        }

        if (!blockedByConfig) return false;
        if (isAllowanceUsedUp(rule, player)) return true;
        if (uses == 0) return false;

        int globalLimit = rule.limit().global();
        int playerLimit = rule.limit().perPlayer();
        if (globalLimit > 0 && (playerLimit < 0 || playerLimit > globalLimit)) {
            playerLimit = globalLimit;
        }

        if (player != null && playerLimit > 0
                && !usage.tryIncrement(player.getUniqueId(), rule.key(), "sources", playerLimit, uses)) {
            return true;
        }

        if (globalLimit > 0 && !usage.tryIncrement(UsageTracker.GLOBAL_UUID, rule.key(), "sources", globalLimit, uses)) {
            // Rollback player increment, global limit reached
            if (player != null) {
                usage.decrement(player.getUniqueId(), rule.key(), "sources", uses);
            }
            return true;
        }

        if (player != null) sendRemainingCrafts(player, rule);

        int remaining = -1;
        if (globalLimit > 0) {
            remaining = globalLimit - usage.getGlobalUsage(rule.key(), "sources");
        } else if (player != null && playerLimit > 0) {
            remaining = playerLimit - usage.getPlayerUsage(player.getUniqueId(), rule.key(), "sources");
        }
        if (player != null) {
            announce(rule, source, player, player.getLocation(), remaining);
        } else if (crafterBlock != null) {
            announce(rule, source, null, crafterBlock.getLocation(), remaining);
        }

        return false;
    }

    private void announce(ItemRule rule, Sources source, Player player, Location loc, int remaining) {
        String numbered = notifyMessages.get(remaining);
        if (numbered != null) broadcast(numbered, rule, source, player, loc, remaining);
        if (alwaysMessage != null) broadcast(alwaysMessage, rule, source, player, loc, remaining);
    }

    private void broadcast(String message, ItemRule rule, Sources source, Player player, Location loc, int remaining) {
        FileConfiguration config = plugin.getConfigManager().getConfig("config.yml");
        String name = player != null ? player.getName() : config.getString("placeholders.unknown_player", "Someone");
        String text = message.replace("%player%", name)
                .replace("%item%", rule.key())
                .replace("%source_name%", config.getString("sources." + source.name().toLowerCase(Locale.ROOT), source.name()))
                .replace("%left_sources%", remaining >= 0 ? String.valueOf(remaining) : "∞")
                .replace("%x%", String.valueOf(loc.getBlockX()))
                .replace("%y%", String.valueOf(loc.getBlockY()))
                .replace("%z%", String.valueOf(loc.getBlockZ()));
        plugin.getServer().broadcast(player != null ? Messager.translate(text, player) : Messager.translate(text));
    }

    private void sendRemainingCrafts(Player player, ItemRule rule) {
        if (rule == null || craftingWarningMsg.isEmpty()) return;
        int remaining = Integer.MAX_VALUE;
        if (rule.limit().perPlayer() > 0) {
            remaining = rule.limit().perPlayer() - usage.getPlayerUsage(player.getUniqueId(), rule.key(), "sources");
        }
        if (rule.limit().global() > 0) {
            remaining = Math.min(remaining, rule.limit().global() - usage.getGlobalUsage(rule.key(), "sources"));
        }
        if (remaining <= 0 || remaining == Integer.MAX_VALUE) return;
        Messager.sendMessage(player, craftingWarningMsg
                .replace("%remaining%", String.valueOf(remaining))
                .replace("%item%", rule.key()));
    }

    private void capPotionEffect(PotionMeta meta, PotionEffect effect, ItemStack stack, Player player, World world) {
        PotionEffectType type = effect.getType();
        int level = effect.getAmplifier() + 1;
        int duration = effect.getDuration();
        activePotionRestriction(type, stack, player, world).ifPresent(restriction -> {
            if (restriction.maxLevel() <= 0) {
                meta.removeCustomEffect(type);
                return;
            }

            int cappedLevel = level;
            int cappedDuration = duration;

            if (level > restriction.maxLevel()) {
                cappedLevel = restriction.maxLevel();
            }
            int maxDurationTicks = restriction.maxDuration() * 20;
            if (maxDurationTicks > 0 && duration > maxDurationTicks) {
                cappedDuration = maxDurationTicks;
            }

            if (cappedLevel != level || cappedDuration != duration) {
                meta.removeCustomEffect(type);
                meta.addCustomEffect(new PotionEffect(type, cappedDuration, cappedLevel - 1), true);
            }
        });
    }

    private boolean isPotionOverLimit(PotionMeta meta, ItemStack stack, Player player, World world) {
        PotionType base = meta.getBasePotionType();
        List<PotionEffect> baseEffects = base != null ? base.getPotionEffects() : List.of();
        List<PotionEffect> effects = new ArrayList<>(meta.getCustomEffects());
        PotionRestriction compound = items.getCompoundPotionRestriction(stack)
                .filter(restriction -> isActive(restriction, stack, player, world))
                .orElse(null);
        if (compound != null) {
            // Check potion tier (1 or 2), Turtle Master uses level III/IV
            int level = base.name().startsWith("STRONG_") ? 2 : 1;
            if (level > compound.maxLevel()) return true;
        } else {
            effects.addAll(baseEffects);
        }
        for (PotionEffect effect : baseEffects) {
            PotionRestriction restriction = compound != null ? compound
                    : activePotionRestriction(effect.getType(), stack, player, world).orElse(null);
            if (restriction != null && restriction.maxDuration() > 0
                    && effect.getDuration() > restriction.maxDuration() * 20) return true;
        }
        for (PotionEffect effect : effects) {
            PotionRestriction restriction = activePotionRestriction(effect.getType(), stack, player, world).orElse(null);
            if (restriction == null) continue;
            if (restriction.maxLevel() <= 0 || effect.getAmplifier() + 1 > restriction.maxLevel()) return true;
        }
        return false;
    }

    private Optional<PotionRestriction> activePotionRestriction(PotionEffectType type, ItemStack stack, Player player, World world) {
        return items.getPotionRestriction(type).filter(restriction -> isActive(restriction, stack, player, world));
    }

    private boolean isActive(PotionRestriction restriction, ItemStack stack, Player player, World world) {
        return items.getItem(restriction.name())
                .map(rule -> !rule.isBypassed(world, player, stack))
                .orElse(true);
    }
}
