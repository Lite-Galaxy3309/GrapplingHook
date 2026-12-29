package com.minecwork.grapplinghook;

import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Entry point: loads settings, registers the recipe/listeners and wires the
 * admin command.
 */
public final class GrapplingHookPlugin extends JavaPlugin implements CommandExecutor, TabCompleter {

    /**
     * Build marker, printed on enable and by {@code /gh info}. When a fix "does not
     * seem to do anything", the first question is always whether the new jar is
     * actually the one that loaded - this makes that answerable from the console
     * instead of guessed at.
     */
    public static final String BUILD = "1.0.0+b4 (ballistic hook, click+rod-cast triggers)";

    private HookItemFactory items;
    private GrappleManager manager;
    private GrappleRecipe recipe;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        reloadConfig();

        items = new HookItemFactory(this);
        GrappleSettings settings = GrappleSettings.load(getConfig(), getLogger());

        manager = new GrappleManager(this, items, settings);
        manager.start();

        GrappleRecipe recipe = new GrappleRecipe(this, items);
        recipe.registerRecipes();
        this.recipe = recipe;

        getServer().getPluginManager().registerEvents(recipe, this);
        getServer().getPluginManager().registerEvents(new GrappleListener(this, items, manager), this);

        if (getCommand("grapplinghook") != null) {
            getCommand("grapplinghook").setExecutor(this);
            getCommand("grapplinghook").setTabCompleter(this);
        }

