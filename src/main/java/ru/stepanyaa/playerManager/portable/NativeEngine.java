package ru.stepanyaa.playerManager.portable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Collectors;

public final class NativeEngine implements AutoCloseable {
    private final NativePlatform platform;
    private final NativeStore store;
    private final ru.stepanyaa.playerManager.menu.MenuHistory menuHistory;
    private volatile NativeMessages messages;
    private final Path directory;
    private final Map<UUID, UUID> noteInputs = new ConcurrentHashMap<>();
    private final Map<UUID, Long> inputDeadlines = new ConcurrentHashMap<>();
    private volatile boolean closed;
    private final NativeBackground background = new NativeBackground();
    private volatile String latestVersion;
    private final Set<UUID> updateNotified = ConcurrentHashMap.newKeySet();
    private long cleanupAt;
    private final Map<UUID, java.util.function.Consumer<String>> customInputs =
            new ConcurrentHashMap<>();

    public NativeEngine(NativePlatform platform, Path directory) throws IOException {
        this.platform = platform;
        this.directory = directory;
        messages = new NativeMessages(directory);
        store = new NativeStore(directory.resolve("native-state.json"));
        new NativeLegacyMigration(directory, platform).migrate(store);
        store.activate(String.valueOf(messages.setting("storage.type", "sqlite")), platform);
        menuHistory =
                new ru.stepanyaa.playerManager.menu.MenuHistory(
                        directory.resolve("menu-state"), platform::error);
    }

    public void start() {
        cleanupAt = System.currentTimeMillis();
        if (Boolean.parseBoolean(String.valueOf(messages.setting("check-updates", true))))
            background.updates(
                    "2.1.1",
                    version -> {
                        latestVersion = version;
                        for (UUID id : platform.online())
                            platform.actor(id, this::notifyUpdate, () -> {});
                    },
                    error -> {});
        for (UUID id : platform.online()) platform.actor(id, this::joined, () -> {});
        platform.repeat(
                this::refreshSkins,
                Math.max(
                                1,
                                ((Number) messages.setting("skins.batch-interval-seconds", 1))
                                        .longValue())
                        * 20L);
        platform.repeat(
                this::refreshInventories,
                Math.max(
                        1,
                        ((Number) messages.setting("inventory-viewer.live-sync-ticks", 10))
                                .longValue()));
        platform.repeat(
                () -> {
                    if (closed) return;
                    long now = System.currentTimeMillis();
                    if (now >= cleanupAt) {
                        cleanupAt =
                                now
                                        + Math.max(
                                                        1,
                                                        ((Number)
                                                                        messages.setting(
                                                                                "cleanup-interval-hours",
                                                                                24))
                                                                .longValue())
                                                * 3600000L;
                        background.work(this::cleanup);
                    }
                    for (Map.Entry<UUID, Long> entry : inputDeadlines.entrySet())
                        if (entry.getValue() <= now
                                && inputDeadlines.remove(entry.getKey(), entry.getValue())) {
                            noteInputs.remove(entry.getKey());
                            customInputs.remove(entry.getKey());
                            reply(entry.getKey(), "staff.timed-out", "Input timed out");
                        }
                    for (UUID id : platform.online())
                        platform.actor(
                                id,
                                a -> {
                                    NativeStore.PlayerRecord p = store.player(id);
                                    if (p != null
                                            && p.jail != null
                                            && p.jailUntil > 0
                                            && p.jailUntil <= System.currentTimeMillis())
                                        release(a);
                                    snapshot(a, false);
                                },
                                () -> {});
                },
                200);
    }

    private void fetchSkin(
            UUID id, String name, Consumer<String> success, Consumer<Throwable> failure) {
        background.work(
                () -> {
                    try {
                        String custom =
                                Boolean.parseBoolean(
                                                String.valueOf(
                                                        messages.setting(
                                                                "skins.use-skinsrestorer", true)))
                                        ? platform.cachedSkin(id, name)
                                        : null;
                        if (custom != null && !custom.isEmpty()) success.accept(custom);
                        else background.skin(id, success, failure);
                    } catch (Exception error) {
                        failure.accept(error);
                    }
                });
    }

    private void refreshSkins() {
        if (closed
                || !Boolean.parseBoolean(String.valueOf(messages.setting("skins.enabled", true))))
            return;
        int queued = 0;
        long now = System.currentTimeMillis();
        long cooldown =
                Math.max(
                                1,
                                ((Number) messages.setting("skins.refresh-cooldown-minutes", 30))
                                        .longValue())
                        * 60000L;
        for (NativeStore.PlayerRecord player : store.players()) {
            if (queued
                    >= Math.max(1, ((Number) messages.setting("skins.batch-size", 3)).intValue()))
                break;
            if (player.texture != null && now - player.textureUpdated < cooldown) continue;
            UUID id = UUID.fromString(player.id);
            if (!background.eligibleSkin(id)) continue;
            queued++;
            fetchSkin(
                    id,
                    player.name,
                    texture ->
                            mutate(
                                    null,
                                    state -> {
                                        NativeStore.PlayerRecord p = NativeStore.record(state, id);
                                        p.texture = texture;
                                        p.textureUpdated = System.currentTimeMillis();
                                    }),
                    error -> {});
        }
    }

    public boolean banned(UUID id, String ip) {
        return store.banned(id, ip);
    }

    public String denialMessage() {
        return message(null, "portable.banned", "Banned");
    }

    public void joined(NativePlatform.Actor actor) {
        notifyUpdate(actor);
        UUID id = actor.id();
        selectCodec(id);
        NativeStore.PlayerRecord old = store.player(id);
        if (old != null) {
            if (old.frozen
                    && Boolean.parseBoolean(
                            String.valueOf(messages.setting("freeze.blindness", false))))
                actor.freezeEffects(true);
            restore(actor, old, false);
            restore(actor, old, true);
            if (old.jail != null) {
                NativePlatform.Position position = store.jail(old.jail);
                if (position != null
                        && (old.jailUntil == 0 || old.jailUntil > System.currentTimeMillis()))
                    actor.teleport(position, b -> {});
                else release(actor);
            }
        }
        if (old != null && old.jail == null && old.pendingReturn)
            returnFromJail(actor, old.returnPosition);
        mutate(
                null,
                state -> {
                    NativeStore.PlayerRecord p = NativeStore.record(state, id);
                    p.lastJoin = System.currentTimeMillis();
                    p.quitReason = "disconnected";
                    p.details.remove("quit-in-combat");
                });
        snapshot(actor, false);
        NativeStore.PlayerRecord current = store.player(id);
        if (current != null && !current.returnedItems.isEmpty())
            for (String item : new ArrayList<>(current.returnedItems))
                if (actor.giveItem(item))
                    mutate(
                            actor,
                            state -> NativeStore.record(state, id).returnedItems.remove(item));
        if (banned(id, actor.address()))
            actor.kick(message(actor, "portable.banned", "Access denied"));
    }

    private void selectCodec(UUID id) {
        NativeStore.PlayerRecord old = store.player(id);
        if (old == null || Objects.equals(old.codec, platform.codec())) return;
        mutate(
                null,
                state -> {
                    NativeStore.PlayerRecord p = NativeStore.record(state, id);
                    if (p.codec != null) {
                        NativeStore.InventoryArchive archived = new NativeStore.InventoryArchive();
                        archived.inventory = p.inventory;
                        archived.ender = p.ender;
                        archived.pendingInventory = p.pendingInventory;
                        archived.pendingEnder = p.pendingEnder;
                        archived.returnedItems = p.returnedItems;
                        p.platformInventories.put(p.codec, archived);
                    }
                    NativeStore.InventoryArchive saved =
                            p.platformInventories.remove(platform.codec());
                    p.inventory = saved == null ? null : saved.inventory;
                    p.ender = saved == null ? null : saved.ender;
                    p.pendingInventory = saved != null && saved.pendingInventory;
                    p.pendingEnder = saved != null && saved.pendingEnder;
                    p.returnedItems = saved == null ? new ArrayList<>() : saved.returnedItems;
                    p.codec = platform.codec();
                });
    }

    private void restore(NativePlatform.Actor a, NativeStore.PlayerRecord p, boolean ender) {
        if (!(ender ? p.pendingEnder : p.pendingInventory)) return;
        String[] saved = ender ? p.ender : p.inventory;
        if (saved == null || !platform.codec().equals(p.codec)) return;
        String[] current = a.inventory(ender);
        if (current.length != saved.length) {
            platform.error(
                    new IllegalStateException("Pending inventory size mismatch for " + a.id()));
            return;
        }
        int applied = 0;
        try {
            for (; applied < current.length; applied++)
                if (!a.setSlot(ender, applied, current[applied], saved[applied])) break;
            if (applied == current.length
                    && mutate(
                            a,
                            s -> {
                                NativeStore.PlayerRecord r = NativeStore.record(s, a.id());
                                if (ender) r.pendingEnder = false;
                                else r.pendingInventory = false;
                            })) return;
        } catch (RuntimeException error) {
            platform.error(error);
        }
        for (int i = applied - 1; i >= 0; i--)
            try {
                if (!a.setSlot(ender, i, saved[i], current[i]))
                    platform.error(
                            new IllegalStateException(
                                    "Pending inventory rollback conflict at slot "
                                            + i
                                            + " for "
                                            + a.id()));
            } catch (RuntimeException error) {
                platform.error(error);
            }
    }

    public void left(NativePlatform.Actor actor) {
        UUID player = actor.id();
        String name = actor.name();
        inventoryWatches.remove(player);
        noteInputs.remove(player);
        customInputs.remove(player);
        inputDeadlines.remove(player);
        snapshot(actor, true);
        NativeStore.PlayerRecord record = store.player(player);
        if (record != null
                && record.frozen
                && Boolean.parseBoolean(
                        String.valueOf(messages.setting("freeze.notify-on-quit", true))))
            for (UUID id : platform.online())
                platform.actor(
                        id,
                        a -> {
                            if (a.allowed("playermanager.admin"))
                                send(
                                        a,
                                        "portable.frozen-left",
                                        "Frozen player left: %player%",
                                        "player",
                                        name);
                        },
                        () -> {});
    }

    private boolean snapshot(NativePlatform.Actor actor, boolean quitting) {
        if (closed || actor.id() == null) return false;
        UUID id = actor.id();
        String name = actor.name();
        String ip = actor.address();
        NativePlatform.Position position = actor.position();
        String[] inventory = actor.inventory(false);
        String[] ender = actor.inventory(true);
        Map<String, String> details = new LinkedHashMap<>(actor.details());
        List<String> effects = new ArrayList<>(actor.effects());
        String texture = actor.texture();
        boolean admin =
                actor.allowed("playermanager.admin")
                        || ((List<?>) messages.setting("admin-uuids", Collections.emptyList()))
                                .contains(id.toString());
        return mutate(
                null,
                s -> {
                    NativeStore.PlayerRecord p = NativeStore.record(s, id);
                    p.name = name;
                    p.address = ip;
                    p.position = position;
                    p.details = details;
                    p.effects = effects;
                    p.admin = admin;
                    if (texture != null) {
                        if (p.texture == null
                                || !Boolean.parseBoolean(
                                        String.valueOf(
                                                messages.setting("skins.use-skinsrestorer", true)))
                                || !platform.pluginAvailable("SkinsRestorer")) {
                            p.texture = texture;
                            p.textureUpdated = System.currentTimeMillis();
                        }
                    }
                    if (p.codec == null) p.codec = platform.codec();
                    if (!p.pendingInventory) p.inventory = inventory;
                    if (!p.pendingEnder) p.ender = ender;
                    long now = System.currentTimeMillis();
                    if (p.firstJoin == 0) p.firstJoin = now;
                    if (p.lastJoin == 0 || p.lastQuit > p.lastJoin) p.lastJoin = now;
                    if (quitting) {
                        p.lastQuit = now;
                        if (p.combatUntil > now) p.details.put("quit-in-combat", "true");
                        p.details.put(
                                "quit-server",
                                String.valueOf(messages.setting("quit-tracking.server-name", "")));
                    } else if (p.lastJoin == now) p.quitReason = "disconnected";
                });
    }

    public boolean blockedChat(UUID id) {
        NativeStore.PlayerRecord p = store.player(id);
        return p != null && NativeStore.active(p.mute);
    }

    public boolean blockedMove(UUID id, NativePlatform.Position destination) {
        NativeStore.PlayerRecord p = store.player(id);
        if (p == null) return false;
        if (p.frozen) return true;
        if (p.jail == null || (p.jailUntil > 0 && p.jailUntil <= System.currentTimeMillis()))
            return false;
        NativePlatform.Position cell = store.jail(p.jail);
        return cell != null
                && (!cell.world.equals(destination.world)
                        || Math.abs(cell.x - destination.x) > 8
                        || Math.abs(cell.z - destination.z) > 8);
    }

    public boolean blockedWorld(UUID id, String destinationWorld) {
        NativeStore.PlayerRecord p = store.player(id);
        if (p == null) return false;
        if (p.frozen) return true;
        if (p.jail == null || (p.jailUntil > 0 && p.jailUntil <= System.currentTimeMillis()))
            return false;
        NativePlatform.Position cell = store.jail(p.jail);
        return cell != null && !cell.world.equals(destinationWorld);
    }

    public boolean noteChat(UUID sender, String text) {
        java.util.function.Consumer<String> input = customInputs.remove(sender);
        if (input != null) {
            Long deadline = inputDeadlines.remove(sender);
            if (deadline != null && deadline <= System.currentTimeMillis()) {
                reply(sender, "staff.timed-out", "Input timed out");
                return true;
            }
            platform.actor(
                    sender,
                    a -> {
                        if (text.equalsIgnoreCase("cancel"))
                            send(a, "staff.cancelled", "Cancelled");
                        else input.accept(text);
                    },
                    () -> {});
            return true;
        }
        UUID target = noteInputs.remove(sender);
        if (target == null) return false;
        Long deadline = inputDeadlines.remove(sender);
        if (deadline != null && deadline <= System.currentTimeMillis()) {
            reply(sender, "staff.timed-out", "Input timed out");
            return true;
        }
        platform.actor(
                sender,
                a -> {
                    if ("cancel".equalsIgnoreCase(text.trim()))
                        send(a, "staff.cancelled", "Cancelled");
                    else addNote(a, target, text);
                },
                () -> {});
        return true;
    }

