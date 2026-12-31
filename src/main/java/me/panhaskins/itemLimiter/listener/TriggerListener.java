package me.panhaskins.itemLimiter.listener;

import com.destroystokyo.paper.event.player.PlayerLaunchProjectileEvent;
import io.papermc.paper.event.block.PlayerShearBlockEvent;
import me.panhaskins.itemLimiter.ItemLimiter;
import me.panhaskins.itemLimiter.data.ConfigItems;
import me.panhaskins.itemLimiter.model.ItemRule;
import me.panhaskins.itemLimiter.model.Trigger;
import me.panhaskins.itemLimiter.utils.Messager;
import me.panhaskins.itemLimiter.utils.SchedulerUtil;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerHarvestBlockEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerShearEntityEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;

import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

public class TriggerListener implements Listener {

    private static final long MESSAGE_THROTTLE_NANOS = TimeUnit.SECONDS.toNanos(2);

    private final ItemLimiter plugin;
    private final ConfigItems items;
    private final String cooldownMsg;
    private final ConcurrentMap<CooldownKey, ActiveCooldown> cooldowns = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, ConcurrentMap<String, Long>> lastMessageNanos = new ConcurrentHashMap<>();

    private record CooldownKey(UUID player, String rule) {}

    private record ActiveCooldown(long endNanos, int startTick, Set<Trigger> triggers) {}

    public TriggerListener(ItemLimiter plugin) {
        this.plugin = plugin;
        this.items = plugin.getItems();
        this.cooldownMsg = plugin.getConfigManager()
                .getConfig("messages.yml")
                .getString("inventory.cooldown", "Please wait %seconds%s before using this item.");
    }

