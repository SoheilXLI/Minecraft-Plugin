package ir.soheil.ah;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

final class Menu implements InventoryHolder {
    enum Type { SHOP, PICK, PRICE }

    record Listing(String id, String seller, long price) {}

    final Type type;
    final Inventory inventory;
    final Map<Integer, Listing> listings = new HashMap<>();
    int page;
    int sourceSlot;
    long price = 100;
    ItemStack source;

    Menu(Type type, String title) {
        this.type = type;
        this.inventory = Bukkit.createInventory(this, 54, text(title, NamedTextColor.DARK_PURPLE));
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }

    static Component text(String value, NamedTextColor color) {
        return Component.text(value, color).decoration(TextDecoration.ITALIC, false);
    }

    static ItemStack button(Material material, String name, NamedTextColor color, String... lines) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(text(name, color));
        meta.lore(java.util.Arrays.stream(lines).map(line -> text(line, NamedTextColor.GRAY)).toList());
        item.setItemMeta(meta);
        return item;
    }

    void fill(int from, int to) {
        ItemStack pane = button(Material.BLACK_STAINED_GLASS_PANE, " ", NamedTextColor.BLACK);
        for (int slot = from; slot < to; slot++) {
            inventory.setItem(slot, pane);
        }
    }

    void set(int slot, Material material, String name, NamedTextColor color, String... lines) {
        inventory.setItem(slot, button(material, name, color, lines));
    }

    static ItemStack withLore(ItemStack original, List<Component> extra) {
        ItemStack item = original.clone();
        ItemMeta meta = item.getItemMeta();
        List<Component> lore = new java.util.ArrayList<>();
        if (meta.lore() != null) {
            lore.addAll(meta.lore());
        }
        lore.addAll(extra);
        meta.lore(lore);
        item.setItemMeta(meta);
        return item;
    }
}
