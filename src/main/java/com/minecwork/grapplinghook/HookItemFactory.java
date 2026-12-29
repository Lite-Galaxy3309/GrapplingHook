package com.minecwork.grapplinghook;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.List;

/**
 * Creates and recognises the grappling hook item.
 *
 * <p>The hook is a plain vanilla {@link Material#FISHING_ROD} carrying a
 * namespaced-key tag in its {@link PersistentDataContainer}. That keeps the
 * inventory icon and the recipe book familiar, while "is this one of ours?" stays
 * a cheap NBT-backed check instead of a fragile display-name comparison - which
 * matters a lot here, because the recipe's centre ingredient is a fishing rod too
 * and an untagged rod must never match as a finished hook.</p>
 */
public final class HookItemFactory {

    /** Item model data, so a resource pack can give the hook its own model. */
    private static final int HOOK_MODEL_DATA = 10003;

    private final NamespacedKey hookKey;

    public HookItemFactory(Plugin plugin) {
        this.hookKey = new NamespacedKey(plugin, "grappling_hook");
    }

    public NamespacedKey hookKey() {
        return hookKey;
    }

    /**
     * One grappling hook: an unbreakable fishing rod that is tagged as our item.
     *
     * <p>Unbreakable on purpose - the hook never spends durability, and the hidden
     * Unbreaking enchantment only exists to give the item the enchantment glint
     * that marks it as special.</p>
     */
    public ItemStack createGrapplingHook() {
        ItemStack item = new ItemStack(Material.FISHING_ROD);
        ItemMeta meta = item.getItemMeta();

        meta.displayName(Component.text("钩爪")
                .color(NamedTextColor.AQUA)
                .decoration(TextDecoration.ITALIC, false));

        List<Component> lore = new ArrayList<>(4);
        lore.add(ColorUtil.loreLine("右键：朝准星方向抛出钩爪（抛物线飞行）", NamedTextColor.GRAY));
        lore.add(ColorUtil.loreLine("命中方块/生物后把自己拉过去", NamedTextColor.GRAY));
        lore.add(ColorUtil.loreLine("再右键 / 潜行：松开；飞满距离上限未命中则收回", NamedTextColor.GRAY));
        lore.add(ColorUtil.loreLine("落地不摔伤；距离/重力/拉力/冷却见 config.yml", NamedTextColor.DARK_GRAY));
        meta.lore(lore);

        meta.setCustomModelData(HOOK_MODEL_DATA);
        meta.setUnbreakable(true);
        meta.addItemFlags(ItemFlag.HIDE_UNBREAKABLE, ItemFlag.HIDE_ENCHANTS);
        // Unbreaking is legal on a fishing rod, so the safe call is enough here.
        meta.addEnchant(Enchantment.DURABILITY, 1, true);
        meta.getPersistentDataContainer().set(hookKey, PersistentDataType.BYTE, (byte) 1);

        item.setItemMeta(meta);
        return item;
    }

    /** Whether the stack is one of our grappling hooks. */
    public boolean isGrapplingHook(ItemStack item) {
        if (item == null || item.getType() != Material.FISHING_ROD || !item.hasItemMeta()) {
            return false;
        }
        ItemMeta meta = item.getItemMeta();
        if (meta == null) {
            return false;
        }
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        return pdc.has(hookKey, PersistentDataType.BYTE);
    }
}
