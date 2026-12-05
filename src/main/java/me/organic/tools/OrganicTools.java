package me.organic.tools;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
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
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.RayTraceResult;

import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Organic Tools - timed pickaxe (3x3), axe (whole tree) and shovel (3x3).
 *
 * Time only runs while the tool is in the inventory (or hand) of an ONLINE player.
 * Chests, shops, ender chests, the ground and offline players pause the timer.
 */
public class OrganicTools extends JavaPlugin implements Listener, TabExecutor {

    // ------------------------------------------------------------------ types

    enum ToolType {
        PICKAXE("pickaxe", Material.NETHERITE_PICKAXE, "&2&lOrganic Pickaxe", "&7Mines &a3x3 &8(sneak = 1 block)"),
        AXE("axe", Material.NETHERITE_AXE, "&2&lOrganic Axe", "&7Cuts the &awhole tree"),
        SHAVLE("shavle", Material.NETHERITE_SHOVEL, "&2&lOrganic Shovel", "&7Digs &a3x3 &7dirt, sand, gravel");

        final String id;
        final Material material;
        final String name;
        final String desc;

        ToolType(String id, Material material, String name, String desc) {
            this.id = id;
            this.material = material;
            this.name = name;
            this.desc = desc;
        }

        static ToolType byId(String s) {
            if (s == null) return null;
            String x = s.toLowerCase(Locale.ROOT);
            if (x.equals("shovel")) x = "shavle";
            for (ToolType t : values()) if (t.id.equals(x)) return t;
            return null;
        }
    }

    static final class Rec {
        ToolType type;
        boolean life;
        long left;   // seconds remaining
        long shown;  // seconds value written in the lore last time

        Rec(ToolType type, boolean life, long left) {
            this.type = type;
            this.life = life;
            this.left = left;
            this.shown = left;
        }
    }

    // ------------------------------------------------------------------ state

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();
    private static final long LORE_REFRESH_SECONDS = 300; // 5 minutes

