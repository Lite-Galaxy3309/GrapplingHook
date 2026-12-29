package com.minecwork.grapplinghook;

import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.inventory.CraftingInventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.plugin.Plugin;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registers the grappling hook recipe and guards it.
 *
 * <pre>
 *   [线] [红石] [线]
 *   [钻石][钓鱼竿][钻石]
 *   [线] [红石] [线]
 * </pre>
 *
 * <p>All eight outer slots are plain vanilla materials, so the vanilla shaped
 * recipe already enforces the layout exactly (the pattern is also left/right
 * symmetric, so the mirror match vanilla adds cannot produce a second valid
 * layout). The one thing a shape cannot express is that the centre rod must be
 * an <em>unconverted</em> fishing rod: a finished hook is itself a fishing rod, so
 * without the extra check a player could recycle hooks into hooks. That check
 * lives in {@link #onPrepareItemCraft} (which blanks the preview and also defeats
 * the recipe-book quick-craft) and again in {@link #onCraftItem} as the final
 * gate.</p>
 */
public final class GrappleRecipe implements Listener {

    private static final char STRING = 'S';
    private static final char REDSTONE = 'R';
    private static final char DIAMOND = 'D';
    private static final char ROD = 'F';

    private static final String REQUIREMENT = "中间 1 根普通钓鱼竿；上下 2 格红石；左右 2 格钻石；四角 4 根线";

    private final Plugin plugin;
    private final HookItemFactory items;

    private NamespacedKey key;

    /**
     * Players already told that this grid cannot craft. Cleared when they leave the
     * crafting screen, so a new attempt gets fresh feedback while assembling the
     * grid does not spam chat.
     */
    private final Set<UUID> warned = ConcurrentHashMap.newKeySet();

    public GrappleRecipe(Plugin plugin, HookItemFactory items) {
        this.plugin = plugin;
        this.items = items;
    }

    /** Adds the recipe to the server (removing a stale copy from a previous load). */
    public void registerRecipes() {
        if (key != null) {
            plugin.getServer().removeRecipe(key);
        }
        key = new NamespacedKey(plugin, "grappling_hook");

        ShapedRecipe recipe = new ShapedRecipe(key, items.createGrapplingHook());
        recipe.shape("SRS", "DFD", "SRS");
        recipe.setIngredient(STRING, Material.STRING);
        recipe.setIngredient(REDSTONE, Material.REDSTONE);
        recipe.setIngredient(DIAMOND, Material.DIAMOND);
        recipe.setIngredient(ROD, Material.FISHING_ROD);

        plugin.getServer().addRecipe(recipe);
    }

    /** The recipe key, so {@code /gh info} can report whether the server really holds it. */
    public NamespacedKey key() {
        return key;
    }

    /** Whether the server currently knows this recipe; {@code false} means it failed to register. */
    public boolean isRegistered() {
        return key != null && plugin.getServer().getRecipe(key) != null;
    }

    /** Blanks the preview when the grid is not the real recipe. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onPrepareItemCraft(PrepareItemCraftEvent event) {
        if (!isOurRecipe(event.getRecipe())) {
            return;
        }
        CraftingInventory matrix = event.getInventory();
        ItemStack[] contents = matrix.getMatrix();

        if (isValidMatrix(contents)) {
            matrix.setResult(items.createGrapplingHook());
            return;
        }

        matrix.setResult(null);
        boolean debug = plugin.getConfig().getBoolean("diagnostics.log-rejected-grids", false);
        if (debug) {
            plugin.getLogger().info("[grid] rejected grappling hook | " + describeGrid(contents));
        }
        if (!plugin.getConfig().getBoolean("diagnostics.warn-on-invalid-grid", true)) {
            return;
        }

        Player player = event.getViewers().isEmpty() ? null
                : (event.getViewers().get(0) instanceof Player ? (Player) event.getViewers().get(0) : null);
        if (player == null || !warned.add(player.getUniqueId())) {
            return;
        }
        ColorUtil.send(player, "【钩爪】配方：" + REQUIREMENT, NamedTextColor.YELLOW);
        String problems = describeProblems(contents);
        if (!problems.isEmpty()) {
            ColorUtil.send(player, "不满足：" + problems, NamedTextColor.RED);
        }
    }

    /** Last line of defence: never let an invalid grid turn into a real item. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onCraftItem(CraftItemEvent event) {
        if (!isOurRecipe(event.getRecipe()) || !(event.getInventory() instanceof CraftingInventory)) {
            return;
        }
        if (!isValidMatrix(((CraftingInventory) event.getInventory()).getMatrix())) {
            event.setCancelled(true);
        }
    }

    /** Forgets per-player hint state when they leave the crafting screen. */
    @EventHandler
    public void onClose(InventoryCloseEvent event) {
        if (event.getPlayer() instanceof Player) {
            warned.remove(event.getPlayer().getUniqueId());
        }
    }

    private boolean isOurRecipe(Recipe recipe) {
        if (key == null || !(recipe instanceof org.bukkit.Keyed)) {
            return false;
        }
        return key.equals(((org.bukkit.Keyed) recipe).getKey());
    }

    /**
     * Corners: string. Top/bottom middle: redstone. Left/right middle: diamond.
     * Centre: a fishing rod that is not already a finished hook.
     */
    private boolean isValidMatrix(ItemStack[] contents) {
        if (contents.length < 9) {
            return false;
        }
        if (!isPlainRod(contents[4])) {
            return false;
        }
        for (int slot : new int[] {1, 7}) {
            if (!isMaterial(contents[slot], Material.REDSTONE)) {
                return false;
            }
        }
        for (int slot : new int[] {3, 5}) {
            if (!isMaterial(contents[slot], Material.DIAMOND)) {
                return false;
            }
        }
        for (int slot : new int[] {0, 2, 6, 8}) {
            if (!isMaterial(contents[slot], Material.STRING)) {
                return false;
            }
        }
        return true;
    }

    private boolean isPlainRod(ItemStack item) {
        if (item == null || item.getType() != Material.FISHING_ROD) {
            return false;
        }
        // A finished hook must not be recyclable into another hook.
        return !items.isGrapplingHook(item);
    }

    private static boolean isMaterial(ItemStack item, Material material) {
        return item != null && item.getType() == material;
    }

    /** Names the slots that fail validation, so the player knows which cell is wrong. */
    private String describeProblems(ItemStack[] contents) {
        StringBuilder builder = new StringBuilder();
        for (int slot = 0; slot < 9; slot++) {
            String problem = describeSlot(contents, slot);
            if (problem == null) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append('；');
            }
            builder.append("第").append(slot + 1).append("格").append(problem);
        }
        return builder.toString();
    }

    private String describeSlot(ItemStack[] contents, int slot) {
        ItemStack item = slot < contents.length ? contents[slot] : null;
        String wanted;
        if (slot == 4) {
            if (item == null) {
                return "空，需要普通钓鱼竿";
            }
            if (item.getType() != Material.FISHING_ROD) {
                return "是" + item.getType() + "，需要普通钓鱼竿";
            }
            if (items.isGrapplingHook(item)) {
                return "放的是成品钩爪，需要一根普通钓鱼竿";
            }
            return null;
        } else if (slot == 1 || slot == 7) {
            wanted = "红石";
        } else if (slot == 3 || slot == 5) {
            wanted = "钻石";
        } else {
            wanted = "线";
        }
        if (item == null) {
            return "空，需要" + wanted;
        }
        if (item.getType() == Material.FISHING_ROD) {
            return "是钓鱼竿，需要" + wanted;
        }
        return "是" + item.getType() + "，需要" + wanted;
    }

    /** Compact one-line dump of the 9 grid slots, for diagnosing field reports. */
    private String describeGrid(ItemStack[] contents) {
        StringBuilder builder = new StringBuilder();
        for (int slot = 0; slot < contents.length; slot++) {
            ItemStack item = contents[slot];
            if (slot > 0) {
                builder.append(' ');
            }
            builder.append(slot).append(':');
            if (item == null) {
                builder.append("empty");
            } else if (items.isGrapplingHook(item)) {
                builder.append("grapplingHook");
            } else {
                builder.append(item.getType()).append('x').append(item.getAmount());
            }
        }
        return builder.toString();
    }
}