    /** Don't set ignoreCancelled, air clicks start cancelled in Bukkit. */
    @EventHandler
    public void onInteract(PlayerInteractEvent event) {
        if (!event.getAction().isRightClick() || event.useItemInHand() == Event.Result.DENY) return;
        ItemStack stack = event.getItem();
        if (stack == null) return;
        if (handleUse(event.getPlayer(), stack, Trigger.INTERACT)) {
            event.setCancelled(true);
            return;
        }
        // Stop draw early because cancelling the shot still consumes ammo
        if (stack.getType() == Material.BOW || stack.getType() == Material.CROSSBOW) {
            ItemRule rule = activeRule(event.getPlayer(), stack, Trigger.THROW);
            if (rule != null && isCoolingDown(event.getPlayer(), rule)) event.setUseItemInHand(Event.Result.DENY);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onConsume(PlayerItemConsumeEvent event) {
        if (handleUse(event.getPlayer(), event.getItem(), Trigger.CONSUME))
            event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onAttack(EntityDamageByEntityEvent event) {
        if (event.getCause() == EntityDamageEvent.DamageCause.THORNS) return;
        if (event.getDamager() instanceof Player player) {
            ItemStack stack = player.getInventory().getItem(EquipmentSlot.HAND);
            boolean sweep = event.getCause() == EntityDamageEvent.DamageCause.ENTITY_SWEEP_ATTACK;
            if (handleUse(player, stack, Trigger.DAMAGE, sweep)) event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onLaunch(PlayerLaunchProjectileEvent event) {
        if (handleUse(event.getPlayer(), event.getItemStack(), Trigger.THROW)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onShoot(EntityShootBowEvent event) {
        if (event.getEntity() instanceof Player player) {
            ItemStack bow = event.getBow();
            if (bow == null || (bow.getType() != Material.BOW && bow.getType() != Material.CROSSBOW)) return;
            if (handleUse(player, bow, Trigger.THROW, true)) event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onFishing(PlayerFishEvent event) {
        Player player = event.getPlayer();
        EquipmentSlot hand = event.getHand();
        if (hand == null) return;
        ItemStack rod = player.getInventory().getItem(hand);
        if (rod.getType() != Material.FISHING_ROD) return;
        if (event.getState() == PlayerFishEvent.State.FISHING) {
            if (handleUse(player, rod, Trigger.THROW)) event.setCancelled(true);
        } else if (event.getState() == PlayerFishEvent.State.CAUGHT_ENTITY ||
                   event.getState() == PlayerFishEvent.State.CAUGHT_FISH) {
            if (handleUse(player, rod, Trigger.FISHING)) event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        ItemStack stack = event.getPlayer().getInventory().getItem(EquipmentSlot.HAND);
        if (handleUse(event.getPlayer(), stack, Trigger.BLOCK_BREAK)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onHarvest(PlayerHarvestBlockEvent event) {
        ItemStack stack = event.getPlayer().getInventory().getItem(EquipmentSlot.HAND);
        if (stack.getType().name().endsWith("_HOE")) {
            if (handleUse(event.getPlayer(), stack, Trigger.BLOCK_BREAK)) {
                event.setCancelled(true);
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        ItemStack stack = event.getItemInHand();
        if (handleUse(event.getPlayer(), stack, Trigger.BLOCK_PLACE)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onShearBlock(PlayerShearBlockEvent event) {
        ItemStack stack = event.getItem();
        if (stack.getType() == Material.SHEARS) {
            if (handleUse(event.getPlayer(), stack, Trigger.SHEAR)) event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onShearEntity(PlayerShearEntityEvent event) {
        ItemStack stack = event.getItem();
        if (stack.getType() == Material.SHEARS) {
            if (handleUse(event.getPlayer(), stack, Trigger.SHEAR)) event.setCancelled(true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        cooldowns.keySet().removeIf(key -> key.player().equals(id));
        lastMessageNanos.remove(id);
        var cooldownPackets = plugin.getCooldownPackets();
        if (cooldownPackets != null) cooldownPackets.forgetPlayer(id);
    }

    private boolean handleUse(Player player, ItemStack stack, Trigger trigger) {
        return handleUse(player, stack, trigger, false);
    }

    /** Returns true if blocked, repeats is for sweep and multishot that fire several times a tick. */
    private boolean handleUse(Player player, ItemStack stack, Trigger trigger, boolean repeats) {
        ItemRule rule = activeRule(player, stack, trigger);
        if (rule == null) return false;

        long now = System.nanoTime();
        int tick = Bukkit.getCurrentTick();
        CooldownKey key = new CooldownKey(player.getUniqueId(), rule.key());
        ActiveCooldown started = new ActiveCooldown(
                now + TimeUnit.SECONDS.toNanos(rule.cooldown().seconds()), tick, EnumSet.of(trigger));
        ActiveCooldown current = cooldowns.merge(key, started,
                (running, fresh) -> running.endNanos() - now > 0 ? running : fresh);

        if (current != started) {
            // One click can fire multiple triggers in the same tick
            if (current.startTick() == tick && (current.triggers().add(trigger) || repeats)) return false;
            long remainingSec = (current.endNanos() - now) / 1_000_000_000L + 1;
            sendThrottledMessage(player, rule.key(), remainingSec);
            return true;
        }

        Material heldMaterial = stack.getType();
        int cooldownTicks = rule.cooldown().seconds() * 20;
        var cooldownPackets = plugin.getCooldownPackets();
        if (cooldownPackets != null) {
            cooldownPackets.sendCooldown(player, heldMaterial, cooldownTicks);
        } else if (rule.key().equals(heldMaterial.name()) && rule.exception().items().isEmpty()) {
            // Blocks the whole material, next tick so it doesn't stop this click
            SchedulerUtil.runForEntity(plugin, player, () -> player.setCooldown(heldMaterial, cooldownTicks));
        }
        return false;
    }

    private ItemRule activeRule(Player player, ItemStack stack, Trigger trigger) {
        return items.getItem(stack)
                .filter(rule -> rule.shouldTriggerCooldown(trigger) && !rule.isBypassed(player.getWorld(), player, stack))
                .orElse(null);
    }

    private boolean isCoolingDown(Player player, ItemRule rule) {
        ActiveCooldown running = cooldowns.get(new CooldownKey(player.getUniqueId(), rule.key()));
        if (running == null) return false;
        long remaining = running.endNanos() - System.nanoTime();
        if (remaining <= 0) return false;
        sendThrottledMessage(player, rule.key(), remaining / 1_000_000_000L + 1);
        return true;
    }

    private void sendThrottledMessage(Player player, String ruleKey, long remainingSec) {
        ConcurrentMap<String, Long> msgMap = lastMessageNanos.computeIfAbsent(
                player.getUniqueId(), k -> new ConcurrentHashMap<>());
        long now = System.nanoTime();
        Long last = msgMap.get(ruleKey);
        if (last != null && now - last < MESSAGE_THROTTLE_NANOS) return;
        msgMap.put(ruleKey, now);
        Messager.sendMessage(player, cooldownMsg.replace("%seconds%", String.valueOf(remainingSec)));
    }
}
