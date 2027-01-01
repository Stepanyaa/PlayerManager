package ru.stepanyaa.playerManager.portable;

import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.io.*;

import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class BukkitNativePlatform
        implements NativePlatform, Listener, CommandExecutor, TabCompleter {
    private final JavaPlugin plugin;
    private final boolean folia;
    private final Set<UUID> knownOnline = ConcurrentHashMap.newKeySet();
    private final List<Runnable> cancellations = new ArrayList<>();
    private NativeEngine engine;
    private volatile boolean closed;
    private final Map<UUID, Holder> menus = new ConcurrentHashMap<>();

    private static final class Holder implements InventoryHolder {
        Inventory inventory;
        List<Button> buttons;
        String[] contents;
        boolean editable;
        Consumer<Edit> edits;
        String session;
        int controlsAt;
        List<Button> controls;

        public Inventory getInventory() {
            return inventory;
        }
    }

    public BukkitNativePlatform(JavaPlugin plugin) {
        this.plugin = plugin;
        folia = isFolia();
    }

    public static boolean isFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    public NativeEngine boot() throws IOException {
        engine = new NativeEngine(this, plugin.getDataFolder().toPath());
        Bukkit.getPluginManager().registerEvents(this, plugin);
        PluginCommand command = plugin.getCommand("playermanager");
        if (command == null) throw new IOException("Missing playermanager command");
        command.setExecutor(this);
        command.setTabCompleter(this);
        for (Player player : Bukkit.getOnlinePlayers()) knownOnline.add(player.getUniqueId());
        engine.start();
        return engine;
    }

    private void global(Runnable action) {
        if (closed) return;
        if (!folia) {
            Bukkit.getScheduler().runTask(plugin, action);
            return;
        }
        try {
            Object scheduler = Bukkit.class.getMethod("getGlobalRegionScheduler").invoke(null);
            Class.forName("io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler")
                    .getMethod("execute", Plugin.class, Runnable.class)
                    .invoke(scheduler, plugin, action);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot dispatch global task", e);
        }
    }

    public void actor(UUID id, Consumer<Actor> action, Runnable offline) {
        if (closed) return;
        if (id == null) {
            global(
                    () -> {
                        if (!closed) action.accept(new BukkitActor(Bukkit.getConsoleSender()));
                    });
            return;
        }
        Player player = Bukkit.getPlayer(id);
        if (player == null) {
            offline.run();
            return;
        }
        Runnable run =
                () -> {
                    if (!closed) {
                        if (player.isOnline()) {
                            try {
                                action.accept(new BukkitActor(player));
                            } catch (Throwable e) {
                                error(e);
                            }
                        } else offline.run();
                    }
                };
        if (!folia) {
            Bukkit.getScheduler().runTask(plugin, run);
            return;
        }
        AtomicBoolean retired = new AtomicBoolean();
        Runnable retirement =
                () -> {
                    if (retired.compareAndSet(false, true) && !closed) offline.run();
                };
        try {
            Object scheduler = player.getClass().getMethod("getScheduler").invoke(player);
            boolean accepted =
                    (Boolean)
                            Class.forName(
                                            "io.papermc.paper.threadedregions.scheduler.EntityScheduler")
                                    .getMethod(
                                            "execute",
                                            Plugin.class,
                                            Runnable.class,
                                            Runnable.class,
                                            long.class)
                                    .invoke(scheduler, plugin, run, retirement, 1L);
            if (!accepted) retirement.run();
        } catch (Exception e) {
            error(e);
            retirement.run();
        }
    }

    public String codec() {
        return "bukkit";
    }

    public String[] decodeLegacyInventory(String blob) {
        try (BukkitObjectInputStream stream =
                new BukkitObjectInputStream(
                        new ByteArrayInputStream(Base64.getDecoder().decode(blob)))) {
            int length = stream.readInt();
            if (length < 0 || length > 128) throw new IOException("Invalid inventory length");
            String[] result = new String[length];
            for (int i = 0; i < length; i++) {
                Object item = stream.readObject();
                if (item != null && !(item instanceof ItemStack))
                    throw new IOException("Invalid legacy item");
                result[i] = encode((ItemStack) item);
            }
            return result;
        } catch (Exception error) {
            throw new IllegalArgumentException("Cannot decode legacy Bukkit inventory", error);
        }
    }

    public String encodeLegacyInventory(String[] items) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                BukkitObjectOutputStream stream = new BukkitObjectOutputStream(bytes)) {
            stream.writeInt(items.length);
            for (String item : items) stream.writeObject(decode(item));
            stream.flush();
            return Base64.getEncoder().encodeToString(bytes.toByteArray());
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }

    public boolean pluginAvailable(String name) {
        org.bukkit.plugin.Plugin target = Bukkit.getPluginManager().getPlugin(name);
        return target != null && target.isEnabled();
    }

    public void dispatch(String command, Consumer<Boolean> completed) {
        global(
                () -> {
                    try {
                        completed.accept(
                                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command));
                    } catch (Throwable error) {
                        error(error);
                        completed.accept(false);
                    }
                });
    }

    public List<UUID> online() {
        return new ArrayList<>(knownOnline);
    }

    private static String color(String value) {
        return ChatColor.translateAlternateColorCodes('&', value);
    }

    public void menu(Actor viewer, String title, List<Button> buttons) {
        if (viewer.id() == null) return;
        Player player = ((BukkitActor) viewer).player();
        Holder holder = new Holder();
        holder.buttons = new ArrayList<>(buttons);
        holder.inventory =
                Bukkit.createInventory(
                        holder,
                        Math.max(9, Math.min(54, ((buttons.size() + 8) / 9) * 9)),
                        trim(color(title), 64));
        for (int i = 0; i < buttons.size() && i < holder.inventory.getSize(); i++) {
            Button button = buttons.get(i);
            if (button == null) continue;
            Material material = Material.matchMaterial(button.material);
            if (material == null) material = Material.PAPER;
            ItemStack item = new ItemStack(material);
            ItemMeta meta = item.getItemMeta();
            if (meta != null) {
                applyHead(meta, button);
                meta.setDisplayName(color(button.label));
                List<String> lore = new ArrayList<>();
                for (String s : button.lore) lore.add(color(s));
                meta.setLore(lore);
                item.setItemMeta(meta);
            }
            holder.inventory.setItem(i, item);
        }
        player.openInventory(holder.inventory);
        menus.put(player.getUniqueId(), holder);
    }

    public String cachedSkin(UUID id, String name) {
        if (!pluginAvailable("SkinsRestorer")) return null;
        try {
            Class<?> provider = Class.forName("net.skinsrestorer.api.SkinsRestorerProvider");
            Object api = NativeReflection.call(provider, "get");
            Object storage = NativeReflection.call(api, "getPlayerStorage");
            Object value = NativeReflection.call(storage, "getSkinForPlayer", id, name);
            if (value == null)
                value = NativeReflection.call(storage, "getSkinForPlayer", id, name, Boolean.FALSE);
            if (value instanceof Optional) value = ((Optional<?>) value).orElse(null);
            Object property = NativeReflection.first(value, "getValue", "value");
            if (property instanceof String) return (String) property;
        } catch (ClassNotFoundException ignored) {
            try {
                Class<?> legacy = Class.forName("net.skinsrestorer.api.SkinsRestorerAPI");
                Object api = NativeReflection.call(legacy, "getApi");
                Object skinName = NativeReflection.call(api, "getSkinName", name);
                Object data =
                        NativeReflection.call(
                                api, "getSkinData", skinName == null ? name : skinName);
                if (data == null) data = NativeReflection.call(api, "getProfile", name);
                Object property = NativeReflection.first(data, "getValue", "value");
                if (property instanceof String) return (String) property;
            } catch (ClassNotFoundException absent) {
            }
        }
        return null;
    }

    public void closeMenu(Actor actor) {
        if (actor.id() != null) ((BukkitActor) actor).player().closeInventory();
    }

    public void inventoryMenu(
            Actor viewer, String title, String[] contents, boolean editable, Consumer<Edit> edits) {
        inventoryMenu(
                viewer,
                title,
                contents,
                editable,
                edits,
                Collections.emptyList(),
                UUID.randomUUID().toString());
    }

    public void inventoryMenu(
            Actor viewer,
            String title,
            String[] contents,
            boolean editable,
            Consumer<Edit> edits,
            List<Button> controls,
            String session) {
        Player player = ((BukkitActor) viewer).player();
        Holder holder = new Holder();
        holder.contents = contents.clone();
        holder.editable = editable;
        holder.edits = edits;
        holder.session = session;
        holder.controlsAt = controls.isEmpty() ? ((contents.length + 8) / 9) * 9 : 45;
        holder.controls = controls;
        holder.inventory =
                Bukkit.createInventory(
                        holder,
                        Math.max(9, Math.min(54, holder.controlsAt + (controls.isEmpty() ? 0 : 9))),
                        trim(color(title), 64));
        for (int i = 0; i < contents.length && i < holder.inventory.getSize(); i++)
            holder.inventory.setItem(i, decode(contents[i]));
        for (int i = contents.length; i < holder.controlsAt; i++) {
            ItemStack filler =
                    new ItemStack(
                            contents.length == 27
                                    ? Material.BLACK_STAINED_GLASS_PANE
                                    : Material.GRAY_STAINED_GLASS_PANE);
            ItemMeta meta = filler.getItemMeta();
            if (meta != null) {
                meta.setDisplayName(" ");
                filler.setItemMeta(meta);
            }
            holder.inventory.setItem(i, filler);
        }
        for (int i = 0;
                i < controls.size() && holder.controlsAt + i < holder.inventory.getSize();
                i++) {
            Button button = controls.get(i);
            if (button == null) continue;
            Material material = Material.matchMaterial(button.material);
            ItemStack item = new ItemStack(material == null ? Material.PAPER : material);
            ItemMeta meta = item.getItemMeta();
            if (meta != null) {
                applyHead(meta, button);
                meta.setDisplayName(color(button.label));
                List<String> lore = new ArrayList<>();
                for (String line : button.lore) lore.add(color(line));
                meta.setLore(lore);
                item.setItemMeta(meta);
            }
            holder.inventory.setItem(holder.controlsAt + i, item);
        }
        player.openInventory(holder.inventory);
        menus.put(player.getUniqueId(), holder);
    }

    public boolean refreshInventoryMenu(Actor actor, String session, String[] contents) {
        Holder holder = menus.get(actor.id());
        if (holder == null
                || !Objects.equals(session, holder.session)
                || ru.stepanyaa.playerManager.util.BukkitCompat.topInventory(
                                ((BukkitActor) actor).player().getOpenInventory())
                        != holder.inventory) return false;
        for (int i = 0; i < contents.length && i < holder.contents.length; i++)
            if (!Objects.equals(contents[i], holder.contents[i])) {
                holder.inventory.setItem(i, decode(contents[i]));
                holder.contents[i] = contents[i];
            }
        return true;
    }

    private void applyHead(ItemMeta meta, Button button) {
        if (!(meta instanceof org.bukkit.inventory.meta.SkullMeta) || button.profile == null)
            return;
        ru.stepanyaa.playerManager.util.HeadTextures.apply(
                (org.bukkit.inventory.meta.SkullMeta) meta,
                button.profile,
                "PlayerManager",
                button.texture);
    }

    private static org.bukkit.potion.PotionEffectType slowness() {
        org.bukkit.potion.PotionEffectType type =
                org.bukkit.potion.PotionEffectType.getByName("SLOWNESS");
        if (type == null) type = org.bukkit.potion.PotionEffectType.getByName("SLOW");
        if (type == null) throw new IllegalStateException("Missing slowness potion type");
        return type;
    }

    private static String trim(String s, int max) {
        if (s.length() <= max) return s;
        int cut = max;
        if (cut > 0 && Character.isHighSurrogate(s.charAt(cut - 1))) cut--;
        return s.substring(0, cut);
    }

    public void repeat(Runnable task, long ticks) {
        Runnable guarded =
                () -> {
                    try {
                        if (!closed) task.run();
                    } catch (Throwable e) {
                        error(e);
                    }
                };
        if (!folia) {
            org.bukkit.scheduler.BukkitTask scheduled =
                    Bukkit.getScheduler().runTaskTimer(plugin, guarded, ticks, ticks);
            cancellations.add(scheduled::cancel);
            return;
        }
        try {
            Object scheduler = Bukkit.class.getMethod("getGlobalRegionScheduler").invoke(null);
            Consumer<Object> callback = ignored -> guarded.run();
            Object scheduled =
                    Class.forName(
                                    "io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler")
                            .getMethod(
                                    "runAtFixedRate",
                                    Plugin.class,
                                    Consumer.class,
                                    long.class,
                                    long.class)
                            .invoke(scheduler, plugin, callback, ticks, ticks);
            cancellations.add(
                    () -> {
                        try {
                            Class.forName(
                                            "io.papermc.paper.threadedregions.scheduler.ScheduledTask")
                                    .getMethod("cancel")
                                    .invoke(scheduled);
                        } catch (Exception e) {
                            error(e);
                        }
                    });
        } catch (Exception e) {
            throw new IllegalStateException("Cannot schedule maintenance", e);
        }
    }

    public void error(Throwable e) {
        plugin.getLogger()
                .log(java.util.logging.Level.SEVERE, "PlayerManager native operation failed", e);
    }

    public void close() {
        closed = true;
        for (Runnable cancel : cancellations) cancel.run();
        cancellations.clear();
        menus.clear();
        knownOnline.clear();
        HandlerList.unregisterAll(this);
    }

    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        engine.command(new BukkitActor(sender), args);
        return true;
    }

    public List<String> onTabComplete(
            CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("playermanager.admin")
                && !sender.hasPermission("playermanager.gui")) return Collections.emptyList();
        String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        List<String> result = new ArrayList<>();
        for (String s : engine.completion(args))
            if (s.toLowerCase(Locale.ROOT).startsWith(prefix)) result.add(s);
        return result;
    }

    @EventHandler
    public void joined(PlayerJoinEvent event) {
        knownOnline.add(event.getPlayer().getUniqueId());
        engine.joined(new BukkitActor(event.getPlayer()));
    }

    @EventHandler
    public void left(PlayerQuitEvent event) {
        knownOnline.remove(event.getPlayer().getUniqueId());
        menus.remove(event.getPlayer().getUniqueId());
        engine.left(new BukkitActor(event.getPlayer()));
    }

    @EventHandler
    public void login(AsyncPlayerPreLoginEvent event) {
        String address = event.getAddress() != null ? event.getAddress().getHostAddress() : "unknown";
        if (engine.banned(event.getUniqueId(), address))
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_BANNED, engine.denialMessage());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void chat(AsyncPlayerChatEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        if (engine.noteChat(id, event.getMessage()) || engine.blockedChat(id))
            event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void move(PlayerMoveEvent event) {
        Location to = event.getTo();
        Location from = event.getFrom();
        if (to == null
                || (to.getWorld() == from.getWorld()
                        && to.getX() == from.getX()
                        && to.getY() == from.getY()
                        && to.getZ() == from.getZ())) return;
        if (engine.blockedMove(event.getPlayer().getUniqueId(), position(to))) event.setTo(from);
    }

    @EventHandler(ignoreCancelled = true)
    public void damage(org.bukkit.event.entity.EntityDamageByEntityEvent event) {
        if (event.getEntity() instanceof Player) engine.combat(event.getEntity().getUniqueId());
        if (event.getDamager() instanceof Player) engine.combat(event.getDamager().getUniqueId());
    }

    @EventHandler(ignoreCancelled = true)
    public void kicked(PlayerKickEvent event) {
        engine.kicked(
                event.getPlayer().getUniqueId(),
                engine.banned(event.getPlayer().getUniqueId(), null));
    }

    @EventHandler
    public void click(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player)
                || !(ru.stepanyaa
                                .playerManager
                                .util
                                .BukkitCompat
                                .topInventory(event.getView())
                                .getHolder()
                        instanceof Holder)) return;
        Holder h =
                (Holder)
                        ru.stepanyaa
                                .playerManager
                                .util
                                .BukkitCompat
                                .topInventory(event.getView())
                                .getHolder();
        int slot = event.getRawSlot();
        if (slot >= h.inventory.getSize()
                && (event.getClick() == ClickType.LEFT
                        || event.getClick() == ClickType.RIGHT
                        || event.getClick() == ClickType.NUMBER_KEY
                        || event.getClick() == ClickType.SWAP_OFFHAND
                        || event.getClick() == ClickType.DROP
                        || event.getClick() == ClickType.CONTROL_DROP)) return;
        event.setCancelled(true);
        if (slot < 0
                || slot >= h.inventory.getSize()
                || event.getClick() == ClickType.NUMBER_KEY
                || event.getClick() == ClickType.DOUBLE_CLICK
                || event.getClick() == ClickType.SWAP_OFFHAND) return;
        Player player = (Player) event.getWhoClicked();
        boolean right = event.isRightClick();
        boolean shifted = event.isShiftClick();
        if (h.controls != null && slot >= h.controlsAt && slot - h.controlsAt < h.controls.size()) {
            Button button = h.controls.get(slot - h.controlsAt);
            if (button != null)
                actor(
                        player.getUniqueId(),
                        a -> {
                            if (ru.stepanyaa.playerManager.util.BukkitCompat.topInventory(
                                            player.getOpenInventory())
                                    == h.inventory) button.action.run();
                        },
                        () -> {});
            return;
        }
        if (h.buttons != null && slot < h.buttons.size()) {
            Button button = h.buttons.get(slot);
            if (button != null)
                actor(
                        player.getUniqueId(),
                        a -> {
                            if (ru.stepanyaa.playerManager.util.BukkitCompat.topInventory(
                                            player.getOpenInventory())
                                    == h.inventory) {
                                Runnable action =
                                        shifted && right && button.shifted != null
                                                ? button.shifted
                                                : right && button.right != null
                                                        ? button.right
                                                        : button.action;
                                action.run();
                            }
                        },
                        () -> {});
        } else if (h.contents != null
                && h.editable
                && slot < h.contents.length
                && (event.isLeftClick() || event.isRightClick())) {
            String replacement = event.isRightClick() ? null : encode(event.getCursor());
            actor(
                    player.getUniqueId(),
                    a -> {
                        if (ru.stepanyaa.playerManager.util.BukkitCompat.topInventory(
                                        player.getOpenInventory())
                                == h.inventory) h.edits.accept(new Edit(slot, replacement));
                    },
                    () -> {});
        }
    }

    @EventHandler
    public void drag(InventoryDragEvent event) {
        if (ru.stepanyaa.playerManager.util.BukkitCompat.topInventory(event.getView()).getHolder()
                instanceof Holder)
            for (int slot : event.getRawSlots())
                if (slot
                        < ru.stepanyaa
                                .playerManager
                                .util
                                .BukkitCompat
                                .topInventory(event.getView())
                                .getSize()) {
                    event.setCancelled(true);
                    break;
                }
    }

    @EventHandler
    public void closeMenu(InventoryCloseEvent event) {
        Holder current = menus.get(event.getPlayer().getUniqueId());
        if (current != null && current.inventory == event.getInventory())
            menus.remove(event.getPlayer().getUniqueId(), current);
    }

    private static Position position(Location l) {
        return new Position(l.getWorld().getUID().toString(), l.getX(), l.getY(), l.getZ());
    }

    private static String encode(ItemStack item) {
        if (item == null || item.getType() == Material.AIR) return null;
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
                BukkitObjectOutputStream object = new BukkitObjectOutputStream(out)) {
            object.writeObject(item.clone());
            object.flush();
            return Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ItemStack decode(String value) {
        if (value == null) return null;
        if (value.length() > 2000000) throw new IllegalArgumentException("Item too large");
        try (BukkitObjectInputStream in =
                new BukkitObjectInputStream(
                        new ByteArrayInputStream(Base64.getDecoder().decode(value)))) {
            Object item = in.readObject();
            if (!(item instanceof ItemStack)) throw new IOException("Not an item");
            return ((ItemStack) item).clone();
        } catch (Exception e) {
            throw new IllegalArgumentException("Cannot decode item", e);
        }
    }

    private final class BukkitActor implements Actor {
        private final CommandSender sender;

        BukkitActor(CommandSender sender) {
            this.sender = sender;
        }

        Player player() {
            if (!(sender instanceof Player)) throw new IllegalStateException("Player only");
            return (Player) sender;
        }

        public UUID id() {
            return sender instanceof Player ? player().getUniqueId() : null;
        }

        public String name() {
            return sender.getName();
        }

        public String locale() {
            return sender instanceof Player ? player().getLocale() : "en_us";
        }

        public boolean allowed(String permission) {
            return sender.hasPermission(permission);
        }

        public void send(String message) {
            sender.sendMessage(color(message));
        }

        public void suggest(String message, String value, String hover) {
            ru.stepanyaa.playerManager.util.ChatMessages.send(
                    player(),
                    ru.stepanyaa
                            .playerManager
                            .util
                            .ChatMessages
                            .suggest(color(message), value)
                            .hover(color(hover)));
        }

        public Map<String, String> details() {
            Player p = player();
            Map<String, String> values = new LinkedHashMap<>();
            values.put("health", String.valueOf(p.getHealth()));
            values.put("max-health", String.valueOf(p.getMaxHealth()));
            values.put("level", String.valueOf(p.getLevel()));
            values.put("hunger", String.valueOf(p.getFoodLevel()));
            values.put("gamemode", p.getGameMode().name().toLowerCase(Locale.ROOT));
            values.put("world", p.getWorld().getName());
            long mined = 0;
            for (Material material : Material.values())
                if (material.isBlock() && !material.isLegacy())
                    try {
                        mined += p.getStatistic(Statistic.MINE_BLOCK, material);
                    } catch (IllegalArgumentException ignored) {
                    }
            values.put("blocks-broken", String.valueOf(mined));
            values.put("deaths", String.valueOf(p.getStatistic(Statistic.DEATHS)));
            values.put("mob-kills", String.valueOf(p.getStatistic(Statistic.MOB_KILLS)));
            values.put("player-kills", String.valueOf(p.getStatistic(Statistic.PLAYER_KILLS)));
            values.put(
                    "distance-walked",
                    String.valueOf(p.getStatistic(Statistic.WALK_ONE_CM) / 100D));
            values.put("playtime", String.valueOf(p.getStatistic(Statistic.PLAY_ONE_MINUTE) / 20L));
            return values;
        }

        public List<String> effects() {
            List<String> values = new ArrayList<>();
            for (org.bukkit.potion.PotionEffect effect : player().getActivePotionEffects())
                values.add(
                        effect.getType().getName()
                                + " | "
                                + (effect.getAmplifier() + 1)
                                + " | "
                                + (effect.getDuration() / 20)
                                + "s");
            return values;
        }

        public String texture() {
            return NativeReflection.skin(
                    NativeReflection.first(player(), "getPlayerProfile", "getProfile"));
        }

        public boolean reserveCursor(String expected) {
            if (!Objects.equals(encode(player().getItemOnCursor()), expected)) return false;
            player().setItemOnCursor(null);
            return true;
        }

        public boolean giveItem(String encoded) {
            ItemStack item = decode(encoded);
            if (item == null) return true;
            if (player().getItemOnCursor() == null
                    || player().getItemOnCursor().getType() == Material.AIR) {
                player().setItemOnCursor(item);
                return true;
            }
            Map<Integer, ItemStack> leftovers = player().getInventory().addItem(item);
            for (ItemStack leftover : leftovers.values())
                player().getWorld().dropItemNaturally(player().getLocation(), leftover);
            return true;
        }

        public void freezeEffects(boolean active) {
            if (active) {
                player().addPotionEffect(
                                new org.bukkit.potion.PotionEffect(
                                        org.bukkit.potion.PotionEffectType.BLINDNESS,
                                        Integer.MAX_VALUE,
                                        0,
                                        false,
                                        false));
                player().addPotionEffect(
                                new org.bukkit.potion.PotionEffect(
                                        slowness(), Integer.MAX_VALUE, 10, false, false));
            } else
                for (org.bukkit.potion.PotionEffectType type :
                        new org.bukkit.potion.PotionEffectType[] {
                            org.bukkit.potion.PotionEffectType.BLINDNESS, slowness()
                        }) {
                    org.bukkit.potion.PotionEffect effect = player().getPotionEffect(type);
                    if (effect != null
                            && effect.getDuration() > Integer.MAX_VALUE / 2
                            && (effect.getAmplifier() == 0 || effect.getAmplifier() == 10))
                        player().removePotionEffect(type);
                }
        }

        public String address() {
            return player().getAddress() == null
                    ? "unknown"
                    : player().getAddress().getAddress().getHostAddress();
        }

        private Inventory nativeInventory(boolean ender) {
            return ender ? player().getEnderChest() : player().getInventory();
        }

        public String[] inventory(boolean ender) {
            ItemStack[] items = nativeInventory(ender).getContents();
            String[] result = new String[items.length];
            for (int i = 0; i < items.length; i++) result[i] = encode(items[i]);
            return result;
        }

        public boolean setSlot(boolean ender, int slot, String expected, String replacement) {
            Inventory inv = nativeInventory(ender);
            if (slot < 0
                    || slot >= inv.getSize()
                    || !Objects.equals(encode(inv.getItem(slot)), expected)) return false;
            inv.setItem(slot, decode(replacement));
            return true;
        }

        public Position position() {
            return BukkitNativePlatform.position(player().getLocation());
        }

        public void teleport(Position position, Consumer<Boolean> completion) {
            World world;
            try {
                world = Bukkit.getWorld(UUID.fromString(position.world));
            } catch (IllegalArgumentException e) {
                world = Bukkit.getWorld(position.world);
            }
            if (world == null) {
                completion.accept(false);
                return;
            }
            Location location = new Location(world, position.x, position.y, position.z);
            if (!folia) {
                completion.accept(player().teleport(location));
                return;
            }
            try {
                Object future =
                        player().getClass()
                                .getMethod("teleportAsync", Location.class)
                                .invoke(player(), location);
                ((CompletableFuture<?>) future)
                        .whenComplete(
                                (success, error) -> {
                                    if (error != null) BukkitNativePlatform.this.error(error);
                                    completion.accept(
                                            error == null && Boolean.TRUE.equals(success));
                                });
            } catch (Exception e) {
                error(e);
                completion.accept(false);
            }
        }

        public void heal() {
            Player p = player();
            p.setHealth(p.getMaxHealth());
            p.setFoodLevel(20);
            p.setFireTicks(0);
        }

        public void kill() {
            player().setHealth(0);
        }

        public void gameMode(String mode) {
            player().setGameMode(GameMode.valueOf(mode.toUpperCase(Locale.ROOT)));
        }

        public void kick(String reason) {
            player().kickPlayer(color(reason));
        }
    }
}