    public List<String> completion(String[] args) {
        if (args.length <= 1)
            return Arrays.asList(
                    "gui",
                    "reload",
                    "ip-search",
                    "ban",
                    "tempban",
                    "kick",
                    "warn",
                    "mute",
                    "unban",
                    "unmute",
                    "jail",
                    "unjail",
                    "setjail",
                    "teleport",
                    "bring",
                    "inventory",
                    "enderchest",
                    "notes",
                    "tags",
                    "freeze",
                    "unfreeze",
                    "gamemode",
                    "history",
                    "info",
                    "stats",
                    "effects",
                    "skin",
                    "reset",
                    "ban-ip",
                    "unban-ip");
        return store.players().stream()
                .map(p -> p.name)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    public void command(NativePlatform.Actor actor, String[] args) {
        if (closed) return;
        try {
            process(actor, args);
        } catch (IllegalArgumentException e) {
            send(actor, "staff.invalid-input", "Invalid input");
        } catch (Exception e) {
            platform.error(e);
            send(actor, "staff.storage-error", "Operation failed; see server log");
        }
    }

    private void process(NativePlatform.Actor actor, String[] args) throws IOException {
        String operation = args.length == 0 ? "gui" : args[0].toLowerCase(Locale.ROOT);
        String feature = feature(operation);
        if (Arrays.asList(
                                "info",
                                "stats",
                                "effects",
                                "skin",
                                "history",
                                "gamemode",
                                "freeze",
                                "unfreeze")
                        .contains(operation)
                && !Boolean.parseBoolean(
                        String.valueOf(messages.setting("features.player-info-actions", true)))) {
            send(actor, "staff.disabled", "Disabled");
            return;
        }
        if (feature != null
                && !Boolean.parseBoolean(String.valueOf(messages.setting(feature, true)))) {
            send(actor, "staff.disabled", "Disabled");
            return;
        }
        String permission = permission(operation, args);
        if (!actor.allowed("playermanager.admin") && !actor.allowed(permission)) {
            send(actor, "error.no-permission", "No permission");
            return;
        }
        if (operation.equals("reload")) {
            messages = new NativeMessages(directory);
            send(actor, "portable.reloaded", "Configuration reloaded");
            return;
        }
        if (operation.equals("gui") || operation.equals("reset")) {
            NativeStore.MenuState saved =
                    actor.id() == null ? new NativeStore.MenuState() : store.menu(actor.id());
            if (operation.equals("reset")) {
                saved = new NativeStore.MenuState();
                final NativeStore.MenuState fresh = saved;
                if (actor.id() != null)
                    mutate(actor, state -> state.menus.put(actor.id().toString(), fresh));
            }
            ru.stepanyaa.playerManager.menu.MenuHistory.State recent =
                    actor.id() == null ? null : menuHistory.get(actor.id());
            if (operation.equals("gui")
                    && args.length <= 1
                    && recent != null
                    && recent.target != null) {
                UUID restored = store.resolve(recent.target);
                if (restored != null) {
                    playerMenu(actor, restored);
                    return;
                }
            }
            if (operation.equals("gui")
                    && args.length <= 1
                    && recent == null
                    && saved.target != null
                    && !saved.view.equals("list")) {
                UUID restored = store.resolve(saved.target);
                if (restored != null) {
                    playerMenu(actor, restored);
                    return;
                }
            }
            list(
                    actor,
                    args.length > 1 ? args[1] : saved.query,
                    args.length > 1 ? 0 : saved.page,
                    args.length == 1 && saved.ip);
            return;
        }
        if (operation.equals("ip-search")) {
            list(actor, args.length > 1 ? args[1] : "", 0, true);
            return;
        }
        if (operation.equals("setjail")) {
            if (actor.id() == null || args.length < 2 || !args[1].matches("[a-z0-9_-]{1,64}")) {
                usage(actor);
                return;
            }
            NativePlatform.Position pos = actor.position();
            if (mutate(actor, s -> s.jails.put(args[1], pos)))
                send(actor, "portable.saved", "Saved");
            return;
        }
        if (operation.equals("notes") || operation.equals("tags")) {
            staff(actor, args, operation);
            return;
        }
        if (operation.equals("unban-ip")
                || (operation.equals("ban-ip") && args.length > 1 && isAddress(args[1]))) {
            if (args.length < 2 || !isAddress(args[1])) {
                send(actor, "staff.invalid-input", "Invalid input");
                return;
            }
            final String ip = java.net.InetAddress.getByName(args[1]).getHostAddress();
            if (operation.equals("ban-ip")
                    && store.players().stream()
                            .anyMatch(p -> protectedPlayer(p) && ip.equals(p.address))) {
                send(actor, "error.cannot-ban-admin", "Cannot punish a protected administrator");
                return;
            }
            NativeStore.Punishment item = new NativeStore.Punishment();
            item.type = "ban-ip";
            item.reason =
                    args.length > 2
                            ? String.join(" ", Arrays.copyOfRange(args, 2, args.length))
                            : String.valueOf(
                                    messages.setting(
                                            "punishments.default-reason", "Rule violation"));
            item.author = actor.name();
            item.created = System.currentTimeMillis();
            if (item.reason.trim().isEmpty()
                    || item.reason.length()
                            > ((Number) messages.setting("punishments.max-reason-length", 128))
                                    .intValue()
                    || item.reason.codePoints().anyMatch(Character::isISOControl)) {
                send(actor, "staff.invalid-input", "Invalid input");
                return;
            }
            if (mutate(
                    actor,
                    state -> {
                        if (operation.equals("unban-ip")) state.bannedAddresses.remove(ip);
                        else state.bannedAddresses.put(ip, item);
                    })) {
                if (operation.equals("ban-ip"))
                    for (UUID id : platform.online())
                        platform.actor(
                                id,
                                a -> {
                                    if (ip.equals(a.address())) {
                                        kicked(id, true);
                                        a.kick(item.reason);
                                    }
                                },
                                () -> {});
                send(actor, "portable.done", "Done");
            }
            return;
        }
        if (args.length < 2) {
            usage(actor);
            return;
        }
        UUID target = store.resolve(args[1]);
        if (target == null) {
            send(actor, "staff.unknown-player", "Unknown player");
            return;
        }
        if (operation.equals("info") || operation.equals("stats") || operation.equals("effects")) {
            profilePanel(actor, target, operation);
            return;
        }
        if (operation.equals("skin")) {
            UUID viewer = actor.id();
            String name = store.player(target).name;
            fetchSkin(
                    target,
                    name,
                    texture -> {
                        if (mutate(
                                null,
                                state -> {
                                    NativeStore.PlayerRecord p = NativeStore.record(state, target);
                                    p.texture = texture;
                                    p.textureUpdated = System.currentTimeMillis();
                                }))
                            reply(viewer, "skin.refreshed", "Skin refreshed", "player", name);
                    },
                    error -> reply(viewer, "skin.not-found", "Skin not found", "player", name));
            return;
        }
        if (operation.equals("history") && actor.id() != null) {
            history(actor, target, 0);
            return;
        }
        if (operation.equals("history")) {
            NativeStore.PlayerRecord p = store.player(target);
            actor.send(
                    p.name
                            + " | "
                            + p.id
                            + (actor.allowed("playermanager.admin")
                                            || actor.allowed("playermanager.ip-search")
                                    ? " | " + p.address
                                    : ""));
            if (operation.equals("history"))
                for (NativeStore.Punishment item : p.history)
                    actor.send(
                            item.type
                                    + " | "
                                    + item.reason
                                    + " | "
                                    + new Date(item.created)
                                    + " | "
                                    + (item.expires == 0
                                            ? message(actor, "portable.permanent", "Permanent")
                                            : new Date(item.expires).toString()));
            return;
        }
        if (operation.equals("inventory") || operation.equals("enderchest")) {
            inventory(actor, target, operation.equals("enderchest"));
            return;
        }
        if (operation.equals("bring")) {
            if (actor.id() == null) {
                send(actor, "error.player-only", "Player only");
                return;
            }
            UUID viewer = actor.id();
            NativePlatform.Position destination = actor.position();
            platform.actor(
                    target,
                    t ->
                            t.teleport(
                                    destination,
                                    ok ->
                                            reply(
                                                    viewer,
                                                    ok ? "portable.done" : "portable.failed",
                                                    ok ? "Done" : "Failed")),
                    () -> reply(viewer, "error.player-offline", "Player offline"));
            return;
        }
        if (operation.equals("teleport")) {
            UUID viewer = actor.id();
            if (viewer == null) {
                send(actor, "error.player-only", "Player only");
                return;
            }
            platform.actor(
                    target,
                    t -> {
                        NativePlatform.Position pos = t.position();
                        platform.actor(
                                viewer,
                                a ->
                                        a.teleport(
                                                pos,
                                                ok ->
                                                        reply(
                                                                viewer,
                                                                ok
                                                                        ? "portable.done"
                                                                        : "portable.failed",
                                                                ok ? "Done" : "Failed")),
                                () -> {});
                    },
                    () -> {
                        NativeStore.PlayerRecord p = store.player(target);
                        platform.actor(
                                viewer,
                                a -> {
                                    if (p.position == null) send(a, "portable.failed", "Failed");
                                    else
                                        a.teleport(
                                                p.position,
                                                ok ->
                                                        reply(
                                                                viewer,
                                                                ok
                                                                        ? "portable.done"
                                                                        : "portable.failed",
                                                                ok ? "Done" : "Failed"));
                                },
                                () -> {});
                    });
            return;
        }
        if (operation.equals("gamemode")) {
            if (args.length < 3
                    || !Arrays.asList("survival", "creative", "adventure", "spectator")
                            .contains(args[2].toLowerCase(Locale.ROOT))) {
                usage(actor);
                return;
            }
            UUID viewer = actor.id();
            String mode = args[2].toLowerCase(Locale.ROOT);
            platform.actor(
                    target,
                    t -> {
                        t.gameMode(mode);
                        reply(viewer, "portable.done", "Done");
                    },
                    () -> reply(viewer, "error.player-offline", "Player offline"));
            return;
        }
        if (operation.equals("freeze") || operation.equals("unfreeze")) {
            if (mutate(
                    actor,
                    s -> NativeStore.record(s, target).frozen = operation.equals("freeze"))) {
                platform.actor(
                        target,
                        a -> {
                            if (operation.equals("unfreeze")
                                    || Boolean.parseBoolean(
                                            String.valueOf(
                                                    messages.setting("freeze.blindness", false))))
                                a.freezeEffects(operation.equals("freeze"));
                            a.send(
                                    String.valueOf(
                                            messages.setting(
                                                    operation.equals("freeze")
                                                            ? "freeze.message-frozen"
                                                            : "freeze.message-unfrozen",
                                                    operation)));
                        },
                        () -> {});
                send(actor, "portable.done", "Done");
            }
            return;
        }
        if (operation.equals("jail") || operation.equals("unjail")) {
            if (operation.equals("jail") && args.length < 3) {
                usage(actor);
                return;
            }
            String cell = operation.equals("jail") ? args[2] : "";
            long until = operation.equals("jail") && args.length > 3 ? expiry(args[3]) : 0;
            long seconds =
                    until == 0 ? 0 : Math.max(1, (until - System.currentTimeMillis() + 999) / 1000);
            UUID admin = actor.id();
            String author = actor.name();
            String reason =
                    args.length > 4
                            ? String.join(" ", Arrays.copyOfRange(args, 4, args.length))
                            : String.valueOf(
                                    messages.setting(
                                            "punishments.default-reason", "Rule violation"));
            if (reason.length()
                    > ((Number) messages.setting("punishments.max-reason-length", 128))
                            .intValue()) {
                send(actor, "staff.invalid-input", "Invalid input");
                return;
            }
            if (new NativeProviders(platform, messages)
                    .jail(
                            operation,
                            store.player(target),
                            cell,
                            seconds,
                            reason,
                            author,
                            ok -> {
                                if (ok) recordExternal(target, operation, reason, author, until);
                                reply(
                                        admin,
                                        ok ? "portable.done" : "portable.provider-failed",
                                        ok ? "Done" : "The provider did not confirm the command");
                            })) return;
        }
        if (operation.equals("unjail")) {
            UUID viewer = actor.id();
            platform.actor(
                    target,
                    t -> {
                        release(t);
                        reply(viewer, "portable.done", "Done");
                    },
                    () -> {
                        if (mutate(
                                null,
                                s -> {
                                    NativeStore.PlayerRecord p = NativeStore.record(s, target);
                                    p.pendingReturn = p.returnPosition != null;
                                    p.jail = null;
                                    p.jailUntil = 0;
                                    markReleased(p);
                                })) reply(viewer, "portable.done", "Done");
                    });
            return;
        }
        if (operation.equals("jail")) {
            if (args.length < 3 || store.jail(args[2]) == null) {
                send(actor, "portable.jail-missing", "Create a jail with /pm setjail <name>");
                return;
            }
            long expires = args.length > 3 ? expiry(args[3]) : 0;
            String cell = args[2];
            UUID viewer = actor.id();
            String author = actor.name();
            String reason =
                    args.length > 4
                            ? String.join(" ", Arrays.copyOfRange(args, 4, args.length))
                            : String.valueOf(
                                    messages.setting(
                                            "punishments.default-reason", "Rule violation"));
            platform.actor(
                    target,
                    t -> {
                        NativePlatform.Position previous = t.position();
                        NativeStore.PlayerRecord before = store.player(target);
                        NativeStore.Punishment history = jailRecord(cell, reason, author, expires);
                        if (mutate(
                                null,
                                s -> {
                                    NativeStore.PlayerRecord p = NativeStore.record(s, target);
                                    p.returnPosition =
                                            before.jail != null && before.returnPosition != null
                                                    ? before.returnPosition
                                                    : previous;
                                    p.pendingReturn = false;
                                    p.jail = cell;
                                    p.jailUntil = expires;
                                    p.history.add(history);
                                }))
                            t.teleport(
                                    store.jail(cell),
                                    ok -> {
                                        if (!ok)
                                            mutate(
                                                    null,
                                                    state -> {
                                                        NativeStore.PlayerRecord p =
                                                                NativeStore.record(state, target);
                                                        if (Objects.equals(p.jail, cell)
                                                                && p.jailUntil == expires) {
                                                            p.jail = before.jail;
                                                            p.jailUntil = before.jailUntil;
                                                            p.returnPosition =
                                                                    before.returnPosition;
                                                            p.pendingReturn = before.pendingReturn;
                                                            p.history.removeIf(
                                                                    item ->
                                                                            item.type.equals("jail")
                                                                                    && item.created
                                                                                            == history.created
                                                                                    && Objects
                                                                                            .equals(
                                                                                                    item.cell,
                                                                                                    cell));
                                                        }
                                                    });
                                        reply(
                                                viewer,
                                                ok ? "portable.done" : "portable.failed",
                                                ok ? "Done" : "Failed");
                                    });
                    },
                    () -> {
                        if (mutate(
                                null,
                                s -> {
                                    NativeStore.PlayerRecord p = NativeStore.record(s, target);
                                    if (p.jail == null) p.returnPosition = p.position;
                                    p.pendingReturn = false;
                                    p.jail = cell;
                                    p.jailUntil = expires;
                                    p.history.add(jailRecord(cell, reason, author, expires));
                                })) reply(viewer, "portable.done", "Done");
                    });
            return;
        }
        if (operation.equals("unban") || operation.equals("unmute")) {
            UUID admin = actor.id();
            if (new NativeProviders(platform, messages)
                    .punishment(
                            operation,
                            store.player(target),
                            null,
                            "",
                            ok ->
                                    reply(
                                            admin,
                                            ok ? "portable.done" : "portable.provider-failed",
                                            ok
                                                    ? "Done"
                                                    : "The provider did not confirm the command")))
                return;
        }
        if (operation.equals("unban") || operation.equals("unmute")) {
            if (mutate(
                    actor,
                    s -> {
                        NativeStore.PlayerRecord p = NativeStore.record(s, target);
                        if (operation.equals("unban")) p.ban = null;
                        else p.mute = null;
                    })) send(actor, "portable.done", "Done");
            return;
        }
        if (operation.equals("ban-ip")) {
            String address = store.player(target).address;
            if (address == null
                    || store.players().stream()
                            .anyMatch(p -> address.equals(p.address) && protectedPlayer(p))) {
                send(actor, "error.cannot-ban-admin", "Cannot punish a protected administrator");
                return;
            }
        }
        if (protectedPlayer(store.player(target))
                && Arrays.asList("ban", "tempban", "kick", "ban-ip").contains(operation)) {
            send(actor, "error.cannot-ban-admin", "Cannot punish a protected administrator");
            return;
        }
        if (!Arrays.asList("ban", "tempban", "kick", "warn", "mute", "ban-ip")
                .contains(operation)) {
            usage(actor);
            return;
        }
        int reasonIndex = 2;
        long expires = 0;
        if (operation.equals("tempban")
                || operation.equals("mute")
                || (operation.equals("warn")
                        && args.length > 3
                        && args[2].matches("(?i)(permanent|0|[1-9][0-9]{0,9}[smhdw])"))) {
            if (args.length < 3) {
                usage(actor);
                return;
            }
            expires = expiry(args[2]);
            reasonIndex = 3;
        }
        String reason =
                args.length > reasonIndex
                        ? String.join(" ", Arrays.copyOfRange(args, reasonIndex, args.length))
                        : String.valueOf(
                                messages.setting("punishments.default-reason", "Rule violation"));
        if (reason.trim().isEmpty()
                || reason.length()
                        > Math.max(
                                1,
                                ((Number) messages.setting("punishments.max-reason-length", 128))
                                        .intValue())
                || reason.indexOf('\n') >= 0
                || reason.indexOf('\r') >= 0) {
            send(actor, "staff.invalid-input", "Invalid input");
            return;
        }
        NativeStore.Punishment item = new NativeStore.Punishment();
        item.type = operation;
        item.reason = reason;
        item.created = System.currentTimeMillis();
        item.expires = expires;
        item.author = actor.name();
        UUID sender = actor.id();
        String duration = reasonIndex == 3 ? args[2] : null;
        if (!operation.equals("ban-ip")
                && new NativeProviders(platform, messages)
                        .punishment(
                                operation,
                                store.player(target),
                                duration,
                                reason,
                                ok -> {
                                    if (ok)
                                        recordExternal(
                                                target,
                                                item.type,
                                                item.reason,
                                                item.author,
                                                item.expires);
                                    reply(
                                            sender,
                                            ok ? "portable.done" : "portable.provider-failed",
                                            ok
                                                    ? "Done"
                                                    : "The provider did not confirm the command");
                                })) return;
        if (!mutate(
                actor,
                s -> {
                    NativeStore.PlayerRecord p = NativeStore.record(s, target);
                    p.history.add(item);
                    if (operation.equals("ban") || operation.equals("tempban")) p.ban = item;
                    if (operation.equals("mute")) p.mute = item;
                    if (operation.equals("ban-ip") && p.address != null)
                        s.bannedAddresses.put(p.address, item);
                })) return;
        if ((operation.equals("ban") || operation.equals("tempban")) && expires == 0) {
            NativeStore.PlayerRecord banned = store.player(target);
            if (banned != null && banned.name != null && banned.name.matches("[A-Za-z0-9_]{1,16}"))
                platform.dispatch("ban " + banned.name + " " + reason, ok -> {});
        }
        if (operation.equals("kick")
                || operation.equals("ban")
                || operation.equals("tempban")
                || operation.equals("ban-ip")) {
            String screen =
                    String.valueOf(
                                    messages.setting(
                                            "punishments."
                                                    + (operation.equals("tempban")
                                                            ? "tempban"
                                                            : operation.equals("kick")
                                                                    ? "kick"
                                                                    : "ban")
                                                    + "-screen",
                                            reason))
                            .replace("%reason%", reason)
                            .replace("%admin%", actor.name())
                            .replace(
                                    "%time%",
                                    args.length > 2
                                            ? args[2]
                                            : message(actor, "portable.permanent", "Permanent"));
            if (operation.equals("ban-ip")) {
                String address = store.player(target).address;
                for (UUID id : platform.online())
                    platform.actor(
                            id,
                            t -> {
                                if (address.equals(t.address())) {
                                    kicked(id, true);
                                    t.kick(screen);
                                }
                            },
                            () -> {});
            } else
                platform.actor(
                        target,
                        t -> {
                            kicked(target, !operation.equals("kick"));
                            t.kick(screen);
                        },
                        () -> {});
        }
        if (operation.equals("warn")) platform.actor(target, t -> t.send(reason), () -> {});
        send(actor, "portable.done", "Done");
    }

    private NativeStore.Punishment jailRecord(
            String cell, String reason, String author, long expires) {
        NativeStore.Punishment item = new NativeStore.Punishment();
        item.type = "jail";
        item.reason = reason;
        item.author = author;
        item.created = System.currentTimeMillis();
        item.expires = expires;
        item.cell = cell;
        item.provider = "native";
        return item;
    }

    private void recordExternal(
            UUID target, String type, String reason, String author, long expires) {
        NativeStore.Punishment item = new NativeStore.Punishment();
        item.type = type;
        item.reason = reason;
        item.author = author;
        item.created = System.currentTimeMillis();
        item.expires = expires;
        mutate(null, state -> NativeStore.record(state, target).history.add(item));
    }

    public void combat(UUID player) {
        long until =
                System.currentTimeMillis()
                        + Math.max(
                                        1,
                                        ((Number)
                                                        messages.setting(
                                                                "quit-tracking.combat-seconds", 15))
                                                .longValue())
                                * 1000L;
        mutate(null, state -> NativeStore.record(state, player).combatUntil = until);
    }

    public void kicked(UUID player, boolean banned) {
        mutate(
                null,
                state ->
                        NativeStore.record(state, player).quitReason =
                                banned ? "banned" : "kicked");
    }

    private boolean protectedPlayer(NativeStore.PlayerRecord player) {
        return player.admin
                || ((List<?>) messages.setting("admin-uuids", Collections.emptyList()))
                        .contains(player.id);
    }

    private static boolean isAddress(String text) {
        if ((!text.contains(":") && !text.matches("[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+"))
                || !text.matches("[0-9a-fA-F:.]+")
                || (!text.contains(".") && !text.contains(":"))) return false;
        try {
            java.net.InetAddress.getByName(text);
            return true;
        } catch (java.net.UnknownHostException e) {
            return false;
        }
    }

    private static String feature(String op) {
        if (op.equals("notes")) return "features.player-notes";
        if (op.equals("tags")) return "features.player-tags";
        if (op.equals("teleport") || op.equals("bring")) return "features.player-teleportation";
        if (op.equals("inventory")) return "features.inventory-inspection";
        if (op.equals("enderchest")) return "features.ender-chest-inspection";
        if (op.equals("jail") || op.equals("unjail") || op.equals("setjail"))
            return "features.jail-system";
        if (op.equals("ip-search")) return "features.ip-search";
        if (Arrays.asList(
                        "ban",
                        "tempban",
                        "ban-ip",
                        "unban-ip",
                        "unban",
                        "kick",
                        "warn",
                        "mute",
                        "unmute")
                .contains(op)) return "features.punishment-system";
        return null;
    }

    private static String permission(String op, String[] args) {
        if (op.equals("notes"))
            return "playermanager.notes."
                    + (args.length > 1 && args[1].equals("add")
                            ? "add"
                            : args.length > 1 && args[1].equals("delete") ? "delete" : "view");
        if (op.equals("tags"))
            return "playermanager.tags."
                    + (args.length > 1 && (args[1].equals("add") || args[1].equals("remove"))
                            ? "manage"
                            : "view");
        if (op.equals("enderchest")) op = "inventory";
        if (op.equals("bring")) op = "teleport";
        if (op.equals("reset")) op = "gui";
        if (op.equals("tempban") || op.equals("ban-ip")) op = "ban";
        if (op.equals("unban-ip")) op = "unban";
        if (op.equals("setjail") || op.equals("unjail")) op = "jail";
        if (op.equals("freeze")
                || op.equals("unfreeze")
                || op.equals("info")
                || op.equals("stats")
                || op.equals("effects")
                || op.equals("skin")
                || op.equals("history")) op = "gui";
        if (op.equals("unmute")) op = "mute";
        return "playermanager." + op;
    }

    private void staff(NativePlatform.Actor actor, String[] args, String op) {
        if (args.length < 2) {
            usage(actor);
            return;
        }
        if (op.equals("notes") && args[1].equals("cancel")) {
            if (actor.id() != null) {
                noteInputs.remove(actor.id());
                inputDeadlines.remove(actor.id());
                customInputs.remove(actor.id());
            }
            send(actor, "staff.cancelled", "Cancelled");
            return;
        }
        boolean mutation = Arrays.asList("add", "delete", "remove", "read").contains(args[1]);
        int targetIndex = mutation ? 2 : 1;
        if (args.length <= targetIndex) {
            usage(actor);
            return;
        }
        UUID target = store.resolve(args[targetIndex]);
        if (target == null) {
            send(actor, "staff.unknown-player", "Unknown player");
            return;
        }
        if (!mutation) {
            if (op.equals("notes")) notes(actor, target, 0);
            else tags(actor, target, 0);
            return;
        }
        if (op.equals("notes") && args[1].equals("add")) {
            if (args.length == 3 && actor.id() != null) {
                int seconds =
                        Math.max(
                                10,
                                Math.min(
                                        3600,
                                        ((Number)
                                                        messages.setting(
                                                                "player-notes.input-timeout-seconds",
                                                                120))
                                                .intValue()));
                noteInputs.put(actor.id(), target);
                inputDeadlines.put(actor.id(), System.currentTimeMillis() + seconds * 1000L);
                send(
                        actor,
                        "staff.input-prompt",
                        "Enter note; cancel to stop",
                        "player",
                        store.player(target).name,
                        "max",
                        String.valueOf(messages.setting("player-notes.max-length", 4096)),
                        "seconds",
                        String.valueOf(seconds));
            } else if (args.length > 3)
                addNote(actor, target, String.join(" ", Arrays.copyOfRange(args, 3, args.length)));
            else usage(actor);
            return;
        }
        if (args.length < 4) {
            usage(actor);
            return;
        }
        String id = args[3];
        if (op.equals("notes")) {
            NativeStore.Note found =
                    store.player(target).notes.stream()
                            .filter(n -> n.id.equals(id))
                            .findFirst()
                            .orElse(null);
            if (found == null) {
                send(actor, "staff.not-found", "Not found");
                return;
            }
            if (args[1].equals("read")) {
                actor.send(found.authorName + " | " + new Date(found.created) + " | " + found.text);
                return;
            }
            if (!args[1].equals("delete") || args.length < 5 || !args[4].equals("confirm")) {
                send(
                        actor,
                        "staff.delete-command-confirm",
                        "Confirm deletion",
                        "player",
                        store.player(target).name,
                        "id",
                        id);
                return;
            }
            if (mutate(
                    actor,
                    s -> {
                        NativeStore.record(s, target).notes.removeIf(n -> n.id.equals(id));
                        s.deletedNotes.add(id);
                    })) send(actor, "staff.note-deleted", "Deleted");
        } else {
            if (!id.matches("[a-z0-9_-]{1,64}")
                    || !(messages.setting("player-tags.definitions." + id, null) instanceof Map)) {
                send(actor, "staff.invalid-tag", "Invalid tag");
                return;
            }
            if (mutate(
                    actor,
                    s -> {
                        if (args[1].equals("add")) NativeStore.record(s, target).tags.add(id);
                        else NativeStore.record(s, target).tags.remove(id);
                    })) send(actor, "portable.done", "Done");
        }
    }

    private void addNote(NativePlatform.Actor actor, UUID target, String text) {
        if (!Boolean.parseBoolean(
                String.valueOf(messages.setting("features.player-notes", true)))) {
            send(actor, "staff.disabled", "Disabled");
            return;
        }
        if (!actor.allowed("playermanager.admin") && !actor.allowed("playermanager.notes.add")) {
            send(actor, "error.no-permission", "No permission");
            return;
        }
        int max = ((Number) messages.setting("player-notes.max-length", 4096)).intValue();
        if (text.trim().isEmpty()
                || text.length() > Math.min(16384, max)
                || text.codePoints().anyMatch(c -> Character.isISOControl(c) || c == 167)) {
            send(actor, "staff.invalid-text", "Invalid text", "max", String.valueOf(max));
            return;
        }
        NativeStore.Note note = new NativeStore.Note();
        note.id = UUID.randomUUID().toString();
        note.author =
                actor.id() == null ? "00000000-0000-0000-0000-000000000000" : actor.id().toString();
        note.authorName = actor.name();
        note.created = System.currentTimeMillis();
        note.text = text;
        if (mutate(actor, s -> NativeStore.record(s, target).notes.add(note)))
            send(actor, "staff.note-added", "Saved", "id", note.id);
    }

    private static void markReleased(NativeStore.PlayerRecord record) {
        for (int i = record.history.size() - 1; i >= 0; i--) {
            NativeStore.Punishment entry = record.history.get(i);
            if (entry.type.equals("jail") && entry.released == 0) {
                entry.released = System.currentTimeMillis();
                break;
            }
        }
    }

    private void returnFromJail(NativePlatform.Actor actor, NativePlatform.Position destination) {
        if (destination == null) return;
        UUID id = actor.id();
        actor.teleport(
                destination,
                ok -> {
                    if (ok)
                        mutate(
                                null,
                                state -> {
                                    NativeStore.PlayerRecord record = NativeStore.record(state, id);
                                    if (record.jail == null
                                            && record.pendingReturn
                                            && samePosition(record.returnPosition, destination)) {
                                        record.pendingReturn = false;
                                        record.returnPosition = null;
                                    }
                                });
                });
    }

    private static boolean samePosition(NativePlatform.Position a, NativePlatform.Position b) {
        return a != null
                && b != null
                && Objects.equals(a.world, b.world)
                && a.x == b.x
                && a.y == b.y
                && a.z == b.z;
    }

    private void release(NativePlatform.Actor actor) {
        NativeStore.PlayerRecord p = store.player(actor.id());
        if (p == null) return;
        if (mutate(
                actor,
                s -> {
                    NativeStore.PlayerRecord r = NativeStore.record(s, actor.id());
                    r.jail = null;
                    r.jailUntil = 0;
                    r.pendingReturn = r.returnPosition != null;
                    markReleased(r);
                })) returnFromJail(actor, p.returnPosition);
    }

    private void inventory(NativePlatform.Actor viewer, UUID target, boolean ender) {
        UUID admin = viewer.id();
        if (admin == null) {
            send(viewer, "error.player-only", "Player only");
            return;
        }
        platform.actor(
                target,
                t -> {
                    String[] data = t.inventory(ender);
                    platform.actor(admin, a -> inventoryView(a, target, ender, data), () -> {});
                },
                () -> {
                    NativeStore.PlayerRecord p = store.player(target);
                    String[] data = ender ? p.ender : p.inventory;
                    platform.actor(
                            admin,
                            a -> {
                                if (data == null)
                                    send(a, "portable.no-snapshot", "No saved inventory");
                                else inventoryView(a, target, ender, data);
                            },
                            () -> {});
                });
    }

    private String inventoryTitle(
            NativePlatform.Actor a, NativeStore.PlayerRecord p, boolean ender) {
        String title =
                message(
                        a,
                        ender ? "gui.ender-chest-title" : "gui.inventory-title",
                        ender ? "&5Ender chest: %player%" : "&bInventory: %player%",
                        "player",
                        p.name);
        title = title.replace("{player}", p.name);
        if (!title.contains(p.name)) title += "&e" + p.name;
        if (title.length() > 32) {
            int cut = 32;
            if (Character.isHighSurrogate(title.charAt(cut - 1))) cut--;
            title = title.substring(0, cut);
            if (title.endsWith("&")) title = title.substring(0, title.length() - 1);
        }
        return title;
    }

    private List<String> inventoryLore(NativePlatform.Actor a, NativeStore.PlayerRecord p) {
        boolean online = platform.online().contains(UUID.fromString(p.id));
        List<String> lore = new ArrayList<>();
        lore.add("&7" + message(a, "gui.status", "Status") + ": " + activity(a, p, online));
        if (!online) {
            lore.add(
                    "&7"
                            + message(a, "gui.snapshot-time", "Snapshot")
                            + ": &f"
                            + (p.lastQuit > 0 ? date(p.lastQuit) : "-"));
            lore.add(
                    "&e"
                            + message(
                                    a,
                                    "gui.offline-edit-hint",
                                    "Changes are saved and applied on the next join"));
        }
        return lore;
    }

    private void inventoryReport(NativePlatform.Actor viewer, UUID target, boolean effects) {
        if (!allowed(viewer, "inventory")) {
            send(viewer, "error.no-permission", "No permission");
            return;
        }
        UUID admin = viewer.id();
        platform.actor(
                target,
                t -> {
                    Map<String, String> details = new LinkedHashMap<>(t.details());
                    List<String> active = new ArrayList<>(t.effects());
                    platform.actor(
                            admin,
                            a ->
                                    sendInventoryReport(
                                            a, store.player(target), effects, details, active),
                            () -> {});
                },
                () -> {
                    if (effects) send(viewer, "error.player-offline", "Player is offline!");
                    else {
                        NativeStore.PlayerRecord p = store.player(target);
                        sendInventoryReport(viewer, p, false, p.details, p.effects);
                    }
                });
    }

    private void sendInventoryReport(
            NativePlatform.Actor a,
            NativeStore.PlayerRecord p,
            boolean effects,
            Map<String, String> details,
            List<String> active) {
        a.send(
                "&6── "
                        + message(
                                a,
                                effects ? "gui.button-effects" : "gui.button-stats",
                                effects ? "Active effects" : "Statistics")
                        + ": &e"
                        + p.name
                        + "&6 ──");
        if (effects) {
            if (active.isEmpty()) send(a, "gui.no-effects", "No active effects");
            else for (String effect : active) a.send("&7• &f" + effect);
            return;
        }
        try {
            long seconds = Long.parseLong(details.getOrDefault("playtime", "0"));
            a.send(
                    "&7"
                            + message(a, "stats.playtime", "Playtime")
                            + ": &f"
                            + (seconds / 3600)
                            + "h "
                            + ((seconds / 60) % 60)
                            + "m");
            for (String key : new String[] {"deaths", "player-kills", "mob-kills"})
                a.send(
                        "&7"
                                + message(a, "stats." + key, key)
                                + ": &f"
                                + details.getOrDefault(key, "0"));
        } catch (RuntimeException error) {
            send(a, "error.no-statistics", "No statistics available for this player.");
        }
    }

    private final Map<UUID, InventoryWatch> inventoryWatches = new ConcurrentHashMap<>();

    private static final class InventoryWatch {
        UUID target;
        boolean ender;
        String session;
        String[] contents;
    }

    private final Set<UUID> inventoryBusy = ConcurrentHashMap.newKeySet();

    private void inventoryView(
            NativePlatform.Actor viewer, UUID target, boolean ender, String[] data) {
        if (!viewer.allowed("playermanager.admin") && !viewer.allowed("playermanager.inventory"))
            return;
        UUID admin = viewer.id();
        boolean editable =
                Boolean.parseBoolean(
                                String.valueOf(
                                        messages.setting("inventory-viewer.allow-editing", true)))
                        && (viewer.allowed("playermanager.admin")
                                || viewer.allowed("playermanager.inventory.edit"));
        NativeStore.PlayerRecord record = store.player(target);
        if (record != null && record.codec != null && !platform.codec().equals(record.codec)) {
            send(viewer, "portable.codec-mismatch", "This inventory was saved by another platform");
            return;
        }
        String session = UUID.randomUUID().toString();
        InventoryWatch watch = new InventoryWatch();
        watch.target = target;
        watch.ender = ender;
        watch.session = session;
        watch.contents = data;
        inventoryWatches.put(admin, watch);
        List<NativePlatform.Button> controls =
                Arrays.asList(
                        button(
                                viewer,
                                "ARROW",
                                "gui.button-back",
                                "&cGo back",
                                () -> {
                                    NativeStore.MenuState state = store.menu(admin);
                                    list(viewer, state.query, state.page, state.ip);
                                }),
                        button(
                                viewer,
                                "PLAYER_HEAD",
                                "gui.button-player-menu",
                                "&eOpen player menu",
                                () -> playerMenu(viewer, target)),
                        button(
                                viewer,
                                "ENDER_CHEST",
                                ender ? "gui.button-inventory" : "gui.button-ender-chest",
                                ender ? "&dOpen inventory" : "&dOpen ender chest",
                                () -> inventory(viewer, target, !ender)),
                        button(
                                viewer,
                                "ENDER_PEARL",
                                "gui.button-teleport",
                                "&bTeleport",
                                () ->
                                        command(
                                                viewer,
                                                new String[] {"teleport", target.toString()})),
                        new NativePlatform.Button(
                                "BOOK",
                                "&b" + record.name,
                                inventoryLore(viewer, record),
                                () -> {}),
                        new NativePlatform.Button(
                                "NAME_TAG",
                                message(viewer, "gui.button-copy-uuid", "&fCopy UUID"),
                                Collections.singletonList("&7" + target),
                                () ->
                                        viewer.suggest(
                                                "&7UUID: &f" + target,
                                                target.toString(),
                                                message(
                                                        viewer,
                                                        "action.uuid-copy",
                                                        "Click to copy the UUID"))),
                        button(
                                viewer,
                                "PAPER",
                                "gui.button-stats",
                                "&aStatistics",
                                () -> inventoryReport(viewer, target, false)),
                        button(
                                viewer,
                                "POTION",
                                "gui.button-effects",
                                "&5Active effects",
                                () -> inventoryReport(viewer, target, true)),
                        button(
                                viewer,
                                "SUNFLOWER",
                                "gui.button-refresh",
                                "&eRefresh",
                                () -> {
                                    inventory(viewer, target, ender);
                                    send(viewer, "action.refreshed", "Contents refreshed");
                                }));
        platform.inventoryMenu(
                viewer,
                inventoryTitle(viewer, record, ender),
                data,
                editable,
                edit -> {
                    if (edit.slot < 0
                            || edit.slot >= data.length
                            || (!viewer.allowed("playermanager.admin")
                                    && !viewer.allowed("playermanager.inventory.edit"))
                            || !inventoryBusy.add(admin)) return;
                    String expected = data[edit.slot];
                    if (!viewer.reserveCursor(edit.replacement)) {
                        inventoryBusy.remove(admin);
                        send(viewer, "portable.inventory-conflict", "Inventory changed; refresh");
                        return;
                    }
                    platform.actor(
                            target,
                            t -> {
                                boolean ok = false;
                                try {
                                    ok = t.setSlot(ender, edit.slot, expected, edit.replacement);
                                    if (ok) {
                                        if (!snapshot(t, false)) {
                                            boolean restored =
                                                    t.setSlot(
                                                            ender,
                                                            edit.slot,
                                                            edit.replacement,
                                                            expected);
                                            if (restored) ok = false;
                                            else
                                                platform.error(
                                                        new IllegalStateException(
                                                                "Inventory persistence failed and"
                                                                    + " slot could not be rolled"
                                                                    + " back"));
                                        }
                                    }
                                } catch (Throwable error) {
                                    platform.error(error);
                                }
                                finishInventory(admin, ok ? expected : edit.replacement, ok);
                            },
                            () -> {
                                boolean[] applied = {false};
                                boolean saved =
                                        mutate(
                                                null,
                                                state -> {
                                                    NativeStore.PlayerRecord p =
                                                            NativeStore.record(state, target);
                                                    String[] contents =
                                                            ender ? p.ender : p.inventory;
                                                    if (platform.codec().equals(p.codec)
                                                            && contents != null
                                                            && edit.slot < contents.length
                                                            && Objects.equals(
                                                                    contents[edit.slot],
                                                                    expected)) {
                                                        contents[edit.slot] = edit.replacement;
                                                        applied[0] = true;
                                                        if (ender) p.pendingEnder = true;
                                                        else p.pendingInventory = true;
                                                    }
                                                });
                                boolean ok = saved && applied[0];
                                finishInventory(admin, ok ? expected : edit.replacement, ok);
                            });
                },
                controls,
                session);
    }

    private void refreshInventories() {
        for (Map.Entry<UUID, InventoryWatch> entry : inventoryWatches.entrySet()) {
            UUID viewer = entry.getKey();
            InventoryWatch watch = entry.getValue();
            if (inventoryBusy.contains(viewer)) continue;
            platform.actor(
                    watch.target,
                    t -> {
                        String[] items = t.inventory(watch.ender);
                        platform.actor(
                                viewer,
                                a -> refreshInventory(a, watch, items),
                                () -> inventoryWatches.remove(viewer, watch));
                    },
                    () -> {
                        NativeStore.PlayerRecord p = store.player(watch.target);
                        String[] items = p == null ? null : watch.ender ? p.ender : p.inventory;
                        if (items != null)
                            platform.actor(
                                    viewer,
                                    a -> refreshInventory(a, watch, items),
                                    () -> inventoryWatches.remove(viewer, watch));
                    });
        }
    }

    private void refreshInventory(
            NativePlatform.Actor actor, InventoryWatch watch, String[] items) {
        if (!actor.allowed("playermanager.admin") && !actor.allowed("playermanager.inventory")) {
            platform.closeMenu(actor);
            inventoryWatches.remove(actor.id(), watch);
            return;
        }
        if (!inventoryBusy.contains(actor.id())) {
            if (!platform.refreshInventoryMenu(actor, watch.session, items))
                inventoryWatches.remove(actor.id(), watch);
            else
                System.arraycopy(
                        items, 0, watch.contents, 0, Math.min(items.length, watch.contents.length));
        }
    }

    private void finishInventory(UUID admin, String item, boolean success) {
        if (item != null)
            mutate(null, state -> NativeStore.record(state, admin).returnedItems.add(item));
        platform.actor(
                admin,
                a -> {
                    try {
                        if (item != null && a.giveItem(item))
                            mutate(
                                    a,
                                    state ->
                                            NativeStore.record(state, admin)
                                                    .returnedItems
                                                    .remove(item));
                        send(
                                a,
                                success ? "portable.done" : "portable.inventory-conflict",
                                success ? "Done" : "Inventory changed; refresh");
                    } finally {
                        inventoryBusy.remove(admin);
                    }
                },
                () -> inventoryBusy.remove(admin));
    }

    private void list(NativePlatform.Actor actor, String query, int page, boolean ip) {
        if (!allowed(actor, ip ? "ip-search" : "gui")) {
            send(actor, "error.no-permission", "No permission");
            return;
        }
        if (actor.id() == null) {
            for (NativeStore.PlayerRecord p : store.players()) actor.send(p.name + " | " + p.id);
            return;
        }
        if (ip) {
            ipList(actor, query, page);
            return;
        }
        NativeStore.MenuState saved = store.menu(actor.id());
        String filter = query.toLowerCase(Locale.ROOT);
        Set<UUID> online = new HashSet<>(platform.online());
        List<NativeStore.PlayerRecord> players =
                store.players().stream()
                        .filter(
                                p ->
                                        (String.valueOf(p.name) + p.id)
                                                .toLowerCase(Locale.ROOT)
                                                .contains(filter))
                        .filter(p -> matches(p, saved, online))
                        .sorted(
                                Comparator.comparing(
                                        p -> String.valueOf(p.name), String.CASE_INSENSITIVE_ORDER))
                        .collect(Collectors.toList());
        int last = Math.max(0, (players.size() - 1) / 36);
        final int current = Math.max(0, Math.min(last, page));
        menuHistory.remember(
                actor.id(),
                new ru.stepanyaa.playerManager.menu.MenuHistory.State("search", current, null));
        saved.query = query;
        saved.page = current;
        saved.ip = false;
        saved.view = "list";
        saved.target = null;
        mutate(actor, state -> state.menus.put(actor.id().toString(), saved));
        List<NativePlatform.Button> buttons = slots(54);
        buttons.set(
                0,
                ui(
                        actor,
                        "CLOCK",
                        "&a",
                        "gui.refresh",
                        "Refresh List",
                        () -> list(actor, query, current, false),
                        "gui.refresh-hint",
                        "Click to refresh player list"));
        if (enabled("features.ip-search") && allowed(actor, "ip-search"))
            buttons.set(
                    1,
                    ui(
                            actor,
                            "PAPER",
                            "&a",
                            "gui.ip-search",
                            "IP Search",
                            () -> ipGroups(actor, 0),
                            "gui.ip-search-hint",
                            "Left click: Search by IP"));
        buttons.set(
                4,
                new NativePlatform.Button(
                                "COMPASS",
                                "&e"
                                        + message(
                                                actor,
                                                "gui.search",
                                                "Search: %query%",
                                                "query",
                                                query.isEmpty()
                                                        ? message(actor, "gui.search-all", "all")
                                                        : query),
                                Arrays.asList(
                                        "&7"
                                                + message(
                                                        actor,
                                                        "gui.search-hint",
                                                        "Left click: Enter query | Right click:"
                                                            + " Reset search")),
                                () ->
                                        input(
                                                actor,
                                                "gui.enter-search",
                                                "Enter name or UUID:",
                                                text -> list(actor, text, 0, false)))
                        .right(() -> list(actor, "", 0, false)));
        buttons.set(
                49,
                ui(actor, "BARRIER", "&c", "gui.close", "Close", () -> platform.closeMenu(actor)));
        if (players.isEmpty())
            buttons.set(
                    22,
                    ui(
                            actor,
                            "BARRIER",
                            "&c",
                            "gui.no-results",
                            "No players found",
                            () -> {},
                            "gui.no-results-lore",
                            "Try changing the search query or filter"));
        for (int i = current * 36; i < Math.min(players.size(), (current + 1) * 36); i++) {
            NativeStore.PlayerRecord p = players.get(i);
            UUID target = UUID.fromString(p.id);
            buttons.set(
                    9 + i - current * 36,
                    head(actor, p, () -> playerMenu(actor, target))
                            .right(() -> command(actor, new String[] {"teleport", p.id}))
                            .shifted(() -> punishmentMenu(actor, target)));
        }
        String[] filters = {"all", "online", "offline", "banned", "recently-left"},
                icons = {"COMPASS", "LIME_DYE", "GRAY_DYE", "REDSTONE", "CLOCK"},
                colors = {"&e", "&a", "&c", "&4", "&d"};
        int[] positions = {47, 48, 50, 51, 52};
        for (int i = 0; i < filters.length; i++) {
            final String f = filters[i];
            NativePlatform.Button b =
                    new NativePlatform.Button(
                            icons[i],
                            colors[i] + message(actor, "filter." + f, f),
                            f.equals(saved.filter)
                                    ? Arrays.asList(
                                            "&a"
                                                    + message(
                                                            actor,
                                                            "gui.filter-active",
                                                            "Active filter"))
                                    : Collections.emptyList(),
                            () -> {
                                saved.filter = f;
                                saved.page = 0;
                                mutate(
                                        actor,
                                        state -> state.menus.put(actor.id().toString(), saved));
                                list(actor, query, 0, false);
                            });
            if (f.equals("recently-left")) b.right(() -> recentCategories(actor, query, saved));
            buttons.set(positions[i], b);
        }
        pageButtons(
                actor,
                buttons,
                current,
                last,
                () -> list(actor, query, current - 1, false),
                () -> list(actor, query, current + 1, false),
                () -> list(actor, query, current - 5, false),
                () -> list(actor, query, current + 5, false));
        platform.menu(actor, message(actor, "gui.title", "Player Management"), buttons);
    }

    private void recentCategories(
            NativePlatform.Actor actor, String query, NativeStore.MenuState saved) {
        List<NativePlatform.Button> b = slots(27);
        String[] ids = {"under_minute", "5m", "10m", "30m", "1h", "today", "yesterday"};
        for (int i = 0; i < ids.length; i++) {
            String id = ids[i];
            b.set(
                    10 + i,
                    ui(
                            actor,
                            "CLOCK",
                            "&e",
                            "filter.recently-left-categories." + id,
                            id,
                            () -> {
                                saved.category = id;
                                saved.filter = "recently-left";
                                mutate(
                                        actor,
                                        state -> state.menus.put(actor.id().toString(), saved));
                                list(actor, query, 0, false);
                            }));
        }
        b.set(22, back(actor, () -> list(actor, query, 0, false)));
        platform.menu(actor, message(actor, "filter.recently-left", "Recently left"), b);
    }

    private void ipList(NativePlatform.Actor actor, String query, int page) {
        if (query.isEmpty()) {
            ipGroups(actor, page);
            return;
        }
        List<NativeStore.PlayerRecord> records =
                store.players().stream()
                        .filter(p -> String.valueOf(p.address).contains(query))
                        .collect(Collectors.toList());
        int last = Math.max(0, (records.size() - 1) / 36),
                current = Math.max(0, Math.min(last, page));
        List<NativePlatform.Button> b = slots(54);
        for (int i = current * 36; i < Math.min(records.size(), (current + 1) * 36); i++) {
            NativeStore.PlayerRecord p = records.get(i);
            b.set(i - current * 36, head(actor, p, () -> playerMenu(actor, UUID.fromString(p.id))));
        }
        b.set(49, back(actor, () -> ipGroups(actor, 0)));
        pageButtons(
                actor,
                b,
                current,
                last,
                () -> ipList(actor, query, current - 1),
                () -> ipList(actor, query, current + 1),
                () -> ipList(actor, query, current - 5),
                () -> ipList(actor, query, current + 5));
        platform.menu(
                actor, message(actor, "ip-gui.players-title", "Players: %ip%", "ip", query), b);
    }

    private void ipGroups(NativePlatform.Actor actor, int page) {
        if (!enabled("features.ip-search") || !allowed(actor, "ip-search")) return;
        Map<String, List<NativeStore.PlayerRecord>> groups = new TreeMap<>();
        for (NativeStore.PlayerRecord p : store.players())
            if (p.address != null)
                groups.computeIfAbsent(p.address, key -> new ArrayList<>()).add(p);
        List<String> ips = new ArrayList<>(groups.keySet());
        int last = Math.max(0, (ips.size() - 1) / 36), current = Math.max(0, Math.min(last, page));
        NativeStore.MenuState saved = store.menu(actor.id());
        saved.ip = true;
        saved.query = "";
        saved.page = current;
        saved.target = null;
        saved.view = "list";
        mutate(actor, state -> state.menus.put(actor.id().toString(), saved));
        List<NativePlatform.Button> b = slots(54);
        b.set(
                4,
                ui(
                        actor,
                        "COMPASS",
                        "&e",
                        "gui.ip-search",
                        "IP Search",
                        () ->
                                input(
                                        actor,
                                        "gui.enter-ip",
                                        "Click to enter IP",
                                        text -> ipList(actor, text, 0)),
                        "gui.enter-ip",
                        "Click to enter IP"));
        for (int i = current * 36; i < Math.min(ips.size(), (current + 1) * 36); i++) {
            String ip = ips.get(i);
            b.set(
                    9 + i - current * 36,
                    new NativePlatform.Button(
                            "PAPER",
                            "&e" + ip,
                            ipLore(actor, ip, groups.get(ip)),
                            () -> ipDetails(actor, ip)));
        }
        b.set(
                49,
                ui(actor, "BARRIER", "&c", "gui.close", "Close", () -> platform.closeMenu(actor)));
        pageButtons(
                actor,
                b,
                current,
                last,
                () -> ipGroups(actor, current - 1),
                () -> ipGroups(actor, current + 1),
                () -> ipGroups(actor, current - 5),
                () -> ipGroups(actor, current + 5));
        platform.menu(actor, "&8" + message(actor, "gui.ip-search-title", "IP Search"), b);
    }

    private List<NativeStore.PlayerRecord> ipPlayers(String ip) {
        return store.players().stream()
                .filter(p -> ip.equals(p.address))
                .collect(Collectors.toList());
    }

    private List<String> ipLore(
            NativePlatform.Actor a, String ip, List<NativeStore.PlayerRecord> players) {
        long banned = players.stream().filter(p -> NativeStore.active(p.ban)).count();
        return Arrays.asList(
                "&7"
                        + message(
                                a,
                                "gui.accounts",
                                "Accounts: %count%",
                                "count",
                                String.valueOf(players.size())),
                "&7"
                        + message(
                                a,
                                "gui.banned-accounts",
                                "Banned Accounts: %count%",
                                "count",
                                String.valueOf(banned)),
                "&7"
                        + message(
                                a,
                                "gui.ip-banned",
                                "IP Banned: %status%",
                                "status",
                                store.banned(null, ip) ? "Yes" : "No"),
                "&e" + message(a, "gui.click-for-details", "Click for details"));
    }

    private void ipDetails(NativePlatform.Actor a, String ip) {
        if (!allowed(a, "ip-search") || !enabled("features.ip-search")) return;
        List<NativePlatform.Button> b = slots(54);
        b.set(
                4,
                new NativePlatform.Button(
                        "PAPER", "&e" + ip, ipLore(a, ip, ipPlayers(ip)), () -> {}));
        b.set(
                10,
                ui(
                        a,
                        "REDSTONE_BLOCK",
                        "&c",
                        "gui.ban-ip",
                        "Ban IP",
                        () ->
                                confirm(
                                        a,
                                        () ->
                                                command(
                                                        a,
                                                        new String[] {
                                                            store.banned(null, ip)
                                                                    ? "unban-ip"
                                                                    : "ban-ip",
                                                            ip
                                                        }),
                                        () -> ipDetails(a, ip)),
                        "gui.ban-ip-hint",
                        "Click to ban this IP"));
        b.set(
                12,
                ui(
                        a,
                        "DIAMOND_SWORD",
                        "&c",
                        "gui.ban-users",
                        "Ban All Users",
                        () -> ipBulkConfirm(a, ip),
                        "gui.ban-users-hint",
                        "Click to ban all non-admin users on this IP"));
        b.set(
                14,
                ui(
                        a,
                        "BOOK",
                        "&e",
                        "gui.show-users",
                        "Show All Users",
                        () -> ipList(a, ip, 0),
                        "gui.show-users-hint",
                        "Click to view all users on this IP"));
        b.set(
                16,
                ui(
                        a,
                        "EMERALD",
                        "&a",
                        "gui.unban-users",
                        "Unban All Users",
                        () -> {
                            for (NativeStore.PlayerRecord p : ipPlayers(ip))
                                command(a, new String[] {"unban", p.id});
                            ipDetails(a, ip);
                        },
                        "gui.unban-users-hint",
                        "Click to unban all users on this IP"));
        b.set(22, back(a, () -> ipGroups(a, 0)));
        platform.menu(a, "&8" + message(a, "gui.ip-search-title", "IP Search"), b);
    }

    private void ipBulkConfirm(NativePlatform.Actor a, String ip) {
        List<NativePlatform.Button> b = slots(27);
        b.set(
                4,
                new NativePlatform.Button(
                        "PAPER", "&e" + ip, ipLore(a, ip, ipPlayers(ip)), () -> {}));
        b.set(
                12,
                ui(
                        a,
                        "RED_CONCRETE",
                        "&c",
                        "gui.confirm",
                        "Confirm",
                        () -> {
                            for (NativeStore.PlayerRecord p : ipPlayers(ip))
                                if (!protectedPlayer(p) && !p.id.equals(a.id().toString()))
                                    command(a, new String[] {"ban", p.id});
                            ipDetails(a, ip);
                        }));
        b.set(14, ui(a, "GREEN_CONCRETE", "&a", "gui.cancel", "Cancel", () -> ipDetails(a, ip)));
        b.set(22, back(a, () -> ipDetails(a, ip)));
        platform.menu(
                a,
                "&4"
                        + message(a, "gui.confirm-ban-all-title", "Confirm Ban All Users on IP: ")
                        + "&e"
                        + ip,
                b);
    }

    private String activity(
            NativePlatform.Actor actor, NativeStore.PlayerRecord player, boolean online) {
        if (online)
            return String.valueOf(messages.setting("activity-status.online.icon", ""))
                    + " "
                    + message(actor, "activity.online", "Online");
        long elapsed = System.currentTimeMillis() - Math.max(player.lastJoin, player.lastQuit);
        Object configured = messages.setting("activity-status.statuses", Collections.emptyList());
        String label = message(actor, "status.offline", "Offline");
        if (configured instanceof List)
            for (Object entry : (List<?>) configured) {
                Map<String, Object> status = NativeLegacyMigration.map(entry);
                String id = String.valueOf(status.getOrDefault("id", ""));
                label =
                        String.valueOf(status.getOrDefault("icon", ""))
                                + " "
                                + message(
                                        actor,
                                        "activity." + id,
                                        String.valueOf(status.getOrDefault("text", id)));
                long threshold = Long.MAX_VALUE;
                if (status.get("max-minutes") instanceof Number)
                    threshold = ((Number) status.get("max-minutes")).longValue() * 60000L;
                else if (status.get("max-hours") instanceof Number)
                    threshold = ((Number) status.get("max-hours")).longValue() * 3600000L;
                else if (status.get("max-days") instanceof Number)
                    threshold = ((Number) status.get("max-days")).longValue() * 86400000L;
                if (elapsed <= threshold) break;
            }
        return label;
    }

    private boolean matches(
            NativeStore.PlayerRecord p, NativeStore.MenuState menu, Set<UUID> online) {
        boolean connected = online.contains(UUID.fromString(p.id));
        if (menu.filter.equals("online")) return connected;
        if (menu.filter.equals("offline")) return !connected;
        if (menu.filter.equals("banned"))
            return NativeStore.active(p.ban)
                    || (p.address != null && store.banned(UUID.fromString(p.id), p.address));
        if (!menu.filter.equals("recently-left")) return true;
        if (connected || p.lastQuit <= 0) return false;
        java.time.ZoneId zone = java.time.ZoneId.systemDefault();
        java.time.LocalDate day =
                java.time.Instant.ofEpochMilli(p.lastQuit).atZone(zone).toLocalDate();
        if (menu.category.equals("today")) return day.equals(java.time.LocalDate.now(zone));
        if (menu.category.equals("yesterday"))
            return day.equals(java.time.LocalDate.now(zone).minusDays(1));
        long minutes =
                menu.category.equals("under_minute")
                        ? 1
                        : menu.category.equals("5m")
                                ? 5
                                : menu.category.equals("10m")
                                        ? 10
                                        : menu.category.equals("30m") ? 30 : 60;
        return System.currentTimeMillis() - p.lastQuit <= minutes * 60000L;
    }

    private void input(
            NativePlatform.Actor actor, String key, String fallback, Consumer<String> completed) {
        if (actor.id() == null) {
            send(actor, "error.player-only", "Player only");
            return;
        }
        noteInputs.remove(actor.id());
        customInputs.put(actor.id(), completed);
        inputDeadlines.put(actor.id(), System.currentTimeMillis() + 120000L);
        platform.closeMenu(actor);
        send(actor, key, fallback);
    }

    private NativePlatform.Button button(
            NativePlatform.Actor actor, String icon, String key, String fallback, Runnable action) {
        return new NativePlatform.Button(
                icon, message(actor, key, fallback), Collections.emptyList(), action);
    }

    private static List<NativePlatform.Button> slots(int size) {
        return new ArrayList<>(Collections.nCopies(size, null));
    }

    private static String namedColor(String name) {
        String[] names = {
            "BLACK",
            "DARK_BLUE",
            "DARK_GREEN",
            "DARK_AQUA",
            "DARK_RED",
            "DARK_PURPLE",
            "GOLD",
            "GRAY",
            "DARK_GRAY",
            "BLUE",
            "GREEN",
            "AQUA",
            "RED",
            "LIGHT_PURPLE",
            "YELLOW",
            "WHITE"
        };
        for (int i = 0; i < names.length; i++)
            if (names[i].equalsIgnoreCase(name)) return "&" + Integer.toHexString(i);
        return name.startsWith("&") ? name : "&f";
    }

    private boolean enabled(String key) {
        return Boolean.parseBoolean(String.valueOf(messages.setting(key, true)));
    }

    private boolean allowed(NativePlatform.Actor a, String permission) {
        return a.allowed("playermanager.admin") || a.allowed("playermanager." + permission);
    }

    private NativePlatform.Button ui(
            NativePlatform.Actor a,
            String icon,
            String color,
            String key,
            String fallback,
            Runnable run,
            String... lore) {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i + 1 < lore.length; i += 2)
            lines.add("&7" + message(a, lore[i], lore[i + 1]));
        return new NativePlatform.Button(icon, color + message(a, key, fallback), lines, run);
    }

