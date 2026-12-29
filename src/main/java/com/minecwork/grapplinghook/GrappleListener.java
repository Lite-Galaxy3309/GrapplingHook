package com.minecwork.grapplinghook;

import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

/**
 * Wires player actions to the {@link GrappleManager}.
 *
 * <p>Two rules are enforced here rather than in the manager:</p>
 * <ul>
 *   <li>A grappling hook never behaves like a fishing rod. The item click is
 *       cancelled before vanilla can cast a bobber, and any {@link PlayerFishEvent}
 *       that still happens is cancelled too - its cast is turned into the throw
 *       instead of being dropped (see {@link #onFish}).</li>
 *   <li>A rope ends when the player's situation changes: sneaking, teleporting,
 *       changing world, dying or logging out.</li>
 * </ul>
 *
 * <p><b>Why the throw has two triggers.</b> A right-click is delivered to plugins as
 * an item-click event ({@link PlayerInteractEvent}), but that delivery has always
 * been the fragile half of the pair: which hand it names, and whether the air
 * variant arrives at all, depends on the server implementation and on what the held
 * item does. The rod's own cast ({@link PlayerFishEvent}) is the part the client
 * never skips, so both routes feed {@link GrappleManager#handleUse} and the
 * manager's dedupe window makes sure one physical click can only ever produce one
 * throw. Neither route is trusted alone.</p>
 */
public final class GrappleListener implements Listener {

    private final Plugin plugin;
    private final HookItemFactory items;
    private final GrappleManager manager;

    public GrappleListener(Plugin plugin, HookItemFactory items, GrappleManager manager) {
        this.plugin = plugin;
        this.items = items;
        this.manager = manager;
    }

