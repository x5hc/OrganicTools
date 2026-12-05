package me.organic.tools;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.Particle;
import org.bukkit.Registry;
import org.bukkit.Tag;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Container;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.FurnaceRecipe;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.RayTraceResult;

/**
 * OrganicTools v2 - fully configurable timed tools.
 * Time only counts while the tool is in the inventory/hand of an ONLINE player.
 */
public class OrganicTools extends JavaPlugin implements Listener, TabExecutor {

    private final Map<String, ToolDef> defs = new LinkedHashMap<>();
    private final Map<String, String> aliasMap = new HashMap<>();
    private final Map<String, Rec> registry = new LinkedHashMap<>();
    private final Map<Material, Optional<ItemStack>> smeltCache = new HashMap<>();

    private Storage storage;
    private Msg msg;
    private NamespacedKey keyUid;
    private NamespacedKey keyRev;

    private volatile boolean dirty = false;
    private boolean processing = false;
    private int saveCounter = 0;
    private int holdCounter = 0;
    private List<Long> warnTimes = new ArrayList<>();

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        if (!new File(getDataFolder(), "messages.yml").exists()) saveResource("messages.yml", false);
        keyUid = new NamespacedKey(this, "tool_uid");
        keyRev = new NamespacedKey(this, "tool_rev");
        msg = new Msg(this);
        loadDefs();
        initStorage();

        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("tools") != null) {
            getCommand("tools").setExecutor(this);
            getCommand("tools").setTabCompleter(this);
        }
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 20L, 20L);
        getLogger().info("Enabled: " + defs.size() + " tool types, " + registry.size()
                + " tools stored, storage = " + storage.name());
    }

    @Override
    public void onDisable() {
        if (storage != null) {
            try {
                storage.saveAll(snapshot());
            } catch (Exception ex) {
                getLogger().warning("Could not save on shutdown: " + ex.getMessage());
            }
            storage.close();
        }
    }

    private void loadDefs() {
        defs.clear();
        aliasMap.clear();
        ConfigurationSection sec = getConfig().getConfigurationSection("tools");
        if (sec != null) {
            for (String id : sec.getKeys(false)) {
                ConfigurationSection s = sec.getConfigurationSection(id);
                if (s == null) continue;
                ToolDef d = ToolDef.parse(id, s, getLogger());
                if (d == null) continue;
                defs.put(d.id, d);
                for (String a : d.aliases) aliasMap.put(a, d.id);
            }
        }
        warnTimes = new ArrayList<>();
        if (getConfig().getBoolean("warnings.enabled", true)) {
            for (Number n : getConfig().getList("warnings.at-seconds", new ArrayList<>()).stream()
                    .filter(o -> o instanceof Number).map(o -> (Number) o).toList()) {
                warnTimes.add(n.longValue());
            }
        }
    }

    private void initStorage() {
        String type = getConfig().getString("settings.storage.type", "sqlite").toLowerCase(Locale.ROOT);
        File yamlFile = new File(getDataFolder(), getConfig().getString("settings.storage.yaml-file", "data.yml"));
        File sqlFile = new File(getDataFolder(), getConfig().getString("settings.storage.sqlite-file", "data.db"));

        Storage primary = type.equals("yaml") ? new YamlStorage(yamlFile) : new SqliteStorage(sqlFile);
        try {
            primary.init();
        } catch (Throwable ex) {
            getLogger().warning("Storage '" + primary.name() + "' failed (" + ex + "), falling back to YAML.");
            primary = new YamlStorage(yamlFile);
            try {
                primary.init();
            } catch (Exception ex2) {
                getLogger().severe("YAML storage failed too: " + ex2);
            }
        }
        storage = primary;
        try {
            registry.putAll(storage.loadAll());
        } catch (Exception ex) {
            getLogger().severe("Could not load tools: " + ex);
        }

        // automatic import from the other storage when the chosen one is empty
        if (registry.isEmpty()) {
            try {
                if (storage instanceof SqliteStorage && yamlFile.exists()) {
                    YamlStorage old = new YamlStorage(yamlFile);
                    old.init();
                    registry.putAll(old.loadAll());
                    if (!registry.isEmpty()) {
                        storage.saveAll(snapshot());
                        File moved = new File(yamlFile.getPath() + ".migrated");
                        yamlFile.renameTo(moved);
                        getLogger().info("Imported " + registry.size() + " tools from " + yamlFile.getName() + " into SQLite.");
                    }
                } else if (storage instanceof YamlStorage && sqlFile.exists()) {
                    SqliteStorage old = new SqliteStorage(sqlFile);
                    old.init();
                    registry.putAll(old.loadAll());
                    old.close();
                    if (!registry.isEmpty()) {
                        storage.saveAll(snapshot());
                        File moved = new File(sqlFile.getPath() + ".migrated");
                        sqlFile.renameTo(moved);
                        getLogger().info("Imported " + registry.size() + " tools from " + sqlFile.getName() + " into YAML.");
                    }
                }
            } catch (Throwable ex) {
                getLogger().warning("Import failed: " + ex);
            }
        }
    }

    private List<Rec> snapshot() {
        List<Rec> snap = new ArrayList<>(registry.size());
        for (Rec r : registry.values()) snap.add(r.copy());
        return snap;
    }

    private void saveAsync() {
        if (!dirty || storage == null) return;
        dirty = false;
        final List<Rec> snap = snapshot();
        final Storage st = storage;
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                st.saveAll(snap);
            } catch (Exception ex) {
                getLogger().warning("Save failed: " + ex.getMessage());
                dirty = true;
            }
        });
    }

    private void saveNow() {
        if (storage == null) return;
        dirty = false;
        try {
            storage.saveAll(snapshot());
        } catch (Exception ex) {
            getLogger().warning("Save failed: " + ex.getMessage());
            dirty = true;
        }
    }

    private void reloadAll() {
        reloadConfig();
        msg.reload();
        loadDefs();
        smeltCache.clear();
        for (Rec r : registry.values()) r.rev++;
        dirty = true;
    }

    // ------------------------------------------------------------------ helpers

    private String fmt(long total) {
        String ud = getConfig().getString("settings.time-format.units.d", "d");
        String uh = getConfig().getString("settings.time-format.units.h", "h");
        String um = getConfig().getString("settings.time-format.units.m", "m");
        String us = getConfig().getString("settings.time-format.units.s", "s");
        long d = total / 86400;
        long h = (total % 86400) / 3600;
        long m = (total % 3600) / 60;
        long s = total % 60;
        StringBuilder sb = new StringBuilder();
        if (d > 0) sb.append(d).append(ud).append(' ');
        if (h > 0) sb.append(h).append(uh).append(' ');
        if (m > 0) sb.append(m).append(um).append(' ');
        sb.append(s).append(us);
        return sb.toString();
    }

    /** "56h55m", "1d", "30s" -> seconds, or -1 if invalid. */
    static long parseTime(String s) {
        if (s == null) return -1;
        String x = s.toLowerCase(Locale.ROOT).trim();
        if (!x.matches("(\\d+[dhms])+")) return -1;
        Matcher m = Pattern.compile("(\\d+)([dhms])").matcher(x);
        long total = 0;
        try {
            while (m.find()) {
                long n = Long.parseLong(m.group(1));
                switch (m.group(2)) {
                    case "d" -> total += n * 86400L;
                    case "h" -> total += n * 3600L;
                    case "m" -> total += n * 60L;
                    default -> total += n;
                }
            }
        } catch (NumberFormatException ex) {
            return -1;
        }
        return total;
    }

    private String timeText(Rec r) {
        if (r.life) return getConfig().getString("settings.time-format.lifetime", "&aLifetime");
        return getConfig().getString("settings.time-format.timed", "&e{value}").replace("{value}", fmt(r.left));
    }

    private String toolName(Rec r, ToolDef d) {
        String n = r.name != null ? r.name : (d != null ? d.name : r.tool);
        return n.replace("{id}", r.tool);
    }

    private String fill(String line, Rec r, ToolDef d) {
        return line
                .replace("{time}", timeText(r))
                .replace("{mined}", String.valueOf(r.mined))
                .replace("{id}", r.tool)
                .replace("{tool}", toolName(r, d))
                .replace("{uid}", r.uid);
    }

    private Enchantment enchant(String name) {
        if (name == null) return null;
        NamespacedKey key = NamespacedKey.fromString(name.toLowerCase(Locale.ROOT));
        if (key == null) return null;
        return Registry.ENCHANTMENT.get(key);
    }

    private Map<String, Integer> effectiveEnchants(Rec r, ToolDef d) {
        Map<String, Integer> out = new LinkedHashMap<>(d.enchants);
        out.putAll(r.ench);
        return out;
    }

    private void applyMeta(ItemStack item, Rec r, ToolDef d) {
        if (item.getType() != d.material) item.setType(d.material);
        ItemMeta meta = item.getItemMeta();
        meta.setUnbreakable(d.unbreakable);
        meta.displayName(Msg.c(toolName(r, d)));
        List<net.kyori.adventure.text.Component> lore = new ArrayList<>();
        for (String line : d.lore) lore.add(Msg.c(fill(line, r, d)));
        meta.lore(lore);

        for (Enchantment e : new ArrayList<>(meta.getEnchants().keySet())) meta.removeEnchant(e);
        for (Map.Entry<String, Integer> en : effectiveEnchants(r, d).entrySet()) {
            Enchantment e = enchant(en.getKey());
            if (e != null && en.getValue() > 0) meta.addEnchant(e, en.getValue(), true);
        }
        meta.setEnchantmentGlintOverride(d.glow ? Boolean.TRUE : null);
        if (d.customModelData > 0) meta.setCustomModelData(d.customModelData);
        meta.removeItemFlags(ItemFlag.values());
        for (ItemFlag f : d.flags) meta.addItemFlags(f);

        meta.getPersistentDataContainer().set(keyUid, PersistentDataType.STRING, r.uid);
        meta.getPersistentDataContainer().set(keyRev, PersistentDataType.INTEGER, r.rev);
        item.setItemMeta(meta);
        r.shown = r.left;
    }

    private ItemStack build(ToolDef d, boolean life, long secs) {
        Rec r = new Rec(UUID.randomUUID().toString(), d.id, life, secs);
        registry.put(r.uid, r);
        dirty = true;
        ItemStack it = new ItemStack(d.material);
        applyMeta(it, r, d);
        return it;
    }

    private void refreshSlot(Inventory inv, int slot, Rec r, ToolDef d) {
        ItemStack it = inv.getItem(slot);
        if (it == null) return;
        ItemStack copy = it.clone();
        applyMeta(copy, r, d);
        inv.setItem(slot, copy);
    }

    private String uidOf(ItemStack item) {
        if (item == null || item.getType().isAir() || !item.hasItemMeta()) return null;
        return item.getItemMeta().getPersistentDataContainer().get(keyUid, PersistentDataType.STRING);
    }

    private Rec recOf(ItemStack item) {
        String uid = uidOf(item);
        return uid == null ? null : registry.get(uid);
    }

    private ToolDef resolve(String s) {
        if (s == null) return null;
        String x = s.toLowerCase(Locale.ROOT);
        ToolDef d = defs.get(x);
        if (d != null) return d;
        String id = aliasMap.get(x);
        return id == null ? null : defs.get(id);
    }

    private List<ToolDef> resolveMany(String s) {
        if (s.equalsIgnoreCase("all")) {
            List<ToolDef> out = new ArrayList<>();
            for (ToolDef d : defs.values()) if (d.enabled) out.add(d);
            return out;
        }
        ToolDef d = resolve(s);
        return d == null ? null : List.of(d);
    }

    // ------------------------------------------------------------------ effects

    private void playSound(Player p, ConfigurationSection s) {
        if (s == null || !s.getBoolean("enabled", true)) return;
        String sound = s.getString("sound", "");
        if (sound == null || sound.isEmpty()) return;
        p.playSound(p.getLocation(), sound, (float) s.getDouble("volume", 1.0), (float) s.getDouble("pitch", 1.0));
    }

    private void spawnParticle(Location loc, ConfigurationSection s) {
        if (s == null || !s.getBoolean("enabled", false) || loc.getWorld() == null) return;
        try {
            Object o = Particle.class.getField(s.getString("type", "SMOKE").toUpperCase(Locale.ROOT)).get(null);
            if (o instanceof Particle pt) {
                loc.getWorld().spawnParticle(pt, loc, s.getInt("count", 5), 0.4, 0.6, 0.4, 0.05);
            }
        } catch (Exception ignored) {
            // unknown particle or one that needs extra data - ignore
        }
    }

    private void fx(Player p, String event, String... kv) {
        ConfigurationSection s = getConfig().getConfigurationSection("events." + event);
        if (s == null) return;
        playSound(p, s.getConfigurationSection("sound"));
        ConfigurationSection t = s.getConfigurationSection("title");
        if (t != null && t.getBoolean("enabled", false)) {
            Title title = Title.title(
                    Msg.c(Msg.ph(t.getString("title", ""), kv)),
                    Msg.c(Msg.ph(t.getString("subtitle", ""), kv)),
                    Title.Times.times(
                            Duration.ofMillis(t.getInt("fade-in", 10) * 50L),
                            Duration.ofMillis(t.getInt("stay", 40) * 50L),
                            Duration.ofMillis(t.getInt("fade-out", 10) * 50L)));
            p.showTitle(title);
        }
        spawnParticle(p.getLocation().add(0, 1, 0), s.getConfigurationSection("particle"));
        String ab = s.getString("actionbar", "");
        if (ab != null && !ab.isEmpty()) p.sendActionBar(Msg.c(Msg.ph(ab, kv)));
    }

    // ------------------------------------------------------------------ timer

    private void tick() {
        Set<String> counted = new HashSet<>();
        int refresh = Math.max(5, getConfig().getInt("settings.lore-refresh-seconds", 300));
        boolean hold = getConfig().getBoolean("actionbar.while-holding.enabled", false);
        int holdInt = Math.max(1, getConfig().getInt("actionbar.while-holding.interval-seconds", 5));
        boolean doHold = false;
        if (hold && ++holdCounter >= holdInt) {
            holdCounter = 0;
            doHold = true;
        }

        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerInventory inv = p.getInventory();
            int size = inv.getSize();
            for (int i = 0; i < size; i++) {
                ItemStack it = inv.getItem(i);
                String uid = uidOf(it);
                if (uid == null) continue;
                Rec r = registry.get(uid);
                if (r == null) {
                    inv.setItem(i, null);
                    msg.send(p, "tool-removed");
                    fx(p, "revoke");
                    continue;
                }
                ToolDef d = defs.get(r.tool);
                String ownerId = p.getUniqueId().toString();
                if (!ownerId.equals(r.owner)) {
                    r.owner = ownerId;
                    dirty = true;
                }
                boolean active = d != null && d.enabled;

                if (active && !r.life && counted.add(uid)) {
                    r.left--;
                    dirty = true;
                    if (r.left <= 0) {
                        expire(p, inv, i, r, d);
                        continue;
                    }
                    if (warnTimes.contains(r.left)) {
                        String name = toolName(r, d);
                        String time = fmt(r.left);
                        msg.send(p, "time-warning", "tool", name, "time", time);
                        fx(p, "warning", "tool", name, "time", time);
                    }
                }

                if (d != null) {
                    int itemRev = it.getItemMeta().getPersistentDataContainer()
                            .getOrDefault(keyRev, PersistentDataType.INTEGER, -1);
                    boolean timeStale = !r.life && Math.abs(r.shown - r.left) >= refresh;
                    if (itemRev != r.rev || timeStale) refreshSlot(inv, i, r, d);
                }

                if (doHold && i == inv.getHeldItemSlot() && d != null) {
                    String f = getConfig().getString("actionbar.while-holding.format", "{tool} &8| &f{time}");
                    p.sendActionBar(Msg.c(fill(f, r, d)));
                }
            }
        }

        int interval = Math.max(5, getConfig().getInt("settings.save-interval-seconds", 60));
        if (++saveCounter >= interval) {
            saveCounter = 0;
            saveAsync();
        }
    }

    private void expire(Player p, Inventory inv, int slot, Rec r, ToolDef d) {
        registry.remove(r.uid);
        inv.setItem(slot, null);
        dirty = true;
        String name = toolName(r, d);
        msg.send(p, "expired", "tool", name);
        fx(p, "expire", "tool", name);

        List<String> cmds = new ArrayList<>(getConfig().getStringList("on-expire-commands"));
        cmds.addAll(d.expireCommands);
        for (String c : cmds) {
            if (c == null || c.isEmpty()) continue;
            String run = c.replace("{player}", p.getName()).replace("{tool_id}", r.tool).replace("{uid}", r.uid);
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), run.startsWith("/") ? run.substring(1) : run);
        }
    }

    // ------------------------------------------------------------------ action bar on click

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (!getConfig().getBoolean("actionbar.on-right-click.enabled", true)) return;
        Rec r = recOf(e.getItem());
        if (r == null) return;
        ToolDef d = defs.get(r.tool);
        String f = getConfig().getString("actionbar.on-right-click.format", "{tool} &8| &eTime left: &f{time}");
        e.getPlayer().sendActionBar(Msg.c(fill(f, r, d)));
    }

    // ------------------------------------------------------------------ abilities

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (processing) return;
        Player p = e.getPlayer();
        ItemStack tool = p.getInventory().getItemInMainHand();
        Rec r = recOf(tool);
        if (r == null) return;
        ToolDef d = defs.get(r.tool);
        if (d == null || !d.enabled || d.type == ToolDef.Type.NONE) return;
        if (getConfig().getBoolean("settings.only-survival", true) && p.getGameMode() != GameMode.SURVIVAL) return;
        if (d.sneakDisables && p.isSneaking()) return;

        Block center = e.getBlock();
        if (!canBreak(d, center)) return;

        List<Block> targets = d.type == ToolDef.Type.TREE ? treeBlocks(d, center) : areaBlocks(d, p, center);

        processing = true;
        try {
            boolean pick = d.autoPickup || d.autoSmelt;
            if (pick) {
                Collection<ItemStack> drops = center.getDrops(tool, p);
                e.setDropItems(false);
                deliver(p, d, drops, center.getLocation().add(0.5, 0.5, 0.5));
            }
            int broke = 1;
            for (Block b : targets) {
                if (b.equals(center)) continue;
                if (!canBreak(d, b)) continue;
                BlockBreakEvent ev = new BlockBreakEvent(b, p); // lets protection plugins veto
                Bukkit.getPluginManager().callEvent(ev);
                if (ev.isCancelled()) continue;
                Location loc = b.getLocation().add(0.5, 0.5, 0.5);
                if (!ev.isDropItems()) {
                    b.setType(Material.AIR);
                } else if (pick) {
                    Collection<ItemStack> drops = b.getDrops(tool, p);
                    b.setType(Material.AIR);
                    deliver(p, d, drops, loc);
                } else {
                    b.breakNaturally(tool);
                }
                if (d.effects != null) spawnParticle(loc, d.effects.getConfigurationSection("break-particle"));
                broke++;
            }
            r.mined += broke;
            dirty = true;
            if (d.effects != null) playSound(p, d.effects.getConfigurationSection("break-sound"));
        } finally {
            processing = false;
        }
    }

    private boolean canBreak(ToolDef d, Block b) {
        Material m = b.getType();
        if (m.isAir() || m.getHardness() < 0) return false;
        if (b.getState(false) instanceof Container) return false;
        if (d.type == ToolDef.Type.TREE && d.breakLeaves && Tag.LEAVES.isTagged(m)) return true;
        return d.allows(m);
    }

    private void deliver(Player p, ToolDef d, Collection<ItemStack> drops, Location loc) {
        for (ItemStack drop : drops) {
            ItemStack out = drop;
            if (d.autoSmelt) {
                ItemStack sm = smeltResult(drop.getType());
                if (sm != null) {
                    out = sm.clone();
                    out.setAmount(Math.min(out.getMaxStackSize(), sm.getAmount() * drop.getAmount()));
                }
            }
            if (d.autoPickup) {
                Map<Integer, ItemStack> left = p.getInventory().addItem(out);
                for (ItemStack rest : left.values()) loc.getWorld().dropItemNaturally(loc, rest);
            } else {
                loc.getWorld().dropItemNaturally(loc, out);
            }
        }
    }

    private ItemStack smeltResult(Material m) {
        Optional<ItemStack> o = smeltCache.computeIfAbsent(m, k -> {
            ItemStack probe = new ItemStack(k);
            Iterator<Recipe> it = Bukkit.recipeIterator();
            while (it.hasNext()) {
                Recipe rc = it.next();
                if (rc instanceof FurnaceRecipe fr && fr.getInputChoice().test(probe)) {
                    return Optional.of(fr.getResult().clone());
                }
            }
            return Optional.empty();
        });
        return o.orElse(null);
    }

    /** radius x radius square (times depth) on the face the player is mining. */
    private List<Block> areaBlocks(ToolDef d, Player p, Block center) {
        BlockFace face = null;
        RayTraceResult rr = p.rayTraceBlocks(8.0);
        if (rr != null && center.equals(rr.getHitBlock()) && rr.getHitBlockFace() != null) {
            face = rr.getHitBlockFace();
        }
        if (face == null) {
            face = Math.abs(p.getLocation().getPitch()) >= 50 ? BlockFace.UP : p.getFacing();
        }
        int r = d.radius;
        List<Block> out = new ArrayList<>();
        for (int dd = 0; dd < d.depth; dd++) {
            for (int a = -r; a <= r; a++) {
                for (int b = -r; b <= r; b++) {
                    int ox, oy, oz;
                    if (face.getModX() != 0) {
                        ox = 0; oy = a; oz = b;
                    } else if (face.getModY() != 0) {
                        ox = a; oy = 0; oz = b;
                    } else {
                        ox = a; oy = b; oz = 0;
                    }
                    ox -= face.getModX() * dd;
                    oy -= face.getModY() * dd;
                    oz -= face.getModZ() * dd;
                    out.add(center.getRelative(ox, oy, oz));
                    if (out.size() >= d.maxBlocks) return out;
                }
            }
        }
        return out;
    }

    /** All connected logs (and optionally leaves) of a tree. */
    private List<Block> treeBlocks(ToolDef d, Block start) {
        List<Block> result = new ArrayList<>();
        Set<Block> seen = new HashSet<>();
        ArrayDeque<Block> queue = new ArrayDeque<>();
        queue.add(start);
        seen.add(start);
        while (!queue.isEmpty() && result.size() < d.maxBlocks) {
            Block cur = queue.poll();
            result.add(cur);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) continue;
                        Block n = cur.getRelative(dx, dy, dz);
                        if (seen.contains(n)) continue;
                        if (!d.allows(n.getType())) continue;
                        if (Math.abs(n.getX() - start.getX()) > d.treeRadius
                                || Math.abs(n.getZ() - start.getZ()) > d.treeRadius) continue;
                        seen.add(n);
                        queue.add(n);
                    }
                }
            }
        }
        if (d.breakLeaves) {
            List<Block> logs = new ArrayList<>(result);
            for (Block log : logs) {
                for (int dx = -2; dx <= 2; dx++) {
                    for (int dy = -2; dy <= 2; dy++) {
                        for (int dz = -2; dz <= 2; dz++) {
                            if (result.size() >= d.maxBlocks) return result;
                            Block n = log.getRelative(dx, dy, dz);
                            if (seen.contains(n)) continue;
                            if (!Tag.LEAVES.isTagged(n.getType())) continue;
                            seen.add(n);
                            result.add(n);
                        }
                    }
                }
            }
        }
        return result;
    }

    // ------------------------------------------------------------------ commands

    private boolean allowed(CommandSender s) {
        if (s.isOp() || s instanceof ConsoleCommandSender) return true;
        String perm = getConfig().getString("settings.admin-permission", "");
        return perm != null && !perm.isEmpty() && s.hasPermission(perm);
    }

    private List<Player> targets(String s) {
        List<Player> out = new ArrayList<>();
        String x = s.toLowerCase(Locale.ROOT);
        if (x.equals("all") || x.equals("@a") || x.equals("*")) {
            out.addAll(Bukkit.getOnlinePlayers());
        } else {
            Player p = Bukkit.getPlayerExact(s);
            if (p != null) out.add(p);
        }
        return out;
    }

    private String toolList() {
        return String.join(", ", defs.keySet());
    }

    private int grant(Collection<Player> players, List<ToolDef> list, boolean life, long secs) {
        int count = 0;
        for (Player p : players) {
            for (ToolDef d : list) {
                ItemStack item = build(d, life, secs);
                Rec r = recOf(item);
                Map<Integer, ItemStack> left = p.getInventory().addItem(item);
                for (ItemStack rest : left.values()) p.getWorld().dropItem(p.getLocation(), rest);
                String name = toolName(r, d);
                if (life) {
                    msg.send(p, "received-lifetime", "tool", name);
                    fx(p, "give", "tool", name, "time", getConfig().getString("settings.time-format.lifetime", "Lifetime"));
                } else {
                    msg.send(p, "received", "tool", name, "time", fmt(secs));
                    fx(p, "give", "tool", name, "time", fmt(secs));
                }
                count++;
            }
        }
        saveNow();
        return count;
    }

    private int removeFrom(Inventory inv, String toolId, int max) {
        int removed = 0;
        for (int i = 0; i < inv.getSize() && removed < max; i++) {
            ItemStack it = inv.getItem(i);
            String uid = uidOf(it);
            if (uid == null) continue;
            Rec r = registry.get(uid);
            if (r == null || !r.tool.equals(toolId)) continue;
            inv.setItem(i, null);
            registry.remove(uid);
            removed++;
        }
        return removed;
    }

    private UUID findUuid(String name) {
        Player p = Bukkit.getPlayerExact(name);
        if (p != null) return p.getUniqueId();
        OfflinePlayer op = Bukkit.getOfflinePlayerIfCached(name);
        return op == null ? null : op.getUniqueId();
    }

    private String ownerName(String uuid) {
        if (uuid == null) return "-";
        try {
            String n = Bukkit.getOfflinePlayer(UUID.fromString(uuid)).getName();
            return n == null ? "-" : n;
        } catch (IllegalArgumentException ex) {
            return "-";
        }
    }

    /** returns null when OK, otherwise the message key to show. */
    private String editRec(Rec r, String field, String[] rest) {
        switch (field) {
            case "time" -> {
                if (rest.length < 2) return "edit-bad-value";
                long secs = parseTime(rest[1]);
                if (secs <= 0) return "invalid-time";
                String op = rest[0].toLowerCase(Locale.ROOT);
                switch (op) {
                    case "set" -> r.left = secs;
                    case "add" -> r.left += secs;
                    case "remove" -> r.left = Math.max(1, r.left - secs);
                    default -> {
                        return "edit-bad-value";
                    }
                }
                r.life = false;
            }
            case "lifetime" -> {
                if (rest.length < 1) return "edit-bad-value";
                boolean v = rest[0].equalsIgnoreCase("true") || rest[0].equalsIgnoreCase("on");
                r.life = v;
                if (!v && r.left <= 0) r.left = 3600;
            }
            case "enchant" -> {
                if (rest.length < 2) return "edit-bad-value";
                if (enchant(rest[0]) == null) return "edit-bad-enchant";
                int lvl;
                try {
                    lvl = Integer.parseInt(rest[1]);
                } catch (NumberFormatException ex) {
                    return "invalid-number";
                }
                r.ench.put(rest[0].toLowerCase(Locale.ROOT), Math.max(0, Math.min(lvl, 255)));
            }
            case "clearench" -> r.ench.clear();
            case "name" -> {
                if (rest.length < 1) return "edit-bad-value";
                String n = String.join(" ", rest);
                r.name = n.equalsIgnoreCase("reset") ? null : n;
            }
            case "reset" -> {
                r.ench.clear();
                r.name = null;
            }
            default -> {
                return "edit-bad-value";
            }
        }
        r.rev++;
        return null;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!allowed(sender)) {
            msg.send(sender, "no-permission");
            return true;
        }
        if (args.length == 0) {
            msg.send(sender, "usage");
            return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "give" -> {
                if (args.length < 4) { msg.send(sender, "usage"); return true; }
                List<Player> ps = targets(args[1]);
                if (ps.isEmpty()) { msg.send(sender, "player-offline"); return true; }
                List<ToolDef> ts = resolveMany(args[2]);
                if (ts == null) { msg.send(sender, "unknown-tool", "tools", toolList()); return true; }
                long secs = parseTime(args[3]);
                if (secs <= 0) { msg.send(sender, "invalid-time"); return true; }
                int n = grant(ps, ts, false, secs);
                msg.send(sender, "given", "amount", String.valueOf(n), "time", fmt(secs), "players", args[1]);
            }
            case "set" -> {
                if (args.length < 3) { msg.send(sender, "usage"); return true; }
                List<Player> ps = targets(args[1]);
                if (ps.isEmpty()) { msg.send(sender, "player-offline"); return true; }
                List<ToolDef> ts = resolveMany(args[2]);
                if (ts == null) { msg.send(sender, "unknown-tool", "tools", toolList()); return true; }
                int n = grant(ps, ts, true, 0);
                msg.send(sender, "given-lifetime", "amount", String.valueOf(n), "players", args[1]);
            }
            case "giveall" -> {
                if (args.length < 3) { msg.send(sender, "usage"); return true; }
                List<ToolDef> ts = resolveMany(args[1]);
                if (ts == null) { msg.send(sender, "unknown-tool", "tools", toolList()); return true; }
                long secs = parseTime(args[2]);
                if (secs <= 0) { msg.send(sender, "invalid-time"); return true; }
                int n = grant(new ArrayList<>(Bukkit.getOnlinePlayers()), ts, false, secs);
                msg.send(sender, "given", "amount", String.valueOf(n), "time", fmt(secs), "players", "everyone online");
            }
            case "setall" -> {
                if (args.length < 2) { msg.send(sender, "usage"); return true; }
                List<ToolDef> ts = resolveMany(args[1]);
                if (ts == null) { msg.send(sender, "unknown-tool", "tools", toolList()); return true; }
                int n = grant(new ArrayList<>(Bukkit.getOnlinePlayers()), ts, true, 0);
                msg.send(sender, "given-lifetime", "amount", String.valueOf(n), "players", "everyone online");
            }
            case "take" -> {
                if (args.length < 3) { msg.send(sender, "usage"); return true; }
                List<ToolDef> ts = resolveMany(args[2]);
                if (ts == null) { msg.send(sender, "unknown-tool", "tools", toolList()); return true; }
                int num = 1;
                if (args.length >= 4) {
                    try {
                        num = Integer.parseInt(args[3]);
                    } catch (NumberFormatException ex) {
                        msg.send(sender, "invalid-number");
                        return true;
                    }
                    if (num < 1) num = 1;
                }
                Player p = null;
                if (!args[1].equalsIgnoreCase("@none")) {
                    p = Bukkit.getPlayerExact(args[1]);
                    if (p == null) { msg.send(sender, "player-offline"); return true; }
                }
                int fromPlayer = 0;
                int revoked = 0;
                for (ToolDef d : ts) {
                    int remaining = num;
                    if (p != null) {
                        int a = removeFrom(p.getInventory(), d.id, remaining);
                        remaining -= a;
                        fromPlayer += a;
                        if (remaining > 0) {
                            int b = removeFrom(p.getEnderChest(), d.id, remaining);
                            remaining -= b;
                            fromPlayer += b;
                        }
                    }
                    if (remaining > 0) {
                        Iterator<Map.Entry<String, Rec>> it = registry.entrySet().iterator();
                        while (it.hasNext() && remaining > 0) {
                            Map.Entry<String, Rec> en = it.next();
                            if (en.getValue().tool.equals(d.id)) {
                                it.remove();
                                remaining--;
                                revoked++;
                            }
                        }
                    }
                }
                saveNow();
                msg.send(sender, "take-result", "taken", String.valueOf(fromPlayer), "revoked", String.valueOf(revoked));
            }
            case "edit" -> {
                if (args.length < 4) { msg.send(sender, "usage"); return true; }
                Player p = Bukkit.getPlayerExact(args[1]);
                if (p == null) { msg.send(sender, "player-offline"); return true; }
                List<ToolDef> ts = resolveMany(args[2]);
                if (ts == null) { msg.send(sender, "unknown-tool", "tools", toolList()); return true; }
                Set<String> ids = new HashSet<>();
                for (ToolDef d : ts) ids.add(d.id);
                String field = args[3].toLowerCase(Locale.ROOT);
                String[] rest = new String[Math.max(0, args.length - 4)];
                for (int i = 4; i < args.length; i++) rest[i - 4] = args[i];

                PlayerInventory inv = p.getInventory();
                Set<String> done = new HashSet<>();
                int count = 0;
                for (int i = 0; i < inv.getSize(); i++) {
                    String uid = uidOf(inv.getItem(i));
                    if (uid == null) continue;
                    Rec r = registry.get(uid);
                    if (r == null || !ids.contains(r.tool) || !done.add(uid)) continue;
                    String err = editRec(r, field, rest);
                    if (err != null) { msg.send(sender, err, "value", rest.length > 0 ? rest[0] : ""); return true; }
                    ToolDef d = defs.get(r.tool);
                    if (d != null) refreshSlot(inv, i, r, d);
                    count++;
                }
                if (count == 0) { msg.send(sender, "edit-none"); return true; }
                saveNow();
                msg.send(sender, "edit-done", "count", String.valueOf(count));
            }
            case "list" -> {
                List<Rec> recs = new ArrayList<>();
                if (args.length >= 2) {
                    UUID u = findUuid(args[1]);
                    if (u == null) { msg.send(sender, "player-offline"); return true; }
                    for (Rec r : registry.values()) if (u.toString().equals(r.owner)) recs.add(r);
                } else {
                    recs.addAll(registry.values());
                }
                if (recs.isEmpty()) { msg.send(sender, "list-empty"); return true; }
                msg.send(sender, "list-header", "count", String.valueOf(recs.size()));
                int shown = 0;
                for (Rec r : recs) {
                    if (shown++ >= 30) break;
                    msg.send(sender, "list-line",
                            "tool", toolName(r, defs.get(r.tool)),
                            "time", timeText(r),
                            "mined", String.valueOf(r.mined),
                            "owner", ownerName(r.owner),
                            "uid", r.uid);
                }
            }
            case "info" -> {
                if (!(sender instanceof Player p)) { msg.send(sender, "info-none"); return true; }
                Rec r = recOf(p.getInventory().getItemInMainHand());
                if (r == null) { msg.send(sender, "info-none"); return true; }
                msg.send(sender, "info",
                        "tool", toolName(r, defs.get(r.tool)),
                        "id", r.tool,
                        "time", timeText(r),
                        "mined", String.valueOf(r.mined),
                        "owner", ownerName(r.owner),
                        "uid", r.uid);
            }
            case "reload" -> {
                reloadAll();
                msg.send(sender, "reload-done");
            }
            default -> msg.send(sender, "usage");
        }
        return true;
    }

    // ------------------------------------------------------------------ tab complete

    private List<String> toolOptions() {
        List<String> l = new ArrayList<>(defs.keySet());
        l.add("all");
        return l;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (!allowed(sender)) return out;
        List<String> options = new ArrayList<>();
        String sub = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "";
        List<String> times = List.of("30m", "1h", "1d", "7d", "30d");
        if (args.length == 1) {
            options = List.of("give", "set", "giveall", "setall", "take", "edit", "list", "info", "reload");
        } else if (args.length == 2) {
            switch (sub) {
                case "give", "set", "take", "edit", "list" -> {
                    for (Player p : Bukkit.getOnlinePlayers()) options.add(p.getName());
                    if (sub.equals("take")) options.add("@none");
                    if (sub.equals("give") || sub.equals("set")) options.add("all");
                }
                case "giveall", "setall" -> options = toolOptions();
                default -> { }
            }
        } else if (args.length == 3) {
            switch (sub) {
                case "give", "set", "take", "edit" -> options = toolOptions();
                case "giveall" -> options = times;
                default -> { }
            }
        } else if (args.length == 4) {
            switch (sub) {
                case "give" -> options = times;
                case "take" -> options = List.of("1", "2", "5");
                case "edit" -> options = List.of("time", "lifetime", "enchant", "clearench", "name", "reset");
                default -> { }
            }
        } else if (args.length == 5 && sub.equals("edit")) {
            switch (args[3].toLowerCase(Locale.ROOT)) {
                case "time" -> options = List.of("set", "add", "remove");
                case "lifetime" -> options = List.of("true", "false");
                case "enchant" -> {
                    for (Enchantment e : Registry.ENCHANTMENT) options.add(e.getKey().getKey());
                }
                case "name" -> options = List.of("reset");
                default -> { }
            }
        } else if (args.length == 6 && sub.equals("edit")) {
            String f = args[3].toLowerCase(Locale.ROOT);
            if (f.equals("time")) options = times;
            else if (f.equals("enchant")) options = List.of("0", "1", "5", "10");
        }
        String last = args[args.length - 1].toLowerCase(Locale.ROOT);
        for (String o : options) if (o.toLowerCase(Locale.ROOT).startsWith(last)) out.add(o);
        return out;
    }
}