    private NativePlatform.Button back(NativePlatform.Actor a, Runnable run) {
        return ui(a, "ARROW", "&c", "gui.back", "Back", run);
    }

    private String title(NativePlatform.Actor a, UUID target, String key, String fallback) {
        return message(a, key, fallback) + "&e" + store.player(target).name;
    }

    private List<NativePlatform.Button> targetSlots(
            NativePlatform.Actor actor, UUID target, Runnable back) {
        List<NativePlatform.Button> b = slots(27);
        b.set(4, head(actor, store.player(target), () -> {}));
        b.set(22, back(actor, back));
        return b;
    }

    private List<String> infoLore(NativePlatform.Actor a, NativeStore.PlayerRecord p) {
        List<String> lore = new ArrayList<>();
        boolean online = platform.online().contains(UUID.fromString(p.id));
        String[][] fields = {
            {"uuid", "UUID", p.id},
            {"first-played", "First played", date(p.firstJoin)},
            {"last-login", "Last login", date(p.lastJoin)},
            {"last-logout", "Last logout", date(p.lastQuit)}
        };
        for (String[] f : fields) lore.add("&7" + message(a, "gui." + f[0], f[1]) + ": &f" + f[2]);
        if (!online)
            lore.add(
                    "&7"
                            + message(a, "gui.time-since-logout", "Time since logout")
                            + ": &f"
                            + timeAgo(a, p.lastQuit));
        if (enabled("activity-status.enabled")
                && !(p.lastQuit > 0 && enabled("activity-status.hide-when-quit-known")))
            lore.add("&7" + message(a, "gui.activity", "Activity") + ": " + activity(a, p, online));
        if (!online && p.lastQuit > 0) {
            lore.add(
                    "&7"
                            + message(a, "gui.last-server", "Last server")
                            + ": &f"
                            + p.details.getOrDefault("quit-server", ""));
            if (p.position != null)
                lore.add(
                        "&7"
                                + message(a, "gui.last-coordinates", "Last coordinates")
                                + ": &f"
                                + String.format(
                                        Locale.ROOT,
                                        "%s X: %.1f, Y: %.1f, Z: %.1f",
                                        p.position.world,
                                        p.position.x,
                                        p.position.y,
                                        p.position.z));
            lore.add(
                    "&7"
                            + message(a, "gui.quit-reason", "Quit reason")
                            + ": &f"
                            + message(a, "quit-reason." + p.quitReason, p.quitReason));
            lore.add("&7" + message(a, "gui.quit-time", "Quit time") + ": &f" + date(p.lastQuit));
            if ("true".equals(p.details.get("quit-in-combat")))
                lore.add("&c⚔ " + message(a, "gui.quit-in-combat", "Logged out during combat!"));
        }
        lore.add(
                "&7"
                        + message(a, "gui.status", "Status")
                        + ": "
                        + (online
                                ? "&a" + message(a, "status.online", "Online")
                                : "&c" + message(a, "status.offline", "Offline")));
        boolean banned = store.banned(UUID.fromString(p.id), p.address);
        lore.add(
                "&7"
                        + message(a, "gui.ban-status", "Ban status")
                        + ": "
                        + (banned
                                ? "&c" + message(a, "status.banned", "Banned")
                                : "&a" + message(a, "status.not-banned", "Not banned")));
        if (enabled("features.show-ip-in-gui") && allowed(a, "ip-search"))
            lore.add(
                    "&7IP: &f"
                            + (p.address == null
                                    ? message(a, "gui.unknown", "Unknown")
                                    : p.address));
        return lore;
    }

