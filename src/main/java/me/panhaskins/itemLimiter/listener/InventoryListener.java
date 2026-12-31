package me.panhaskins.itemLimiter.listener;

import me.panhaskins.itemLimiter.ItemLimiter;
import me.panhaskins.itemLimiter.data.ConfigItems;
import me.panhaskins.itemLimiter.model.ItemRule;
import me.panhaskins.itemLimiter.utils.Messager;
import me.panhaskins.itemLimiter.utils.SchedulerUtil;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.AbstractHorseInventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.PlayerInventory;
import me.panhaskins.itemLimiter.utils.ItemUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Handles inventory based restrictions such as pickup limits and join checks.
 */
public class InventoryListener implements Listener {

    private final ItemLimiter plugin;
    private final ConfigItems items;
    private final String inventoryLimitMsg;
    private final String inventoryWarningMsg;
    private final Map<UUID, Long> limitMessageTimes = new ConcurrentHashMap<>();
    private final Map<UUID, Long> warningMessageTimes = new ConcurrentHashMap<>();

    public InventoryListener(ItemLimiter plugin) {
        this.plugin = plugin;
        this.items = plugin.getItems();
        var msgs = plugin.getConfigManager().getConfig("messages.yml");
        this.inventoryLimitMsg = msgs.getString("inventory.limit_reached", "Restricted item removed");
        this.inventoryWarningMsg = msgs.getString("inventory.limit_warning", "");
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        SchedulerUtil.runForEntity(plugin, player, () -> checkInventory(player, null));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        limitMessageTimes.remove(event.getPlayer().getUniqueId());
        warningMessageTimes.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        ItemStack itemStack = event.getItem().getItemStack();
        int before = itemStack.getAmount();
        if (!handleIncomingItem(player, itemStack, before, true)) return;
        event.setCancelled(true);
        if (itemStack.getAmount() == before) return;

        // Cancelling reverts the old stack's count, replace it with the rest
        ItemStack rest = itemStack.clone();
        rest.setAmount(itemStack.getAmount() + event.getRemaining());
        event.getItem().setItemStack(rest);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        Inventory clicked = event.getClickedInventory();
        if (clicked == null) return;
        Inventory playerInv = player.getInventory();
        InventoryAction action = event.getAction();

        if (action == InventoryAction.MOVE_TO_OTHER_INVENTORY) {
            if (clicked == playerInv) return;
            ItemStack clickedStack = event.getCurrentItem();
            if (clickedStack == null || clickedStack.getType().isAir()) return;
            boolean allowPartial = event.getSlotType() != InventoryType.SlotType.RESULT;
            if (handleIncomingItem(player, clickedStack, clickedStack.getAmount(), allowPartial)) {
                if (allowPartial) event.setCurrentItem(clickedStack);
                event.setCancelled(true);
            }
            return;
        }

        if (clicked == playerInv && event.getView().getTopInventory() != playerInv) {
            if (action == InventoryAction.PLACE_ALL || action == InventoryAction.PLACE_ONE
                    || action == InventoryAction.PLACE_SOME || action == InventoryAction.SWAP_WITH_CURSOR) {
                ItemStack cursorStack = event.getCursor();
                if (cursorStack.getType().isAir()) return;
                int amount = action == InventoryAction.PLACE_ONE ? 1 : cursorStack.getAmount();
                if (handleIncomingItem(player, cursorStack, amount, true)) event.setCancelled(true);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (event.getView().getTopInventory() == player.getInventory()) return;
        int playerStart = event.getView().getTopInventory().getSize();
        int incoming = 0;
        for (Map.Entry<Integer, ItemStack> entry : event.getNewItems().entrySet()) {
            if (entry.getKey() < playerStart) continue;
            ItemStack current = event.getView().getItem(entry.getKey());
            incoming += entry.getValue().getAmount() - (current == null ? 0 : current.getAmount());
        }
        if (incoming <= 0) return;
        // oldCursor is a copy, partial moves would duplicate items
        if (handleIncomingItem(player, event.getOldCursor(), incoming, false)) event.setCancelled(true);
    }

    @EventHandler
    public void onInventoryClose(InventoryCloseEvent event) {
        if (event.getPlayer() instanceof Player player) {
            Inventory top = event.getView().getTopInventory();
            // Other close reasons may mean the container is gone or out of reach
            Inventory container = event.getReason() == InventoryCloseEvent.Reason.PLAYER && isStorage(top) ? top : null;
            SchedulerUtil.runForEntity(plugin, player, () -> checkInventory(player, container));
        }
    }

    private static boolean isStorage(Inventory inventory) {
        return switch (inventory.getType()) {
            case CHEST, BARREL, SHULKER_BOX, ENDER_CHEST, HOPPER, DISPENSER, DROPPER ->
                    inventory.getLocation() != null && !(inventory instanceof AbstractHorseInventory);
            default -> false;
        };
    }

    /**
     * Ensures a player's inventory does not exceed configured item limits.
     * In_inventory values of {@code 0} completely ban the item, negative values
     * allow unlimited amounts.
     */
    private void checkInventory(Player player, Inventory returnInv) {
        PlayerInventory inventory = player.getInventory();
        ItemStack[] contents = inventory.getContents();
        Map<String, Integer> kept = new HashMap<>(contents.length);
        List<ItemStack> extras = new ArrayList<>(contents.length);

        for (int i = 0; i < contents.length; i++) {
            ItemStack stack = contents[i];
            if (stack == null || stack.getType().isAir()) continue;
            ItemUtils.capEnchantments(stack, items, player);
            List<ItemRule> rules = items.getInventoryRules(stack, player);
            if (rules.isEmpty()) continue;

            int allowed = Integer.MAX_VALUE;
            for (ItemRule rule : rules) {
                allowed = Math.min(allowed, rule.limit().inInventory() - kept.getOrDefault(rule.key(), 0));
            }
            if (allowed <= 0) {
                extras.add(stack.clone());
                inventory.setItem(i, null);
                continue;
            }

            if (stack.getAmount() > allowed) {
                ItemStack extra = stack.clone();
                extra.setAmount(stack.getAmount() - allowed);
                extras.add(extra);
                stack.setAmount(allowed);
                inventory.setItem(i, stack);
            }
            for (ItemRule rule : rules) kept.merge(rule.key(), stack.getAmount(), Integer::sum);
        }

        for (ItemStack extra : extras) {
            if (returnInv != null) {
                Map<Integer, ItemStack> leftover = returnInv.addItem(extra);
                leftover.values().forEach(left -> player.getWorld().dropItem(player.getLocation(), left));
            } else {
                player.getWorld().dropItem(player.getLocation(), extra);
            }
        }
        if (!extras.isEmpty()) sendPickupMessage(player);
    }

    /** Returns true to cancel. Passing allowPartial mutates stack in place. */
    private boolean handleIncomingItem(Player player, ItemStack stack, int amount, boolean allowPartial) {
        ItemUtils.capEnchantments(stack, items, player);
        ItemRule rule = null;
        int allowed = Integer.MAX_VALUE;
        for (ItemRule candidate : items.getInventoryRules(stack, player)) {
            int limit = candidate.limit().inInventory();
            int left = limit - ItemUtils.countItems(player, candidate, items, limit);
            if (left >= allowed) continue;
            allowed = left;
            rule = candidate;
        }
        if (rule == null) return false;
        if (allowed <= 0) {
            sendPickupMessage(player);
            return true;
        }

        if (amount > allowed) {
            if (allowPartial) {
                ItemStack allowedStack = stack.clone();
                allowedStack.setAmount(allowed);
                Map<Integer, ItemStack> leftover = player.getInventory().addItem(allowedStack);
                int actuallyAdded = allowed;
                for (ItemStack remaining : leftover.values()) {
                    actuallyAdded -= remaining.getAmount();
                }
                stack.setAmount(stack.getAmount() - actuallyAdded);
            }
            sendPickupMessage(player);
            return true;
        }
        if (!inventoryWarningMsg.isEmpty()) {
            int remaining = allowed - amount;
            if (remaining > 0) {
                String msg = inventoryWarningMsg
                        .replace("%remaining%", String.valueOf(remaining))
                        .replace("%item%", rule.key());
                sendThrottled(player, warningMessageTimes, msg);
            }
        }
        return false;
    }

    private void sendPickupMessage(Player player) {
        sendThrottled(player, limitMessageTimes, inventoryLimitMsg);
    }

    static void sendThrottled(Player player, Map<UUID, Long> times, String message) {
        long now = System.currentTimeMillis();
        Long last = times.get(player.getUniqueId());
        if (last == null || now - last >= 2000L) {
            times.put(player.getUniqueId(), now);
            Messager.sendMessage(player, message);
        }
    }
}