        getLogger().info("GrapplingHook enabled, build=" + BUILD);
        getLogger().info("Triggers: item click (PlayerInteractEvent) + rod cast (PlayerFishEvent); "
                + "a click into empty air is handled by whichever one the server delivers.");
        getLogger().info("Settings: flight-limit=" + settings.maxRange()
                + " blocks, launch-speed=" + settings.launchSpeed()
                + ", gravity=" + settings.gravity()
                + ", pull-speed=" + settings.pullSpeed()
                + ", cooldown=" + settings.cooldownTicks() + " ticks"
                + ", fall-protection=" + settings.fallProtectionMillis() + " ms");
    }

    @Override
    public void onDisable() {
        if (manager != null) {
            // Hook entities must not outlive the plugin: they are non-persistent, but
            // they still sit in loaded chunks until something removes them.
            manager.shutdown();
        }
        getLogger().info("GrapplingHook disabled.");
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (args.length == 0) {
            ColorUtil.send(sender, "用法: /" + label + " <reload|give|info|check>", NamedTextColor.YELLOW);
            return true;
        }

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "reload": {
                reloadConfig();
                manager.setSettings(GrappleSettings.load(getConfig(), getLogger()));
                ColorUtil.send(sender, "配置已重载（正在使用的钩爪会继续生效，规则立即更新）。",
                        NamedTextColor.GREEN);
                return true;
            }
            case "give": {
                return handleGive(sender, label, args);
            }
            case "info": {
                ColorUtil.send(sender, "build: " + BUILD, NamedTextColor.GREEN);
                ColorUtil.send(sender, "触发方式：物品右键事件 + 钓鱼竿抛竿事件（哪个到达用哪个）",
                        NamedTextColor.AQUA);
                for (String line : manager.settings().describe()) {
                    ColorUtil.send(sender, line, NamedTextColor.AQUA);
                }
                ColorUtil.send(sender, "当前正在使用钩爪的玩家: " + manager.activeCount() + " 人",
                        NamedTextColor.AQUA);
                ColorUtil.send(sender, "配方：" + "中间 1 根普通钓鱼竿；上下 2 格红石；左右 2 格钻石；四角 4 根线",
                        NamedTextColor.GRAY);
                boolean registered = recipe != null && recipe.isRegistered();
                ColorUtil.send(sender, "合成配方注册状态：" + (registered ? "已注册" : "未注册（异常！请完整重启服务端）"),
                        registered ? NamedTextColor.GREEN : NamedTextColor.RED);
                return true;
            }
            case "check": {
                if (sender instanceof Player) {
                    describeHeldItem((Player) sender);
                } else {
                    ColorUtil.send(sender, "/" + label + " check 需要在游戏内由玩家执行。", NamedTextColor.RED);
                }
                return true;
            }
            default:
                ColorUtil.send(sender, "未知子命令: " + args[0], NamedTextColor.RED);
                return true;
        }
    }

    /** {@code /gh give [player]} - hands out one ready-to-use hook. */
    private boolean handleGive(CommandSender sender, String label, String[] args) {
        Player target;
        if (args.length >= 2) {
            target = getServer().getPlayerExact(args[1]);
            if (target == null) {
                ColorUtil.send(sender, "找不到在线玩家: " + args[1], NamedTextColor.RED);
                return true;
            }
        } else if (sender instanceof Player) {
            target = (Player) sender;
        } else {
            ColorUtil.send(sender, "控制台请使用 /" + label + " give <玩家>", NamedTextColor.RED);
            return true;
        }

        ItemStack hook = items.createGrapplingHook();
        // Anything that does not fit is dropped at the player's feet instead of
        // vanishing, which is what an admin expects from a give command.
        Map<Integer, ItemStack> leftover = target.getInventory().addItem(hook);
        for (ItemStack rest : leftover.values()) {
            target.getWorld().dropItemNaturally(target.getLocation(), rest);
        }

        if (!target.equals(sender)) {
            ColorUtil.send(target, "你收到了一把钩爪（右键抛出，再右键收回）。", NamedTextColor.GREEN);
        }
        ColorUtil.send(sender, "已给予 " + target.getName() + " 一把钩爪。", NamedTextColor.GREEN);
        return true;
    }

    /**
     * Prints what the server actually sees on the held item plus the player's
     * recipe materials. Built for field reports: "the recipe does not work" and
     * "I am not holding what I think I am holding" look identical in chat.
     */
    private void describeHeldItem(Player player) {
        ItemStack held = player.getInventory().getItemInMainHand();
        if (held == null || held.getType() == Material.AIR) {
            ColorUtil.send(player, "手上没有物品，请握着要检查的物品再执行一次。", NamedTextColor.RED);
        } else if (items.isGrapplingHook(held)) {
            ColorUtil.send(player, "手上物品：钩爪（已识别，可以正常使用）", NamedTextColor.GREEN);
        } else if (held.getType() == Material.FISHING_ROD) {
            ColorUtil.send(player, "手上物品：普通钓鱼竿（未识别为钩爪，可用作合成材料）", NamedTextColor.YELLOW);
        } else {
            ColorUtil.send(player, "手上物品：" + held.getType() + " x" + held.getAmount(), NamedTextColor.AQUA);
        }

        int rods = 0;
        int hooks = 0;
        int string = 0;
        int redstone = 0;
        int diamonds = 0;
        for (ItemStack item : player.getInventory().getContents()) {
            if (item == null) {
                continue;
            }
            if (items.isGrapplingHook(item)) {
                hooks += item.getAmount();
            } else if (item.getType() == Material.FISHING_ROD) {
                rods += item.getAmount();
            } else if (item.getType() == Material.STRING) {
                string += item.getAmount();
            } else if (item.getType() == Material.REDSTONE) {
                redstone += item.getAmount();
            } else if (item.getType() == Material.DIAMOND) {
                diamonds += item.getAmount();
            }
        }
        ColorUtil.send(player, "背包里：普通钓鱼竿 " + rods + "（需要 1），线 " + string
                + "（需要 4），红石 " + redstone + "（需要 2），钻石 " + diamonds + "（需要 2），钩爪 " + hooks,
                NamedTextColor.AQUA);
        ColorUtil.send(player, "钩爪配方：" + "中间 1 根普通钓鱼竿；上下 2 格红石；左右 2 格钻石；四角 4 根线",
                NamedTextColor.GRAY);
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String alias, @NotNull String[] args) {
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            List<String> matches = new ArrayList<>();
            for (String option : Arrays.asList("reload", "give", "info", "check")) {
                if (option.startsWith(prefix)) {
                    matches.add(option);
                }
            }
            return matches;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("give")) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            List<String> names = new ArrayList<>();
            for (Player online : getServer().getOnlinePlayers()) {
                if (online.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    names.add(online.getName());
                }
            }
            return names;
        }
        return List.of();
    }
}