    private String timeAgo(NativePlatform.Actor a, long time) {
        if (time <= 0) return message(a, "gui.unknown", "Unknown");
        long seconds = Math.max(0, (System.currentTimeMillis() - time) / 1000);
        return seconds < 60
                ? seconds + " " + message(a, "time.seconds-ago", "seconds ago")
                : seconds < 3600
                        ? seconds / 60 + " " + message(a, "time.minutes-ago", "minutes ago")
                        : seconds < 86400
                                ? seconds / 3600 + " " + message(a, "time.hours-ago", "hours ago")
                                : seconds / 86400 + " " + message(a, "time.days-ago", "days ago");
    }

    private NativePlatform.Button head(
            NativePlatform.Actor a, NativeStore.PlayerRecord p, Runnable run) {
        List<String> lore = infoLore(a, p);
        lore.add("");
        lore.add(
                message(
                        a,
                        "gui.actions",
                        "&7Left click: Menu | Right click: Teleport | Shift+Right click:"
                            + " Punishments"));
        return new NativePlatform.Button("PLAYER_HEAD", "&e" + p.name, lore, run)
                .profile(UUID.fromString(p.id), p.texture);
    }

    private void pageButtons(
            NativePlatform.Actor a,
            List<NativePlatform.Button> b,
            int current,
            int last,
            Runnable previous,
            Runnable next,
            Runnable previousFive,
            Runnable nextFive) {
        String info =
                "&7"
                        + message(
                                a,
                                "gui.page-info",
                                "Page %current%/%total%",
                                "current",
                                String.valueOf(current + 1),
                                "total",
                                String.valueOf(last + 1));
        for (int side = 0; side < 2; side++) {
            boolean active = side == 0 ? current > 0 : current < last;
            NativePlatform.Button button =
                    new NativePlatform.Button(
                            active ? "ARROW" : "RED_STAINED_GLASS_PANE",
                            (active ? "&e" : "&c")
                                    + message(
                                            a,
                                            active
                                                    ? (side == 0
                                                            ? "gui.previous-page"
                                                            : "gui.next-page")
                                                    : "gui.no-page",
                                            active
                                                    ? (side == 0 ? "Previous page" : "Next page")
                                                    : "No page"),
                            active
                                    ? Arrays.asList(
                                            info,
                                            "&7"
                                                    + message(
                                                            a,
                                                            "gui.shift-rmb-page",
                                                            "Shift+RMB: Skip 5 pages"))
                                    : Arrays.asList(info),
                            active ? (side == 0 ? previous : next) : () -> {});
            if (active) button.shifted(side == 0 ? previousFive : nextFive);
            b.set(side == 0 ? 45 : 53, button);
        }
    }

