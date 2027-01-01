package ru.stepanyaa.playerManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

import dev.faststats.ErrorTracker;
import dev.faststats.data.Metric;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.OfflinePlayer;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bstats.bukkit.Metrics;
import dev.faststats.bukkit.BukkitContext;

public class PlayerManager extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {
    public static final ErrorTracker ERROR_TRACKER = ErrorTracker.contextAware();
    private final AtomicInteger gameCount = new AtomicInteger();

    private BukkitContext context;
    private ru.stepanyaa.playerManager.portable.BukkitNativePlatform nativePlatform;
    private ru.stepanyaa.playerManager.portable.NativeEngine nativeEngine;

    private File playerDataFile;
    private FileConfiguration playerDataConfig;
    private PlayerSearchGUI playerSearchGUI;
    private PlayerManagerIpGUI playerManagerIpGUI;
    private MessageManager messageManager;
    private ru.stepanyaa.playerManager.menu.MenuHistory menuHistory;
    private ru.stepanyaa.playerManager.staff.StaffService staffService;

    public ru.stepanyaa.playerManager.staff.StaffService getStaffService() { return staffService; }
    private ru.stepanyaa.playerManager.jail.JailManager jailManager;
    private ru.stepanyaa.playerManager.jail.JailHistory jailHistory;
    private ru.stepanyaa.playerManager.jail.JailGUI jailGUI;
    private ru.stepanyaa.playerManager.jail.JailHistoryGUI jailHistoryGUI;
    private ru.stepanyaa.playerManager.punish.PunishmentManager punishmentManager;
    private ru.stepanyaa.playerManager.util.ActivityStatusManager activityStatusManager;
    private ru.stepanyaa.playerManager.util.FreezeManager freezeManager;
    private ru.stepanyaa.playerManager.quit.QuitTracker quitTracker;
    private ru.stepanyaa.playerManager.inventory.OfflineInventoryManager offlineInventoryManager;
    private ru.stepanyaa.playerManager.inventory.InventoryViewGUI inventoryViewGUI;
    private ru.stepanyaa.playerManager.util.SkinService skinService;
    private ru.stepanyaa.playerManager.storage.DataStore dataStore;
    private volatile boolean playerDataDirty = false;
    private volatile boolean playerDataSaveScheduled = false;
    private final Object playerDataSaveLock = new Object();
    private final List<String> cachedPlayerNames = new ArrayList<>();
    private final Set<String> adminUUIDs = new HashSet<>();
    public final Map<UUID, BiConsumer<String, Player>> pendingActions = new HashMap<>();