    private final Map<String, Rec> registry = new LinkedHashMap<>();
    private NamespacedKey keyUid;
    private File dataFile;
    private boolean processing = false;
    private int saveCounter = 0;

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onEnable() {
        keyUid = new NamespacedKey(this, "tool_uid");
        dataFile = new File(getDataFolder(), "data.yml");
        load();
        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("tools") != null) {
            getCommand("tools").setExecutor(this);
            getCommand("tools").setTabCompleter(this);
        }
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 20L, 20L);
        getLogger().info("OrganicTools enabled, " + registry.size() + " tools registered.");
    }

    @Override
    public void onDisable() {
        save();
    }

    private void load() {
        registry.clear();
        if (!dataFile.exists()) return;
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(dataFile);
        ConfigurationSection sec = yml.getConfigurationSection("tools");
        if (sec == null) return;
        for (String uid : sec.getKeys(false)) {
            ToolType t = ToolType.byId(sec.getString(uid + ".type"));
            if (t == null) continue;
            boolean life = sec.getBoolean(uid + ".life", false);
            long left = sec.getLong(uid + ".left", 0L);
            Rec r = new Rec(t, life, left);
            r.shown = sec.getLong(uid + ".shown", left);
            registry.put(uid, r);
        }
    }

    private void save() {
        YamlConfiguration yml = new YamlConfiguration();
        for (Map.Entry<String, Rec> e : registry.entrySet()) {
            String p = "tools." + e.getKey();
            Rec r = e.getValue();
            yml.set(p + ".type", r.type.id);
            yml.set(p + ".life", r.life);
            yml.set(p + ".left", r.left);
            yml.set(p + ".shown", r.shown);
        }
        try {
            getDataFolder().mkdirs();
            yml.save(dataFile);
        } catch (IOException ex) {
            getLogger().warning("Could not save data.yml: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ helpers

    private static Component c(String legacy) {
        return LEGACY.deserialize(legacy).decoration(TextDecoration.ITALIC, false);
    }

    static String fmt(long total) {
        long d = total / 86400;
        long h = (total % 86400) / 3600;
        long m = (total % 3600) / 60;
        long s = total % 60;
        StringBuilder sb = new StringBuilder();
        if (d > 0) sb.append(d).append("d ");
        if (h > 0) sb.append(h).append("h ");
        if (m > 0) sb.append(m).append("m ");
        sb.append(s).append("s");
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

    private List<Component> loreFor(ToolType t, Rec r) {
        List<Component> lore = new ArrayList<>();
        lore.add(c(t.desc));
        lore.add(c(r.life ? "&7Time: &aLifetime" : "&7Time: &e" + fmt(r.left)));
        return lore;
    }

    private ItemStack build(ToolType t, boolean life, long secs) {
        String uid = UUID.randomUUID().toString();
        Rec r = new Rec(t, life, secs);
        registry.put(uid, r);

        ItemStack item = new ItemStack(t.material);
        ItemMeta meta = item.getItemMeta();
        meta.setUnbreakable(true);
        meta.displayName(c(t.name));
        meta.addEnchant(Enchantment.EFFICIENCY, 7, true);
        if (t == ToolType.AXE) {
            meta.addEnchant(Enchantment.UNBREAKING, 5, true);
        } else {
            meta.addEnchant(Enchantment.FORTUNE, 5, true);
        }
        meta.lore(loreFor(t, r));
        meta.getPersistentDataContainer().set(keyUid, PersistentDataType.STRING, uid);
        item.setItemMeta(meta);
        return item;
    }

    private String uidOf(ItemStack item) {
        if (item == null || item.getType().isAir() || !item.hasItemMeta()) return null;
        return item.getItemMeta().getPersistentDataContainer().get(keyUid, PersistentDataType.STRING);
    }

    private Rec recOf(ItemStack item) {
        String uid = uidOf(item);
        return uid == null ? null : registry.get(uid);
    }

    // ------------------------------------------------------------------ timer

    private void tick() {
        Set<String> counted = new HashSet<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            Inventory inv = p.getInventory();
            int size = inv.getSize();
            for (int i = 0; i < size; i++) {
                ItemStack it = inv.getItem(i);
                String uid = uidOf(it);
                if (uid == null) continue;
                Rec r = registry.get(uid);
                if (r == null) {
                    // revoked tool -> vanish
                    inv.setItem(i, null);
                    p.sendMessage(c("&cA tool has been removed."));
                    continue;
                }
                if (r.life) continue;
                if (!counted.add(uid)) continue; // count each tool once per second

                r.left--;
                if (r.left <= 0) {
                    registry.remove(uid);
                    inv.setItem(i, null);
                    p.sendMessage(c("&cYour " + r.type.name + " &chas expired."));
                    p.playSound(p.getLocation(), "entity.item.break", 1f, 1f);
                    continue;
                }
                if (r.shown - r.left >= LORE_REFRESH_SECONDS) {
                    r.shown = r.left;
                    ItemStack copy = it.clone();
                    copy.editMeta(m -> m.lore(loreFor(r.type, r)));
                    inv.setItem(i, copy);
                }
            }
        }
        if (++saveCounter >= 60) {
            saveCounter = 0;
            save();
        }
    }

    // ------------------------------------------------------------------ remaining time

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Rec r = recOf(e.getItem());
        if (r == null) return;
        String msg = r.life
                ? r.type.name + " &8| &aLifetime"
                : r.type.name + " &8| &eTime left: &f" + fmt(r.left);
        e.getPlayer().sendActionBar(LEGACY.deserialize(msg));
    }

    // ------------------------------------------------------------------ abilities

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (processing) return;
        Player p = e.getPlayer();
        if (p.getGameMode() != GameMode.SURVIVAL) return;
        if (p.isSneaking()) return;

        ItemStack tool = p.getInventory().getItemInMainHand();
        Rec r = recOf(tool);
        if (r == null) return;

        Block center = e.getBlock();
        if (!suitable(r.type, center)) return;

        List<Block> targets = (r.type == ToolType.AXE) ? treeBlocks(center) : areaBlocks(p, center);

        processing = true;
        try {
            for (Block b : targets) {
                if (b.equals(center)) continue;
                if (!suitable(r.type, b)) continue;
                // let protection plugins (WorldGuard, claims...) veto each block
                BlockBreakEvent ev = new BlockBreakEvent(b, p);
                Bukkit.getPluginManager().callEvent(ev);
                if (ev.isCancelled()) continue;
                if (ev.isDropItems()) {
                    b.breakNaturally(tool);
                } else {
                    b.setType(Material.AIR);
                }
            }
        } finally {
            processing = false;
        }
    }

    private boolean suitable(ToolType type, Block b) {
        Material m = b.getType();
        if (m.isAir() || m.getHardness() < 0) return false;
        if (m == Material.SPAWNER || m == Material.TRIAL_SPAWNER || m == Material.REINFORCED_DEEPSLATE) return false;
        if (b.getState(false) instanceof org.bukkit.block.Container) return false;
        return switch (type) {
            case PICKAXE -> Tag.MINEABLE_PICKAXE.isTagged(m);
            case SHAVLE -> Tag.MINEABLE_SHOVEL.isTagged(m);
            case AXE -> Tag.LOGS.isTagged(m);
        };
    }

    /** 3x3 square perpendicular to the face the player is mining. */
    private List<Block> areaBlocks(Player p, Block center) {
        BlockFace face = null;
        RayTraceResult rr = p.rayTraceBlocks(8.0);
        if (rr != null && center.equals(rr.getHitBlock()) && rr.getHitBlockFace() != null) {
            face = rr.getHitBlockFace();
        }
        if (face == null) {
            float pitch = p.getLocation().getPitch();
            face = Math.abs(pitch) >= 50 ? BlockFace.UP : p.getFacing();
        }
        List<Block> out = new ArrayList<>(9);
        for (int a = -1; a <= 1; a++) {
            for (int b = -1; b <= 1; b++) {
                int dx, dy, dz;
                if (face.getModX() != 0) {
                    dx = 0; dy = a; dz = b;
                } else if (face.getModY() != 0) {
                    dx = a; dy = 0; dz = b;
                } else {
                    dx = a; dy = b; dz = 0;
                }
                out.add(center.getRelative(dx, dy, dz));
            }
        }
        return out;
    }

    /** All connected log blocks (max 256, within 10 blocks horizontally). */
    private List<Block> treeBlocks(Block start) {
        List<Block> result = new ArrayList<>();
        Set<Block> seen = new HashSet<>();
        ArrayDeque<Block> queue = new ArrayDeque<>();
        queue.add(start);
        seen.add(start);
        while (!queue.isEmpty() && result.size() < 256) {
            Block cur = queue.poll();
            result.add(cur);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) continue;
                        Block n = cur.getRelative(dx, dy, dz);
                        if (seen.contains(n)) continue;
                        if (!Tag.LOGS.isTagged(n.getType())) continue;
                        if (Math.abs(n.getX() - start.getX()) > 10 || Math.abs(n.getZ() - start.getZ()) > 10) continue;
                        seen.add(n);
                        queue.add(n);
                    }
                }
            }
        }
        return result;
    }

    // ------------------------------------------------------------------ commands

    private static final List<String> TYPE_IDS = List.of("pickaxe", "axe", "shavle");

    private boolean allowed(CommandSender s) {
        return s.isOp() || s instanceof ConsoleCommandSender;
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

    private List<ToolType> types(String s) {
        if (s.equalsIgnoreCase("all")) return Arrays.asList(ToolType.values());
        ToolType t = ToolType.byId(s);
        return t == null ? null : List.of(t);
    }

    private int grant(Collection<Player> players, List<ToolType> types, boolean life, long secs) {
        int count = 0;
        for (Player p : players) {
            for (ToolType t : types) {
                ItemStack item = build(t, life, secs);
                Map<Integer, ItemStack> left = p.getInventory().addItem(item);
                for (ItemStack rest : left.values()) {
                    Location loc = p.getLocation();
                    loc.getWorld().dropItem(loc, rest);
                }
                p.sendMessage(c("&aYou received " + t.name + " &a(" + (life ? "lifetime" : fmt(secs)) + ")"));
                count++;
            }
        }
        save();
        return count;
    }

    private int removeFrom(Inventory inv, ToolType type, int max) {
        int removed = 0;
        for (int i = 0; i < inv.getSize() && removed < max; i++) {
            ItemStack it = inv.getItem(i);
            String uid = uidOf(it);
            if (uid == null) continue;
            Rec r = registry.get(uid);
            if (r == null || r.type != type) continue;
            inv.setItem(i, null);
            registry.remove(uid);
            removed++;
        }
        return removed;
    }

    private void usage(CommandSender s) {
        s.sendMessage(c("&e/tools give <player|all> <pickaxe|axe|shavle|all> <time>"));
        s.sendMessage(c("&e/tools set <player|all> <pickaxe|axe|shavle|all> &7(lifetime)"));
        s.sendMessage(c("&e/tools giveall <pickaxe|axe|shavle|all> <time> &7(everyone online)"));
        s.sendMessage(c("&e/tools setall <pickaxe|axe|shavle|all> &7(everyone online, lifetime)"));
        s.sendMessage(c("&e/tools take <player|@none> <pickaxe|axe|shavle|all> <number>"));
        s.sendMessage(c("&7Time examples: 30s 5m 1h 2d 100d 56h55m"));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!allowed(sender)) {
            sender.sendMessage(c("&cOnly operators can use this command."));
            return true;
        }
        if (args.length == 0) {
            usage(sender);
            return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "give" -> {
                if (args.length < 4) { usage(sender); return true; }
                List<Player> ps = targets(args[1]);
                if (ps.isEmpty()) { sender.sendMessage(c("&cPlayer not online.")); return true; }
                List<ToolType> ts = types(args[2]);
                if (ts == null) { sender.sendMessage(c("&cUnknown item. Use: pickaxe, axe, shavle, all")); return true; }
                long secs = parseTime(args[3]);
                if (secs <= 0) { sender.sendMessage(c("&cInvalid time. Example: 30m, 1h, 2d, 56h55m")); return true; }
                int n = grant(ps, ts, false, secs);
                sender.sendMessage(c("&aGave &f" + n + "&a tool(s) for &f" + fmt(secs)));
            }
            case "set" -> {
                if (args.length < 3) { usage(sender); return true; }
                List<Player> ps = targets(args[1]);
                if (ps.isEmpty()) { sender.sendMessage(c("&cPlayer not online.")); return true; }
                List<ToolType> ts = types(args[2]);
                if (ts == null) { sender.sendMessage(c("&cUnknown item. Use: pickaxe, axe, shavle, all")); return true; }
                int n = grant(ps, ts, true, 0);
                sender.sendMessage(c("&aGave &f" + n + "&a lifetime tool(s)"));
            }
            case "giveall" -> {
                if (args.length < 3) { usage(sender); return true; }
                List<ToolType> ts = types(args[1]);
                if (ts == null) { sender.sendMessage(c("&cUnknown item. Use: pickaxe, axe, shavle, all")); return true; }
                long secs = parseTime(args[2]);
                if (secs <= 0) { sender.sendMessage(c("&cInvalid time. Example: 30m, 1h, 2d, 56h55m")); return true; }
                int n = grant(new ArrayList<>(Bukkit.getOnlinePlayers()), ts, false, secs);
                sender.sendMessage(c("&aGave &f" + n + "&a tool(s) to everyone online for &f" + fmt(secs)));
            }
            case "setall" -> {
                if (args.length < 2) { usage(sender); return true; }
                List<ToolType> ts = types(args[1]);
                if (ts == null) { sender.sendMessage(c("&cUnknown item. Use: pickaxe, axe, shavle, all")); return true; }
                int n = grant(new ArrayList<>(Bukkit.getOnlinePlayers()), ts, true, 0);
                sender.sendMessage(c("&aGave &f" + n + "&a lifetime tool(s) to everyone online"));
            }
            case "take" -> {
                if (args.length < 3) { usage(sender); return true; }
                List<ToolType> ts = types(args[2]);
                if (ts == null) { sender.sendMessage(c("&cUnknown item. Use: pickaxe, axe, shavle, all")); return true; }
                int num = 1;
                if (args.length >= 4) {
                    try {
                        num = Integer.parseInt(args[3]);
                    } catch (NumberFormatException ex) {
                        sender.sendMessage(c("&cNumber must be an integer."));
                        return true;
                    }
                    if (num < 1) num = 1;
                }
                Player p = null;
                if (!args[1].equalsIgnoreCase("@none")) {
                    p = Bukkit.getPlayerExact(args[1]);
                    if (p == null) {
                        sender.sendMessage(c("&cPlayer is offline. Use @none to revoke from anywhere."));
                        return true;
                    }
                }
                int fromPlayer = 0;
                int revoked = 0;
                for (ToolType t : ts) {
                    int remaining = num;
                    if (p != null) {
                        int a = removeFrom(p.getInventory(), t, remaining);
                        remaining -= a;
                        fromPlayer += a;
                        if (remaining > 0) {
                            int b = removeFrom(p.getEnderChest(), t, remaining);
                            remaining -= b;
                            fromPlayer += b;
                        }
                    }
                    // the rest: revoke from anywhere (chest, shop, offline player, ground...)
                    if (remaining > 0) {
                        Iterator<Map.Entry<String, Rec>> it = registry.entrySet().iterator();
                        while (it.hasNext() && remaining > 0) {
                            Map.Entry<String, Rec> en = it.next();
                            if (en.getValue().type == t) {
                                it.remove();
                                remaining--;
                                revoked++;
                            }
                        }
                    }
                }
                save();
                sender.sendMessage(c("&aTaken &f" + fromPlayer + "&a from player, &f" + revoked
                        + "&a revoked from anywhere (they vanish when found)."));
            }
            default -> usage(sender);
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (!allowed(sender)) return out;
        List<String> options = new ArrayList<>();
        String sub = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "";
        if (args.length == 1) {
            options = List.of("give", "set", "giveall", "setall", "take");
        } else if (args.length == 2) {
            if (sub.equals("give") || sub.equals("set") || sub.equals("take")) {
                for (Player p : Bukkit.getOnlinePlayers()) options.add(p.getName());
                options.add(sub.equals("take") ? "@none" : "all");
            } else if (sub.equals("giveall") || sub.equals("setall")) {
                options = typeOptions();
            }
        } else if (args.length == 3) {
            if (sub.equals("give") || sub.equals("set") || sub.equals("take")) options = typeOptions();
            else if (sub.equals("giveall")) options = List.of("30m", "1h", "1d", "7d");
        } else if (args.length == 4) {
            if (sub.equals("give")) options = List.of("30m", "1h", "1d", "7d");
            else if (sub.equals("take")) options = List.of("1", "2", "5");
        }
        String last = args[args.length - 1].toLowerCase(Locale.ROOT);
        for (String o : options) if (o.toLowerCase(Locale.ROOT).startsWith(last)) out.add(o);
        return out;
    }

    private List<String> typeOptions() {
        List<String> l = new ArrayList<>(TYPE_IDS);
        l.add("all");
        return l;
    }
}
