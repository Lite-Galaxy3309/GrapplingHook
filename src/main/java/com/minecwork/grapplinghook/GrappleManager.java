package com.minecwork.grapplinghook;

import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Runs the whole grapple lifecycle: throw, ballistic flight, attach, pull the
 * player in, release.
 *
 * <p>The hook is a <em>projectile</em>, not a hitscan: right-clicking always throws
 * it, in the direction the player is looking, with gravity applied every tick so it
 * flies a parabola. Nothing about the throw depends on what the crosshair is
 * pointing at - aiming at empty sky is a normal throw and simply ends with the hook
 * being retracted once it has covered {@code range.max} blocks of flight without
 * hitting anything.</p>
 *
 * <p>Because the hook moves up to {@code launch-speed} blocks per tick, collisions
 * are swept: each tick traces the segment from the previous position to the next
 * one, so a fast hook cannot tunnel through a thin wall or skip past a mob. A block
 * hit sticks the hook to that spot; an entity hit makes the hook follow the entity.
 * Only then does the pull start.</p>
 *
 * <p>State is kept in one {@link Session} per player and advanced from a single
 * repeating task that runs every tick, so every mutation happens on the main
 * thread and the maps need no synchronisation. Releasing is always the same path
 * ({@link #release(UUID, ReleaseReason)}), which guarantees the hook display entity
 * is removed and the cooldown is applied no matter why the rope ended.</p>
 *
 * <p>The hook itself is an {@link ItemDisplay} holding a tripwire hook: a real
 * entity gives the hook a physical position to fly from, to collide with and to
 * hang the rope particles on, while a display entity is non-solid, silent and
 * (with {@code setPersistent(false)}) never written to the world save.</p>
 */
public final class GrappleManager {

    /** Why a rope ended; drives the feedback message, the sound and the cooldown. */
    public enum ReleaseReason {
        /** The player reached the hook. */
        ARRIVED,
        /** The player right-clicked again. */
        MANUAL,
        /** The player started sneaking. */
        SNEAK,
        /** The player was hurt. */
        DAMAGED,
        /** The hook item left both hands. */
        LOST_ITEM,
        /** The hooked block/entity or the hook entity is gone. */
        TARGET_LOST,
        /** Flight or pull ran longer than its tick budget. */
        TIMEOUT,
        /** The hook used up {@code range.max} blocks of flight without hitting anything. */
        OUT_OF_RANGE,
        /** The hook hit something closer than {@code pull.min-distance}, so pulling is pointless. */
        TOO_CLOSE,
        /** Teleport, world change, death, quit or a plugin shutdown. */
        INTERRUPTED
    }

    /**
     * Two events can describe one click:
     * <ul>
     *   <li>the main-hand and off-hand {@code PlayerInteractEvent} of a single
     *       right-click, when a hook sits in both hands;</li>
     *   <li>the item-click event and the rod cast, on servers that deliver both for
     *       the same click.</li>
     * </ul>
     * Anything inside this window counts as the same click, so a throw can never be
     * doubled by a second event describing the click that produced it.
     */
    private static final long USE_DEDUPE_MILLIS = 250L;
    /** Only one failure message per this window, so spam-clicking is quiet. */
    private static final long FAIL_FEEDBACK_MILLIS = 600L;
    /** Rope particle spacing, in blocks. */
    private static final double ROPE_STEP = 0.55D;
    /** Hard cap on rope particles per tick, for very long lines. */
    private static final int ROPE_MAX_POINTS = 80;
    /** How far in front of the eyes the hook starts, when that spot is not inside a block. */
    private static final double LAUNCH_OFFSET = 0.4D;
    /** The hook sits this far back along its travel direction from the surface it hit. */
    private static final double SURFACE_OFFSET = 0.15D;
    /** Entity hitbox padding for the swept ray trace. */
    private static final double ENTITY_RAY_SIZE = 0.4D;

    private final Plugin plugin;
    private final HookItemFactory items;
    private GrappleSettings settings;

    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Map<UUID, Long> cooldownUntil = new HashMap<>();
    private final Map<UUID, Long> fallProtectionUntil = new HashMap<>();
    private final Map<UUID, Long> lastUse = new HashMap<>();
    private final Map<UUID, Long> lastFailure = new HashMap<>();

    private BukkitTask task;

    public GrappleManager(Plugin plugin, HookItemFactory items, GrappleSettings settings) {
        this.plugin = plugin;
        this.items = items;
        this.settings = settings;
    }

    public GrappleSettings settings() {
        return settings;
    }

    public void setSettings(GrappleSettings settings) {
        this.settings = settings;
    }

    /** Starts the per-tick driver. Safe to call twice (a reload restarts it). */
    public void start() {
        stopTask();
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    /**
     * Removes every hook entity and stops the driver. Called on disable; without it
     * a server stop would leave orphaned display entities behind, because they are
     * spawned non-persistent but still live in the loaded chunks.
     */
    public void shutdown() {
        stopTask();
        for (Session session : new ArrayList<>(sessions.values())) {
            destroyHook(session);
        }
        sessions.clear();
        cooldownUntil.clear();
        fallProtectionUntil.clear();
        lastUse.clear();
        lastFailure.clear();
    }

    private void stopTask() {
        if (task != null) {
            task.cancel();
            task = null;
        }
    }

    public int activeCount() {
        return sessions.size();
    }

    public boolean isGrappling(Player player) {
        return sessions.containsKey(player.getUniqueId());
    }

    /** While true, fall damage is cancelled because a pull just ended. */
    public boolean hasFallProtection(Player player) {
        Long until = fallProtectionUntil.get(player.getUniqueId());
        return until != null && System.currentTimeMillis() < until;
    }

    /**
     * Entry point for a click with the hook: releases an active rope, or throws a
     * new one. A throw never depends on having something in the crosshair.
     *
     * @param source which listener delivered the click, for {@code diagnostics.log-casts}
     */
    public void handleUse(Player player, String source) {
        long now = System.currentTimeMillis();

        Long last = lastUse.get(player.getUniqueId());
        if (last != null && now - last < USE_DEDUPE_MILLIS) {
            if (settings.logCasts()) {
                plugin.getLogger().info("[cast] " + player.getName() + " via " + source
                        + " -> ignored (same click, dedupe window)");
            }
            return;
        }
        lastUse.put(player.getUniqueId(), now);

        if (sessions.containsKey(player.getUniqueId())) {
            logUse(player, source, "release");
            release(player.getUniqueId(), ReleaseReason.MANUAL);
            return;
        }
        logUse(player, source, "throw");

        if (settings.requirePermission() && !player.hasPermission("grapplinghook.use")) {
            failure(player, "你没有使用钩爪的权限。");
            return;
        }

        Long until = cooldownUntil.get(player.getUniqueId());
        if (until != null && now < until) {
            failure(player, "钩爪冷却中：" + String.format(Locale.ROOT, "%.1f", (until - now) / 1000.0D) + "s");
            return;
        }

        if (player.isInsideVehicle()) {
            failure(player, "载具上无法使用钩爪。");
            return;
        }

        throwHook(player);
    }

    /**
     * Spawns the hook in front of the player and gives it the launch velocity.
     *
     * <p>This is unconditional: the direction comes from the crosshair, and whether
     * anything is actually there is decided later, while the hook flies. The launch
     * offset is skipped when that spot would be inside a block, so throwing while
     * pressed against a wall still starts from the eyes.</p>
     */
    private void throwHook(Player player) {
        Location eye = player.getEyeLocation();
        Vector direction = eye.getDirection().clone().normalize();

        Location start = eye.clone();
        Location forward = eye.clone().add(direction.clone().multiply(LAUNCH_OFFSET));
        if (forward.getBlock().isPassable()) {
            start = forward;
        }

        ItemDisplay hook = spawnHook(player, start);
        if (hook == null) {
            failure(player, "钩爪生成失败，请重试或联系管理员。");
            return;
        }

        Vector velocity = direction.clone().multiply(settings.launchSpeed());
        sessions.put(player.getUniqueId(), new Session(player.getUniqueId(), hook.getUniqueId(), velocity));

        if (settings.sounds()) {
            player.playSound(player.getLocation(), Sound.ENTITY_FISHING_BOBBER_THROW, 0.9F, 1.2F);
        }
        feedback(player, "钩爪已抛出。", NamedTextColor.AQUA);
    }

    // ------------------------------------------------------------------
    // per-tick driver
    // ------------------------------------------------------------------

    private void tick() {
        if (!sessions.isEmpty()) {
            // Iterate a copy: tickSession() may release and thereby mutate the map.
            for (Session session : new ArrayList<>(sessions.values())) {
                Player player = Bukkit.getPlayer(session.playerId());
                if (player == null || !player.isOnline() || player.isDead()) {
                    release(session.playerId(), ReleaseReason.INTERRUPTED);
                    continue;
                }
                tickSession(session, player);
            }
        }
        long now = System.currentTimeMillis();
        cooldownUntil.values().removeIf(until -> until <= now);
        fallProtectionUntil.values().removeIf(until -> until <= now);
        lastUse.values().removeIf(stamp -> now - stamp > 5000L);
        lastFailure.values().removeIf(stamp -> now - stamp > 5000L);
    }

    private void tickSession(Session session, Player player) {
        ItemDisplay hook = resolveHook(session);
        if (hook == null) {
            release(session.playerId(), ReleaseReason.TARGET_LOST);
            return;
        }
        if (!hook.getWorld().equals(player.getWorld())) {
            release(session.playerId(), ReleaseReason.INTERRUPTED);
            return;
        }
        if (settings.requireItemInHand() && !holdsHook(player)) {
            release(session.playerId(), ReleaseReason.LOST_ITEM);
            return;
        }

        if (!session.attached()) {
            fly(session, player, hook);
            return;
        }
        pullIn(session, player, hook);
    }

    /**
     * Flight phase: integrate gravity into the hook velocity, sweep the segment the
     * hook is about to travel and either attach on the first hit or keep flying.
     *
     * <p>The sweep is what makes a fast hook trustworthy. Moving the display entity
     * and only afterwards asking "am I inside a block?" would let a 1.9 block/tick
     * hook pass straight through a one-block wall, so the trace covers the whole
     * step and a hit stops the hook exactly on the surface.</p>
     */
    private void fly(Session session, Player player, ItemDisplay hook) {
        session.setFlightTicks(session.flightTicks() + 1);
        if (session.flightTicks() > settings.maxFlightTicks()) {
            release(session.playerId(), ReleaseReason.TIMEOUT);
            return;
        }

        Vector velocity = session.velocity();
        velocity.setY(velocity.getY() - settings.gravity());

        Location from = hook.getLocation();
        double step = velocity.length();
        if (step < 0.0001D) {
            release(session.playerId(), ReleaseReason.TIMEOUT);
            return;
        }
        Vector direction = velocity.clone().multiply(1.0D / step);
        World world = from.getWorld();

        RayTraceResult blockHit = world.rayTraceBlocks(from, direction, step, FluidCollisionMode.NEVER, true);
        RayTraceResult entityHit = settings.entityGrapple()
                ? world.rayTraceEntities(from, direction, step, ENTITY_RAY_SIZE,
                        entity -> isGrappleTarget(player, entity))
                : null;

        if (blockHit != null || entityHit != null) {
            if (entityHit != null && (blockHit == null
                    || entityHit.getHitPosition().distanceSquared(from.toVector())
                    <= blockHit.getHitPosition().distanceSquared(from.toVector()))) {
                Entity target = entityHit.getHitEntity();
                if (target != null) {
                    attach(session, player, hook, hookAnchor(target), target.getUniqueId());
                    return;
                }
            }
            if (blockHit != null) {
                Vector surface = blockHit.getHitPosition().clone()
                        .subtract(direction.clone().multiply(SURFACE_OFFSET));
                attach(session, player, hook, surface.toLocation(world), null);
                return;
            }
        }

        double traveled = session.traveled() + step;
        if (traveled >= settings.maxRange()) {
            // The limit was reached with nothing but air in the way: retract.
            release(session.playerId(), ReleaseReason.OUT_OF_RANGE);
            return;
        }
        session.setTraveled(traveled);

        Location next = from.clone().add(velocity);
        hook.teleport(next);
        if (settings.ropeParticles()) {
            drawRope(player, next);
        }
    }

    /**
     * Sticks the hook to a surface or entity and starts the pull, unless the hit is
     * right in front of the player's nose - pulling someone two blocks is just a
     * jitter, so that case retracts instead.
     */
    private void attach(Session session, Player player, ItemDisplay hook, Location anchor, UUID entityId) {
        double distance = anchor.toVector().distance(player.getEyeLocation().toVector());
        if (distance <= settings.minPullDistance()) {
            release(session.playerId(), ReleaseReason.TOO_CLOSE);
            return;
        }

        session.setTargetEntityId(entityId);
        session.setTarget(anchor);
        session.setAttached(true);
        hook.teleport(anchor);

        if (settings.sounds()) {
            player.playSound(player.getLocation(), Sound.BLOCK_TRIPWIRE_ATTACH, 0.9F, 1.1F);
        }
        feedback(player, "钩爪已固定，正在拉近…", NamedTextColor.AQUA);
    }

    /**
     * Attached phase: the hook is fixed and the player is reeled in.
     *
     * <p>The velocity is re-applied every tick instead of adding impulses, so the
     * pull curve is exactly what the config describes and cannot accumulate into a
     * launch. Fall distance is cleared while attached, which is what actually
     * prevents the landing damage of a long drop.</p>
     */
    private void pullIn(Session session, Player player, ItemDisplay hook) {
        // A hooked entity moves, so the anchor is re-read before the pull is computed.
        if (session.targetEntityId() != null) {
            Entity target = Bukkit.getEntity(session.targetEntityId());
            if (target == null || !target.isValid() || target.isDead()
                    || !target.getWorld().equals(player.getWorld())) {
                release(session.playerId(), ReleaseReason.TARGET_LOST);
                return;
            }
            session.setTarget(hookAnchor(target));
            hook.teleport(session.target());
        }

        session.setAttachedTicks(session.attachedTicks() + 1);
        if (session.attachedTicks() > settings.maxAttachTicks()) {
            release(session.playerId(), ReleaseReason.TIMEOUT);
            return;
        }

        Location anchor = hook.getLocation();
        if (settings.ropeParticles()) {
            drawRope(player, anchor);
        }

        Vector delta = anchor.toVector().subtract(player.getEyeLocation().toVector());
        double distance = delta.length();
        if (distance <= settings.arriveDistance() || distance < 0.0001D) {
            release(session.playerId(), ReleaseReason.ARRIVED);
            return;
        }

        Vector direction = delta.multiply(1.0D / distance);
        double speed = Math.min(settings.pullSpeed(), 0.30D + distance * settings.pullAcceleration());
        Vector velocity = direction.clone().multiply(speed);
        if (player.getLocation().getY() + 0.4D < anchor.getY()) {
            // A little lift keeps a long horizontal swing from scraping the ground.
            velocity.setY(velocity.getY() + 0.10D);
        }

        player.setFallDistance(0.0F);
        player.setVelocity(velocity);
    }

    /** Everything the hook may stick to: any living thing that is not the thrower or a hook. */
    private boolean isGrappleTarget(Player player, Entity entity) {
        if (!entity.isValid() || entity.isDead()) {
            return false;
        }
        if (entity.equals(player)) {
            return false;
        }
        // Our own hook visuals must never be grapple targets.
        return !(entity instanceof ItemDisplay);
    }

    /** The point on an entity the hook holds on to (roughly chest height). */
    private static Location hookAnchor(Entity entity) {
        return entity.getLocation().add(0.0D, entity.getHeight() * 0.6D, 0.0D);
    }

    // ------------------------------------------------------------------
    // release
    // ------------------------------------------------------------------

    /**
     * Ends the rope. Every ending funnels through here so the display entity is
     * always removed and the cooldown always applied; unknown ids are a no-op.
     */
    public void release(UUID playerId, ReleaseReason reason) {
        Session session = sessions.remove(playerId);
        if (session == null) {
            return;
        }
        destroyHook(session);

        long now = System.currentTimeMillis();
        cooldownUntil.put(playerId, now + settings.cooldownTicks() * 50L);

        // Fall protection is only for a rope that actually carried the player. A
        // throw that never attached (out of range, cancelled mid-flight, too close)
        // must not hand out free fall immunity, or bailing out of a fall would be
        // as simple as throwing the hook at the sky.
        if (session.attached()
                && (reason == ReleaseReason.ARRIVED || reason == ReleaseReason.MANUAL
                    || reason == ReleaseReason.SNEAK)) {
            fallProtectionUntil.put(playerId, now + settings.fallProtectionMillis());
        }

        Player player = Bukkit.getPlayer(playerId);
        if (player == null || !player.isOnline()) {
            return;
        }
        player.setFallDistance(0.0F);

        if (reason == ReleaseReason.ARRIVED) {
            // Keep a little of the pull and add a hop, so climbing a wall ends on top
            // of it instead of sliding straight back down.
            Vector velocity = player.getVelocity().clone().multiply(0.4D);
            velocity.setY(Math.max(velocity.getY(), settings.arrivalUpwardBoost()));
            player.setVelocity(velocity);
        }

        if (settings.sounds()) {
            switch (reason) {
                case ARRIVED:
                case MANUAL:
                case SNEAK:
                    player.playSound(player.getLocation(), Sound.BLOCK_TRIPWIRE_DETACH, 0.8F, 1.3F);
                    break;
                case LOST_ITEM:
                case TARGET_LOST:
                case TIMEOUT:
                case OUT_OF_RANGE:
                case TOO_CLOSE:
                    player.playSound(player.getLocation(), Sound.BLOCK_TRIPWIRE_CLICK_OFF, 0.7F, 1.0F);
                    break;
                default:
                    break;
            }
        }

        switch (reason) {
            case ARRIVED:
                feedback(player, "已到达钩爪位置。", NamedTextColor.GREEN);
                break;
            case MANUAL:
                feedback(player, "已收回钩爪。", NamedTextColor.YELLOW);
                break;
            case SNEAK:
                feedback(player, "已松开钩爪。", NamedTextColor.YELLOW);
                break;
            case DAMAGED:
                feedback(player, "受到伤害，钩爪已松开。", NamedTextColor.RED);
                break;
            case LOST_ITEM:
                feedback(player, "手中没有钩爪，已松开。", NamedTextColor.YELLOW);
                break;
            case TARGET_LOST:
                feedback(player, "钩爪目标丢失，已收回。", NamedTextColor.YELLOW);
                break;
            case OUT_OF_RANGE:
                feedback(player, String.format(Locale.ROOT, "钩爪飞出 %.0f 格未命中，已收回。",
                        settings.maxRange()), NamedTextColor.YELLOW);
                break;
            case TOO_CLOSE:
                feedback(player, "目标太近，钩爪已收回。", NamedTextColor.YELLOW);
                break;
            case TIMEOUT:
                feedback(player, "钩爪超时，已自动收回。", NamedTextColor.YELLOW);
                break;
            default:
                // INTERRUPTED: teleports, world changes, death and shutdown are
                // already visible to the player; a chat line would just be noise.
                break;
        }
    }

    // ------------------------------------------------------------------
    // hook entity
    // ------------------------------------------------------------------

    private ItemDisplay spawnHook(Player player, Location at) {
        try {
            ItemDisplay display = player.getWorld().spawn(at, ItemDisplay.class);
            display.setItemStack(new ItemStack(Material.TRIPWIRE_HOOK));
            display.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.FIXED);
            display.setBillboard(Display.Billboard.FIXED);
            display.setInvulnerable(true);
            display.setGravity(false);
            display.setSilent(true);
            // Never written to the world save; chunk unloads simply drop the hook and
            // the session notices the missing entity on the next tick.
            display.setPersistent(false);
            return display;
        } catch (RuntimeException exception) {
            plugin.getLogger().warning("Could not spawn the hook display entity: " + exception);
            return null;
        }
    }

    private ItemDisplay resolveHook(Session session) {
        Entity entity = Bukkit.getEntity(session.hookEntityId());
        if (entity instanceof ItemDisplay && entity.isValid() && !entity.isDead()) {
            return (ItemDisplay) entity;
        }
        return null;
    }

    private void destroyHook(Session session) {
        Entity entity = Bukkit.getEntity(session.hookEntityId());
        if (entity != null) {
            entity.remove();
        }
    }

    private boolean holdsHook(Player player) {
        return items.isGrapplingHook(player.getInventory().getItemInMainHand())
                || items.isGrapplingHook(player.getInventory().getItemInOffHand());
    }

    // ------------------------------------------------------------------
    // effects and feedback
    // ------------------------------------------------------------------

    /**
     * Draws the rope as a line of particles from the rod tip to the hook.
     *
     * <p>The vanilla fishing line cannot be re-pointed, so this stands in for it.
     * The rod tip is approximated from the eye position (slightly forward and down),
     * which is where a held rod's tip sits in the first-person view.</p>
     */
    private void drawRope(Player player, Location hookLocation) {
        Location eye = player.getEyeLocation();
        Vector from = eye.toVector()
                .add(eye.getDirection().clone().multiply(0.55D))
                .subtract(new Vector(0.0D, 0.25D, 0.0D));
        Vector to = hookLocation.toVector();

        double length = from.distance(to);
        if (length < 0.1D) {
            return;
        }
        int points = (int) Math.max(2, Math.min(ROPE_MAX_POINTS, Math.round(length / ROPE_STEP)));
        Vector step = to.clone().subtract(from).multiply(1.0D / points);
        World world = player.getWorld();

        Vector point = from.clone();
        for (int i = 0; i <= points; i++) {
            world.spawnParticle(Particle.END_ROD, point.getX(), point.getY(), point.getZ(), 1, 0.0D, 0.0D, 0.0D, 0.0D);
            point.add(step);
        }
    }

    private void feedback(Player player, String message, NamedTextColor color) {
        if (settings.actionBarFeedback()) {
            player.sendActionBar(ColorUtil.plain(message, color));
        }
    }

    /** Console breadcrumb for {@code diagnostics.log-casts}: which route delivered the click. */
    private void logUse(Player player, String source, String action) {
        if (settings.logCasts()) {
            plugin.getLogger().info("[cast] " + player.getName() + " via " + source + " -> " + action);
        }
    }

    /** A refused throw, rate-limited so holding right-click does not spam the action bar. */
    private void failure(Player player, String message) {
        long now = System.currentTimeMillis();
        Long last = lastFailure.get(player.getUniqueId());
        if (last != null && now - last < FAIL_FEEDBACK_MILLIS) {
            return;
        }
        lastFailure.put(player.getUniqueId(), now);
        feedback(player, message, NamedTextColor.RED);
        if (settings.sounds()) {
            player.playSound(player.getLocation(), Sound.BLOCK_DISPENSER_FAIL, 0.6F, 1.4F);
        }
    }

    /** Mutable per-player rope state. All access is main-thread only. */
    private static final class Session {

        private final UUID playerId;
        private final UUID hookEntityId;
        /** Hook velocity while flying; gravity is subtracted from it every tick. */
        private final Vector velocity;
        /** Non-null while the hook is attached to an entity instead of a fixed block. */
        private UUID targetEntityId;
        /** Where the hook is stuck. Null until the hook attaches. */
        private Location target;
        private boolean attached;
        private int flightTicks;
        private int attachedTicks;
        /** Path length covered so far, compared against {@code range.max}. */
        private double traveled;

        Session(UUID playerId, UUID hookEntityId, Vector velocity) {
            this.playerId = playerId;
            this.hookEntityId = hookEntityId;
            this.velocity = velocity;
        }

        UUID playerId() {
            return playerId;
        }

        UUID hookEntityId() {
            return hookEntityId;
        }

        Vector velocity() {
            return velocity;
        }

        UUID targetEntityId() {
            return targetEntityId;
        }

        void setTargetEntityId(UUID targetEntityId) {
            this.targetEntityId = targetEntityId;
        }

        Location target() {
            return target;
        }

        void setTarget(Location target) {
            this.target = target;
        }

        boolean attached() {
            return attached;
        }

        void setAttached(boolean attached) {
            this.attached = attached;
        }

        int flightTicks() {
            return flightTicks;
        }

        void setFlightTicks(int flightTicks) {
            this.flightTicks = flightTicks;
        }

        int attachedTicks() {
            return attachedTicks;
        }

        void setAttachedTicks(int attachedTicks) {
            this.attachedTicks = attachedTicks;
        }

        double traveled() {
            return traveled;
        }

        void setTraveled(double traveled) {
            this.traveled = traveled;
        }
    }
}