    @Override
    public void onEnable() {
        if (ru.stepanyaa.playerManager.portable.BukkitNativePlatform.isFolia()) {
            nativePlatform = new ru.stepanyaa.playerManager.portable.BukkitNativePlatform(this);
            try {
                nativeEngine = nativePlatform.boot();
            } catch (Exception exception) {
                getLogger().log(java.util.logging.Level.SEVERE, "Cannot start Folia native adapter", exception);
                getServer().getPluginManager().disablePlugin(this);
            }
            return;
        }
        context = new BukkitContext.Factory(this, "4ea8158bdc0ac2f372861cba02783a3f")
            .errorTrackerService(ERROR_TRACKER)
            .metrics(factory -> factory
                    .addMetric(Metric.number("game_count", gameCount::get))
                    .addMetric(Metric.string("server_version", () -> "1.0.0"))

                    .onFlush(() -> gameCount.set(0))

                    .create())
            .create();
        this.saveDefaultConfig();
        this.reloadConfig();

        this.messageManager = new MessageManager(this);
        this.messageManager.init();

        this.playerDataFile = new File(this.getDataFolder(), "player_data.yml");
        if (!this.playerDataFile.exists()) {
            this.playerDataFile.getParentFile().mkdirs();
            this.saveResource("player_data.yml", false);
        }
        context.ready();
        this.playerDataConfig = YamlConfiguration.loadConfiguration(this.playerDataFile);
        if (!this.playerDataFile.canWrite()) {
            getLogger().severe("Cannot write to player_data.yml! Check file permissions in " + this.playerDataFile.getAbsolutePath());
        }
        if (this.playerDataConfig.getConfigurationSection("players") == null) {
            this.playerDataConfig.createSection("players");
            this.savePlayerDataConfig();
        }

        Runnable saver = new Runnable() {
            @Override
            public void run() {
                savePlayerDataConfig();
            }
        };
        this.dataStore = new ru.stepanyaa.playerManager.storage.DataStore(this, this.playerDataConfig, saver);
        this.dataStore.start();
        this.punishmentManager = new ru.stepanyaa.playerManager.punish.PunishmentManager(this);
        this.activityStatusManager = new ru.stepanyaa.playerManager.util.ActivityStatusManager(this);
        this.freezeManager = new ru.stepanyaa.playerManager.util.FreezeManager(this);
        this.quitTracker = new ru.stepanyaa.playerManager.quit.QuitTracker(this, this.playerDataConfig, saver);
        this.offlineInventoryManager =
                new ru.stepanyaa.playerManager.inventory.OfflineInventoryManager(this, this.playerDataConfig, saver, this.dataStore);
        this.skinService = new ru.stepanyaa.playerManager.util.SkinService(this, this.dataStore);
        if (!this.skinService.hasSkinsRestorer()) {
            getLogger().info(getMessage("skin.skinsrestorer-missing",
                    "SkinsRestorer not found - vanilla skins are used."));
        }
        this.jailManager = new ru.stepanyaa.playerManager.jail.JailManager(this);
        this.jailManager.reload();
        this.jailHistory = new ru.stepanyaa.playerManager.jail.JailHistory(
                this.playerDataConfig, saver, getConfig().getInt("jail.history-size", 25));

        try {
            this.menuHistory = new ru.stepanyaa.playerManager.menu.MenuHistory(
                    getDataFolder().toPath().resolve("menu-state"),
                    error -> getLogger().log(java.util.logging.Level.WARNING, "Cannot save menu history", error));
        } catch (IOException error) {
            getLogger().log(java.util.logging.Level.SEVERE, "Cannot load menu history", error);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        this.playerSearchGUI = new PlayerSearchGUI(this);
        this.staffService = new ru.stepanyaa.playerManager.staff.StaffService(this);
        this.getServer().getPluginManager().registerEvents(this.staffService, this);
        this.skinService.setGuiRefresh(new Runnable() {
            @Override
            public void run() {
                if (playerSearchGUI != null) {
                    playerSearchGUI.refreshOpenGUIs();
                }
            }
        });
        this.playerManagerIpGUI = new PlayerManagerIpGUI(this, this.playerSearchGUI);
        this.inventoryViewGUI = new ru.stepanyaa.playerManager.inventory.InventoryViewGUI(this);
        this.jailGUI = new ru.stepanyaa.playerManager.jail.JailGUI(this);
        this.jailHistoryGUI = new ru.stepanyaa.playerManager.jail.JailHistoryGUI(this);

        this.getServer().getPluginManager().registerEvents(this, this);
        this.getServer().getPluginManager().registerEvents(this.playerSearchGUI, this);
        this.getServer().getPluginManager().registerEvents(this.playerManagerIpGUI, this);
        this.getServer().getPluginManager().registerEvents(this.freezeManager, this);
        this.getServer().getPluginManager().registerEvents(this.quitTracker, this);
        this.getServer().getPluginManager().registerEvents(this.offlineInventoryManager, this);
        this.getServer().getPluginManager().registerEvents(this.inventoryViewGUI, this);
        this.getServer().getPluginManager().registerEvents(this.jailGUI, this);
        this.getServer().getPluginManager().registerEvents(this.jailHistoryGUI, this);
        try {
            this.getServer().getPluginManager()
                    .registerEvents(new ru.stepanyaa.playerManager.util.LocaleListener(this), this);
        } catch (Throwable throwable) {
            getLogger().info("PlayerLocaleChangeEvent is not available on this server, "
                    + "languages will only be detected on join.");
        }
        PluginCommand command = this.getCommand("playermanager");
        if (command != null) {
            command.setExecutor(this);
            command.setTabCompleter(this);
            command.setPermissionMessage(ChatColor.RED + getMessage("error.no-permission", "You don't have permission!"));
        } else {
            getLogger().warning(getMessage("warning.command-register-fail", "Failed to register command 'playermanager'!"));
        }
        cachedPlayerNames.clear();
        for (OfflinePlayer offlinePlayer : Bukkit.getOfflinePlayers()) {
            String name = offlinePlayer.getName();
            if (name != null && !name.isEmpty()) {
                cachedPlayerNames.add(name.toLowerCase());
            }
        }
        cachedPlayerNames.sort(String.CASE_INSENSITIVE_ORDER);
        getLogger().info("Initialized player name cache: " + cachedPlayerNames.size() + " players");

        adminUUIDs.clear();
        adminUUIDs.addAll(getConfig().getStringList("admin-uuids"));

        java.util.logging.Logger authlibLogger = java.util.logging.Logger.getLogger("com.mojang.authlib");
        authlibLogger.setLevel(java.util.logging.Level.WARNING);

        for (Player player : Bukkit.getOnlinePlayers()) {
            this.loadPlayerMenuState(player);
            this.updatePlayerDataOnJoin(player);
            this.messageManager.cacheLocale(player);
            this.skinService.refresh(player);
        }
        this.messageManager.checkForUpdates();
        checkConfigInactivityPeriod();
        schedulePlayerDataCleanup();
        getLogger().info(getMessage("warning.plugin-enabled", "PlayerManager enabled with language: %lang%")
                .replace("%lang%", messageManager.isAutoLanguage()
                        ? "auto (fallback " + messageManager.getLanguage() + ")"
                        : messageManager.getLanguage()));
        getLogger().info("Running on " + Bukkit.getName() + " " + Bukkit.getBukkitVersion()
                + " (compiled API baseline: 1.16.1; experimental platform build).");

        int pluginId = 30935;
        Metrics metrics = new Metrics(this, pluginId);
    }

    @Override
    public void onDisable() {
        if (nativePlatform != null) {
            if (nativeEngine != null) nativeEngine.close();
            else nativePlatform.close();
            return;
        }
        if (staffService != null) staffService.shutdown();
        if (playerSearchGUI != null) playerSearchGUI.shutdownChatInputs();
        if (this.inventoryViewGUI != null) {
            this.inventoryViewGUI.closeAll();
        }
        if (this.offlineInventoryManager != null) {
            for (Player online : Bukkit.getOnlinePlayers()) {
                this.offlineInventoryManager.snapshot(online);
            }
        }
        saveAllPlayerMenuStates();
        if (menuHistory != null) menuHistory.close();
        savePlayerDataConfigNow();
        if (this.skinService != null) {
            this.skinService.stopWorker();
        }
        if (this.dataStore != null) {
            this.dataStore.shutdown();
        }
        if (context != null) context.shutdown();
    }

    public ru.stepanyaa.playerManager.jail.JailManager getJailManager() {
        return this.jailManager;
    }

    public ru.stepanyaa.playerManager.jail.JailHistory getJailHistory() {
        return this.jailHistory;
    }

    public ru.stepanyaa.playerManager.jail.JailGUI getJailGUI() {
        return this.jailGUI;
    }

    public ru.stepanyaa.playerManager.jail.JailHistoryGUI getJailHistoryGUI() {
        return this.jailHistoryGUI;
    }

    public ru.stepanyaa.playerManager.punish.PunishmentManager getPunishmentManager() {
        return this.punishmentManager;
    }

    public ru.stepanyaa.playerManager.util.ActivityStatusManager getActivityStatusManager() {
        return this.activityStatusManager;
    }

    public ru.stepanyaa.playerManager.util.FreezeManager getFreezeManager() {
        return this.freezeManager;
    }

    public ru.stepanyaa.playerManager.quit.QuitTracker getQuitTracker() {
        return this.quitTracker;
    }

    public ru.stepanyaa.playerManager.inventory.OfflineInventoryManager getOfflineInventoryManager() {
        return this.offlineInventoryManager;
    }

    public ru.stepanyaa.playerManager.inventory.InventoryViewGUI getInventoryViewGUI() {
        return this.inventoryViewGUI;
    }

    public String formatDatePublic(long timestamp) {
        if (timestamp <= 0L) {
            return "-";
        }
        String pattern = getConfig().getString("date-format", "dd.MM.yyyy HH:mm");
        return new java.text.SimpleDateFormat(pattern).format(new java.util.Date(timestamp));
    }

    private void schedulePlayerDataCleanup() {
        long intervalHours = Math.max(1, getConfig().getLong("cleanup-interval-hours", 24));
        long intervalTicks = intervalHours * 20 * 60 * 60;

        Bukkit.getScheduler().runTaskAsynchronously(this, this::runCleanupTask);

        if (intervalHours > 0) {
            Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::runCleanupTask, intervalTicks, intervalTicks);
        }
    }