    private void playerMenu(NativePlatform.Actor actor, UUID target) {
        NativeStore.PlayerRecord p = store.player(target);
        if (p == null) return;
        if (!allowed(actor, "gui")) {
            send(actor, "error.no-permission", "No permission");
            return;
        }
        menuHistory.remember(
                actor.id(),
                new ru.stepanyaa.playerManager.menu.MenuHistory.State(
                        "player", 0, target.toString()));
        List<NativePlatform.Button> b =
                targetSlots(
                        actor,
                        target,
                        () -> {
                            NativeStore.MenuState state = store.menu(actor.id());
                            list(actor, state.query, state.page, state.ip);
                        });
        b.set(
                10,
                new NativePlatform.Button(
                        "BOOK",
                        "&e" + message(actor, "gui.info", "Information"),
                        infoLore(actor, p),
                        () -> {}));
        if (enabled("features.player-teleportation"))
            b.set(
                    11,
                    ui(
                                    actor,
                                    "ENDER_PEARL",
                                    "&a",
                                    "gui.teleport",
                                    "Teleport",
                                    () -> command(actor, new String[] {"teleport", p.id}),
                                    "gui.teleport-lmb",
                                    "Left click: Teleport to player",
                                    "gui.teleport-rmb",
                                    "Right click: Bring player to you")
                            .right(() -> command(actor, new String[] {"bring", p.id})));
        if (enabled("features.inventory-inspection"))
            b.set(
                    14,
                    ui(
                            actor,
                            "CHEST",
                            "&b",
                            "gui.inspect-inventory",
                            "Inspect Inventory",
                            () -> command(actor, new String[] {"inventory", p.id})));
        if (enabled("features.ender-chest-inspection"))
            b.set(
                    15,
                    ui(
                            actor,
                            "ENDER_CHEST",
                            "&5",
                            "gui.ender-chest",
                            "Inspect Ender Chest",
                            () -> command(actor, new String[] {"enderchest", p.id})));
        if (enabled("features.punishment-system"))
            b.set(
                    12,
                    ui(
                            actor,
                            "IRON_SWORD",
                            "&c",
                            "gui.punishments",
                            "Punishments",
                            () -> punishmentMenu(actor, target)));
        if (enabled("features.player-info-actions"))
            b.set(
                    16,
                    ui(
                            actor,
                            "NAME_TAG",
                            "&9",
                            "gui.player-info",
                            "Player Info & Actions",
                            () -> profilePanel(actor, target, "info")));
        if (enabled("features.player-notes") && allowed(actor, "notes.view"))
            b.set(
                    18,
                    button(
                            actor,
                            "WRITABLE_BOOK",
                            "staff.notes-button",
                            "Notes",
                            () -> notes(actor, target, 0)));
        if (enabled("features.player-tags") && allowed(actor, "tags.view")) {
            List<String> lore = new ArrayList<>();
            for (String tag : p.tags)
                if (enabled("player-tags.definitions." + tag + ".show-in-profile"))
                    lore.add(
                            tagText(
                                    actor,
                                    tag,
                                    "display-name",
                                    String.valueOf(
                                            messages.setting(
                                                    "player-tags.definitions."
                                                            + tag
                                                            + ".display-name",
                                                    tag))));
            if (lore.isEmpty()) lore.add(message(actor, "staff.no-tags", "No tags"));
            b.set(
                    26,
                    new NativePlatform.Button(
                            "NAME_TAG",
                            message(actor, "staff.tags-button", "Tags"),
                            lore,
                            () -> tags(actor, target, 0)));
        }
        platform.menu(actor, title(actor, target, "gui.player-menu-prefix", "Player Menu: "), b);
    }