/** One issued tool (one physical item). */
final class Rec {
    final String uid;
    String tool;
    boolean life;
    long left;      // seconds remaining
    long shown;     // seconds value last written to the lore
    long mined;     // blocks mined with this tool
    int rev;        // bumped when the item must be re-rendered
    String name;    // per-item custom name override (null = from config)
    String owner;   // last online holder (uuid)
    long created;
    /** per-item enchant overrides: name -> level (0 = remove) */
    final Map<String, Integer> ench = new LinkedHashMap<>();

    Rec(String uid, String tool, boolean life, long left) {
        this.uid = uid;
        this.tool = tool;
        this.life = life;
        this.left = left;
        this.shown = left;
        this.created = System.currentTimeMillis();
    }

    Rec copy() {
        Rec r = new Rec(uid, tool, life, left);
        r.shown = shown;
        r.mined = mined;
        r.rev = rev;
        r.name = name;
        r.owner = owner;
        r.created = created;
        r.ench.putAll(ench);
        return r;
    }

    String encEnch() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> e : ench.entrySet()) {
            if (sb.length() > 0) sb.append(',');
            sb.append(e.getKey()).append(':').append(e.getValue());
        }
        return sb.toString();
    }

    void decEnch(String s) {
        ench.clear();
        if (s == null || s.isEmpty()) return;
        for (String part : s.split(",")) {
            String[] kv = part.split(":");
            if (kv.length != 2) continue;
            try {
                ench.put(kv[0], Integer.parseInt(kv[1]));
            } catch (NumberFormatException ignored) {
            }
        }
    }
}

