package ru.stepanyaa.playerManager.staff;

import ru.stepanyaa.playerManager.PlayerManager;
import org.bukkit.*;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.scheduler.BukkitTask;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class StaffService implements Listener {
    private static final int PAGE_SIZE = 36;
    private final PlayerManager plugin;
    private final StaffStore store;
    private final Map<UUID, Input> inputs = new ConcurrentHashMap<>();
    private final Map<UUID, Long> requests = new HashMap<>();
    private final Map<Inventory, Menu> menus = Collections.synchronizedMap(new IdentityHashMap<Inventory, Menu>());
    private final Set<UUID> writes = new HashSet<>();
    private volatile boolean stopped;
    private long sequence;
    private Map<String, Tag> definitions = Collections.emptyMap();

    private static final class Tag {
        final String id, name, description, color;
        final Material icon;
        final boolean profile;
        Tag(String id, ConfigurationSection s) {
            this.id = id;
            name = s.getString("display-name", id);
            description = s.getString("description", "");
            String c = s.getString("color", "&e");
            try { c = ChatColor.valueOf(c.toUpperCase(Locale.ROOT)).toString(); } catch (IllegalArgumentException ignored) { }
            color = c;
            Material m = Material.matchMaterial(s.getString("icon", "NAME_TAG"));
            icon = m == null || !m.isItem() || m == Material.AIR ? Material.NAME_TAG : m;
            profile = s.getBoolean("show-in-profile", true);
        }
    }
    private static final class Input {
        final UUID target, noteId = UUID.randomUUID();
        final AtomicBoolean claimed = new AtomicBoolean();
        BukkitTask timeout;
        Input(UUID target) { this.target = target; }
    }
    private static final class Menu implements InventoryHolder {
        final UUID viewer, target;
        final String kind;
        final int page;
        final Map<Integer, UUID> notes = new HashMap<>();
        final Map<Integer, String> tags = new HashMap<>();
        Set<String> assigned = Collections.emptySet();
        StaffStore.Note note;
        Inventory inventory;
        boolean next, used;
        Menu(UUID viewer, UUID target, String kind, int page) {
            this.viewer = viewer; this.target = target; this.kind = kind; this.page = page;
        }
        @Override public Inventory getInventory() { return inventory; }
    }
    public StaffService(PlayerManager plugin) {
        this.plugin = plugin;
        this.store = plugin.getDataStore().getStaffStore();
        reload();
    }
    public void reload() {
        Map<String, Tag> tags = new LinkedHashMap<>();
        ConfigurationSection section = plugin.getConfig().getConfigurationSection("player-tags.definitions");
        if (section != null) for (String id : section.getKeys(false)) {
            ConfigurationSection s = section.getConfigurationSection(id);
            if (validTag(id) && s != null) tags.put(id, new Tag(id, s));
            else plugin.getLogger().warning("Ignoring invalid tag definition: " + id);
        }
        definitions = Collections.unmodifiableMap(tags);
        for (Player p : Bukkit.getOnlinePlayers()) {
            cancel(p, "cancelled");
            requests.remove(p.getUniqueId());
            if (menus.containsKey(ru.stepanyaa.playerManager.util.BukkitCompat.topInventory(p.getOpenInventory()))) p.closeInventory();
        }
    }
    private boolean enabled(String feature) {
        return plugin.getConfig().getBoolean("features.player-" + feature, true);
    }
    private boolean allowed(CommandSender sender, String action) {
        return sender.hasPermission("playermanager." + action);
    }
    private boolean check(CommandSender sender, String action) {
        String feature = action.startsWith("notes.") ? "notes" : "tags";
        if (!enabled(feature)) { send(sender, "disabled"); return false; }
        if (!allowed(sender, action)) { sender.sendMessage(plugin.getMessage(sender, "error.no-permission", null)); return false; }
        return true;
    }
    private String message(CommandSender sender, String key, String... pairs) {
        String text = plugin.getMessage(sender, "staff." + key, null);
        for (int i = 0; i + 1 < pairs.length; i += 2) text = text.replace("%" + pairs[i] + "%", pairs[i + 1]);
        return ChatColor.translateAlternateColorCodes('&', text);
    }
    private void send(CommandSender sender, String key, String... pairs) { sender.sendMessage(message(sender, key, pairs)); }
    private String name(UUID target) {
        Player player = Bukkit.getPlayer(target);
        if (player != null) return player.getName();
        String stored = plugin.getPlayerDataConfig().getString("players." + target + ".name");
        if (stored != null) return stored;
        String offline = Bukkit.getOfflinePlayer(target).getName();
        return offline == null ? target.toString() : offline;
    }
    private UUID resolve(String value) {
        try {
            UUID id = canonicalUuid(value);
            if (Bukkit.getPlayer(id) != null || plugin.getPlayerDataConfig().contains("players." + id)
                    || Bukkit.getOfflinePlayer(id).hasPlayedBefore()) return id;
            return null;
        } catch (IllegalArgumentException ignored) { }
        Player online = Bukkit.getPlayerExact(value);
        if (online != null) return online.getUniqueId();
        ConfigurationSection players = plugin.getPlayerDataConfig().getConfigurationSection("players");
        if (players != null) for (String id : players.getKeys(false)) {
            if (value.equalsIgnoreCase(players.getString(id + ".name", ""))) {
                try { return canonicalUuid(id); } catch (IllegalArgumentException ignored) { }
            }
        }
        for (OfflinePlayer player : Bukkit.getOfflinePlayers())
            if (player.getName() != null && player.getName().equalsIgnoreCase(value)) return player.getUniqueId();
        return null;
    }
    public static UUID canonicalUuid(String value) {
        UUID id = UUID.fromString(value);
        if (!id.toString().equalsIgnoreCase(value)) throw new IllegalArgumentException("UUID");
        return id;
    }
    public static boolean validTag(String id) { return id != null && id.matches("[a-z0-9_-]{1,64}"); }
    public static boolean validText(String text, int max) {
        return text != null && !text.trim().isEmpty() && text.length() <= max
                && text.codePoints().noneMatch(c -> (Character.isISOControl(c) && c != '\n' && c != '\t') || c == 0x00a7);
    }
    private int maxLength() { return Math.max(1, Math.min(16384, plugin.getConfig().getInt("player-notes.max-length", 4096))); }
    private void main(Runnable task) {
        if (stopped || !plugin.isEnabled()) return;
        try { Bukkit.getScheduler().runTask(plugin, () -> { if (!stopped) task.run(); }); }
        catch (IllegalStateException ignored) { }
    }
    private <T> void result(CommandSender sender, CompletableFuture<T> future, Consumer<T> success) {
        future.whenComplete((value, error) -> main(() -> {
            if (sender instanceof Player && !((Player)sender).isOnline()) return;
            if (error != null) send(sender, "storage-error");
            else success.accept(value);
        }));
    }
    private <T> void render(Player viewer, UUID target, String permission, CompletableFuture<T> future, Consumer<T> callback) {
        long token = ++sequence;
        Menu loading = menu(viewer, target, "loading", 0, "loading");
        viewer.openInventory(loading.inventory);
        requests.put(viewer.getUniqueId(), token);
        future.whenComplete((value, error) -> main(() -> {
            if (!viewer.isOnline() || !Objects.equals(requests.get(viewer.getUniqueId()), token)
                    || ru.stepanyaa.playerManager.util.BukkitCompat.topInventory(viewer.getOpenInventory()) != loading.inventory) return;
            requests.remove(viewer.getUniqueId());
            if (!check(viewer, permission)) { viewer.closeInventory(); return; }
            if (error != null) { viewer.closeInventory(); send(viewer, "storage-error"); }
            else callback.accept(value);
        }));
    }
    private Menu menu(Player viewer, UUID target, String kind, int page, String title) {
        Menu m = new Menu(viewer.getUniqueId(), target, kind, page);
        String t = message(viewer, title, "player", name(target), "page", String.valueOf(page + 1));
        m.inventory = Bukkit.createInventory(m, 54, t.length() > 64 ? t.substring(0, 64) : t);
        menus.put(m.inventory, m);
        for (int i = 36; i < 54; i++) m.inventory.setItem(i, item(Material.GRAY_STAINED_GLASS_PANE, " ", Collections.emptyList()));
        m.inventory.setItem(49, button(viewer, Material.ARROW, "back"));
        return m;
    }
    private ItemStack button(Player p, Material type, String key, String... pairs) {
        return item(type, message(p, key, pairs), Collections.emptyList());
    }
    private static ItemStack item(Material material, String title, List<String> lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) { meta.setDisplayName(title); meta.setLore(lore); item.setItemMeta(meta); }
        return item;
    }
    private String tagName(Player viewer, String id) {
        Tag tag = definitions.get(id);
        return tag == null ? message(viewer, "unknown-tag", "id", id)
                : ChatColor.translateAlternateColorCodes('&', tag.color + TagTranslations.text(id, "display-name", tag.name,
                        (key, fallback) -> plugin.getMessage(viewer, key, fallback)));
    }
    public void decorateProfile(Player viewer, UUID target, Inventory inventory) {
        if (enabled("notes") && allowed(viewer, "notes.view"))
            inventory.setItem(18, button(viewer, Material.WRITABLE_BOOK, "notes-button"));
        if (!enabled("tags") || !allowed(viewer, "tags.view")) return;
        inventory.setItem(26, button(viewer, Material.NAME_TAG, "tags-button"));
        store.tags(target).whenComplete((assigned, error) -> main(() -> {
            if (!viewer.isOnline() || ru.stepanyaa.playerManager.util.BukkitCompat.topInventory(viewer.getOpenInventory()) != inventory
                    || !enabled("tags") || !allowed(viewer, "tags.view")) return;
            List<String> lore = new ArrayList<>();
            if (error != null) lore.add(message(viewer, "storage-error"));
            else for (String id : assigned) {
                Tag tag = definitions.get(id);
                if (tag == null || tag.profile) lore.add(tagName(viewer, id));
            }
            if (lore.isEmpty()) lore.add(message(viewer, "no-tags"));
            inventory.setItem(26, item(Material.NAME_TAG, message(viewer, "tags-button"), lore));
        }));
    }
    public void openNotes(Player viewer, UUID target, int page) {
        if (!check(viewer, "notes.view")) return;
        render(viewer, target, "notes.view", store.page(target, page, PAGE_SIZE), data -> {
            Menu m = menu(viewer, target, "notes", data.page, "notes-title");
            for (int i = 0; i < data.notes.size(); i++) {
                StaffStore.Note n = data.notes.get(i);
                m.notes.put(i, n.id);
                m.inventory.setItem(i, item(Material.PAPER, message(viewer, "note-item", "id", n.id.toString()), Arrays.asList(
                        message(viewer, "author", "author", n.authorName),
                        message(viewer, "created", "date", plugin.formatDatePublic(n.created)),
                        ChatColor.GRAY + safePreview(n.text), message(viewer, "read-hint"))));
            }
            if (data.total == 0) m.inventory.setItem(13, button(viewer, Material.BARRIER, "no-notes"));
            if (data.page > 0) m.inventory.setItem(45, button(viewer, Material.ARROW, "previous"));
            m.next = ((long)data.page + 1) * PAGE_SIZE < data.total;
            if (m.next) m.inventory.setItem(53, button(viewer, Material.ARROW, "next"));
            if (allowed(viewer, "notes.add")) m.inventory.setItem(47, button(viewer, Material.WRITABLE_BOOK, "add-note"));
            if (enabled("tags") && allowed(viewer, "tags.view")) m.inventory.setItem(51, button(viewer, Material.NAME_TAG, "tags-button"));
            viewer.openInventory(m.inventory);
        });
    }
    private static String safePreview(String text) {
        String preview = text.replace('\n', ' ').replace('\t', ' ');
        return preview.length() > 60 ? preview.substring(0, 60) + "…" : preview;
    }
    public static List<String> lines(String text, int width) {
        if (width < 2) throw new IllegalArgumentException("line width");
        List<String> result = new ArrayList<>();
        for (String paragraph : text.split("\n", -1)) {
            String plain = paragraph.replace('\t', ' ');
            if (plain.isEmpty()) result.add("");
            for (int offset = 0; offset < plain.length();) {
                int end = Math.min(offset + width, plain.length());
                if (end < plain.length() && Character.isHighSurrogate(plain.charAt(end - 1))) end--;
                result.add(plain.substring(offset, end)); offset = end;
            }
        }
        return result;
    }
    private void openNote(Player viewer, UUID target, UUID id, int page) {
        if (!check(viewer, "notes.view")) return;
        render(viewer, target, "notes.view", store.get(target, id), note -> {
            if (note == null) { send(viewer, "not-found"); openNotes(viewer, target, 0); return; }
            List<String> text = lines(note.text, 48);
            int p = Math.max(0, Math.min(page, (text.size() - 1) / 12));
            Menu m = menu(viewer, target, "note", p, "note-title");
            m.note = note;
            List<String> lore = new ArrayList<>();
            lore.add(message(viewer, "author", "author", note.authorName));
            lore.add(message(viewer, "author-uuid", "uuid", note.author.toString()));
            lore.add(message(viewer, "created", "date", plugin.formatDatePublic(note.created)));
            lore.add(message(viewer, "note-item", "id", note.id.toString()));
            lore.add(" ");
            for (int i = p * 12; i < Math.min(text.size(), (p + 1) * 12); i++) lore.add(ChatColor.WHITE + text.get(i));
            m.inventory.setItem(13, item(Material.BOOK, message(viewer, "view-note"), lore));
            if (p > 0) m.inventory.setItem(45, button(viewer, Material.ARROW, "previous"));
            m.next = (p + 1) * 12 < text.size();
            if (m.next) m.inventory.setItem(53, button(viewer, Material.ARROW, "next"));
            if (allowed(viewer, "notes.delete")) m.inventory.setItem(51, button(viewer, Material.BARRIER, "delete-note"));
            viewer.openInventory(m.inventory);
        });
    }
    public void openTags(Player viewer, UUID target, int requested) {
        if (!check(viewer, "tags.view")) return;
        render(viewer, target, "tags.view", store.tags(target), assigned -> {
            Set<String> ids = new LinkedHashSet<>(definitions.keySet());
            ids.addAll(assigned);
            List<String> all = new ArrayList<>(ids);
            int page = Math.max(0, Math.min(requested, Math.max(0, (all.size() - 1) / PAGE_SIZE)));
            Menu m = menu(viewer, target, "tags", page, "tags-title");
            m.assigned = Collections.unmodifiableSet(assigned);
            for (int i = page * PAGE_SIZE; i < Math.min(all.size(), (page + 1) * PAGE_SIZE); i++) {
                String id = all.get(i);
                Tag tag = definitions.get(id);
                List<String> lore = new ArrayList<>();
                if (tag != null && !tag.description.isEmpty()) for (String line : lines(TagTranslations.text(id, "description", tag.description,
                        (key, fallback) -> plugin.getMessage(viewer, key, fallback)), 48))
                    lore.add(ChatColor.translateAlternateColorCodes('&', line));
                lore.add(message(viewer, "tag-id", "id", id));
                lore.add(message(viewer, assigned.contains(id) ? "assigned" : "unassigned"));
                if (allowed(viewer, "tags.manage")) lore.add(message(viewer, assigned.contains(id) ? "remove-tag" : "assign-tag"));
                m.tags.put(i % PAGE_SIZE, id);
                m.inventory.setItem(i % PAGE_SIZE, item(tag == null ? Material.BARRIER : tag.icon, tagName(viewer, id), lore));
            }
            if (all.isEmpty()) m.inventory.setItem(13, button(viewer, Material.BARRIER, "no-tags"));
            if (page > 0) m.inventory.setItem(45, button(viewer, Material.ARROW, "previous"));
            m.next = (page + 1) * PAGE_SIZE < all.size();
            if (m.next) m.inventory.setItem(53, button(viewer, Material.ARROW, "next"));
            if (enabled("notes") && allowed(viewer, "notes.view")) m.inventory.setItem(47, button(viewer, Material.WRITABLE_BOOK, "notes-button"));
            viewer.openInventory(m.inventory);
        });
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void click(InventoryClickEvent event) {
        Inventory top = ru.stepanyaa.playerManager.util.BukkitCompat.topInventory(event.getView());
        Menu m = menus.get(top);
        if (m == null) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player)) return;
        Player p = (Player)event.getWhoClicked();
        if (!m.viewer.equals(p.getUniqueId()) || m.inventory != top || m.used
                || event.getRawSlot() < 0 || event.getRawSlot() >= top.getSize()
                || event.getClick() != ClickType.LEFT && event.getClick() != ClickType.RIGHT) return;
        int slot = event.getRawSlot();
        String permission = m.kind.equals("tags") ? "tags.view" : "notes.view";
        if (!m.kind.equals("loading") && !check(p, permission)) { p.closeInventory(); return; }
        m.used = true;
        main(() -> {
            if (!p.isOnline() || ru.stepanyaa.playerManager.util.BukkitCompat.topInventory(p.getOpenInventory()) != top) return;
            if (slot == 49) {
                if (m.kind.equals("note") || m.kind.equals("confirm")) openNotes(p, m.target, 0);
                else plugin.getPlayerSearchGUI().openPlayerMenuByUuid(p, m.target.toString());
            } else if (m.kind.equals("notes")) {
                if (m.notes.containsKey(slot)) openNote(p, m.target, m.notes.get(slot), 0);
                else if (slot == 45 && m.page > 0) openNotes(p, m.target, m.page - 1);
                else if (slot == 53 && m.next) openNotes(p, m.target, m.page + 1);
                else if (slot == 47) startInput(p, m.target);
                else if (slot == 51) openTags(p, m.target, 0);
            } else if (m.kind.equals("note")) {
                if (slot == 45 && m.page > 0) openNote(p, m.target, m.note.id, m.page - 1);
                else if (slot == 53 && m.next) openNote(p, m.target, m.note.id, m.page + 1);
                else if (slot == 51 && check(p, "notes.delete")) {
                    Menu confirm = menu(p, m.target, "confirm", 0, "delete-title");
                    confirm.note = m.note;
                    confirm.inventory.setItem(11, button(p, Material.RED_CONCRETE, "confirm-delete"));
                    confirm.inventory.setItem(15, button(p, Material.GREEN_CONCRETE, "cancel"));
                    p.openInventory(confirm.inventory);
                }
            } else if (m.kind.equals("confirm")) {
                if (slot == 11 && check(p, "notes.view") && check(p, "notes.delete")) {
                    p.closeInventory(); delete(p, m.target, m.note.id, () -> openNotes(p, m.target, 0));
                } else if (slot == 15) openNote(p, m.target, m.note.id, 0);
            } else if (m.kind.equals("tags")) {
                if (m.tags.containsKey(slot)) {
                    String id = m.tags.get(slot);
                    if (check(p, "tags.manage")) {
                        p.closeInventory(); changeTag(p, m.target, id, !m.assigned.contains(id), () -> openTags(p, m.target, m.page));
                    }
                } else if (slot == 45 && m.page > 0) openTags(p, m.target, m.page - 1);
                else if (slot == 53 && m.next) openTags(p, m.target, m.page + 1);
                else if (slot == 47) openNotes(p, m.target, 0);
            }
            m.used = false;
        });
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void drag(InventoryDragEvent event) {
        if (menus.containsKey(ru.stepanyaa.playerManager.util.BukkitCompat.topInventory(event.getView()))) event.setCancelled(true);
    }
    @EventHandler
    public void close(InventoryCloseEvent event) {
        if (menus.remove(event.getInventory()) != null) requests.remove(event.getPlayer().getUniqueId());
    }
    public boolean isInputActive(UUID id) { return inputs.containsKey(id); }
    public boolean isWriting(UUID id) { return writes.contains(id); }
    private void startInput(Player p, UUID target) {
        if (!check(p, "notes.add")) return;
        if (inputs.containsKey(p.getUniqueId()) || writes.contains(p.getUniqueId())
                || plugin.pendingActions.containsKey(p.getUniqueId()) || plugin.getPlayerSearchGUI().hasPendingInput(p.getUniqueId())) {
            send(p, "busy"); return;
        }
        p.closeInventory();
        Input input = new Input(target);
        inputs.put(p.getUniqueId(), input);
        int seconds = Math.max(10, Math.min(3600, plugin.getConfig().getInt("player-notes.input-timeout-seconds", 120)));
        input.timeout = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (inputs.get(p.getUniqueId()) == input) cancel(p, "timed-out");
        }, seconds * 20L);
        send(p, "input-prompt", "player", name(target), "max", String.valueOf(maxLength()), "seconds", String.valueOf(seconds));
    }
    private void cancel(Player p, String key) {
        Input input = inputs.remove(p.getUniqueId());
        if (input != null) {
            if (input.timeout != null) input.timeout.cancel();
            if (key != null) send(p, key);
        }
    }
    @EventHandler(priority = EventPriority.LOWEST)
    public void chat(AsyncPlayerChatEvent event) {
        Player p = event.getPlayer();
        Input input = inputs.get(p.getUniqueId());
        if (input == null) return;
        event.setCancelled(true);
        if (!input.claimed.compareAndSet(false, true)) return;
        String text = event.getMessage().trim();
        main(() -> {
            if (!p.isOnline() || inputs.get(p.getUniqueId()) != input) return;
            if (text.equalsIgnoreCase("cancel")) { cancel(p, "cancelled"); return; }
            if (!check(p, "notes.add")) { cancel(p, null); return; }
            if (!validText(text, maxLength())) {
                send(p, "invalid-text", "max", String.valueOf(maxLength())); input.claimed.set(false); return;
            }
            cancel(p, null);
            add(p, input.target, input.noteId, text, () -> {
                if (allowed(p, "notes.view")) openNotes(p, input.target, 0);
            });
        });
    }
    @EventHandler(priority = EventPriority.LOWEST)
    public void cancelCommand(PlayerCommandPreprocessEvent event) {
        if (!isInputActive(event.getPlayer().getUniqueId())) return;
        String command = event.getMessage().trim();
        if (command.equalsIgnoreCase("/cancel") || command.equalsIgnoreCase("/pm notes cancel")
                || command.equalsIgnoreCase("/playermanager notes cancel")) {
            event.setCancelled(true); cancel(event.getPlayer(), "cancelled");
        }
    }
    @EventHandler public void quit(PlayerQuitEvent event) {
        cancel(event.getPlayer(), null);
        requests.remove(event.getPlayer().getUniqueId());
    }
    private <T> void write(CommandSender sender, CompletableFuture<T> future, Consumer<T> callback) {
        UUID id = sender instanceof Player ? ((Player)sender).getUniqueId() : null;
        if (id != null) writes.add(id);
        future.whenComplete((value, error) -> main(() -> {
            if (id != null) writes.remove(id);
            if (sender instanceof Player && !((Player)sender).isOnline()) return;
            if (error != null) send(sender, "storage-error");
            else callback.accept(value);
        }));
    }
    private boolean busy(CommandSender sender) {
        if (sender instanceof Player && writes.contains(((Player)sender).getUniqueId())) { send(sender, "busy"); return true; }
        return false;
    }
    private Runnable guardedNavigation(CommandSender sender, Runnable after) {
        if (after == null || !(sender instanceof Player)) return after;
        Player player = (Player)sender;
        Inventory expected = ru.stepanyaa.playerManager.util.BukkitCompat.topInventory(player.getOpenInventory());
        return () -> {
            if (player.isOnline() && ru.stepanyaa.playerManager.util.BukkitCompat.topInventory(player.getOpenInventory()) == expected
                    && !inputs.containsKey(player.getUniqueId())) after.run();
        };
    }
    private void add(CommandSender sender, UUID target, UUID id, String text, Runnable after) {
        if (!check(sender, "notes.add") || busy(sender)) return;
        if (!validText(text, maxLength())) { send(sender, "invalid-text", "max", String.valueOf(maxLength())); return; }
        UUID author = sender instanceof Player ? ((Player)sender).getUniqueId() : new UUID(0, 0);
        String authorName = sender instanceof Player ? ((Player)sender).getDisplayName() : sender.getName();
        StaffStore.Note note = new StaffStore.Note(id, target, author, authorName, text, System.currentTimeMillis());
        Runnable navigation = guardedNavigation(sender, after);
        write(sender, store.add(note), changed -> {
            send(sender, changed ? "note-added" : "unchanged", "id", id.toString());
            if (navigation != null) navigation.run();
        });
    }
    private void delete(CommandSender sender, UUID target, UUID id, Runnable after) {
        if (!check(sender, "notes.delete") || busy(sender)) return;
        Runnable navigation = guardedNavigation(sender, after);
        write(sender, store.delete(target, id), changed -> {
            send(sender, changed ? "note-deleted" : "not-found");
            if (navigation != null) navigation.run();
        });
    }
    private void changeTag(CommandSender sender, UUID target, String id, boolean assign, Runnable after) {
        if (!check(sender, "tags.manage") || busy(sender)) return;
        if (!validTag(id) || assign && !definitions.containsKey(id)) { send(sender, "invalid-tag"); return; }
        Runnable navigation = guardedNavigation(sender, after);
        write(sender, store.tag(target, id, assign), changed -> {
            send(sender, changed ? (assign ? "tag-assigned" : "tag-removed") : "unchanged", "id", id);
            if (navigation != null) navigation.run();
        });
    }
    public boolean command(CommandSender sender, String[] args) {
        if (args.length == 0 || !args[0].equalsIgnoreCase("notes") && !args[0].equalsIgnoreCase("tags")) return false;
        boolean notes = args[0].equalsIgnoreCase("notes");
        if (notes && args.length == 2 && args[1].equalsIgnoreCase("cancel")) {
            if (sender instanceof Player) cancel((Player)sender, "cancelled");
            return true;
        }
        String feature = notes ? "notes" : "tags";
        String operation = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "";
        boolean modify = operation.equals("add") || operation.equals("delete") || operation.equals("remove");
        String permission = feature + "." + (modify ? (notes ? (operation.equals("add") ? "add" : "delete") : "manage") : "view");
        if (!check(sender, permission)) return true;
        int targetIndex = modify || operation.equals("read") ? 2 : 1;
        if (args.length <= targetIndex) { send(sender, notes ? "notes-usage" : "tags-usage"); return true; }
        UUID target = resolve(args[targetIndex]);
        if (target == null) { send(sender, "unknown-player"); return true; }
        try {
            if (notes && operation.equals("add")) {
                if (args.length == 3 && sender instanceof Player) startInput((Player)sender, target);
                else if (args.length >= 4) add(sender, target, UUID.randomUUID(), String.join(" ", Arrays.copyOfRange(args, 3, args.length)), null);
                else send(sender, "notes-usage");
            } else if (notes && operation.equals("delete")) {
                if (args.length != 4 && args.length != 5) { send(sender, "notes-usage"); return true; }
                UUID id = canonicalUuid(args[3]);
                if (args.length == 5 && args[4].equalsIgnoreCase("confirm")) delete(sender, target, id, null);
                else send(sender, "delete-command-confirm", "player", target.toString(), "id", id.toString());
            } else if (notes && operation.equals("read")) {
                if (args.length != 4) { send(sender, "notes-usage"); return true; }
                UUID id = canonicalUuid(args[3]);
                if (sender instanceof Player) openNote((Player)sender, target, id, 0);
                else result(sender, store.get(target, id), note -> {
                    if (!check(sender, "notes.view")) return;
                    if (note == null) send(sender, "not-found");
                    else { send(sender, "author", "author", note.authorName); send(sender, "created", "date", plugin.formatDatePublic(note.created)); sender.sendMessage(note.text); }
                });
            } else if (!notes && (operation.equals("add") || operation.equals("remove"))) {
                if (args.length != 4) send(sender, "tags-usage");
                else changeTag(sender, target, args[3], operation.equals("add"), null);
            } else if (!modify && !operation.equals("read")) {
                if (args.length > (notes ? 3 : 2)) { send(sender, notes ? "notes-usage" : "tags-usage"); return true; }
                int page = notes && args.length == 3 ? Integer.parseInt(args[2]) - 1 : 0;
                if (page < 0) throw new IllegalArgumentException();
                if (sender instanceof Player) {
                    if (notes) openNotes((Player)sender, target, page);
                    else openTags((Player)sender, target, 0);
                } else if (notes) result(sender, store.page(target, page, PAGE_SIZE), data -> {
                    if (!check(sender, "notes.view")) return;
                    send(sender, "notes-title", "player", name(target), "page", String.valueOf(data.page + 1));
                    if (data.notes.isEmpty()) send(sender, "no-notes");
                    for (StaffStore.Note n : data.notes) send(sender, "console-note", "id", n.id.toString(), "author", n.authorName,
                            "date", plugin.formatDatePublic(n.created), "text", safePreview(n.text));
                });
                else result(sender, store.tags(target), tags -> {
                    if (!check(sender, "tags.view")) return;
                    if (tags.isEmpty()) send(sender, "no-tags");
                    for (String id : tags) send(sender, "tag-id", "id", id);
                });
            } else send(sender, notes ? "notes-usage" : "tags-usage");
        } catch (IllegalArgumentException e) { send(sender, "invalid-input"); }
        return true;
    }
    public List<String> complete(CommandSender sender, String[] args) {
        List<String> choices = new ArrayList<>();
        if (args.length == 1) {
            if (enabled("notes") && (allowed(sender, "notes.view") || allowed(sender, "notes.add") || allowed(sender, "notes.delete"))) choices.add("notes");
            if (enabled("tags") && (allowed(sender, "tags.view") || allowed(sender, "tags.manage"))) choices.add("tags");
        } else {
            boolean notes = args[0].equalsIgnoreCase("notes");
            String f = notes ? "notes" : "tags";
            if (!enabled(f)) return choices;
            if (args.length == 2) {
                if (allowed(sender, f + ".view")) { choices.addAll(playerNames()); if (notes) choices.add("read"); }
                if (allowed(sender, notes ? "notes.add" : "tags.manage")) choices.add("add");
                if (allowed(sender, notes ? "notes.delete" : "tags.manage")) choices.add(notes ? "delete" : "remove");
                if (notes && sender instanceof Player && isInputActive(((Player)sender).getUniqueId())) choices.add("cancel");
            } else if (args.length == 3) {
                String op = args[1].toLowerCase(Locale.ROOT);
                String permission = notes ? (op.equals("add") ? "notes.add" : op.equals("delete") ? "notes.delete" : "notes.view") : (op.equals("add") || op.equals("remove") ? "tags.manage" : "tags.view");
                if (Arrays.asList("add", "delete", "remove", "read").contains(op) && allowed(sender, permission)) choices.addAll(playerNames());
            } else if (!notes && args.length == 4 && allowed(sender, "tags.manage") && (args[1].equalsIgnoreCase("add") || args[1].equalsIgnoreCase("remove"))) {
                choices.addAll(definitions.keySet());
            } else if (notes && args.length == 5 && args[1].equalsIgnoreCase("delete") && allowed(sender, "notes.delete")) choices.add("confirm");
        }
        String partial = args[args.length - 1].toLowerCase(Locale.ROOT);
        choices.removeIf(s -> !s.toLowerCase(Locale.ROOT).startsWith(partial));
        Collections.sort(choices, String.CASE_INSENSITIVE_ORDER);
        return choices;
    }
    private List<String> playerNames() {
        Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        ConfigurationSection players = plugin.getPlayerDataConfig().getConfigurationSection("players");
        if (players != null) for (String id : players.getKeys(false)) {
            String name = players.getString(id + ".name"); if (name != null) names.add(name);
        }
        for (Player p : Bukkit.getOnlinePlayers()) names.add(p.getName());
        return new ArrayList<>(names);
    }
    public void shutdown() {
        stopped = true;
        for (Input input : inputs.values()) if (input.timeout != null) input.timeout.cancel();
        inputs.clear(); requests.clear(); writes.clear();
        for (Player p : Bukkit.getOnlinePlayers()) if (menus.containsKey(ru.stepanyaa.playerManager.util.BukkitCompat.topInventory(p.getOpenInventory()))) p.closeInventory();
        menus.clear();
    }
}