    private void punishmentMenu(NativePlatform.Actor actor, UUID target) {
        if (!enabled("features.punishment-system") || !allowed(actor, "gui")) return;
        NativeStore.PlayerRecord p = store.player(target);
        if (target.equals(actor.id()) || protectedPlayer(p)) {
            send(actor, "error.cannot-target-admin", "You cannot target this player");
            return;
        }
        List<NativePlatform.Button> b = targetSlots(actor, target, () -> playerMenu(actor, target));
        b.set(
                10,
                ui(
                                actor,
                                "NETHERITE_SWORD",
                                "&4",
                                "gui.ban",
                                "Ban",
                                () -> banType(actor, target),
                                "gui.click-to-ban",
                                "Click to ban",
                                "gui.actions-shift-rmb",
                                "Shift+RMB: Quick action")
                        .shifted(() -> reasonMenu(actor, target, "ban", null)));
        b.set(
                11,
                ui(
                        actor,
                        "BLAZE_ROD",
                        "&c",
                        "gui.kick",
                        "Kick",
                        () -> reasonMenu(actor, target, "kick", null),
                        "gui.click-to-kick",
                        "Click to kick"));
        if (enabled("features.jail-system"))
            b.set(
                    12,
                    ui(
                            actor,
                            "IRON_BARS",
                            "&7",
                            "gui.jail",
                            "Jail",
                            () -> jailActions(actor, target),
                            "gui.click-to-jail",
                            "Click to jail"));
        b.set(
                14,
                ui(
                        actor,
                        "PAPER",
                        "&e",
                        "gui.warn",
                        "Warn",
                        () -> durationMenu(actor, target, "warn"),
                        "gui.click-to-warn",
                        "Click to warn"));
        b.set(
                15,
                ui(
                                actor,
                                "BOOK",
                                "&7",
                                "gui.mute",
                                "Mute",
                                () -> durationMenu(actor, target, "mute"),
                                "gui.click-to-mute",
                                "Click to mute")
                        .right(
                                () ->
                                        confirm(
                                                actor,
                                                () -> command(actor, new String[] {"unmute", p.id}),
                                                () -> punishmentMenu(actor, target))));
        b.set(
                16,
                ui(
                        actor,
                        "EMERALD",
                        "&a",
                        "gui.unban",
                        "Unban",
                        () -> command(actor, new String[] {"unban", p.id}),
                        "gui.click-to-unban",
                        "Click to unban"));
        platform.menu(actor, title(actor, target, "gui.punishment-prefix", "Punishments: "), b);
    }

    private void banType(NativePlatform.Actor actor, UUID target) {
        List<NativePlatform.Button> b = slots(27);
        b.set(
                11,
                ui(
                        actor,
                        "BEDROCK",
                        "&c",
                        "gui.permanent-ban",
                        "Permanent Ban",
                        () -> reasonMenu(actor, target, "ban", null),
                        "gui.click-to-select",
                        "Click to select"));
        b.set(
                15,
                ui(
                        actor,
                        "CLOCK",
                        "&e",
                        "gui.temporary-ban",
                        "Temporary Ban",
                        () -> durationMenu(actor, target, "tempban"),
                        "gui.click-to-select",
                        "Click to select"));
        b.set(22, back(actor, () -> punishmentMenu(actor, target)));
        platform.menu(actor, message(actor, "gui.ban-type-title", "Select Ban Type"), b);
    }

    private void jailActions(NativePlatform.Actor actor, UUID target) {
        List<NativePlatform.Button> b =
                targetSlots(actor, target, () -> punishmentMenu(actor, target));
        b.set(
                12,
                ui(
                        actor,
                        "IRON_BARS",
                        "",
                        "punishment.jail",
                        "Jail",
                        () -> jailMenu(actor, target),
                        "gui.actions-lmb",
                        "LMB: Reason",
                        "gui.actions-shift-rmb",
                        "Shift+RMB: Quick jail"));
        b.set(
                14,
                ui(
                        actor,
                        "EMERALD",
                        "",
                        "punishment.unjail",
                        "Unjail",
                        () -> command(actor, new String[] {"unjail", target.toString()}),
                        "gui.actions-lmb-unjail",
                        "LMB: Quick unjail"));
        platform.menu(actor, title(actor, target, "gui.jail-prefix", "Jail: "), b);
    }

    private void gamemodeMenu(NativePlatform.Actor actor, UUID target) {
        List<NativePlatform.Button> b =
                targetSlots(actor, target, () -> profilePanel(actor, target, "info"));
        String[] modes = {"survival", "creative", "adventure", "spectator"},
                icons = {"GRASS_BLOCK", "DIAMOND", "MAP", "FEATHER"},
                colors = {"&a", "&b", "&9", "&7"};
        for (int i = 0; i < modes.length; i++) {
            String mode = modes[i];
            Runnable run = () -> command(actor, new String[] {"gamemode", target.toString(), mode});
            b.set(
                    10 + i * 2,
                    ui(
                            actor,
                            icons[i],
                            colors[i],
                            "gui." + mode,
                            mode,
                            () -> {
                                if (mode.equals("creative")) {
                                    List<NativePlatform.Button> c =
                                            targetSlots(
                                                    actor,
                                                    target,
                                                    () -> gamemodeMenu(actor, target));
                                    c.set(
                                            11,
                                            ui(
                                                    actor,
                                                    "GREEN_STAINED_GLASS_PANE",
                                                    "&a",
                                                    "gui.confirm",
                                                    "Confirm",
                                                    run));
                                    c.set(
                                            15,
                                            ui(
                                                    actor,
                                                    "RED_STAINED_GLASS_PANE",
                                                    "&c",
                                                    "gui.cancel",
                                                    "Cancel",
                                                    () -> gamemodeMenu(actor, target)));
                                    platform.menu(
                                            actor,
                                            title(
                                                    actor,
                                                    target,
                                                    "gui.confirm-prefix",
                                                    "Confirm Creative: "),
                                            c);
                                } else run.run();
                            }));
        }
        platform.menu(actor, title(actor, target, "gui.gamemode-prefix", "Change Gamemode: "), b);
    }

    private List<NativePlatform.Button> staffSlots(NativePlatform.Actor a, UUID target) {
        List<NativePlatform.Button> b = slots(54);
        for (int i = 36; i < 54; i++)
            b.set(
                    i,
                    new NativePlatform.Button(
                            "GRAY_STAINED_GLASS_PANE", " ", Collections.emptyList(), () -> {}));
        b.set(49, button(a, "ARROW", "staff.back", "Back", () -> playerMenu(a, target)));
        return b;
    }

    private void notes(NativePlatform.Actor actor, UUID target, int page) {
        if (!allowed(actor, "notes.view")) {
            send(actor, "error.no-permission", "No permission");
            return;
        }
        List<NativeStore.Note> notes = store.player(target).notes;
        notes.sort(
                Comparator.comparingLong((NativeStore.Note n) -> n.created)
                        .reversed()
                        .thenComparing(n -> n.id, Comparator.reverseOrder()));
        if (actor.id() == null) {
            for (NativeStore.Note n : notes)
                actor.send(n.id + " | " + n.authorName + " | " + n.text);
            return;
        }
        int last = Math.max(0, (notes.size() - 1) / 36),
                current = Math.max(0, Math.min(last, page));
        List<NativePlatform.Button> b = staffSlots(actor, target);
        for (int i = current * 36; i < Math.min(notes.size(), (current + 1) * 36); i++) {
            NativeStore.Note n = notes.get(i);
            String preview = n.text.replace("\n", " ").replace("\r", " ");
            if (preview.length() > 60) preview = preview.substring(0, 60) + "…";
            b.set(
                    i - current * 36,
                    new NativePlatform.Button(
                            "PAPER",
                            message(actor, "staff.note-item", "Note #%id%", "id", n.id),
                            Arrays.asList(
                                    message(
                                            actor,
                                            "staff.author",
                                            "Author: %author%",
                                            "author",
                                            n.authorName),
                                    message(
                                            actor,
                                            "staff.created",
                                            "Date: %date%",
                                            "date",
                                            date(n.created)),
                                    "&7" + preview,
                                    message(
                                            actor,
                                            "staff.read-hint",
                                            "Click to read the complete note")),
                            () -> noteView(actor, target, n, 0, current)));
        }
        if (notes.isEmpty())
            b.set(13, button(actor, "BARRIER", "staff.no-notes", "No notes", () -> {}));
        if (current > 0)
            b.set(
                    45,
                    button(
                            actor,
                            "ARROW",
                            "staff.previous",
                            "Previous",
                            () -> notes(actor, target, current - 1)));
        if (current < last)
            b.set(
                    53,
                    button(
                            actor,
                            "ARROW",
                            "staff.next",
                            "Next",
                            () -> notes(actor, target, current + 1)));
        if (allowed(actor, "notes.add"))
            b.set(
                    47,
                    button(
                            actor,
                            "WRITABLE_BOOK",
                            "staff.add-note",
                            "Add note",
                            () ->
                                    command(
                                            actor,
                                            new String[] {"notes", "add", target.toString()})));
        if (enabled("features.player-tags") && allowed(actor, "tags.view"))
            b.set(
                    51,
                    button(
                            actor,
                            "NAME_TAG",
                            "staff.tags-button",
                            "Tags",
                            () -> tags(actor, target, 0)));
        platform.menu(
                actor,
                message(
                        actor,
                        "staff.notes-title",
                        "Notes: %player% | %page%",
                        "player",
                        store.player(target).name,
                        "page",
                        String.valueOf(current + 1)),
                b);
    }

