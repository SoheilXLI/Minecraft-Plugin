package ir.soheil.ah;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

public final class AuctionPlugin extends JavaPlugin implements Listener {
    private static final long MAX_PRICE = 1_000_000_000_000L;

    private final Set<String> inFlight = new HashSet<>();
    private final Set<UUID> busy = new HashSet<>();
    private Api api;
    private File pendingFile;
    private YamlConfiguration pending;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        api = new Api(this, getConfig().getString("api-url", ""), getConfig().getString("api-key", ""));
        pendingFile = new File(getDataFolder(), "pending.yml");
        pending = new YamlConfiguration();
        if (pendingFile.exists()) {
            try {
                pending.load(pendingFile);
            } catch (Exception error) {
                throw new IllegalStateException("pending.yml is damaged, fix it before starting", error);
            }
        }
        getServer().getPluginManager().registerEvents(this, this);
        Bukkit.getOnlinePlayers().forEach(this::register);
        Bukkit.getScheduler().runTaskTimer(this, this::processPending, 20L, 100L);
    }

    @Override
    public void onDisable() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.getOpenInventory().getTopInventory().getHolder() instanceof Menu) {
                player.closeInventory();
            }
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        register(event.getPlayer());
    }

    private void register(Player player) {
        JsonObject body = new JsonObject();
        body.addProperty("uuid", player.getUniqueId().toString());
        body.addProperty("name", player.getName());
        api.post("/players/join", body, reply -> {
            if (reply.ok() && player.isOnline()) {
                collect(player);
            }
        });
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Players only.");
            return true;
        }
        if (command.getName().equals("ah--soheil")) {
            collect(player);
            openShop(player, 0);
            return true;
        }
        if (!getConfig().getBoolean("allow-admin-add")) {
            message(player, "This test command is disabled.", NamedTextColor.RED);
            return true;
        }
        long amount = 0;
        if (args.length == 1) {
            try {
                amount = Long.parseLong(args[0]);
            } catch (NumberFormatException ignored) {
                amount = 0;
            }
        }
        if (amount < 1 || amount > MAX_PRICE) {
            message(player, "Usage: /admin-add <1 - " + money(MAX_PRICE) + ">", NamedTextColor.RED);
            return true;
        }
        JsonObject body = new JsonObject();
        body.addProperty("uuid", player.getUniqueId().toString());
        body.addProperty("amount", amount);
        api.post("/admin/add", body, reply -> {
            if (reply.ok()) {
                message(player, "Balance: " + money(reply.body().get("balance").getAsLong()), NamedTextColor.GREEN);
            } else {
                fail(player, reply);
                register(player);
            }
        });
        return true;
    }

    private void openShop(Player player, int page) {
        api.get("/shop/" + player.getUniqueId() + "?page=" + page, reply -> {
            if (!player.isOnline()) {
                return;
            }
            if (!reply.ok()) {
                fail(player, reply);
                register(player);
                return;
            }
            Menu menu = new Menu(Menu.Type.SHOP, "Soheil Auction House");
            menu.page = reply.body().get("page").getAsInt();
            int pages = reply.body().get("pages").getAsInt();
            menu.fill(45, 54);
            int slot = 0;
            for (JsonElement element : reply.body().getAsJsonArray("listings")) {
                JsonObject row = element.getAsJsonObject();
                Menu.Listing listing = new Menu.Listing(
                        row.get("id").getAsString(),
                        row.get("seller").getAsString(),
                        row.get("price").getAsLong());
                boolean own = listing.seller().equals(player.getUniqueId().toString());
                try {
                    menu.inventory.setItem(slot, Menu.withLore(decode(row.get("item").getAsString()), List.of(
                            Menu.text("Price: " + money(listing.price()), NamedTextColor.GOLD),
                            Menu.text("Seller: " + row.get("seller_name").getAsString(), NamedTextColor.AQUA),
                            Menu.text(own ? "Left click to take back" : "Left click to buy", NamedTextColor.GREEN))));
                    menu.listings.put(slot, listing);
                    slot++;
                } catch (RuntimeException error) {
                    getLogger().warning("Unreadable listing " + listing.id());
                }
            }
            if (menu.page > 0) {
                menu.set(45, Material.ARROW, "Previous page", NamedTextColor.YELLOW);
            }
            menu.set(47, Material.CHEST, "Sell an item", NamedTextColor.GREEN,
                    "Or right click any item in your inventory");
            menu.set(49, Material.GOLD_INGOT,
                    "Balance: " + money(reply.body().get("balance").getAsLong()), NamedTextColor.GOLD,
                    "Page " + (menu.page + 1) + " / " + pages);
            menu.set(51, Material.CLOCK, "Refresh", NamedTextColor.AQUA);
            if (menu.page + 1 < pages) {
                menu.set(53, Material.ARROW, "Next page", NamedTextColor.YELLOW);
            }
            player.openInventory(menu.inventory);
        });
    }

    private void openPicker(Player player) {
        Menu menu = new Menu(Menu.Type.PICK, "Right click an item to sell");
        menu.fill(36, 54);
        ItemStack[] contents = player.getInventory().getStorageContents();
        for (int slot = 0; slot < contents.length && slot < 36; slot++) {
            menu.inventory.setItem(slot, contents[slot]);
        }
        menu.set(49, Material.ARROW, "Back to shop", NamedTextColor.YELLOW);
        player.openInventory(menu.inventory);
    }

    private void openPrice(Player player, int sourceSlot) {
        ItemStack[] contents = player.getInventory().getStorageContents();
        if (sourceSlot < 0 || sourceSlot >= contents.length) {
            return;
        }
        ItemStack item = contents[sourceSlot];
        if (item == null || item.getType().isAir()) {
            return;
        }
        Menu menu = new Menu(Menu.Type.PRICE, "Set your price");
        menu.sourceSlot = sourceSlot;
        menu.source = item.clone();
        menu.fill(0, 54);
        menu.inventory.setItem(13, menu.source.clone());
        menu.set(29, Material.RED_CONCRETE, "-1000", NamedTextColor.RED);
        menu.set(30, Material.RED_TERRACOTTA, "-100", NamedTextColor.RED);
        menu.set(32, Material.LIME_TERRACOTTA, "+100", NamedTextColor.GREEN);
        menu.set(33, Material.LIME_CONCRETE, "+1000", NamedTextColor.GREEN);
        menu.set(47, Material.BARRIER, "Cancel", NamedTextColor.RED);
        updatePrice(menu);
        player.openInventory(menu.inventory);
    }

    private void updatePrice(Menu menu) {
        menu.set(31, Material.GOLD_BLOCK, "Price: " + money(menu.price), NamedTextColor.GOLD);
        menu.set(51, Material.EMERALD_BLOCK, "Confirm invoice", NamedTextColor.GREEN,
                "Amount: " + menu.source.getAmount(),
                "Total price: " + money(menu.price));
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof Menu) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof Menu menu)) {
            return;
        }
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || event.getClickedInventory() == null) {
            return;
        }
        ClickType click = event.getClick();
        if (click != ClickType.LEFT && click != ClickType.RIGHT) {
            return;
        }
        boolean top = event.getClickedInventory() == event.getView().getTopInventory();
        int slot = event.getSlot();
        Bukkit.getScheduler().runTask(this, () -> {
            if (player.isOnline() && player.getOpenInventory().getTopInventory() == menu.inventory) {
                handle(player, menu, click, top, slot);
            }
        });
    }

    private void handle(Player player, Menu menu, ClickType click, boolean top, int slot) {
        if (!top) {
            if (menu.type != Menu.Type.PRICE && click == ClickType.RIGHT) {
                openPrice(player, slot);
            }
            return;
        }
        switch (menu.type) {
            case SHOP -> handleShop(player, menu, click, slot);
            case PICK -> {
                if (slot == 49) {
                    openShop(player, 0);
                } else if (slot < 36 && click == ClickType.RIGHT) {
                    openPrice(player, slot);
                }
            }
            case PRICE -> {
                long change = switch (slot) {
                    case 29 -> -1000;
                    case 30 -> -100;
                    case 32 -> 100;
                    case 33 -> 1000;
                    default -> 0;
                };
                if (change != 0) {
                    menu.price = Math.max(100, Math.min(MAX_PRICE, menu.price + change));
                    updatePrice(menu);
                } else if (slot == 47) {
                    openShop(player, 0);
                } else if (slot == 51) {
                    confirmSale(player, menu);
                }
            }
        }
    }

    private void handleShop(Player player, Menu menu, ClickType click, int slot) {
        if (slot == 45 && menu.page > 0) {
            openShop(player, menu.page - 1);
        } else if (slot == 53 && menu.inventory.getItem(53).getType() == Material.ARROW) {
            openShop(player, menu.page + 1);
        } else if (slot == 47) {
            openPicker(player);
        } else if (slot == 51) {
            collect(player);
            openShop(player, menu.page);
        } else if (click == ClickType.LEFT && menu.listings.containsKey(slot) && busy.add(player.getUniqueId())) {
            trade(player, menu.listings.get(slot), menu.page);
        }
    }

    private void trade(Player player, Menu.Listing listing, int page) {
        UUID id = player.getUniqueId();
        boolean own = listing.seller().equals(id.toString());
        JsonObject body = new JsonObject();
        body.addProperty(own ? "seller" : "buyer", id.toString());
        api.post("/listings/" + listing.id() + (own ? "/cancel" : "/buy"), body, reply -> {
            busy.remove(id);
            if (!player.isOnline()) {
                return;
            }
            if (reply.ok()) {
                player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1f);
                message(player, own ? "Listing removed." : "Purchased for " + money(listing.price()), NamedTextColor.GREEN);
                if (!own) {
                    Player seller = Bukkit.getPlayer(UUID.fromString(listing.seller()));
                    if (seller != null) {
                        message(seller, player.getName() + " bought your item for " + money(listing.price()), NamedTextColor.GOLD);
                    }
                }
            } else {
                fail(player, reply);
            }
            collect(player);
            if (player.getOpenInventory().getTopInventory().getHolder() instanceof Menu) {
                openShop(player, page);
            }
        });
    }

    private void confirmSale(Player player, Menu menu) {
        ItemStack current = player.getInventory().getItem(menu.sourceSlot);
        if (current == null || !current.equals(menu.source)) {
            message(player, "Your item changed. Try again.", NamedTextColor.RED);
            player.closeInventory();
            return;
        }
        String encoded = Base64.getEncoder().encodeToString(current.serializeAsBytes());
        if (encoded.length() > 1_000_000) {
            message(player, "This item holds too much data to sell.", NamedTextColor.RED);
            return;
        }
        String id = UUID.randomUUID().toString();
        String path = "sell-" + id;
        pending.set(path + ".type", "sell");
        pending.set(path + ".player", player.getUniqueId().toString());
        pending.set(path + ".listing", id);
        pending.set(path + ".item", encoded);
        pending.set(path + ".price", menu.price);
        if (!save()) {
            pending.set(path, null);
            message(player, "Storage error. Nothing was sold.", NamedTextColor.RED);
            return;
        }
        player.getInventory().setItem(menu.sourceSlot, null);
        player.saveData();
        player.closeInventory();
        message(player, "Sending your item to the shop...", NamedTextColor.YELLOW);
        send(path);
    }

    private void collect(Player player) {
        api.get("/deliveries/" + player.getUniqueId(), reply -> {
            if (!reply.ok()) {
                return;
            }
            boolean added = false;
            for (JsonElement element : reply.body().getAsJsonArray("ids")) {
                long delivery = element.getAsLong();
                String path = "claim-" + delivery;
                if (!pending.contains(path)) {
                    pending.set(path + ".type", "claim");
                    pending.set(path + ".player", player.getUniqueId().toString());
                    pending.set(path + ".delivery", delivery);
                    pending.set(path + ".token", UUID.randomUUID().toString());
                    added = true;
                }
            }
            if (added && save()) {
                processPending();
            }
        });
    }

    private void processPending() {
        for (String path : new ArrayList<>(pending.getKeys(false))) {
            send(path);
        }
    }

    private void send(String path) {
        ConfigurationSection entry = pending.getConfigurationSection(path);
        if (entry == null) {
            return;
        }
        String type = entry.getString("type", "");
        String owner = entry.getString("player", "");
        if (type.equals("give")) {
            give(path, entry);
            return;
        }
        if (!inFlight.add(path)) {
            return;
        }
        JsonObject body = new JsonObject();
        if (type.equals("sell")) {
            body.addProperty("id", entry.getString("listing"));
            body.addProperty("seller", owner);
            body.addProperty("item", entry.getString("item"));
            body.addProperty("price", entry.getLong("price"));
            api.post("/listings", body, reply -> {
                inFlight.remove(path);
                Player player = Bukkit.getPlayer(UUID.fromString(owner));
                if (reply.ok()) {
                    pending.set(path, null);
                    save();
                    if (player != null) {
                        message(player, "Your item is now in the shop.", NamedTextColor.GREEN);
                    }
                } else if (reply.rejected()) {
                    pending.set(path + ".type", "give");
                    save();
                    if (player != null) {
                        fail(player, reply);
                    }
                    send(path);
                }
            });
        } else {
            body.addProperty("player", owner);
            body.addProperty("token", entry.getString("token"));
            api.post("/deliveries/" + entry.getLong("delivery") + "/claim", body, reply -> {
                inFlight.remove(path);
                if (reply.ok()) {
                    pending.set(path + ".type", "give");
                    pending.set(path + ".item", reply.body().get("item").getAsString());
                    save();
                    send(path);
                } else if (reply.rejected()) {
                    pending.set(path, null);
                    save();
                }
            });
        }
    }

    private void give(String path, ConfigurationSection entry) {
        Player player = Bukkit.getPlayer(UUID.fromString(entry.getString("player", "")));
        if (player == null || player.isDead()) {
            return;
        }
        ItemStack item;
        try {
            item = decode(entry.getString("item", ""));
        } catch (RuntimeException error) {
            getLogger().warning("Unreadable pending item " + path);
            return;
        }
        int space = 0;
        for (ItemStack slot : player.getInventory().getStorageContents()) {
            if (slot == null || slot.getType().isAir()) {
                space += item.getMaxStackSize();
            } else if (slot.isSimilar(item)) {
                space += Math.max(0, item.getMaxStackSize() - slot.getAmount());
            }
        }
        if (space < item.getAmount()) {
            player.sendActionBar(Menu.text("Free inventory space to receive your item", NamedTextColor.RED));
            return;
        }
        pending.set(path, null);
        if (!save()) {
            pending.set(path + ".type", "give");
            pending.set(path + ".player", player.getUniqueId().toString());
            pending.set(path + ".item", Base64.getEncoder().encodeToString(item.serializeAsBytes()));
            return;
        }
        player.getInventory().addItem(item);
        player.saveData();
        message(player, "Item received.", NamedTextColor.GREEN);
    }

    private boolean save() {
        try {
            Files.createDirectories(getDataFolder().toPath());
            File temporary = new File(getDataFolder(), "pending.tmp");
            Files.writeString(temporary.toPath(), pending.saveToString(), StandardCharsets.UTF_8);
            Files.move(temporary.toPath(), pendingFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException error) {
            getLogger().severe("Cannot save pending.yml: " + error.getMessage());
            return false;
        }
    }

    private static ItemStack decode(String value) {
        return ItemStack.deserializeBytes(Base64.getDecoder().decode(value));
    }

    private static String money(long value) {
        return NumberFormat.getIntegerInstance(Locale.US).format(value) + " coins";
    }

    private static void message(Player player, String value, NamedTextColor color) {
        player.sendMessage(Menu.text("[AH] " + value, color));
    }

    private static void fail(Player player, Api.Reply reply) {
        String value = switch (reply.error()) {
            case "no_money" -> "You do not have enough coins.";
            case "not_available" -> "This item is no longer available.";
            case "listing_limit" -> "You reached the limit of 45 listings.";
            case "unknown_player" -> "Your account is being created, try again.";
            default -> "The shop could not do that right now.";
        };
        message(player, value, NamedTextColor.RED);
    }
}