/** messages.yml access + colour helpers. */
final class Msg {
    static final LegacyComponentSerializer LEG =
            LegacyComponentSerializer.builder().character('&').hexColors().build();

    private final JavaPlugin plugin;
    private YamlConfiguration cfg = new YamlConfiguration();

    Msg(JavaPlugin plugin) {
        this.plugin = plugin;
        reload();
    }

    void reload() {
        File file = new File(plugin.getDataFolder(), "messages.yml");
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
        InputStream in = plugin.getResource("messages.yml");
        if (in != null) {
            y.setDefaults(YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8)));
        }
        this.cfg = y;
    }

    static Component c(String s) {
        return LEG.deserialize(s == null ? "" : s).decoration(TextDecoration.ITALIC, false);
    }

    static String ph(String s, String... kv) {
        if (s == null) return "";
        for (int i = 0; i + 1 < kv.length; i += 2) {
            s = s.replace("{" + kv[i] + "}", kv[i + 1] == null ? "" : kv[i + 1]);
        }
        return s;
    }

    String raw(String key) {
        String s = cfg.getString(key, "");
        return s == null ? "" : s;
    }

    /** Sends a string message or a list message. Empty = disabled. */
    void send(CommandSender to, String key, String... kv) {
        if (to == null) return;
        if (cfg.isList(key)) {
            List<String> lines = cfg.getStringList(key);
            for (String line : lines) sendLine(to, line, kv);
            return;
        }
        sendLine(to, raw(key), kv);
    }

    private void sendLine(CommandSender to, String line, String... kv) {
        if (line == null || line.isEmpty()) return;
        String out = ph(line, kv).replace("{prefix}", raw("prefix"));
        to.sendMessage(c(out));
    }
}