    private void runCleanupTask() {
        long maxInactivityDays = getConfig().getLong("max-inactivity-days", 30);
        if (maxInactivityDays <= 0) {
            getLogger().info("Player cleanup disabled (max-inactivity-days <= 0)");
            return;
        }

        long maxInactivityMillis = maxInactivityDays * 24L * 60 * 60 * 1000;
        long currentTime = System.currentTimeMillis();
        int removedCount = 0;

        ConfigurationSection playersSection = playerDataConfig.getConfigurationSection("players");
        if (playersSection == null) return;

        List<String> toRemove = new ArrayList<>();

        for (String uuid : playersSection.getKeys(false)) {
            String path = "players." + uuid + ".";
            long lastActivity = Math.max(
                    playerDataConfig.getLong(path + "last_login", 0L),
                    playerDataConfig.getLong(path + "last_logout", 0L)
            );

            if (lastActivity == 0 || (currentTime - lastActivity) <= maxInactivityMillis) {
                continue;
            }

            String name = playerDataConfig.getString(path + "name", "Unknown");
            OfflinePlayer offlinePlayer = Bukkit.getOfflinePlayer(UUID.fromString(uuid));

            if (isAdminPlayer(offlinePlayer)) {
                continue;
            }

            toRemove.add(uuid);
            long inactiveDays = (currentTime - lastActivity) / (24 * 60 * 60 * 1000L);
        }

        for (String uuid : toRemove) {
            playerDataConfig.set("players." + uuid, null);
            removedCount++;
        }

        if (removedCount > 0) {
            savePlayerDataConfig();
            getLogger().info("Cleanup completed: Removed " + removedCount + " inactive player(s).");
        }
    }

    private void checkConfigInactivityPeriod() {
        long maxInactivityDays = getConfig().getLong("max-inactivity-days", 30);
        if (maxInactivityDays > 365) {
            getLogger().severe(ChatColor.RED + getMessage("warning.max-inactivity-too-high", "Warning: max-inactivity-days (%days%) is set too high! Recommended maximum is 365 days.")
                    .replace("%days%", String.valueOf(maxInactivityDays)));
        }
    }

    public boolean isAdminPlayer(Player player) {
        return player.hasPermission("playermanager.admin") ||
                player.hasPermission("playermanager.gui");
    }