    private List<String> noteLines(String text) {
        List<String> result = new ArrayList<>();
        for (String paragraph : text.split("\n", -1)) {
            String plain = paragraph.replace('\t', ' ');
            if (plain.isEmpty()) result.add("");
            for (int offset = 0; offset < plain.length(); ) {
                int end = Math.min(offset + 48, plain.length());
                if (end < plain.length() && Character.isHighSurrogate(plain.charAt(end - 1))) end--;
                result.add(plain.substring(offset, end));
                offset = end;
            }
        }
        return result;
    }

    private void noteView(
            NativePlatform.Actor a, UUID target, NativeStore.Note note, int page, int returnPage) {
        if (!allowed(a, "notes.view")) {
            send(a, "error.no-permission", "No permission");
            return;
        }
        List<String> lines = noteLines(note.text);
        int last = Math.max(0, (lines.size() - 1) / 12),
                current = Math.max(0, Math.min(last, page));
        List<NativePlatform.Button> b = staffSlots(a, target);
        b.set(49, button(a, "ARROW", "staff.back", "Back", () -> notes(a, target, returnPage)));
        List<String> lore =
                new ArrayList<>(
                        Arrays.asList(
                                message(
                                        a,
                                        "staff.author",
                                        "Author: %author%",
                                        "author",
                                        note.authorName),
                                message(
                                        a,
                                        "staff.author-uuid",
                                        "Author UUID: %uuid%",
                                        "uuid",
                                        note.author),
                                message(
                                        a,
                                        "staff.created",
                                        "Created: %date%",
                                        "date",
                                        date(note.created)),
                                message(a, "staff.note-item", "Note %id%", "id", note.id),
                                " "));
        for (String line : lines.subList(current * 12, Math.min(lines.size(), (current + 1) * 12)))
            lore.add("&f" + line);
        b.set(
                13,
                new NativePlatform.Button(
                        "BOOK", message(a, "staff.view-note", "Note"), lore, () -> {}));
        if (current > 0)
            b.set(
                    45,
                    button(
                            a,
                            "ARROW",
                            "staff.previous",
                            "Previous",
                            () -> noteView(a, target, note, current - 1, returnPage)));
        if (current < last)
            b.set(
                    53,
                    button(
                            a,
                            "ARROW",
                            "staff.next",
                            "Next",
                            () -> noteView(a, target, note, current + 1, returnPage)));
        if (allowed(a, "notes.delete"))
            b.set(
                    51,
                    button(
                            a,
                            "BARRIER",
                            "staff.delete-note",
                            "Delete",
                            () -> {
                                List<NativePlatform.Button> c = staffSlots(a, target);
                                c.set(
                                        11,
                                        button(
                                                a,
                                                "RED_CONCRETE",
                                                "staff.confirm-delete",
                                                "Confirm",
                                                () -> {
                                                    command(
                                                            a,
                                                            new String[] {
                                                                "notes",
                                                                "delete",
                                                                target.toString(),
                                                                note.id,
                                                                "confirm"
                                                            });
                                                    notes(a, target, returnPage);
                                                }));
                                c.set(
                                        15,
                                        button(
                                                a,
                                                "GREEN_CONCRETE",
                                                "staff.cancel",
                                                "Cancel",
                                                () ->
                                                        noteView(
                                                                a,
                                                                target,
                                                                note,
                                                                current,
                                                                returnPage)));
                                platform.menu(
                                        a, message(a, "staff.delete-title", "Confirm deletion"), c);
                            }));
        platform.menu(
                a,
                message(
                        a,
                        "staff.note-title",
                        "Note: %player% | %page%",
                        "player",
                        store.player(target).name,
                        "page",
                        String.valueOf(current + 1)),
                b);
    }

    private void confirm(NativePlatform.Actor actor, Runnable action, Runnable cancel) {
        List<NativePlatform.Button> b = slots(27);
        b.set(11, ui(actor, "LIME_CONCRETE", "&a", "gui.confirm", "Confirm", action));
        b.set(15, ui(actor, "RED_CONCRETE", "&c", "gui.cancel", "Cancel", cancel));
        b.set(22, back(actor, cancel));
        platform.menu(actor, message(actor, "gui.confirm", "Confirm"), b);
    }

    private void durationMenu(NativePlatform.Actor actor, UUID target, String operation) {
        List<NativePlatform.Button> b = slots(27);
        String type = operation.equals("tempban") ? "ban" : operation;
        String[] durations = {"1h", "12h", "1d", "3d", "7d", "14d", "permanent", "custom"};
        for (int i = 0; i < durations.length; i++) {
            String duration = durations[i];
            Runnable run =
                    () -> {
                        if (duration.equals("custom"))
                            input(
                                    actor,
                                    "portable.duration-prompt",
                                    "Enter duration such as 1h, 7d or permanent",
                                    text -> {
                                        try {
                                            expiry(text);
                                            reasonMenu(actor, target, operation, text);
                                        } catch (IllegalArgumentException error) {
                                            send(actor, "staff.invalid-input", "Invalid input");
                                        }
                                    });
                        else reasonMenu(actor, target, operation, duration);
                    };
            b.set(
                    10 + i,
                    ui(
                            actor,
                            duration.equals("custom")
                                    ? "PAPER"
                                    : type.equals("ban") && duration.equals("permanent")
                                            ? "BARRIER"
                                            : "CLOCK",
                            "&e",
                            type + ".duration." + duration,
                            duration,
                            run,
                            "gui.actions-lmb-duration",
                            "LMB: Select duration"));
        }
        b.set(
                22,
                back(
                        actor,
                        () -> {
                            if (type.equals("ban")) banType(actor, target);
                            else punishmentMenu(actor, target);
                        }));
        platform.menu(
                actor, title(actor, target, "gui." + type + "-duration-title", "Duration: "), b);
    }

    private void reasonMenu(
            NativePlatform.Actor actor, UUID target, String operation, String duration) {
        String type = operation.equals("tempban") ? "ban" : operation;
        boolean kick = type.equals("kick");
        if (kick && !platform.online().contains(target)) {
            send(actor, "error.player-offline", "Player offline");
            return;
        }
        List<NativePlatform.Button> b =
                kick ? targetSlots(actor, target, () -> punishmentMenu(actor, target)) : slots(27);
        String[] ids, icons, keys;
        int[] positions;
        String color;
        if (type.equals("mute")) {
            ids =
                    new String[] {
                        "insult",
                        "spam_flood",
                        "advertising",
                        "conflict_incitement",
                        "cyberbullying",
                        "custom"
                    };
            icons =
                    new String[] {
                        "REDSTONE", "SLIME_BALL", "OAK_SIGN", "BLAZE_POWDER", "GHAST_TEAR", "PAPER"
                    };
            positions = new int[] {10, 11, 12, 14, 15, 16};
            color = "&e";
            keys = new String[ids.length];
            for (int i = 0; i < ids.length; i++) keys[i] = "mute.reason." + ids[i];
        } else if (type.equals("warn")) {
            ids =
                    new String[] {
                        "griefing",
                        "disrespect_staff",
                        "chat_rule_violation",
                        "private_message_advertising",
                        "custom"
                    };
            icons = new String[] {"TNT", "IRON_SWORD", "PAPER", "BOOK", "PAPER"};
            positions = new int[] {10, 11, 12, 14, 15};
            color = "&e";
            keys = new String[ids.length];
            for (int i = 0; i < ids.length; i++) keys[i] = "warn.reason." + ids[i];
        } else if (kick) {
            ids = new String[] {"spam_advertising", "disrespect_staff", "griefing", "custom"};
            icons = new String[] {"PAPER", "ROTTEN_FLESH", "TNT", "PAPER"};
            positions = new int[] {10, 11, 12, 14};
            color = "&c";
            keys =
                    new String[] {
                        "gui.reason-spam",
                        "gui.reason-disrespect",
                        "gui.reason-griefing",
                        "gui.custom-reason"
                    };
        } else {
            ids = new String[] {"griefing", "cheating", "spam", "custom"};
            icons = new String[] {"TNT", "DIAMOND_SWORD", "BOOK", "WRITABLE_BOOK"};
            positions = new int[] {10, 11, 12, 14};
            color = "&c";
            keys =
                    new String[] {
                        "gui.reason.griefing",
                        "gui.reason.cheating",
                        "gui.reason.spam",
                        "gui.reason.custom"
                    };
        }
        for (int i = 0; i < ids.length; i++) {
            String id = ids[i];
            String text = message(actor, keys[i], id);
            boolean custom = id.equals("custom");
            Runnable run =
                    custom
                            ? () ->
                                    input(
                                            actor,
                                            "portable.reason-prompt",
                                            "Enter reason or cancel",
                                            reason ->
                                                    confirmPunishment(
                                                            actor, target, operation, duration,
                                                            reason))
                            : () -> confirmPunishment(actor, target, operation, duration, text);
            b.set(
                    positions[i],
                    new NativePlatform.Button(
                            icons[i],
                            (custom ? (type.equals("ban") ? "&a" : "&e") : color) + text,
                            kick
                                    ? custom
                                            ? Arrays.asList(
                                                    "&7"
                                                            + message(
                                                                    actor,
                                                                    "gui.enter-in-chat",
                                                                    "Enter in chat"))
                                            : Collections.emptyList()
                                    : Arrays.asList(
                                            "&7"
                                                    + message(
                                                            actor,
                                                            type.equals("ban")
                                                                    ? (custom
                                                                            ? "gui.enter-custom-reason"
                                                                            : "gui.click-to-ban")
                                                                    : "gui.actions-lmb",
                                                            custom
                                                                    ? "Enter custom reason in chat"
                                                                    : "LMB: Select reason")),
                            run));
        }
        b.set(
                22,
                back(
                        actor,
                        () -> {
                            if (duration != null) durationMenu(actor, target, operation);
                            else punishmentMenu(actor, target);
                        }));
        platform.menu(
                actor,
                message(
                                actor,
                                kick ? "gui.kick-reason-prefix" : "gui." + type + "-reason-title",
                                "Select Reason: ")
                        + (type.equals("ban")
                                ? ""
                                : (kick ? "&e" : "") + store.player(target).name),
                b);
    }

    private void confirmPunishment(
            NativePlatform.Actor actor,
            UUID target,
            String operation,
            String duration,
            String reason) {
        List<String> args = new ArrayList<>(Arrays.asList(operation, target.toString()));
        if (duration != null) {
            if (operation.equals("tempban") && duration.equals("permanent")) args.set(0, "ban");
            else args.add(duration);
        }
        args.add(reason);
        command(actor, args.toArray(new String[0]));
        punishmentMenu(actor, target);
    }

    private void history(NativePlatform.Actor actor, UUID target, int page) {
        if (!actor.allowed("playermanager.admin") && !actor.allowed("playermanager.gui")) {
            send(actor, "error.no-permission", "No permission");
            return;
        }
        List<NativeStore.Punishment> items = store.player(target).history;
        items.sort(Comparator.comparingLong((NativeStore.Punishment p) -> p.created).reversed());
        int last = Math.max(0, (items.size() - 1) / 45);
        int current = Math.max(0, Math.min(last, page));
        List<NativePlatform.Button> buttons = new ArrayList<>();
        for (int i = current * 45; i < Math.min(items.size(), (current + 1) * 45); i++) {
            NativeStore.Punishment item = items.get(i);
            buttons.add(
                    new NativePlatform.Button(
                            "PAPER",
                            message(actor, "portable.action-" + item.type, item.type),
                            Arrays.asList(
                                    item.reason,
                                    item.author,
                                    date(item.created),
                                    item.expires == 0
                                            ? message(actor, "portable.permanent", "Permanent")
                                            : date(item.expires)),
                            () -> {}));
        }
        while (buttons.size() < 45) buttons.add(null);
        buttons.add(
                button(
                        actor,
                        "ARROW",
                        "staff.previous",
                        "Previous",
                        () -> history(actor, target, current - 1)));
        buttons.add(
                button(
                        actor,
                        "ARROW",
                        "staff.next",
                        "Next",
                        () -> history(actor, target, current + 1)));
        buttons.add(button(actor, "ARROW", "gui.back", "Back", () -> playerMenu(actor, target)));
        platform.menu(actor, message(actor, "gui.button-history", "History"), buttons);
    }

    private void jailMenu(NativePlatform.Actor actor, UUID target) {
        jailPage(actor, target, 0);
    }

    private void jailPage(NativePlatform.Actor actor, UUID target, int page) {
        Set<String> cells = new LinkedHashSet<>(store.jails());
        NativeProviders.Jail provider = new NativeProviders(platform, messages).jailProvider();
        if (provider != null) cells = new LinkedHashSet<>(provider.jails);
        List<String> all = new ArrayList<>(cells);
        int last = Math.max(0, (all.size() - 1) / 45), current = Math.max(0, Math.min(last, page));
        if (all.isEmpty()) {
            send(actor, "portable.jail-missing", "Create a jail using /pm setjail <name>");
            return;
        }
        List<NativePlatform.Button> b = slots(54);
        for (int i = current * 45; i < Math.min(all.size(), (current + 1) * 45); i++) {
            String jail = all.get(i);
            b.set(
                    i - current * 45,
                    new NativePlatform.Button(
                            "IRON_BARS",
                            "&6" + jail,
                            Arrays.asList(
                                    "&e" + message(actor, "jail.click-select", "Click to select")),
                            () -> jailDuration(actor, target, jail)));
        }
        if (current > 0)
            b.set(
                    45,
                    ui(
                            actor,
                            "ARROW",
                            "&e",
                            "gui.previous-page",
                            "Previous page",
                            () -> jailPage(actor, target, current - 1)));
        if (current < last)
            b.set(
                    53,
                    ui(
                            actor,
                            "ARROW",
                            "&e",
                            "gui.next-page",
                            "Next page",
                            () -> jailPage(actor, target, current + 1)));
        b.set(49, ui(actor, "BARRIER", "&c", "gui.back", "Back", () -> jailActions(actor, target)));
        platform.menu(actor, message(actor, "jail.gui-select-title", "Select jail"), b);
    }