    /**
     * Trigger 1: the item click.
     *
     * <p>Fires for a click on a block, and for a click into empty air on servers that
     * deliver the air variant. A click that names no hand is treated as a main-hand
     * click instead of being dropped - "no hand" is a perfectly normal value for
     * events built without an explicit hand, and silently ignoring those was one of
     * the ways a right-click could look like it did nothing at all.</p>
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = false)
    public void onInteract(PlayerInteractEvent event) {
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK
                && action != Action.LEFT_CLICK_AIR && action != Action.LEFT_CLICK_BLOCK) {
            return;
        }

        Player player = event.getPlayer();
        boolean relevant = holdsHook(player) || looksLikeRod(player.getInventory().getItemInMainHand())
                || looksLikeRod(player.getInventory().getItemInOffHand());
        if (relevant && manager.settings().logCasts()) {
            debug(player, "PlayerInteractEvent action=" + action
                    + " hand=" + event.getHand()
                    + " useItem=" + event.useItemInHand()
                    + " useBlock=" + event.useInteractedBlock()
                    + " main=" + describe(player.getInventory().getItemInMainHand())
                    + " off=" + describe(player.getInventory().getItemInOffHand()));
        }

        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) {
            return;
        }

        // NEVER use isCancelled() (or ignoreCancelled = true) on this event.
        //
        // PlayerInteractEvent#isCancelled() is implemented as
        // "useInteractedBlock() == DENY", and the constructor files every click with
        // no clicked block as DENY:
        //     useClickedBlock = (clickedBlock == null) ? DENY : ALLOW;
        // A RIGHT_CLICK_AIR event therefore reports isCancelled() == true from the
        // moment it is created. A listener with ignoreCancelled = true is never
        // invoked for it at all, which is what "right-clicking the air does nothing"
        // actually was. What a refusing plugin changes is the Result of the part it
        // refuses, so those are the values to test.
        boolean refused = event.useItemInHand() == Event.Result.DENY
                || (action == Action.RIGHT_CLICK_BLOCK && event.useInteractedBlock() == Event.Result.DENY);
        if (refused) {
            if (relevant && manager.settings().logCasts()) {
                debug(player, "-> ignored, another plugin already refused this click");
            }
            return;
        }

        EquipmentSlot hand = event.getHand();
        if (hand == null) {
            // No hand named: use whichever hand actually holds a hook.
            hand = items.isGrapplingHook(player.getInventory().getItemInMainHand())
                    ? EquipmentSlot.HAND : EquipmentSlot.OFF_HAND;
        }
        if (!items.isGrapplingHook(player.getInventory().getItem(hand))) {
            return;
        }

        // Deny the item use (so vanilla never casts a bobber) and, for a block click,
        // the block interaction. The explicit Result form is used rather than
        // setCancelled() because on this event the generic cancel is the ambiguous,
        // deprecated path.
        event.setUseItemInHand(Event.Result.DENY);
        if (action == Action.RIGHT_CLICK_BLOCK) {
            event.setUseInteractedBlock(Event.Result.DENY);
        }

        // With a hook in both hands the main hand wins, so the click is handled once
        // (the manager's dedupe window covers the second event either way).
        if (hand == EquipmentSlot.OFF_HAND && items.isGrapplingHook(player.getInventory().getItemInMainHand())) {
            if (manager.settings().logCasts()) {
                debug(player, "-> off-hand duplicate of a main-hand click, skipped");
            }
            return;
        }

        manager.handleUse(player, "click/" + action.name() + "/" + hand.name());
    }

    /**
     * Trigger 2: the vanilla fishing-rod cast.
     *
     * <p>Right-clicking air with a fishing rod always runs the rod's {@code use()},
     * and that fires {@link PlayerFishEvent} with state {@code FISHING} - the signal
     * the client cannot skip. The event is cancelled so the bobber never survives (a
     * grappling rod must not fish) and the cast is turned into the throw.</p>
     *
     * <p>Only one of the two triggers can fire for a single click: cancelling the
     * click event stops the item use, so no cast happens, and if the click event never
     * arrived the cast is the trigger.</p>
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    public void onFish(PlayerFishEvent event) {
        Player player = event.getPlayer();
        if (!holdsHook(player)) {
            return;
        }

        if (manager.settings().logCasts()) {
            debug(player, "PlayerFishEvent state=" + event.getState() + " cancelled=" + event.isCancelled());
        }

        // No bobber, no fishing, no vanilla reel-in for our rod.
        event.setCancelled(true);

        switch (event.getState()) {
            case FISHING:
            case REEL_IN:
                manager.handleUse(player, "rod-cast/" + event.getState().name());
                break;
            default:
                // BITE / CAUGHT_FISH / CAUGHT_ENTITY / IN_GROUND / FAILED_ATTEMPT cannot
                // happen while FISHING is cancelled; a stale bobber from before the
                // plugin loaded could still produce them, and swallowing them is right.
                break;
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onSneak(PlayerToggleSneakEvent event) {
        if (!event.isSneaking() || !manager.settings().releaseOnSneak()) {
            return;
        }
        if (manager.isGrappling(event.getPlayer())) {
            manager.release(event.getPlayer().getUniqueId(), GrappleManager.ReleaseReason.SNEAK);
        }
    }

    /**
     * Fall damage is cancelled while grappling and during the post-pull grace
     * window; any other damage drops the rope (configurable).
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player)) {
            return;
        }
        Player player = (Player) event.getEntity();

        if (event.getCause() == EntityDamageEvent.DamageCause.FALL) {
            if (manager.isGrappling(player) || manager.hasFallProtection(player)) {
                event.setCancelled(true);
            }
            return;
        }

        if (manager.settings().releaseOnDamage() && manager.isGrappling(player)) {
            manager.release(player.getUniqueId(), GrappleManager.ReleaseReason.DAMAGED);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (!manager.settings().releaseOnTeleport()) {
            return;
        }
        if (manager.isGrappling(event.getPlayer())) {
            manager.release(event.getPlayer().getUniqueId(), GrappleManager.ReleaseReason.INTERRUPTED);
        }
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        if (manager.isGrappling(event.getPlayer())) {
            manager.release(event.getPlayer().getUniqueId(), GrappleManager.ReleaseReason.INTERRUPTED);
        }
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        if (manager.isGrappling(event.getEntity())) {
            manager.release(event.getEntity().getUniqueId(), GrappleManager.ReleaseReason.INTERRUPTED);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        if (manager.isGrappling(event.getPlayer())) {
            manager.release(event.getPlayer().getUniqueId(), GrappleManager.ReleaseReason.INTERRUPTED);
        }
    }

    private boolean holdsHook(Player player) {
        return items.isGrapplingHook(player.getInventory().getItemInMainHand())
                || items.isGrapplingHook(player.getInventory().getItemInOffHand());
    }

    private static boolean looksLikeRod(ItemStack item) {
        return item != null && item.getType() == org.bukkit.Material.FISHING_ROD;
    }

    private static String describe(ItemStack item) {
        if (item == null) {
            return "empty";
        }
        return item.getType() + "x" + item.getAmount();
    }

    private void debug(Player player, String message) {
        plugin.getLogger().info("[debug] " + player.getName() + " " + message);
    }
}
