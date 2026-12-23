package de.smpcore;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.block.CreatureSpawner;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

class Market implements Listener, CommandExecutor {

    static class View implements InventoryHolder {
        final boolean orders;
        final int page;
        final Map<Integer, String> ids = new HashMap<>();
        Inventory inv;
        View(boolean orders, int page) {
            this.orders = orders;
            this.page = page;
            inv = Bukkit.createInventory(this, 54,
                Component.text((orders ? "Orders" : "Auktionshaus") + " - Seite " + (page + 1)));
        }
        public Inventory getInventory() { return inv; }
    }

    private final SmpCore core;
    private final NamespacedKey spawnerKey;

    Market(SmpCore core) {
        this.core = core;
        spawnerKey = new NamespacedKey(core, "spawner");
        for (String c : List.of("ah", "order", "shards", "crate", "spawner"))
            core.getCommand(c).setExecutor(this);
        core.getServer().getPluginManager().registerEvents(this, core);
        // Shards fürs Online-Sein
        core.getServer().getScheduler().runTaskTimer(core, () -> Bukkit.getOnlinePlayers()
            .forEach(p -> addShards(p, core.getConfig().getInt("shards-per-minute"))), 1200, 1200);
    }

    private void addShards(Player p, int n) {
        String key = "shards." + p.getUniqueId();
        core.data.set(key, core.data.getInt(key) + n);
    }

    private void pay(UUID id, double amount) { core.setBal(id, core.bal(id) + amount); }