/** A tool definition read from config.yml. */
final class ToolDef {
    enum Type { AREA, TREE, NONE }

    String id;
    boolean enabled;
    List<String> aliases = new ArrayList<>();
    Material material;
    String name;
    List<String> lore = new ArrayList<>();
    boolean unbreakable;
    boolean glow;
    int customModelData;
    List<ItemFlag> flags = new ArrayList<>();
    Map<String, Integer> enchants = new LinkedHashMap<>();

    Type type = Type.NONE;
    int radius = 1;
    int depth = 1;
    int maxBlocks = 125;
    int treeRadius = 10;
    boolean sneakDisables = true;
    boolean autoPickup;
    boolean autoSmelt;
    boolean breakLeaves;
    Tag<Material> tagObj;
    List<String> materials = new ArrayList<>();
    List<String> blacklist = new ArrayList<>();

    ConfigurationSection effects;
    List<String> expireCommands = new ArrayList<>();

    static ToolDef parse(String id, ConfigurationSection s, Logger log) {
        ToolDef d = new ToolDef();
        d.id = id.toLowerCase(Locale.ROOT);
        d.enabled = s.getBoolean("enabled", true);
        for (String a : s.getStringList("aliases")) d.aliases.add(a.toLowerCase(Locale.ROOT));

        String matName = s.getString("material", "NETHERITE_PICKAXE");
        d.material = Material.matchMaterial(matName == null ? "" : matName);
        if (d.material == null || d.material.isAir()) {
            log.warning("Tool '" + id + "': unknown material '" + matName + "', tool skipped.");
            return null;
        }
        d.name = s.getString("name", "&f" + id);
        d.lore = new ArrayList<>(s.getStringList("lore"));
        d.unbreakable = s.getBoolean("unbreakable", true);
        d.glow = s.getBoolean("glow", false);
        d.customModelData = s.getInt("custom-model-data", 0);
        for (String f : s.getStringList("hide-flags")) {
            try {
                d.flags.add(ItemFlag.valueOf(f.toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException ex) {
                log.warning("Tool '" + id + "': unknown item flag '" + f + "'.");
            }
        }
        ConfigurationSection en = s.getConfigurationSection("enchantments");
        if (en != null) {
            for (String k : en.getKeys(false)) d.enchants.put(k.toLowerCase(Locale.ROOT), en.getInt(k));
        }

        ConfigurationSection ab = s.getConfigurationSection("ability");
        if (ab != null) {
            try {
                d.type = Type.valueOf(ab.getString("type", "NONE").toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                log.warning("Tool '" + id + "': unknown ability type, using NONE.");
                d.type = Type.NONE;
            }
            d.radius = Math.max(0, Math.min(ab.getInt("radius", 1), 10));
            d.depth = Math.max(1, Math.min(ab.getInt("depth", 1), 10));
            d.maxBlocks = Math.max(1, Math.min(ab.getInt("max-blocks", d.type == Type.TREE ? 256 : 125), 5000));
            d.treeRadius = Math.max(1, Math.min(ab.getInt("tree-radius", 10), 40));
            d.sneakDisables = ab.getBoolean("sneak-disables", true);
            d.autoPickup = ab.getBoolean("auto-pickup", false);
            d.autoSmelt = ab.getBoolean("auto-smelt", false);
            d.breakLeaves = ab.getBoolean("break-leaves", false);
            ConfigurationSection bl = ab.getConfigurationSection("blocks");
            if (bl != null) {
                String tag = bl.getString("tag", "");
                if (tag != null && !tag.isEmpty()) {
                    NamespacedKey key = NamespacedKey.fromString(tag.toLowerCase(Locale.ROOT));
                    if (key != null) d.tagObj = Bukkit.getTag(Tag.REGISTRY_BLOCKS, key, Material.class);
                    if (d.tagObj == null) log.warning("Tool '" + id + "': unknown block tag '" + tag + "'.");
                }
                for (String m : bl.getStringList("materials")) d.materials.add(m.toUpperCase(Locale.ROOT));
                for (String m : bl.getStringList("blacklist")) d.blacklist.add(m.toUpperCase(Locale.ROOT));
            }
        }
        d.effects = s.getConfigurationSection("effects");
        d.expireCommands = new ArrayList<>(s.getStringList("on-expire-commands"));
        return d;
    }

    private static boolean match(String pattern, String name) {
        if (pattern.equals("*")) return true;
        boolean start = pattern.startsWith("*");
        boolean end = pattern.endsWith("*");
        if (start && end && pattern.length() > 2) return name.contains(pattern.substring(1, pattern.length() - 1));
        if (start) return name.endsWith(pattern.substring(1));
        if (end) return name.startsWith(pattern.substring(0, pattern.length() - 1));
        return pattern.equals(name);
    }

    /** Is this block type allowed by the tool's config (tag / materials / blacklist)? */
    boolean allows(Material m) {
        String n = m.name();
        for (String b : blacklist) if (match(b, n)) return false;
        if (tagObj != null && tagObj.isTagged(m)) return true;
        for (String s : materials) if (match(s, n)) return true;
        return false;
    }
}

/** Persistent storage for issued tools. */
interface Storage {
    String name();

    void init() throws Exception;

    Map<String, Rec> loadAll() throws Exception;

    /** Replaces everything stored with the given snapshot. */
    void saveAll(Collection<Rec> recs) throws Exception;

    void close();
}

final class YamlStorage implements Storage {
    private final File file;

    YamlStorage(File file) {
        this.file = file;
    }

    @Override
    public String name() {
        return "yaml (" + file.getName() + ")";
    }

    @Override
    public void init() {
        if (file.getParentFile() != null) file.getParentFile().mkdirs();
    }

    @Override
    public synchronized Map<String, Rec> loadAll() {
        Map<String, Rec> out = new LinkedHashMap<>();
        if (!file.exists()) return out;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection sec = y.getConfigurationSection("tools");
        if (sec == null) return out;
        for (String uid : sec.getKeys(false)) {
            // "type" is the key used by the old v1 data file
            String tool = sec.getString(uid + ".tool", sec.getString(uid + ".type"));
            if (tool == null) continue;
            Rec r = new Rec(uid, tool.toLowerCase(), sec.getBoolean(uid + ".life", false), sec.getLong(uid + ".left", 0L));
            r.shown = sec.getLong(uid + ".shown", r.left);
            r.mined = sec.getLong(uid + ".mined", 0L);
            r.rev = sec.getInt(uid + ".rev", 0);
            r.name = sec.getString(uid + ".name");
            r.owner = sec.getString(uid + ".owner");
            r.created = sec.getLong(uid + ".created", r.created);
            ConfigurationSection en = sec.getConfigurationSection(uid + ".ench");
            if (en != null) for (String k : en.getKeys(false)) r.ench.put(k, en.getInt(k));
            out.put(uid, r);
        }
        return out;
    }

    @Override
    public synchronized void saveAll(Collection<Rec> recs) throws Exception {
        YamlConfiguration y = new YamlConfiguration();
        for (Rec r : recs) {
            String p = "tools." + r.uid;
            y.set(p + ".tool", r.tool);
            y.set(p + ".life", r.life);
            y.set(p + ".left", r.left);
            y.set(p + ".shown", r.shown);
            y.set(p + ".mined", r.mined);
            y.set(p + ".rev", r.rev);
            y.set(p + ".created", r.created);
            if (r.name != null) y.set(p + ".name", r.name);
            if (r.owner != null) y.set(p + ".owner", r.owner);
            for (Map.Entry<String, Integer> e : r.ench.entrySet()) y.set(p + ".ench." + e.getKey(), e.getValue());
        }
        if (file.getParentFile() != null) file.getParentFile().mkdirs();
        y.save(file);
    }

    @Override
    public void close() {
    }
}

/** SQLite storage. Uses the sqlite-jdbc driver that ships with Paper. */
final class SqliteStorage implements Storage {
    private final File file;
    private Connection conn;

    SqliteStorage(File file) {
        this.file = file;
    }

    @Override
    public String name() {
        return "sqlite (" + file.getName() + ")";
    }

    @Override
    public synchronized void init() throws Exception {
        Class.forName("org.sqlite.JDBC");
        if (file.getParentFile() != null) file.getParentFile().mkdirs();
        conn = DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS tools ("
                    + "uid TEXT PRIMARY KEY,"
                    + "tool TEXT NOT NULL,"
                    + "life INTEGER NOT NULL,"
                    + "secs_left INTEGER NOT NULL,"
                    + "shown INTEGER NOT NULL,"
                    + "mined INTEGER NOT NULL,"
                    + "rev INTEGER NOT NULL,"
                    + "name TEXT,"
                    + "ench TEXT,"
                    + "owner TEXT,"
                    + "created INTEGER NOT NULL)");
        }
    }

    @Override
    public synchronized Map<String, Rec> loadAll() throws Exception {
        Map<String, Rec> out = new LinkedHashMap<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT uid, tool, life, secs_left, shown, mined, rev, name, ench, owner, created FROM tools")) {
            while (rs.next()) {
                Rec r = new Rec(rs.getString("uid"), rs.getString("tool"), rs.getInt("life") == 1, rs.getLong("secs_left"));
                r.shown = rs.getLong("shown");
                r.mined = rs.getLong("mined");
                r.rev = rs.getInt("rev");
                r.name = rs.getString("name");
                r.decEnch(rs.getString("ench"));
                r.owner = rs.getString("owner");
                r.created = rs.getLong("created");
                out.put(r.uid, r);
            }
        }
        return out;
    }

    @Override
    public synchronized void saveAll(Collection<Rec> recs) throws Exception {
        if (conn == null) return;
        conn.setAutoCommit(false);
        try {
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("DELETE FROM tools");
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO tools (uid, tool, life, secs_left, shown, mined, rev, name, ench, owner, created) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
                for (Rec r : recs) {
                    ps.setString(1, r.uid);
                    ps.setString(2, r.tool);
                    ps.setInt(3, r.life ? 1 : 0);
                    ps.setLong(4, r.left);
                    ps.setLong(5, r.shown);
                    ps.setLong(6, r.mined);
                    ps.setInt(7, r.rev);
                    ps.setString(8, r.name);
                    ps.setString(9, r.encEnch());
                    ps.setString(10, r.owner);
                    ps.setLong(11, r.created);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            conn.commit();
        } catch (Exception ex) {
            conn.rollback();
            throw ex;
        } finally {
            conn.setAutoCommit(true);
        }
    }

    @Override
    public synchronized void close() {
        try {
            if (conn != null) conn.close();
        } catch (Exception ignored) {
        }
        conn = null;
    }
}
