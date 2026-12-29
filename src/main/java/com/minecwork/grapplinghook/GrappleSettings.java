package com.minecwork.grapplinghook;

import org.bukkit.configuration.file.FileConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.logging.Logger;

/**
 * Immutable snapshot of {@code config.yml}.
 *
 * <p>Everything the grapple logic needs is read once into this record, so the
 * per-tick code never touches the {@link FileConfiguration} and a {@code /gh reload}
 * can swap the whole rule set atomically without a tick ever seeing a half-applied
 * configuration.</p>
 *
 * @param maxRange             flight budget: the hook is retracted after this many blocks of travel
 * @param launchSpeed          initial hook speed, in blocks per tick
 * @param gravity              downward acceleration per tick; 0 makes the throw a straight line
 * @param maxFlightTicks       give up on a hook that never hits anything
 * @param pullSpeed            velocity cap while reeling the player in
 * @param pullAcceleration     extra speed per block of distance (far hooks pull harder)
 * @param minPullDistance      hits closer than this only retract, they do not pull
 * @param arriveDistance       release distance, so the player is not dragged into the wall
 * @param maxAttachTicks       longest single pull
 * @param arrivalUpwardBoost   small upward hop when the pull ends (0 disables it)
 * @param cooldownTicks        lockout after every release
 * @param fallProtectionMillis how long fall damage stays cancelled after a pull
 * @param ropeParticles        draw the rope line with particles
 * @param sounds               play the throw/attach/release cues
 * @param actionBarFeedback    send status lines to the action bar
 * @param entityGrapple        allow hooking entities instead of blocks only
 * @param releaseOnDamage      drop the rope when the player is hurt
 * @param releaseOnSneak       drop the rope when the player sneaks
 * @param releaseOnTeleport    drop the rope on teleport / world change
 * @param requireItemInHand    drop the rope when the hook leaves both hands
 * @param requirePermission    gate use behind {@code grapplinghook.use}
 */
public record GrappleSettings(
        double maxRange,
        double launchSpeed,
        double gravity,
        int maxFlightTicks,
        double pullSpeed,
        double pullAcceleration,
        double minPullDistance,
        double arriveDistance,
        int maxAttachTicks,
        double arrivalUpwardBoost,
        int cooldownTicks,
        long fallProtectionMillis,
        boolean ropeParticles,
        boolean sounds,
        boolean actionBarFeedback,
        boolean entityGrapple,
        boolean releaseOnDamage,
        boolean releaseOnSneak,
        boolean releaseOnTeleport,
        boolean requireItemInHand,
        boolean requirePermission,
        boolean logCasts) {

    public static GrappleSettings load(FileConfiguration config, Logger logger) {
        return new GrappleSettings(
                clamp(config.getDouble("range.max", 40.0D), 4.0D, 200.0D, "range.max", logger),
                clamp(config.getDouble("hook.launch-speed", 1.9D), 0.2D, 10.0D, "hook.launch-speed", logger),
                clamp(config.getDouble("hook.gravity", 0.035D), 0.0D, 0.2D, "hook.gravity", logger),
                clampInt(config.getInt("hook.max-flight-ticks", 120), 1, 400, "hook.max-flight-ticks", logger),
                clamp(config.getDouble("pull.speed", 1.8D), 0.1D, 8.0D, "pull.speed", logger),
                clamp(config.getDouble("pull.acceleration", 0.22D), 0.0D, 2.0D, "pull.acceleration", logger),
                clamp(config.getDouble("pull.min-distance", 3.0D), 0.0D, 20.0D, "pull.min-distance", logger),
                clamp(config.getDouble("pull.arrive-distance", 2.0D), 0.5D, 10.0D, "pull.arrive-distance", logger),
                clampInt(config.getInt("pull.max-attach-ticks", 240), 5, 6000, "pull.max-attach-ticks", logger),
                clamp(config.getDouble("pull.arrival-upward-boost", 0.38D), 0.0D, 1.5D,
                        "pull.arrival-upward-boost", logger),
                clampInt(config.getInt("cooldown.ticks", 15), 0, 1200, "cooldown.ticks", logger),
                (long) clamp(config.getDouble("cooldown.fall-protection-millis", 5000.0D), 0.0D, 60000.0D,
                        "cooldown.fall-protection-millis", logger),
                config.getBoolean("effects.rope-particles", true),
                config.getBoolean("effects.sounds", true),
                config.getBoolean("effects.action-bar", true),
                config.getBoolean("behaviour.entity-grapple", true),
                config.getBoolean("behaviour.release-on-damage", true),
                config.getBoolean("behaviour.release-on-sneak", true),
                config.getBoolean("behaviour.release-on-teleport", true),
                config.getBoolean("behaviour.require-item-in-hand", true),
                config.getBoolean("behaviour.require-permission", false),
                config.getBoolean("diagnostics.log-casts", false));
    }

    /** Human-readable dump for {@code /gh info}. */
    public List<String> describe() {
        List<String> lines = new ArrayList<>();
        lines.add(String.format(Locale.ROOT, "抛射：初速 %.2f 格/刻，重力 %.3f 格/刻^2，飞行上限 %.0f 格",
                launchSpeed, gravity, maxRange));
        lines.add(String.format(Locale.ROOT,
                "拉拽速度上限 %.2f 格/刻，加速度 %.2f，太近阈值 %.1f 格，到达判定 %.1f 格",
                pullSpeed, pullAcceleration, minPullDistance, arriveDistance));
        lines.add("冷却 " + cooldownTicks + " 刻，拉拽超时 " + maxAttachTicks + " 刻，摔落保护 "
                + fallProtectionMillis + " 毫秒");
        lines.add("粒子 " + onOff(ropeParticles) + "，音效 " + onOff(sounds)
                + "，动作栏 " + onOff(actionBarFeedback) + "，钩生物 " + onOff(entityGrapple));
        lines.add("受伤松开 " + onOff(releaseOnDamage) + "，潜行松开 " + onOff(releaseOnSneak)
                + "，传送松开 " + onOff(releaseOnTeleport) + "，需要权限 " + onOff(requirePermission));
        lines.add("触发调试日志 " + onOff(logCasts));
        return lines;
    }

    private static String onOff(boolean value) {
        return value ? "开" : "关";
    }

    /**
     * Clamps a configured value. Out-of-range entries are corrected rather than
     * ignored, so a typo cannot leave the plugin in a state that hurts players
     * (for example a pull speed of 50 blocks per tick).
     */
    private static double clamp(double value, double min, double max, String path, Logger logger) {
        if (Double.isNaN(value)) {
            logger.warning(path + " is not a number, using " + min);
            return min;
        }
        if (value < min || value > max) {
            double fixed = Math.max(min, Math.min(max, value));
            logger.warning(path + " = " + value + " is outside " + min + ".." + max + ", using " + fixed);
            return fixed;
        }
        return value;
    }

    private static int clampInt(int value, int min, int max, String path, Logger logger) {
        if (value < min || value > max) {
            int fixed = Math.max(min, Math.min(max, value));
            logger.warning(path + " = " + value + " is outside " + min + ".." + max + ", using " + fixed);
            return fixed;
        }
        return value;
    }
}