    private int count(String section, UUID owner) {
        ConfigurationSection s = core.data.getConfigurationSection(section);
        if (s == null) return 0;
        return (int) s.getKeys(false).stream()
            .filter(k -> owner.toString().equals(s.getString(k + ".owner"))).count();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] a) {
        if (!(sender instanceof Player p)) return true;
        UUID id = p.getUniqueId();
        switch (cmd.getName()) {
            case "ah" -> {
                if (a.length == 0) open(p, false, 0);
                else if (a.length == 2 && a[0].equalsIgnoreCase("sell")) {
                    double price = SmpCore.parse(a[1]);
                    ItemStack hand = p.getInventory().getItemInMainHand();
                    if (price < 0 || hand.getType().isAir()) SmpCore.err(p, "Halte ein Item und gib einen Preis an.");
                    else if (count("ah", id) >= core.getConfig().getInt("max-listings")) SmpCore.err(p, "Zu viele Angebote.");
                    else {
                        String path = "ah." + UUID.randomUUID();
                        core.data.set(path + ".owner", id.toString());
                        core.data.set(path + ".price", price);
                        core.data.set(path + ".item", hand.clone());
                        p.getInventory().setItemInMainHand(null);
                        SmpCore.ok(p, "Angeboten für " + SmpCore.fmt(price));
                    }
                } else SmpCore.err(p, "/ah oder /ah sell <Preis>");
            }
            case "order" -> {
                if (a.length == 0) open(p, true, 0);
                else if (a.length == 1 && a[0].equalsIgnoreCase("claim")) claim(p);
                else if (a.length == 3) {
                    Material m = Material.matchMaterial(a[0]);
                    double each = SmpCore.parse(a[2]);
                    int amount;
                    try { amount = Integer.parseInt(a[1]); } catch (NumberFormatException e) { amount = 0; }
                    if (m == null || !m.isItem() || m.isAir() || amount < 1 || amount > 3456 || each < 0)
                        SmpCore.err(p, "Item, Menge (1-3456) oder Preis ungültig.");
                    else if (count("orders", id) >= core.getConfig().getInt("max-listings")) SmpCore.err(p, "Zu viele Orders.");
                    else if (core.bal(id) < each * amount) SmpCore.err(p, "Zu wenig Geld.");
                    else {
                        pay(id, -each * amount);
                        String path = "orders." + UUID.randomUUID();
                        core.data.set(path + ".owner", id.toString());
                        core.data.set(path + ".price", each);
                        core.data.set(path + ".type", m.name());
                        core.data.set(path + ".left", amount);
                        SmpCore.ok(p, "Order erstellt.");
                    }
                } else SmpCore.err(p, "/order, /order claim oder /order <Item> <Menge> <Preis pro Stück>");
            }
            case "shards" -> SmpCore.ok(p, "Shards: " + core.data.getInt("shards." + id));
            case "crate" -> crate(p);
            case "spawner" -> {
                ConfigurationSection s = core.getConfig().getConfigurationSection("spawners");
                String type = a.length == 1 ? a[0].toUpperCase(Locale.ROOT) : "";
                if (s == null || !s.getKeys(false).contains(type)) {
                    SmpCore.ok(p, "/spawner <Typ>");
                    if (s != null) s.getKeys(false).forEach(k -> SmpCore.ok(p, k + ": " + SmpCore.fmt(s.getDouble(k))));
                } else if (core.bal(id) < s.getDouble(type)) SmpCore.err(p, "Zu wenig Geld.");
                else {
                    pay(id, -s.getDouble(type));
                    core.give(p, spawnerItem(type));
                    SmpCore.ok(p, "Spawner gekauft.");
                }
            }
        }
        return true;
    }

    private void claim(Player p) {
        String key = "claim." + p.getUniqueId();
        List<?> list = core.data.getList(key, List.of());
        core.data.set(key, null);
        for (Object o : list) if (o instanceof ItemStack i) core.give(p, i);
        SmpCore.ok(p, list.isEmpty() ? "Nichts abzuholen." : "Items abgeholt.");
    }

    private void open(Player p, boolean orders, int page) {
        ConfigurationSection s = core.data.getConfigurationSection(orders ? "orders" : "ah");
        List<String> keys = s == null ? List.of() : new ArrayList<>(s.getKeys(false));
        page = Math.max(0, Math.min(page, (keys.size() - 1) / 45));
        View v = new View(orders, page);
        for (int slot = 0; slot < 45 && page * 45 + slot < keys.size(); slot++) {
            String k = keys.get(page * 45 + slot);
            ItemStack item = orders
                ? new ItemStack(Material.valueOf(s.getString(k + ".type")))
                : s.getItemStack(k + ".item").clone();
            boolean own = p.getUniqueId().toString().equals(s.getString(k + ".owner"));
            ItemMeta meta = item.getItemMeta();
            List<Component> lore = meta.hasLore() ? new ArrayList<>(meta.lore()) : new ArrayList<>();
            lore.add(Component.text("Preis" + (orders ? " pro Stück: " : ": ") + SmpCore.fmt(s.getDouble(k + ".price")), NamedTextColor.GREEN));
            if (orders) lore.add(Component.text("Gesucht: " + s.getInt(k + ".left"), NamedTextColor.GRAY));
            lore.add(Component.text(own ? "Klick: abbrechen" : orders ? "Klick: liefern" : "Klick: kaufen", NamedTextColor.YELLOW));
            meta.lore(lore);
            item.setItemMeta(meta);
            v.inv.setItem(slot, item);
            v.ids.put(slot, k);
        }
        v.inv.setItem(45, named(Material.ARROW, "Zurück"));
        v.inv.setItem(53, named(Material.ARROW, "Weiter"));
        p.openInventory(v.inv);
    }

    private static ItemStack named(Material m, String name) {
        ItemStack i = new ItemStack(m);
        ItemMeta meta = i.getItemMeta();
        meta.displayName(Component.text(name));
        i.setItemMeta(meta);
        return i;
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof View v)) return;
        e.setCancelled(true);
        if (e.getClickedInventory() != v.inv || !(e.getClick() == ClickType.LEFT || e.getClick() == ClickType.RIGHT)) return;
        Player p = (Player) e.getWhoClicked();
        int slot = e.getSlot();
        String k = v.ids.get(slot);
        if (k != null) {
            if (v.orders) order(p, "orders." + k); else auction(p, "ah." + k);
        } else if (slot != 45 && slot != 53) return;
        int page = slot == 45 ? v.page - 1 : slot == 53 ? v.page + 1 : v.page;
        core.getServer().getScheduler().runTask(core, () -> open(p, v.orders, page));
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof View) e.setCancelled(true);
    }

    private void auction(Player p, String path) {
        if (!core.data.contains(path)) { SmpCore.err(p, "Schon weg."); return; }
        UUID owner = UUID.fromString(core.data.getString(path + ".owner"));
        double price = core.data.getDouble(path + ".price");
        ItemStack item = core.data.getItemStack(path + ".item");
        if (!owner.equals(p.getUniqueId())) {
            if (core.bal(p.getUniqueId()) < price) { SmpCore.err(p, "Zu wenig Geld."); return; }
            pay(p.getUniqueId(), -price);
            pay(owner, price);
        }
        core.data.set(path, null);
        core.give(p, item);
    }

    private void order(Player p, String path) {
        if (!core.data.contains(path)) { SmpCore.err(p, "Schon weg."); return; }
        UUID owner = UUID.fromString(core.data.getString(path + ".owner"));
        double each = core.data.getDouble(path + ".price");
        int left = core.data.getInt(path + ".left");
        if (owner.equals(p.getUniqueId())) {
            pay(owner, each * left);
            core.data.set(path, null);
            SmpCore.ok(p, "Order abgebrochen, Geld zurück.");
            return;
        }
        Material m = Material.valueOf(core.data.getString(path + ".type"));
        List<Object> claim = new ArrayList<>(core.data.getList("claim." + owner, List.of()));
        ItemStack[] inv = p.getInventory().getStorageContents();
        int done = 0;
        for (int i = 0; i < inv.length && done < left; i++) {
            ItemStack it = inv[i];
            if (it == null || it.getType() != m || it.hasItemMeta()) continue;
            int n = Math.min(it.getAmount(), left - done);
            claim.add(new ItemStack(m, n));
            it.setAmount(it.getAmount() - n);
            done += n;
        }
        if (done == 0) { SmpCore.err(p, "Du hast keine passenden Items."); return; }
        p.getInventory().setStorageContents(inv);
        core.data.set("claim." + owner, claim);
        pay(p.getUniqueId(), each * done);
        if (done == left) core.data.set(path, null);
        else core.data.set(path + ".left", left - done);
        SmpCore.ok(p, done + " geliefert für " + SmpCore.fmt(each * done));
    }

    private void crate(Player p) {
        int cost = core.getConfig().getInt("crate-cost");
        int have = core.data.getInt("shards." + p.getUniqueId());
        if (have < cost) { SmpCore.err(p, "Du brauchst " + cost + " Shards (du hast " + have + ")."); return; }
        addShards(p, -cost);
        List<String> rewards = core.getConfig().getStringList("crate-rewards");
        String[] r = rewards.get(ThreadLocalRandom.current().nextInt(rewards.size())).split(":");
        int n = Integer.parseInt(r[1]);
        if (r[0].equals("MONEY")) pay(p.getUniqueId(), n);
        else core.give(p, new ItemStack(Material.valueOf(r[0]), n));
        SmpCore.ok(p, "Crate: " + n + "x " + r[0]);
    }

    private ItemStack spawnerItem(String type) {
        ItemStack i = named(Material.SPAWNER, type + " Spawner");
        ItemMeta meta = i.getItemMeta();
        meta.getPersistentDataContainer().set(spawnerKey, PersistentDataType.STRING, type);
        i.setItemMeta(meta);
        return i;
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        ItemMeta meta = e.getItemInHand().getItemMeta();
        if (meta == null) return;
        String type = meta.getPersistentDataContainer().get(spawnerKey, PersistentDataType.STRING);
        if (type == null || !(e.getBlockPlaced().getState() instanceof CreatureSpawner s)) return;
        s.setSpawnedType(EntityType.valueOf(type));
        s.getPersistentDataContainer().set(spawnerKey, PersistentDataType.STRING, type);
        s.update();
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onBreak(BlockBreakEvent e) {
        if (!(e.getBlock().getState() instanceof CreatureSpawner s)) return;
        String type = s.getPersistentDataContainer().get(spawnerKey, PersistentDataType.STRING);
        if (type == null || !e.getPlayer().getInventory().getItemInMainHand().containsEnchantment(Enchantment.SILK_TOUCH)) return;
        e.setExpToDrop(0);
        e.getBlock().getWorld().dropItemNaturally(e.getBlock().getLocation(), spawnerItem(type));
    }
}
