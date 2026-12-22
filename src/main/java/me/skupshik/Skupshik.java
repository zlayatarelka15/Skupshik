package me.skupshik;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;

public final class Skupshik extends JavaPlugin implements Listener {

    private record Category(String id, String name, Material icon, Map<Material, Double> prices) {}

    /** Меню плагина. category == null означает главное меню. */
    private static final class Menu implements InventoryHolder {
        final Category category;
        Inventory inventory;
        Menu(Category category) { this.category = category; }
        @Override public Inventory getInventory() { return inventory; }
    }

    private final Map<String, Category> categories = new LinkedHashMap<>();
    private BukkitTask autoTask;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        load();
        getServer().getPluginManager().registerEvents(this, this);
    }

    private void load() {
        reloadConfig();
        categories.clear();
        ConfigurationSection root = getConfig().getConfigurationSection("categories");
        if (root != null) {
            for (String id : root.getKeys(false)) {
                ConfigurationSection section = root.getConfigurationSection(id);
                if (section == null) continue;
                Map<Material, Double> prices = new LinkedHashMap<>();
                ConfigurationSection items = section.getConfigurationSection("items");
                if (items != null) {
                    for (String key : items.getKeys(false)) {
                        Material material = Material.matchMaterial(key);
                        double price = items.getDouble(key);
                        if (material == null || !material.isItem() || material.isAir() || price <= 0) {
                            getLogger().warning("Пропущен предмет: " + id + "." + key);
                        } else if (prices.size() < 45) {
                            prices.put(material, price);
                        }
                    }
                }
                Material icon = Material.matchMaterial(section.getString("icon", "CHEST"));
                if (icon == null || !icon.isItem() || icon.isAir()) icon = Material.CHEST;
                categories.put(id, new Category(id, section.getString("name", id), icon, prices));
            }
        }
        if (autoTask != null) autoTask.cancel();
        long interval = Math.max(10, getConfig().getLong("auto-interval", 40));
        autoTask = getServer().getScheduler().runTaskTimer(this, this::autoSell, interval, interval);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (command.getName().equalsIgnoreCase("skupshikreload")) {
            // Закрываем открытые меню, чтобы в них не остались старые цены
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getOpenInventory().getTopInventory().getHolder() instanceof Menu) p.closeInventory();
            }
            load();
            sender.sendMessage(Component.text("Конфиг скупщика перезагружен", NamedTextColor.GREEN));
        } else if (sender instanceof Player player) {
            openMain(player);
        } else {
            sender.sendMessage("Только для игроков");
        }
        return true;
    }

    // ---------- Меню ----------

    private void openMain(Player player) {
        Menu menu = new Menu(null);
        menu.inventory = Bukkit.createInventory(menu, 27, Component.text("Скупщик"));
        int slot = 11;
        for (Category c : categories.values()) {
            if (slot > 15) break;
            String auto = isAuto(player, c) ? "включена" : "выключена";
            menu.inventory.setItem(slot, button(c.icon(), c.name(), NamedTextColor.GOLD,
                    "Автоскупка: " + auto, "Нажмите, чтобы открыть"));
            slot += 2;
        }
        player.openInventory(menu.inventory);
    }

    private void openCategory(Player player, Category c) {
        Menu menu = new Menu(c);
        menu.inventory = Bukkit.createInventory(menu, 54, Component.text(c.name()));
        int slot = 0;
        for (Map.Entry<Material, Double> e : c.prices().entrySet()) {
            ItemStack icon = new ItemStack(e.getKey());
            ItemMeta meta = icon.getItemMeta();
            meta.lore(List.of(
                    line("Цена: " + money(e.getValue()) + " за шт.", NamedTextColor.GREEN),
                    line("ЛКМ: продать всё", NamedTextColor.GRAY),
                    line("ПКМ: продать 1 шт.", NamedTextColor.GRAY)));
            icon.setItemMeta(meta);
            menu.inventory.setItem(slot++, icon);
        }
        boolean auto = isAuto(player, c);
        menu.inventory.setItem(45, button(Material.ARROW, "Назад", NamedTextColor.YELLOW));
        menu.inventory.setItem(49, button(Material.EMERALD_BLOCK, "Продать всю категорию", NamedTextColor.GREEN));
        menu.inventory.setItem(53, button(auto ? Material.LIME_DYE : Material.GRAY_DYE,
                "Автоскупка: " + (auto ? "ВКЛ" : "ВЫКЛ"), auto ? NamedTextColor.GREEN : NamedTextColor.RED,
                "Нажмите, чтобы переключить"));
        player.openInventory(menu.inventory);
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (event.getClickedInventory() != event.getView().getTopInventory()) return;
        if (!event.isLeftClick() && !event.isRightClick()) return;

        int slot = event.getRawSlot();
        boolean right = event.isRightClick();
        // Открывать инвентарь внутри события клика небезопасно, поэтому на следующий тик
        getServer().getScheduler().runTask(this, () -> {
            if (player.getOpenInventory().getTopInventory().getHolder() != menu) return;
            handle(player, menu.category, slot, right);
        });
    }

    private void handle(Player player, Category c, int slot, boolean right) {
        if (c == null) {
            int index = (slot - 11) / 2;
            if (slot >= 11 && slot <= 15 && (slot - 11) % 2 == 0 && index < categories.size()) {
                openCategory(player, new ArrayList<>(categories.values()).get(index));
            }
            return;
        }
        if (slot == 45) {
            openMain(player);
        } else if (slot == 49) {
            if (sell(player, c.prices(), Integer.MAX_VALUE) == 0) {
                player.sendMessage(Component.text("Нечего продавать", NamedTextColor.RED));
            }
        } else if (slot == 53) {
            if (!player.hasPermission("skupshik.auto")) {
                player.sendMessage(Component.text("Нет прав на автоскупку", NamedTextColor.RED));
                return;
            }
            var data = player.getPersistentDataContainer();
            if (isAuto(player, c)) data.remove(key(c));
            else data.set(key(c), PersistentDataType.BYTE, (byte) 1);
            openCategory(player, c);
        } else if (slot >= 0 && slot < c.prices().size()) {
            Material material = new ArrayList<>(c.prices().keySet()).get(slot);
            if (sell(player, Map.of(material, c.prices().get(material)), right ? 1 : Integer.MAX_VALUE) == 0) {
                player.sendMessage(Component.text("У вас нет этого предмета", NamedTextColor.RED));
            }
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof Menu) event.setCancelled(true);
    }

    // ---------- Продажа ----------

    /** Продаёт только обычные предметы (без имени, чар и т.п.). Возвращает полученную сумму. */
    private double sell(Player player, Map<Material, Double> prices, int limit) {
        if (player.getGameMode() == GameMode.CREATIVE) return 0;
        RegisteredServiceProvider<Economy> provider = getServer().getServicesManager().getRegistration(Economy.class);
        if (provider == null) {
            getLogger().warning("Нет плагина экономики (например, EssentialsX)");
            return 0;
        }
        PlayerInventory inv = player.getInventory();
        ItemStack[] contents = inv.getStorageContents(); // без брони и второй руки
        Map<Integer, Integer> taken = new HashMap<>();
        double total = 0;
        int count = 0;
        for (int i = 0; i < contents.length && count < limit; i++) {
            ItemStack item = contents[i];
            if (item == null) continue;
            Double price = prices.get(item.getType());
            if (price == null || !item.isSimilar(new ItemStack(item.getType()))) continue;
            int amount = Math.min(item.getAmount(), limit - count);
            taken.put(i, amount);
            count += amount;
            total += price * amount;
        }
        if (count == 0 || !provider.getProvider().depositPlayer(player, total).transactionSuccess()) return 0;
        taken.forEach((i, amount) -> {
            ItemStack item = contents[i];
            item.setAmount(item.getAmount() - amount);
            inv.setItem(i, item.getAmount() > 0 ? item : null);
        });
        player.sendActionBar(Component.text("Продано " + count + " шт. за " + money(total), NamedTextColor.GREEN));
        return total;
    }

    private void autoSell() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (!player.hasPermission("skupshik.auto") || player.isDead()) continue;
            Map<Material, Double> prices = new HashMap<>();
            for (Category c : categories.values()) {
                if (isAuto(player, c)) prices.putAll(c.prices());
            }
            if (!prices.isEmpty()) sell(player, prices, Integer.MAX_VALUE);
        }
    }

    // ---------- Вспомогательное ----------

    private NamespacedKey key(Category c) {
        return new NamespacedKey(this, "auto_" + c.id().toLowerCase(Locale.ROOT));
    }

    private boolean isAuto(Player player, Category c) {
        return player.getPersistentDataContainer().has(key(c), PersistentDataType.BYTE);
    }

    private static String money(double value) {
        return String.format(Locale.US, "%.2f$", value);
    }

    private static Component line(String text, NamedTextColor color) {
        return Component.text(text, color).decoration(TextDecoration.ITALIC, false);
    }

    private static ItemStack button(Material material, String name, NamedTextColor color, String... lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(line(name, color));
        meta.lore(Arrays.stream(lore).map(s -> line(s, NamedTextColor.GRAY)).toList());
        item.setItemMeta(meta);
        return item;
    }
}