    public boolean isAdminPlayer(OfflinePlayer offlinePlayer) {
        if (offlinePlayer.isOnline()) {
            return offlinePlayer.getPlayer().hasPermission("playermanager.admin") ||
                    offlinePlayer.getPlayer().hasPermission("playermanager.gui");
        }
        return adminUUIDs.contains(offlinePlayer.getUniqueId().toString());
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length > 0 && (args[0].equalsIgnoreCase("notes") || args[0].equalsIgnoreCase("tags")))
            return staffService.complete(sender, args);
        if (!sender.hasPermission("playermanager.admin") && !hasAnyPermission(sender)) {
            return Collections.emptyList();
        }
        if (args.length == 1) {
            List<String> commands = new ArrayList<>(staffService.complete(sender, args));
            if (sender.hasPermission("playermanager.admin") || sender.hasPermission("playermanager.gui")) {
                commands.add("gui");
            }
            if (sender.hasPermission("playermanager.admin") || sender.hasPermission("playermanager.reload")) {
                commands.add("reload");
            }
            if (sender.hasPermission("playermanager.admin") || sender.hasPermission("playermanager.gui") || sender.hasPermission("playermanager.reset")) {
                commands.add("reset");
            }
            if (sender.hasPermission("playermanager.admin") || sender.hasPermission("playermanager.ban")) {
                commands.add("ban");
                commands.add("tempban");
            }
            if (sender.hasPermission("playermanager.admin") || sender.hasPermission("playermanager.jail")) {
                commands.add("jail");
                commands.add("unjail");
            }
            if (sender.hasPermission("playermanager.admin") || sender.hasPermission("playermanager.kick")) {
                commands.add("kick");
            }
            if (sender.hasPermission("playermanager.admin") || sender.hasPermission("playermanager.warn")) {
                commands.add("warn");
            }
            if (sender.hasPermission("playermanager.admin") || sender.hasPermission("playermanager.mute")) {
                commands.add("mute");
            }
            if (sender.hasPermission("playermanager.admin") || sender.hasPermission("playermanager.unban")) {
                commands.add("unban");
            }
            if (sender.hasPermission("playermanager.admin") || sender.hasPermission("playermanager.teleport")) {
                commands.add("teleport");
            }
            if (sender.hasPermission("playermanager.admin") || sender.hasPermission("playermanager.inventory")) {
                commands.add("inventory");
            }
            if (sender.hasPermission("playermanager.ip-search")) {
                commands.add("search-ip");
            }
            return commands.stream()
                    .filter(cmd -> cmd.toLowerCase().startsWith(args[0].toLowerCase()))
                    .sorted()
                    .collect(Collectors.toList());
        } else if (args.length == 2 && Arrays.asList("ban", "tempban", "kick", "warn", "mute", "unban", "jail", "unjail", "teleport", "inventory").contains(args[0].toLowerCase())) {
            String action = args[0].toLowerCase();
            if (action.equals("tempban")) {
                action = "ban";
            } else if (action.equals("unjail")) {
                action = "jail";
            }
            if (sender.hasPermission("playermanager.admin") || sender.hasPermission("playermanager." + action)) {
                String partialName = args[1].toLowerCase();
                List<String> matches = new ArrayList<>();
                if (action.equals("ban")) {
                    for (String name : cachedPlayerNames) {
                        if (name.startsWith(partialName) && !adminUUIDs.contains(getUUIDForName(name))) {
                            matches.add(name.substring(0, 1).toUpperCase() + name.substring(1));
                        }
                    }
                } else if (action.equals("unban")) {
                    ConfigurationSection playersSection = playerDataConfig.getConfigurationSection("players");
                    if (playersSection != null) {
                        for (String uuid : playersSection.getKeys(false)) {
                            if (playerDataConfig.getBoolean("players." + uuid + ".banned", false)) {
                                String name = playerDataConfig.getString("players." + uuid + ".name", "");
                                if (!name.isEmpty() && name.toLowerCase().startsWith(partialName) && !adminUUIDs.contains(uuid)) {
                                    matches.add(name.substring(0, 1).toUpperCase() + name.substring(1));
                                }
                            }
                        }
                    }
                } else {
                    for (Player onlinePlayer : Bukkit.getOnlinePlayers()) {
                        String name = onlinePlayer.getName().toLowerCase();
                        if (name.startsWith(partialName) && !adminUUIDs.contains(onlinePlayer.getUniqueId().toString())) {
                            matches.add(onlinePlayer.getName());
                        }
                    }
                }
                if (matches.size() > 50) {
                    matches = matches.subList(0, 50);
                }
                return matches;
            }
        } else if (args.length == 3 && Arrays.asList("ban", "warn", "mute").contains(args[0].toLowerCase())) {
            return Collections.singletonList("<reason>");
        } else if (args.length == 2 && args[0].equalsIgnoreCase("search-ip")) {
            if (!this.getConfig().getBoolean("features.ip-tab-complete", true)) {
                return Collections.emptyList();
            }

            if (sender.hasPermission("playermanager.admin") || sender.hasPermission("playermanager.ip-search")) {
                String partialIp = args[1];
                ConfigurationSection players = this.getPlayerDataConfig().getConfigurationSection("players");
                Set<String> matches = new HashSet<>();
                if (players != null) {
                    for (String uuid : players.getKeys(false)) {
                        String ip = this.getPlayerDataConfig().getString("players." + uuid + ".ip");
                        if (ip != null && ip.startsWith(partialIp)) {
                            matches.add(ip);
                        }
                    }
                }
                return new ArrayList<>(matches);
            }
        }
        return Collections.emptyList();
    }

    private String getUUIDForName(String name) {
        String path = "players.";
        ConfigurationSection playersSection = playerDataConfig.getConfigurationSection("players");
        if (playersSection != null) {
            for (String uuid : playersSection.getKeys(false)) {
                if (name.equalsIgnoreCase(playerDataConfig.getString(path + uuid + ".name"))) {
                    return uuid;
                }
            }
        }
        return null;
    }

    private boolean hasAnyPermission(CommandSender sender) {
        return sender.hasPermission("playermanager.notes.view") ||
                sender.hasPermission("playermanager.notes.add") ||
                sender.hasPermission("playermanager.notes.delete") ||
                sender.hasPermission("playermanager.tags.view") ||
                sender.hasPermission("playermanager.tags.manage") ||
                sender.hasPermission("playermanager.gui") ||
                sender.hasPermission("playermanager.reload") ||
                sender.hasPermission("playermanager.reset") ||
                sender.hasPermission("playermanager.ban") ||
                sender.hasPermission("playermanager.kick") ||
                sender.hasPermission("playermanager.warn") ||
                sender.hasPermission("playermanager.mute") ||
                sender.hasPermission("playermanager.unban") ||
                sender.hasPermission("playermanager.teleport") ||
                sender.hasPermission("playermanager.inventory");
    }

    public String getMessage(String key, String defaultValue) {
        return messageManager.getMessage(key, defaultValue);
    }

    public String getMessage(CommandSender sender, String key, String defaultValue) {
        return messageManager.getMessage(sender, key, defaultValue);
    }

    public void useLanguageOf(CommandSender sender) {
        if (messageManager != null) {
            messageManager.setViewer(sender);
        }
    }

    public ru.stepanyaa.playerManager.util.SkinService getSkinService() {
        return this.skinService;
    }

    public ru.stepanyaa.playerManager.storage.DataStore getDataStore() {
        return this.dataStore;
    }

    public void loadPlayerMenuState(Player player) {
        if (!player.hasPermission("playermanager.admin") && !player.hasPermission("playermanager.gui")) return;
        UUID uuid = player.getUniqueId();
        ru.stepanyaa.playerManager.menu.MenuHistory.State saved = menuHistory == null ? null : menuHistory.get(uuid);
        String lastMenu = saved == null ? this.playerDataConfig.getString("admin." + uuid + ".lastOpenedMenu", "search") : saved.view;
        int lastPage = saved == null ? this.playerDataConfig.getInt("admin." + uuid + ".lastPage", 0) : saved.page;
        String lastTarget = saved == null ? this.playerDataConfig.getString("admin." + uuid + ".lastTarget") : saved.target;
        this.playerSearchGUI.setLastOpenedMenu(uuid, lastMenu);
        this.playerSearchGUI.setLastPage(uuid, lastPage);
        this.playerSearchGUI.setLastTarget(uuid, lastTarget);
    }

    public void savePlayerMenuState(Player player) {
        if (player == null || (!player.hasPermission("playermanager.admin") && !player.hasPermission("playermanager.gui"))) return;
        UUID uuid = player.getUniqueId();
        String lastMenu = this.playerSearchGUI.getLastOpenedMenu(uuid);
        int lastPage = this.playerSearchGUI.getLastPage(uuid);
        String lastTarget = this.playerSearchGUI.getLastTarget(uuid);
        if (menuHistory != null) menuHistory.remember(uuid,
                new ru.stepanyaa.playerManager.menu.MenuHistory.State(lastMenu, lastPage, lastTarget));
    }

    private void saveAllPlayerMenuStates() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (playerSearchGUI != null) this.savePlayerMenuState(player);
        }
    }

    private void updatePlayerDataOnJoin(Player player) {
        String uuidStr = player.getUniqueId().toString();
        String path = "players." + uuidStr + ".";
        boolean needsSave = false;

        boolean isAdmin = isAdminPlayer(player);
        boolean storedAdmin = this.playerDataConfig.getBoolean(path + "isAdmin", false);
        if (storedAdmin != isAdmin) {
            this.playerDataConfig.set(path + "isAdmin", isAdmin);
            needsSave = true;
        }

        if (!this.playerDataConfig.contains(path + "first_played")) {
            this.playerDataConfig.set(path + "first_played", player.getFirstPlayed());
            needsSave = true;
        }
        this.playerDataConfig.set(path + "last_login", System.currentTimeMillis());
        this.playerDataConfig.set(path + "name", player.getName());
        String ip = null;
        if (player.getAddress() != null && player.getAddress().getAddress() != null) {
            ip = player.getAddress().getAddress().getHostAddress();
        }
        this.playerDataConfig.set(path + "ip", ip != null ? ip : "unknown");
        boolean storedBanned = this.playerDataConfig.getBoolean(path + "banned", false);
        boolean isBanned = player.isBanned();
        if (storedBanned != isBanned) {
            this.playerDataConfig.set(path + "banned", isBanned);
            needsSave = true;
        }
        String storedName = this.playerDataConfig.getString(path + "name", "");
        if (!player.getName().equals(storedName)) {
            this.playerDataConfig.set(path + "name", player.getName());
            needsSave = true;
        }
        if (needsSave) {
            this.savePlayerDataConfig();
        }
        messageManager.notifyUpdateIfAvailable(player);
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        String uuid = player.getUniqueId().toString();
        String path = "players." + uuid + ".";
        this.messageManager.cacheLocale(player);
        this.messageManager.setViewer(player);
        this.updatePlayerDataOnJoin(event.getPlayer());
        this.loadPlayerMenuState(event.getPlayer());
        String name = event.getPlayer().getName().toLowerCase();
        if (!cachedPlayerNames.contains(name)) {
            cachedPlayerNames.add(name);
            cachedPlayerNames.sort(String.CASE_INSENSITIVE_ORDER);
            getLogger().info("Added " + name + " to player name cache");
        }
        if (isAdminPlayer(event.getPlayer())) {
            adminUUIDs.add(event.getPlayer().getUniqueId().toString());
        }
        if (this.skinService != null) {
            final Player joined = player;
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (joined.isOnline()) {
                    this.skinService.refresh(joined);
                }
            }, 40L);
        }
    }
    public PlayerManagerIpGUI getPlayerManagerIpGUI() {
        return this.playerManagerIpGUI;
    }
    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        String uuidStr = player.getUniqueId().toString();
        String path = "players." + uuidStr + ".";
        long currentTime = System.currentTimeMillis();
        this.playerDataConfig.set(path + "last_logout", currentTime);
        this.playerDataConfig.set(path + "name", player.getName());
        this.savePlayerMenuState(player);
        this.playerSearchGUI.forgetViewerSession(player.getUniqueId());
        this.savePlayerDataConfig();
        if (!isAdminPlayer(player)) {
            adminUUIDs.remove(uuidStr);
        }
        this.messageManager.forget(player.getUniqueId());
    }

    @EventHandler
    public void onPlayerCommand(PlayerCommandPreprocessEvent event) {
        if (event.getMessage().toLowerCase().startsWith("/playermanager reset")) {
            if (!event.getPlayer().hasPermission("playermanager.admin") && !event.getPlayer().hasPermission("playermanager.gui") && !event.getPlayer().hasPermission("playermanager.reset")) {
                event.getPlayer().sendMessage(ChatColor.RED + getMessage("error.no-permission", "You don't have permission!"));
                event.setCancelled(true);
                return;
            }
            this.playerSearchGUI.resetSearch(event.getPlayer());
            event.setCancelled(true);
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        this.messageManager.setViewer(sender);
        if (staffService.command(sender, args)) return true;
        if (!sender.hasPermission("playermanager.admin") && !hasAnyPermission(sender)) {
            sender.sendMessage(ChatColor.RED + getMessage("error.no-permission", "You don't have permission!"));
            return true;
        }
        if (!(sender instanceof Player)) {
            sender.sendMessage(ChatColor.RED + getMessage("error.player-only", "This command is for players only!"));
            return true;
        }
        Player admin = (Player) sender;
        if (args.length == 0) {
            if (admin.hasPermission("playermanager.admin") || admin.hasPermission("playermanager.gui")) {
                this.playerSearchGUI.openLastGUIMenu(admin);
            } else {
                admin.sendMessage(messageManager.getMessage("error.no-permission", "&cYou don't have permission!"));
            }
            return true;
        }
        String action = args[0].toLowerCase();
        if (action.equals("gui")) {
            if (!sender.hasPermission("playermanager.admin") && !sender.hasPermission("playermanager.gui")) {
                sender.sendMessage(ChatColor.RED + getMessage("error.no-permission", "You don't have permission!"));
                return true;
            }
            if (args.length != 1) {
                sender.sendMessage(ChatColor.RED + getMessage("command.usage-gui", "Usage: /playermanager gui"));
                return true;
            }
            this.playerSearchGUI.openLastGUIMenu(admin);
            return true;
        }
        if (action.equals("reload")) {
            if (!sender.hasPermission("playermanager.admin") && !sender.hasPermission("playermanager.reload")) {
                sender.sendMessage(ChatColor.RED + getMessage("error.no-permission", "You don't have permission!"));
                return true;
            }
            if (args.length != 1) {
                sender.sendMessage(ChatColor.RED + getMessage("command.usage-reload", "Usage: /playermanager reload"));
                return true;
            }
            this.reloadPlugin(admin);
            return true;
        }
        if (action.equals("reset")) {
            if (!sender.hasPermission("playermanager.admin") && !sender.hasPermission("playermanager.gui") && !sender.hasPermission("playermanager.reset")) {
                sender.sendMessage(ChatColor.RED + getMessage("error.no-permission", "You don't have permission!"));
                return true;
            }
            if (args.length != 1) {
                sender.sendMessage(ChatColor.RED + getMessage("command.usage", "Usage: /playermanager reset"));
                return true;
            }
            this.playerSearchGUI.resetSearch(admin);
            return true;
        }
        if (action.equals("search-ip")) {

            if (!sender.hasPermission("playermanager.ip-search")) {
                sender.sendMessage(ChatColor.RED + getMessage("error.no-permission", "You don't have permission!"));
                return true;
            }

            if (!(sender instanceof Player)) {
                sender.sendMessage(ChatColor.RED + getMessage("error.player-only", null));
                return true;
            }

            if (args.length < 2) {
                sender.sendMessage(ChatColor.RED + getMessage("command.usage-search-ip", "Usage: /pm search-ip <ip>"));
                return true;
            }

            Player player = (Player) sender;
            String targetIp = args[1];

            this.playerManagerIpGUI.openSearchGUIByIP(player, targetIp);
            return true;
        }
        if (args.length < 2) {
            sender.sendMessage(ChatColor.RED + getMessage("command.usage", "Usage: /playermanager <gui | reload | reset | ban | kick | warn | mute | unban | teleport | inventory>"));
            return true;
        }
        String targetName = args[1];
        OfflinePlayer target = ru.stepanyaa.playerManager.util.NameUtil.resolve(targetName);
        if (target == null) {
            admin.sendMessage(ChatColor.RED + getMessage("error.no-player-data", "Player data is not available."));
            return true;
        }

        if (isAdminPlayer(target)) {
            admin.sendMessage(ChatColor.RED + getMessage("error.cannot-target-admin", "You cannot target another admin."));
            return true;
        }

        if (target.getUniqueId().equals(admin.getUniqueId())) {
            if (action.equals("teleport")) {
                admin.sendMessage(ChatColor.RED + getMessage("error.self-teleport", "You can't teleport to yourself."));
            } else if (Arrays.asList("ban", "tempban", "kick", "warn", "mute", "unban", "jail", "unjail").contains(action)) {
                admin.sendMessage(ChatColor.RED + getMessage("error.self-punish", "You can't punish yourself."));
            }
            return true;
        }
        String permissionNode = action;
        if (action.equals("tempban")) {
            permissionNode = "ban";
        } else if (action.equals("unjail")) {
            permissionNode = "jail";
        }
        if (!sender.hasPermission("playermanager.admin") && !sender.hasPermission("playermanager." + permissionNode)) {
            sender.sendMessage(ChatColor.RED + getMessage("error.no-permission", "You don't have permission!"));
            return true;
        }
        String path = "players." + target.getUniqueId().toString() + ".";
        boolean needsSave = false;
        switch (action) {
            case "ban":
                if (!getConfig().getBoolean("features.punishment-system", true)) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.punishment-system-disabled", "Punishment system is disabled!"));
                    return true;
                }
                if (playerDataConfig.getBoolean(path + "banned", false)) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.already-banned", "This player is already banned!"));
                    return true;
                }
                String banReason = args.length > 2
                        ? String.join(" ", Arrays.copyOfRange(args, 2, args.length))
                        : getConfig().getString("punishments.default-reason", "Banned by admin");
                if (!this.punishmentManager.ban(admin, target, banReason)) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.punishment-failed", "Failed to apply the punishment."));
                    return true;
                }
                if (!playerDataConfig.getBoolean(path + "banned", false)) {
                    playerDataConfig.set(path + "banned", true);
                    needsSave = true;
                }
                admin.sendMessage(ChatColor.YELLOW + getMessage("action.executed", "Executed: %command% for %player%")
                        .replace("%command%", "ban").replace("%player%", target.getName() != null ? target.getName() : targetName));
                break;
            case "tempban": {
                if (!getConfig().getBoolean("features.punishment-system", true)) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.punishment-system-disabled", "Punishment system is disabled!"));
                    return true;
                }
                if (playerDataConfig.getBoolean(path + "banned", false)) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.already-banned", "This player is already banned!"));
                    return true;
                }
                if (args.length < 3) {
                    admin.sendMessage(ChatColor.RED + getMessage("command.usage-tempban", "Usage: /pm tempban <player> <time> [reason]"));
                    return true;
                }
                long seconds = this.punishmentManager.parseDuration(args[2]);
                if (seconds == Long.MIN_VALUE) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.invalid-duration", "Invalid duration. Examples: 30m, 12h, 7d, permanent"));
                    return true;
                }
                String tempReason = args.length > 3
                        ? String.join(" ", Arrays.copyOfRange(args, 3, args.length))
                        : getConfig().getString("punishments.default-reason", "Banned by admin");
                boolean ok = seconds == ru.stepanyaa.playerManager.util.TimeUtil.PERMANENT
                        ? this.punishmentManager.ban(admin, target, tempReason)
                        : this.punishmentManager.tempBan(admin, target, seconds, tempReason);
                if (!ok) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.punishment-failed", "Failed to apply the punishment."));
                    return true;
                }
                playerDataConfig.set(path + "banned", true);
                needsSave = true;
                admin.sendMessage(ChatColor.YELLOW + getMessage("action.executed", "Executed: %command% for %player%")
                        .replace("%command%", "tempban " + this.punishmentManager.humanDuration(seconds))
                        .replace("%player%", target.getName() != null ? target.getName() : targetName));
                break;
            }
            case "jail": {
                if (!getConfig().getBoolean("features.jail-system", true)) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.punishment-system-disabled", "Punishment system is disabled!"));
                    return true;
                }
                if (!this.jailManager.hasProvider()) {
                    admin.sendMessage(ChatColor.RED + getMessage("jail.no-provider", "No supported jail plugin found."));
                    return true;
                }
                if (args.length == 2) {
                    this.jailGUI.open(admin, target.getUniqueId());
                    return true;
                }
                String jailName = args[2];
                long jailSeconds = args.length > 3
                        ? this.punishmentManager.parseDuration(args[3])
                        : ru.stepanyaa.playerManager.util.TimeUtil.PERMANENT;
                if (jailSeconds == Long.MIN_VALUE) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.invalid-duration", "Invalid duration. Examples: 30m, 12h, 7d, permanent"));
                    return true;
                }
                String jailReason = args.length > 4
                        ? String.join(" ", Arrays.copyOfRange(args, 4, args.length))
                        : getConfig().getString("punishments.default-reason", "Violation of the server rules");
                if (!this.jailManager.jailPlayer(admin, target, jailName, jailSeconds, jailReason)) {
                    admin.sendMessage(ChatColor.RED + getMessage("jail.failed", "Failed to jail the player."));
                    return true;
                }
                this.jailHistory.record(target.getUniqueId(), admin.getName(), jailName, jailSeconds,
                        jailReason, this.jailManager.getActiveProviderName());
                admin.sendMessage(ChatColor.GREEN + getMessage("jail.success", "Player successfully sent to jail."));
                break;
            }
            case "unjail": {
                if (!this.jailManager.hasProvider()) {
                    admin.sendMessage(ChatColor.RED + getMessage("jail.no-provider", "No supported jail plugin found."));
                    return true;
                }
                if (!this.jailManager.unjailPlayer(admin, target)) {
                    admin.sendMessage(ChatColor.RED + getMessage("jail.failed", "Failed to jail the player."));
                    return true;
                }
                this.jailHistory.markReleased(target.getUniqueId());
                admin.sendMessage(ChatColor.GREEN + getMessage("jail.unjailed", "Player released from jail."));
                break;
            }
            case "kick":
                if (!getConfig().getBoolean("features.punishment-system", true)) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.punishment-system-disabled", "Punishment system is disabled!"));
                    return true;
                }
                Player onlinePlayer = Bukkit.getPlayer(targetName);
                if (onlinePlayer == null) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.player-offline", "Player is offline."));
                    return true;
                }
                String kickReason = args.length > 2
                        ? String.join(" ", Arrays.copyOfRange(args, 2, args.length))
                        : getConfig().getString("punishments.default-reason", "Kicked by admin");
                this.punishmentManager.kick(admin, onlinePlayer, kickReason);
                admin.sendMessage(ChatColor.YELLOW + getMessage("action.executed", "Executed: %command% for %player%")
                        .replace("%command%", "kick").replace("%player%", targetName));
                break;
            case "warn":
                if (!getConfig().getBoolean("features.punishment-system", true)) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.punishment-system-disabled", "Punishment system is disabled!"));
                    return true;
                }
                onlinePlayer = Bukkit.getPlayer(targetName);
                if (onlinePlayer == null) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.player-offline", "Player is offline."));
                    return true;
                }
                String warnReason = args.length > 2 ? String.join(" ", Arrays.copyOfRange(args, 2, args.length)) : "Warned by admin";
                Bukkit.dispatchCommand(admin, "warn " + targetName + " " + warnReason);
                admin.sendMessage(ChatColor.YELLOW + getMessage("action.executed", "Executed: %command% for %player%")
                        .replace("%command%", "warn").replace("%player%", targetName));
                break;
            case "mute":
                if (!getConfig().getBoolean("features.punishment-system", true)) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.punishment-system-disabled", "Punishment system is disabled!"));
                    return true;
                }
                onlinePlayer = Bukkit.getPlayer(targetName);
                if (onlinePlayer == null) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.player-offline", "Player is offline."));
                    return true;
                }
                String muteReason = args.length > 2 ? String.join(" ", Arrays.copyOfRange(args, 2, args.length)) : "Muted by admin";
                Bukkit.dispatchCommand(admin, "mute " + targetName + " " + muteReason);
                admin.sendMessage(ChatColor.YELLOW + getMessage("action.executed", "Executed: %command% for %player%")
                        .replace("%command%", "mute").replace("%player%", targetName));
                break;
            case "unban":
                if (!getConfig().getBoolean("features.punishment-system", true)) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.punishment-system-disabled", "Punishment system is disabled!"));
                    return true;
                }
                if (!playerDataConfig.getBoolean(path + "banned", false)) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.not-banned", "This player is not banned!"));
                    return true;
                }
                this.punishmentManager.unban(admin, target);
                if (playerDataConfig.getBoolean(path + "banned", false)) {
                    playerDataConfig.set(path + "banned", false);
                    needsSave = true;
                }
                admin.sendMessage(ChatColor.YELLOW + getMessage("action.executed", "Executed: %command% for %player%")
                        .replace("%command%", "unban").replace("%player%", targetName));
                break;
            case "teleport":
                if (!getConfig().getBoolean("features.player-teleportation", true)) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.teleportation-disabled", "Teleportation is disabled!"));
                    return true;
                }
                Player targetPlayer = Bukkit.getPlayer(targetName);
                if (targetPlayer == null) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.player-offline", "Player is offline."));
                    return true;
                }
                admin.teleport(targetPlayer);
                admin.sendMessage(ChatColor.GREEN + getMessage("action.teleported", "Teleported to %player%").replace("%player%", targetName));
                break;
            case "inventory":
                if (!getConfig().getBoolean("features.inventory-inspection", true)) {
                    admin.sendMessage(ChatColor.RED + getMessage("error.inventory-inspection-disabled", "Inventory inspection is disabled!"));
                    return true;
                }
                this.inventoryViewGUI.openInventory(admin, target.getUniqueId());
                break;
            default:
                sender.sendMessage(ChatColor.RED + getMessage("command.usage", "Usage: /playermanager <gui | reload | reset | ban | kick | warn | mute | unban | teleport | inventory>"));
                return true;
        }
        if (needsSave) {
            this.savePlayerDataConfig();
        }
        this.playerSearchGUI.refreshOpenGUIs();
        return true;
    }
    public PlayerSearchGUI getPlayerSearchGUI() {
        return this.playerSearchGUI;
    }
    private void reloadPlugin(Player player) {
        this.reloadConfig();
        this.messageManager.reload();
        if (staffService != null) staffService.reload();
        if (this.activityStatusManager != null) {
            this.activityStatusManager.reload();
        }
        if (this.jailManager != null) {
            this.jailManager.reload();
        }
        if (this.punishmentManager != null) {
            this.punishmentManager.detect();
        }
        if (this.skinService != null) {
            this.skinService.reload();
        }
        for (Player p : Bukkit.getOnlinePlayers()) {
            this.loadPlayerMenuState(p);
        }
        player.sendMessage(ChatColor.GREEN + getMessage("action.config-reloaded", "Configuration reloaded."));
        this.playerSearchGUI.refreshOpenGUIs();
    }

    public FileConfiguration getPlayerDataConfig() {
        return this.playerDataConfig;
    }

    public void savePlayerDataConfig() {
        this.playerDataDirty = true;
        if (this.playerDataSaveScheduled) {
            return;
        }
        this.playerDataSaveScheduled = true;
        try {
            Bukkit.getScheduler().runTaskLaterAsynchronously(this, new Runnable() {
                @Override
                public void run() {
                    playerDataSaveScheduled = false;
                    flushPlayerDataConfig();
                }
            }, 60L);
        } catch (Throwable throwable) {
            this.playerDataSaveScheduled = false;
            flushPlayerDataConfig();
        }
    }

    public void savePlayerDataConfigNow() {
        this.playerDataDirty = true;
        flushPlayerDataConfig();
    }

    private void flushPlayerDataConfig() {
        if (!this.playerDataDirty || this.playerDataConfig == null || this.playerDataFile == null) {
            return;
        }
        synchronized (this.playerDataSaveLock) {
            this.playerDataDirty = false;
            String data;
            try {
                data = this.playerDataConfig.saveToString();
            } catch (Throwable throwable) {
                this.playerDataDirty = true;
                return;
            }
            Writer writer = null;
            try {
                File parent = this.playerDataFile.getParentFile();
                if (parent != null) {
                    parent.mkdirs();
                }
                writer = new OutputStreamWriter(
                        new FileOutputStream(this.playerDataFile), StandardCharsets.UTF_8);
                writer.write(data);
            } catch (IOException e) {
                this.playerDataDirty = true;
                getLogger().severe("Failed to save player_data.yml at "
                        + playerDataFile.getAbsolutePath() + ": " + e.getMessage());
            } finally {
                if (writer != null) {
                    try {
                        writer.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    public MessageManager getMessageManager() {
        return messageManager;
    }

    public void updatePlayerBanStatus(String uuid, boolean banned) {
        String path = "players." + uuid + ".banned";
        playerDataConfig.set(path, banned);
        savePlayerDataConfig();
    }
}
