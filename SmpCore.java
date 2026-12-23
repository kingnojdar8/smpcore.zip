package de.smpcore;

import io.papermc.paper.scoreboard.numbers.NumberFormat;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.*;

import java.io.File;
import java.io.IOException;
import java.util.*;

public class SmpCore extends JavaPlugin implements Listener {

    static class Menu implements InventoryHolder {
        final boolean shop;
        Inventory inv;
        Menu(boolean shop, int size, String title) {
            this.shop = shop;
            inv = Bukkit.createInventory(this, size, Component.text(title));
        }
        public Inventory getInventory() { return inv; }
    }

    record Request(UUID from, long expires) {}

    private File file;
    YamlConfiguration data;
    private final Map<UUID, Request> requests = new HashMap<>();
    private final Map<UUID, Long> rtpCooldown = new HashMap<>();
    private final Set<UUID> teleporting = new HashSet<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        file = new File(getDataFolder(), "data.yml");
        data = YamlConfiguration.loadConfiguration(file);
        getServer().getPluginManager().registerEvents(this, this);
        new Market(this);
        getServer().getScheduler().runTaskTimer(this, () -> Bukkit.getOnlinePlayers().forEach(this::sidebar), 20, 40);
        getServer().getScheduler().runTaskTimer(this, this::save, 1200, 1200);
    }

    @Override
    public void onDisable() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getOpenInventory().getTopInventory().getHolder() instanceof Menu m) {
                if (!m.shop) sell(p, m.inv);
                p.closeInventory();
            }
        }
        save();
    }

    private void save() {
        try { data.save(file); }
        catch (IOException e) { getLogger().severe("Speichern fehlgeschlagen: " + e.getMessage()); }
    }

    // ---------- Geld ----------
    double bal(UUID id) { return data.getDouble("money." + id, getConfig().getDouble("start-money")); }
    void setBal(UUID id, double v) { data.set("money." + id, Math.max(0, Math.round(v * 100) / 100.0)); }

    static String fmt(double v) {
        String[] s = {"", "k", "m", "b", "t"};
        int i = 0;
        while (v >= 1000 && i < s.length - 1) { v /= 1000; i++; }
        return "$" + new java.math.BigDecimal(v).setScale(2, java.math.RoundingMode.DOWN).stripTrailingZeros().toPlainString() + s[i];
    }

    // liefert -1 bei ungültiger Eingabe
    static double parse(String s) {
        try {
            s = s.toLowerCase(Locale.ROOT);
            double f = s.endsWith("k") ? 1e3 : s.endsWith("m") ? 1e6 : s.endsWith("b") ? 1e9 : 1;
            if (f != 1) s = s.substring(0, s.length() - 1);
            double v = Math.floor(Double.parseDouble(s) * f * 100) / 100;
            return Double.isFinite(v) && v > 0 && v <= 1e15 ? v : -1;
        } catch (NumberFormatException e) { return -1; }
    }

    static void msg(CommandSender s, String text, NamedTextColor c) { s.sendMessage(Component.text(text, c)); }
    static void ok(CommandSender s, String t) { msg(s, t, NamedTextColor.GREEN); }
    static void err(CommandSender s, String t) { msg(s, t, NamedTextColor.RED); }

    // ---------- Befehle ----------
    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] a) {
        if (!(sender instanceof Player p)) { err(sender, "Nur für Spieler."); return true; }
        UUID id = p.getUniqueId();
        switch (cmd.getName()) {
            case "bal" -> ok(p, "Kontostand: " + fmt(bal(id)));
            case "pay" -> {
                if (a.length != 2) return false;
                Player t = Bukkit.getPlayerExact(a[0]);
                double v = parse(a[1]);
                if (t == null || t == p) err(p, "Spieler nicht gefunden.");
                else if (v < 0 || v > bal(id)) err(p, "Ungültiger Betrag oder zu wenig Geld.");
                else {
                    setBal(id, bal(id) - v);
                    setBal(t.getUniqueId(), bal(t.getUniqueId()) + v);
                    ok(p, fmt(v) + " an " + t.getName() + " gesendet.");
                    ok(t, p.getName() + " hat dir " + fmt(v) + " gesendet.");
                }
            }
            case "eco" -> {
                if (a.length != 3) return false;
                Player t = Bukkit.getPlayerExact(a[1]);
                double v = parse(a[2]);
                if (t == null || v < 0) { err(p, "Spieler oder Betrag ungültig."); return true; }
                double old = bal(t.getUniqueId());
                switch (a[0].toLowerCase(Locale.ROOT)) {
                    case "give" -> setBal(t.getUniqueId(), old + v);
                    case "take" -> setBal(t.getUniqueId(), old - v);
                    case "set" -> setBal(t.getUniqueId(), v);
                    default -> { return false; }
                }
                ok(p, t.getName() + " hat jetzt " + fmt(bal(t.getUniqueId())));
            }
            case "baltop" -> {
                ConfigurationSection m = data.getConfigurationSection("money");
                if (m == null) return true;
                m.getKeys(false).stream()
                    .sorted(Comparator.comparingDouble((String k) -> m.getDouble(k)).reversed())
                    .limit(10)
                    .forEach(k -> ok(p, data.getString("names." + k, "?") + ": " + fmt(m.getDouble(k))));
            }
            case "sell" -> p.openInventory(new Menu(false, 54, "Verkaufen: Items rein, schließen").inv);
            case "worth" -> {
                Material type = p.getInventory().getItemInMainHand().getType();
                double w = getConfig().getDouble("worth." + type.name());
                if (w > 0) ok(p, "Wert pro Stück: " + fmt(w));
                else err(p, "Dieses Item kann nicht verkauft werden.");
            }
            case "shop" -> openShop(p);
            case "bounty" -> {
                if (a.length == 1 && a[0].equalsIgnoreCase("list")) {
                    ConfigurationSection b = data.getConfigurationSection("bounty");
                    if (b != null) b.getKeys(false).forEach(k -> ok(p, data.getString("names." + k, "?") + ": " + fmt(b.getDouble(k))));
                } else if (a.length == 3 && a[0].equalsIgnoreCase("add")) {
                    Player t = Bukkit.getPlayerExact(a[1]);
                    double v = parse(a[2]);
                    if (t == null || t == p || v < 0 || v > bal(id)) { err(p, "Spieler oder Betrag ungültig."); return true; }
                    setBal(id, bal(id) - v);
                    String key = "bounty." + t.getUniqueId();
                    data.set(key, data.getDouble(key) + v);
                    Bukkit.broadcast(Component.text("Kopfgeld auf " + t.getName() + ": " + fmt(data.getDouble(key)), NamedTextColor.GOLD));
                } else return false;
            }
            case "sethome", "home", "delhome" -> {
                String name = a.length > 0 ? a[0].toLowerCase(Locale.ROOT) : "home";
                if (!name.matches("[a-z0-9_]{1,16}")) { err(p, "Ungültiger Name."); return true; }
                String base = "homes." + id;
                if (cmd.getName().equals("sethome")) {
                    ConfigurationSection h = data.getConfigurationSection(base);
                    if (!data.contains(base + "." + name) && h != null && h.getKeys(false).size() >= getConfig().getInt("max-homes")) {
                        err(p, "Maximale Anzahl an Homes erreicht.");
                    } else {
                        data.set(base + "." + name, p.getLocation());
                        ok(p, "Home gesetzt: " + name);
                    }
                } else {
                    Location l = data.getLocation(base + "." + name);
                    if (l == null) err(p, "Home nicht gefunden.");
                    else if (cmd.getName().equals("home")) teleport(p, l);
                    else { data.set(base + "." + name, null); ok(p, "Home gelöscht."); }
                }
            }
            case "setspawn" -> { data.set("spawn", p.getLocation()); ok(p, "Spawn gesetzt."); }
            case "spawn" -> {
                Location l = data.getLocation("spawn");
                teleport(p, l != null ? l : Bukkit.getWorlds().get(0).getSpawnLocation());
            }
            case "rtp" -> rtp(p);
            case "tpa" -> {
                if (a.length != 1) return false;
                Player t = Bukkit.getPlayerExact(a[0]);
                if (t == null || t == p) { err(p, "Spieler nicht gefunden."); return true; }
                requests.put(t.getUniqueId(), new Request(id, System.currentTimeMillis() + 60_000));
                ok(p, "Anfrage gesendet.");
                ok(t, p.getName() + " möchte zu dir. /tpaccept oder /tpdeny");
            }
            case "tpaccept", "tpdeny" -> {
                Request r = requests.remove(id);
                Player from = r == null ? null : Bukkit.getPlayer(r.from());
                if (from == null || r.expires() < System.currentTimeMillis()) err(p, "Keine offene Anfrage.");
                else if (cmd.getName().equals("tpdeny")) err(from, "Anfrage abgelehnt.");
                else teleport(from, p.getLocation());
            }
            case "stats" -> {
                ok(p, "Geld: " + fmt(bal(id)));
                ok(p, "Kills: " + p.getStatistic(Statistic.PLAYER_KILLS) + " | Tode: " + p.getStatistic(Statistic.DEATHS));
            }
        }
        return true;
    }

    // ---------- Teleport ----------
    private void teleport(Player p, Location target) {
        if (!teleporting.add(p.getUniqueId())) { err(p, "Du teleportierst bereits."); return; }
        Location start = p.getLocation();
        double health = p.getHealth();
        int delay = getConfig().getInt("teleport-delay");
        ok(p, "Teleport in " + delay + "s. Nicht bewegen!");
        getServer().getScheduler().runTaskLater(this, () -> {
            teleporting.remove(p.getUniqueId());
            if (!p.isOnline() || p.isDead()) return;
            if (!p.getWorld().equals(start.getWorld()) || p.getLocation().distanceSquared(start) > 1 || p.getHealth() < health) {
                err(p, "Teleport abgebrochen.");
            } else p.teleportAsync(target);
        }, delay * 20L);
    }

    private void rtp(Player p) {
        long now = System.currentTimeMillis();
        if (rtpCooldown.getOrDefault(p.getUniqueId(), 0L) > now) { err(p, "Bitte warte noch kurz."); return; }
        rtpCooldown.put(p.getUniqueId(), now + getConfig().getInt("rtp-cooldown") * 1000L);
        findSpot(p, 10);
    }

    private void findSpot(Player p, int tries) {
        if (tries == 0 || !p.isOnline()) { err(p, "Kein sicherer Ort gefunden."); return; }
        World w = Bukkit.getWorlds().get(0);
        int r = getConfig().getInt("rtp-radius");
        Random rnd = new Random();
        int x = rnd.nextInt(-r, r + 1), z = rnd.nextInt(-r, r + 1);
        w.getChunkAtAsync(x >> 4, z >> 4).thenAccept(c -> {
            var block = w.getHighestBlockAt(x, z);
            if (block.getType().isSolid() && block.getType() != Material.MAGMA_BLOCK && w.getWorldBorder().isInside(block.getLocation())) {
                teleport(p, block.getLocation().add(0.5, 1, 0.5));
            } else getServer().getScheduler().runTask(this, () -> findSpot(p, tries - 1));
        });
    }

    // ---------- Sell & Shop ----------
    private void openShop(Player p) {
        Menu m = new Menu(true, 27, "Shop (Shift = Stack)");
        ConfigurationSection s = getConfig().getConfigurationSection("shop");
        if (s == null) return;
        for (String key : s.getKeys(false)) {
            Material mat = Material.matchMaterial(key);
            if (mat == null || m.inv.firstEmpty() < 0) continue;
            ItemStack item = new ItemStack(mat);
            ItemMeta meta = item.getItemMeta();
            meta.lore(List.of(Component.text("Preis: " + fmt(s.getDouble(key)), NamedTextColor.GREEN)));
            item.setItemMeta(meta);
            m.inv.addItem(item);
        }
        p.openInventory(m.inv);
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Menu m) || !m.shop) return;
        e.setCancelled(true);
        ItemStack item = e.getCurrentItem();
        if (e.getClickedInventory() != m.inv || item == null || item.getType().isAir()) return;
        Player p = (Player) e.getWhoClicked();
        int amount = e.isShiftClick() ? item.getMaxStackSize() : 1;
        double price = getConfig().getDouble("shop." + item.getType().name()) * amount;
        if (price <= 0 || bal(p.getUniqueId()) < price) { err(p, "Nicht genug Geld."); return; }
        setBal(p.getUniqueId(), bal(p.getUniqueId()) - price);
        give(p, new ItemStack(item.getType(), amount));
        ok(p, "Gekauft für " + fmt(price));
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Menu m && m.shop) e.setCancelled(true);
    }

    @EventHandler
    public void onClose(InventoryCloseEvent e) {
        if (e.getInventory().getHolder() instanceof Menu m && !m.shop) sell((Player) e.getPlayer(), m.inv);
    }

    private void sell(Player p, Inventory inv) {
        double total = 0;
        for (ItemStack item : inv.getContents()) {
            if (item == null) continue;
            double w = getConfig().getDouble("worth." + item.getType().name());
            // verzauberte/umbenannte Items werden nie verkauft
            if (w > 0 && !item.hasItemMeta()) total += w * item.getAmount();
            else give(p, item);
        }
        inv.clear();
        if (total > 0) {
            setBal(p.getUniqueId(), bal(p.getUniqueId()) + total);
            ok(p, "Verkauft für " + fmt(total));
        }
    }

    void give(Player p, ItemStack item) {
        p.getInventory().addItem(item).values().forEach(rest -> p.getWorld().dropItem(p.getLocation(), rest));
    }

    // ---------- Events & Sidebar ----------
    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        data.set("names." + p.getUniqueId(), p.getName());
        setBal(p.getUniqueId(), bal(p.getUniqueId()));
        sidebar(p);
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        Player dead = e.getPlayer(), killer = dead.getKiller();
        String key = "bounty." + dead.getUniqueId();
        double v = data.getDouble(key);
        if (killer == null || killer == dead || v <= 0) return;
        data.set(key, null);
        setBal(killer.getUniqueId(), bal(killer.getUniqueId()) + v);
        Bukkit.broadcast(Component.text(killer.getName() + " kassiert " + fmt(v) + " Kopfgeld!", NamedTextColor.GOLD));
    }

    private void sidebar(Player p) {
        Scoreboard b = Bukkit.getScoreboardManager().getNewScoreboard();
        Objective o = b.registerNewObjective("smp", Criteria.DUMMY,
            Component.text(getConfig().getString("server-name", "SMP"), NamedTextColor.AQUA));
        o.setDisplaySlot(DisplaySlot.SIDEBAR);
        o.numberFormat(NumberFormat.blank());
        String[] lines = {
            "Geld: " + fmt(bal(p.getUniqueId())),
            "Shards: " + data.getInt("shards." + p.getUniqueId()),
            "Kills: " + p.getStatistic(Statistic.PLAYER_KILLS),
            "Tode: " + p.getStatistic(Statistic.DEATHS),
            "Spielzeit: " + p.getStatistic(Statistic.PLAY_ONE_MINUTE) / 72000 + "h"
        };
        for (int i = 0; i < lines.length; i++) {
            Score s = o.getScore("line" + i);
            s.customName(Component.text(lines[i]));
            s.setScore(lines.length - i);
        }
        p.setScoreboard(b);
    }
}