    private void jailDuration(NativePlatform.Actor actor, UUID target, String jail) {
        List<NativePlatform.Button> b = slots(27);
        String[] durations = {
            "1m", "5m", "10m", "15m", "30m", "1h", "3h", "6h", "12h", "1d", "3d", "7d", "permanent"
        };
        int[] positions = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 13};
        for (int i = 0; i < durations.length; i++) {
            String duration = durations[i];
            b.set(
                    positions[i],
                    new NativePlatform.Button(
                            duration.equals("permanent") ? "BEDROCK" : "CLOCK",
                            (duration.equals("permanent") ? "&4" : "&a")
                                    + message(actor, "jail.time." + duration, duration),
                            Arrays.asList(
                                    "&7"
                                            + message(actor, "jail.selected-jail", "Jail")
                                            + ": &f"
                                            + jail,
                                    "",
                                    "&e" + message(actor, "jail.click-select", "Click to select")),
                            () -> jailReasons(actor, target, jail, duration)));
        }
        b.set(22, ui(actor, "BARRIER", "&c", "gui.back", "Back", () -> jailMenu(actor, target)));
        platform.menu(
                actor, message(actor, "jail.gui-time-title", "Jail duration") + ": " + jail, b);
    }

    private void jailReasons(
            NativePlatform.Actor actor, UUID target, String jail, String duration) {
        Object configured = messages.setting("punishments.quick-reasons", Collections.emptyList());
        List<Map<String, Object>> reasons = new ArrayList<>();
        if (configured instanceof List)
            for (Object value : (List<?>) configured) reasons.add(NativeLegacyMigration.map(value));
        if (reasons.isEmpty()) {
            Map<String, Object> custom = new LinkedHashMap<>();
            custom.put("custom", true);
            custom.put("id", "other");
            custom.put("text", "Other...");
            custom.put("icon", "NAME_TAG");
            reasons.add(custom);
        }
        int size = Math.min(54, Math.max(18, ((reasons.size() + 8) / 9 + 1) * 9));
        List<NativePlatform.Button> b = slots(size);
        for (int i = 0; i < Math.min(reasons.size(), size - 9); i++) {
            Map<String, Object> reason = reasons.get(i);
            String id = String.valueOf(reason.getOrDefault("id", "other"));
            String text =
                    message(
                            actor,
                            "jail.reason." + id,
                            String.valueOf(reason.getOrDefault("text", id)));
            boolean custom = Boolean.TRUE.equals(reason.get("custom"));
            Consumer<String> run =
                    value -> {
                        command(
                                actor,
                                new String[] {"jail", target.toString(), jail, duration, value});
                        playerMenu(actor, target);
                    };
            b.set(
                    i,
                    new NativePlatform.Button(
                            String.valueOf(reason.getOrDefault("icon", "PAPER")),
                            "&b" + text,
                            Arrays.asList(
                                    "&7"
                                            + message(actor, "jail.selected-jail", "Jail")
                                            + ": &f"
                                            + jail,
                                    "&7"
                                            + message(actor, "jail.selected-time", "Duration")
                                            + ": &f"
                                            + duration,
                                    "",
                                    "&e"
                                            + message(
                                                    actor,
                                                    custom
                                                            ? "jail.click-custom-reason"
                                                            : "jail.click-select",
                                                    custom
                                                            ? "Click and type the reason in chat"
                                                            : "Click to select")),
                            () -> {
                                if (custom)
                                    input(
                                            actor,
                                            "portable.reason-prompt",
                                            "Enter reason or cancel",
                                            run);
                                else run.accept(text);
                            }));
        }
        b.set(
                size - 5,
                ui(
                        actor,
                        "BARRIER",
                        "&c",
                        "gui.back",
                        "Back",
                        () -> jailDuration(actor, target, jail)));
        platform.menu(actor, message(actor, "jail.gui-reason-title", "Select a reason"), b);
    }

    @SuppressWarnings("unchecked")
    private String tagText(NativePlatform.Actor actor, String id, String field, String configured) {
        return ru.stepanyaa.playerManager.staff.TagTranslations.text(
                id, field, configured, (key, fallback) -> message(actor, key, fallback));
    }

    private void tags(NativePlatform.Actor actor, UUID target, int page) {
        if (!actor.allowed("playermanager.admin") && !actor.allowed("playermanager.tags.view")) {
            send(actor, "error.no-permission", "No permission");
            return;
        }
        if (actor.id() == null) {
            for (String tag : store.player(target).tags) actor.send(tag);
            return;
        }
        Object value = messages.setting("player-tags.definitions", Collections.emptyMap());
        if (!(value instanceof Map)) {
            send(actor, "staff.invalid-tag", "Invalid tags");
            return;
        }
        Map<String, Object> defs = (Map<String, Object>) value;
        List<String> ids = new ArrayList<>(defs.keySet());
        int last = Math.max(0, (ids.size() - 1) / 36);
        final int current = Math.max(0, Math.min(last, page));
        Set<String> assigned = store.player(target).tags;
        List<NativePlatform.Button> buttons = staffSlots(actor, target);
        for (int i = current * 36; i < Math.min(ids.size(), (current + 1) * 36); i++) {
            String id = ids.get(i);
            Object definition = defs.get(id);
            String label = id;
            if (definition instanceof Map)
                label =
                        tagText(
                                actor,
                                id,
                                "display-name",
                                String.valueOf(((Map<?, ?>) definition).get("display-name")));
            final String action = assigned.contains(id) ? "remove" : "add";
            List<String> lore = new ArrayList<>();
            String description =
                    tagText(
                            actor,
                            id,
                            "description",
                            String.valueOf(
                                    messages.setting(
                                            "player-tags.definitions." + id + ".description", "")));
            if (!description.isEmpty()) lore.add(description);
            lore.add(message(actor, "staff.tag-id", "Tag ID: %id%", "id", id));
            lore.add(
                    message(
                            actor,
                            assigned.contains(id) ? "staff.assigned" : "staff.unassigned",
                            assigned.contains(id) ? "Assigned" : "Not assigned"));
            if (actor.allowed("playermanager.admin") || actor.allowed("playermanager.tags.manage"))
                lore.add(
                        message(
                                actor,
                                assigned.contains(id) ? "staff.remove-tag" : "staff.assign-tag",
                                "Click"));
            buttons.set(
                    i - current * 36,
                    new NativePlatform.Button(
                            String.valueOf(
                                    messages.setting(
                                            "player-tags.definitions." + id + ".icon", "NAME_TAG")),
                            namedColor(
                                            String.valueOf(
                                                    messages.setting(
                                                            "player-tags.definitions."
                                                                    + id
                                                                    + ".color",
                                                            "WHITE")))
                                    + label,
                            lore,
                            () -> {
                                command(
                                        actor,
                                        new String[] {"tags", action, target.toString(), id});
                                tags(actor, target, current);
                            }));
        }
        if (ids.isEmpty())
            buttons.set(13, button(actor, "BARRIER", "staff.no-tags", "No tags", () -> {}));
        if (current > 0)
            buttons.set(
                    45,
                    button(
                            actor,
                            "ARROW",
                            "staff.previous",
                            "Previous",
                            () -> tags(actor, target, current - 1)));
        if (current < last)
            buttons.set(
                    53,
                    button(
                            actor,
                            "ARROW",
                            "staff.next",
                            "Next",
                            () -> tags(actor, target, current + 1)));
        if (enabled("features.player-notes") && allowed(actor, "notes.view"))
            buttons.set(
                    47,
                    button(
                            actor,
                            "WRITABLE_BOOK",
                            "staff.notes-button",
                            "Notes",
                            () -> notes(actor, target, 0)));
        platform.menu(
                actor,
                message(
                        actor,
                        "staff.tags-title",
                        "Tags: %player% | %page%",
                        "player",
                        store.player(target).name,
                        "page",
                        String.valueOf(current + 1)),
                buttons);
    }

    private void notifyUpdate(NativePlatform.Actor actor) {
        if (actor.id() != null
                && latestVersion != null
                && (actor.allowed("playermanager.admin") || actor.allowed("playermanager.updates"))
                && updateNotified.add(actor.id()))
            send(actor, "update.available", "New version: %version%", "version", latestVersion);
    }

    private void cleanup() {
        long days = Math.max(1, ((Number) messages.setting("max-inactivity-days", 30)).longValue());
        long cutoff = System.currentTimeMillis() - days * 86400000L;
        Set<UUID> online = new HashSet<>(platform.online());
        mutate(
                null,
                state ->
                        state.players
                                .entrySet()
                                .removeIf(
                                        entry -> {
                                            NativeStore.PlayerRecord p = entry.getValue();
                                            long last = Math.max(p.lastJoin, p.lastQuit);
                                            return !online.contains(UUID.fromString(p.id))
                                                    && !p.admin
                                                    && last > 0
                                                    && last < cutoff
                                                    && p.notes.isEmpty()
                                                    && p.tags.isEmpty()
                                                    && p.history.isEmpty()
                                                    && !NativeStore.active(p.ban)
                                                    && !NativeStore.active(p.mute)
                                                    && p.jail == null
                                                    && !p.frozen
                                                    && !p.pendingInventory
                                                    && !p.pendingEnder
                                                    && !p.pendingReturn
                                                    && p.returnedItems.isEmpty()
                                                    && p.platformInventories.isEmpty()
                                                    && state.legacyBlobs.keySet().stream()
                                                            .noneMatch(
                                                                    key ->
                                                                            key.startsWith(
                                                                                    p.id + ":"));
                                        }));
    }

    private String date(long time) {
        try {
            return new java.text.SimpleDateFormat(
                            String.valueOf(messages.setting("date-format", "dd.MM.yyyy HH:mm")),
                            Locale.ROOT)
                    .format(new Date(time));
        } catch (IllegalArgumentException e) {
            return new Date(time).toString();
        }
    }

    private void profilePanel(NativePlatform.Actor viewer, UUID target, String view) {
        UUID admin = viewer.id();
        if (admin == null) {
            NativeStore.PlayerRecord p = store.player(target);
            for (Map.Entry<String, String> field : p.details.entrySet())
                viewer.send(field.getKey() + ": " + field.getValue());
            return;
        }
        platform.actor(
                target,
                t -> {
                    Map<String, String> details = new LinkedHashMap<>(t.details());
                    List<String> effects = new ArrayList<>(t.effects());
                    mutate(
                            null,
                            state -> {
                                NativeStore.PlayerRecord p = NativeStore.record(state, target);
                                p.details = details;
                                p.effects = effects;
                            });
                    platform.actor(admin, a -> renderProfile(a, target, view), () -> {});
                },
                () -> platform.actor(admin, a -> renderProfile(a, target, view), () -> {}));
    }

    private void renderProfile(NativePlatform.Actor actor, UUID target, String view) {
        if (!allowed(actor, "gui")) {
            send(actor, "error.no-permission", "No permission");
            return;
        }
        NativeStore.PlayerRecord p = store.player(target);
        List<NativePlatform.Button> b = targetSlots(actor, target, () -> playerMenu(actor, target));
        if (view.equals("info")) {
            if (platform.online().contains(target)) {
                b.set(
                        10,
                        new NativePlatform.Button(
                                "APPLE",
                                "&c" + message(actor, "gui.health", "Health"),
                                Arrays.asList(
                                        "&7"
                                                + message(
                                                        actor,
                                                        "gui.current-health",
                                                        "Current Health")
                                                + ": &f"
                                                + p.details.getOrDefault("health", "0")
                                                + "/"
                                                + p.details.getOrDefault("max-health", "20")),
                                () -> {}));
                b.set(
                        12,
                        ui(
                                actor,
                                "GOLDEN_APPLE",
                                "&a",
                                "gui.heal",
                                "Heal",
                                () -> healthAction(actor, target, false)));
                b.set(
                        14,
                        ui(
                                actor,
                                "SKELETON_SKULL",
                                "&4",
                                "gui.kill",
                                "Kill",
                                () -> healthAction(actor, target, true)));
                List<String> lore = new ArrayList<>();
                for (String key : new String[] {"level", "hunger", "health"})
                    lore.add(
                            "&7"
                                    + message(actor, "gui." + key, key)
                                    + ": &f"
                                    + p.details.getOrDefault(key, "?")
                                    + (key.equals("hunger")
                                            ? "/20"
                                            : key.equals("health")
                                                    ? "/"
                                                            + p.details.getOrDefault(
                                                                    "max-health", "20")
                                                    : ""));
                if (p.position != null)
                    lore.add(
                            "&7"
                                    + message(actor, "gui.location", "Location")
                                    + ": &f"
                                    + String.format(
                                            Locale.ROOT,
                                            "X: %.1f, Y: %.1f, Z: %.1f",
                                            p.position.x,
                                            p.position.y,
                                            p.position.z));
                lore.add(
                        "&7"
                                + message(actor, "gui.gamemode-gui", "Gamemode")
                                + ": &f"
                                + p.details
                                        .getOrDefault("gamemode", "?")
                                        .replace("minecraft:", "")
                                        .toUpperCase(Locale.ROOT));
                b.set(
                        16,
                        new NativePlatform.Button(
                                "PAPER",
                                "&e" + message(actor, "gui.stats", "Player Stats"),
                                lore,
                                () -> {}));
            }
            b.set(
                    18,
                    ui(
                            actor,
                            "COMMAND_BLOCK",
                            "&9",
                            "gui.gamemode",
                            "Change Gamemode",
                            () -> gamemodeMenu(actor, target)));
            platform.menu(
                    actor, title(actor, target, "gui.player-info-prefix", "Player Info: "), b);
            return;
        }
        b = slots(54);
        int i = 0;
        if (view.equals("effects")) {
            for (String effect : p.effects)
                if (i < 45)
                    b.set(
                            i++,
                            new NativePlatform.Button(
                                    "POTION", effect, Collections.emptyList(), () -> {}));
        } else
            for (Map.Entry<String, String> field : p.details.entrySet())
                if (i < 45)
                    b.set(
                            i++,
                            new NativePlatform.Button(
                                    "PAPER",
                                    message(actor, "stats." + field.getKey(), field.getKey()),
                                    Collections.singletonList(field.getValue()),
                                    () -> {}));
        b.set(49, back(actor, () -> playerMenu(actor, target)));
        platform.menu(
                actor,
                message(
                                actor,
                                view.equals("effects") ? "gui.button-effects" : "gui.button-stats",
                                view)
                        + ": "
                        + p.name,
                b);
    }

    private void healthAction(NativePlatform.Actor actor, UUID target, boolean kill) {
        if (!enabled("features.player-info-actions") || !allowed(actor, "gui")) {
            send(actor, "error.no-permission", "No permission");
            return;
        }
        UUID viewer = actor.id();
        platform.actor(
                target,
                t -> {
                    if (kill) t.kill();
                    else t.heal();
                    snapshot(t, false);
                    platform.actor(viewer, a -> profilePanel(a, target, "info"), () -> {});
                },
                () -> reply(viewer, "error.player-offline", "Player offline"));
    }

    private boolean mutate(NativePlatform.Actor actor, Consumer<NativeStore.State> mutation) {
        if (closed) return false;
        try {
            store.change(mutation);
            return true;
        } catch (Exception e) {
            platform.error(e);
            if (actor != null) send(actor, "staff.storage-error", "Storage error");
            return false;
        }
    }

    private static long expiry(String text) {
        if (text.equalsIgnoreCase("permanent") || text.equals("0")) return 0;
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("([1-9][0-9]{0,9})([smhdw])").matcher(text);
        if (!m.matches()) throw new IllegalArgumentException("Invalid duration");
        long units = Long.parseLong(m.group(1));
        long multiplier =
                m.group(2).equals("s")
                        ? 1000
                        : m.group(2).equals("m")
                                ? 60000
                                : m.group(2).equals("h")
                                        ? 3600000
                                        : m.group(2).equals("d") ? 86400000 : 604800000;
        return Math.addExact(System.currentTimeMillis(), Math.multiplyExact(units, multiplier));
    }

    private String message(
            NativePlatform.Actor actor, String key, String fallback, String... values) {
        return messages.message(actor, key, fallback, values);
    }

    private void send(NativePlatform.Actor actor, String key, String fallback, String... values) {
        actor.send(message(actor, key, fallback, values));
    }

    private void reply(UUID id, String key, String fallback, String... values) {
        platform.actor(id, a -> send(a, key, fallback, values), () -> {});
    }

    private void usage(NativePlatform.Actor actor) {
        send(
                actor,
                "portable.usage",
                "/pm gui | teleport <player> | inventory <player> | ban <player> [reason] | tempban"
                    + " <player> <time> [reason] | notes <player> | tags <player>");
    }

    public void close() {
        closed = true;
        menuHistory.close();
        background.close();
        inventoryWatches.clear();
        inventoryBusy.clear();
        noteInputs.clear();
        customInputs.clear();
        inputDeadlines.clear();
        platform.close();
        try {
            store.close();
        } catch (IOException error) {
            platform.error(error);
        }
    }
}
