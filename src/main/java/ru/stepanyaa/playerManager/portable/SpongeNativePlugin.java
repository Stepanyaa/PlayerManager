package ru.stepanyaa.playerManager.portable;

import com.google.inject.Inject;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import org.apache.logging.log4j.Logger;
import org.spongepowered.api.*;
import org.spongepowered.api.command.*;
import org.spongepowered.api.command.parameter.ArgumentReader;
import org.spongepowered.api.config.ConfigDir;
import org.spongepowered.api.data.Keys;
import org.spongepowered.api.data.persistence.DataFormats;
import org.spongepowered.api.entity.living.player.gamemode.GameModes;
import org.spongepowered.api.entity.living.player.server.ServerPlayer;
import org.spongepowered.api.event.Listener;
import org.spongepowered.api.event.entity.MoveEntityEvent;
import org.spongepowered.api.event.lifecycle.*;
import org.spongepowered.api.event.message.PlayerChatEvent;
import org.spongepowered.api.event.network.ServerSideConnectionEvent;
import org.spongepowered.api.item.ItemType;
import org.spongepowered.api.item.ItemTypes;
import org.spongepowered.api.item.inventory.*;
import org.spongepowered.api.item.inventory.menu.InventoryMenu;
import org.spongepowered.api.item.inventory.type.ViewableInventory;
import org.spongepowered.api.registry.RegistryTypes;
import org.spongepowered.api.scheduler.Task;
import org.spongepowered.api.util.Ticks;
import org.spongepowered.api.world.server.*;
import org.spongepowered.plugin.PluginContainer;
import org.spongepowered.plugin.builtin.jvm.Plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

@Plugin("playermanager")
public final class SpongeNativePlugin implements NativePlatform, Command.Raw {
    private final PluginContainer container;
    private final Path directory;
    private final Logger logger;
    private NativeEngine engine;
    private volatile boolean closed;
    private final Set<UUID> knownOnline = ConcurrentHashMap.newKeySet();
    private final Map<UUID, InventoryMenu> menus = new ConcurrentHashMap<>();
    private final Map<UUID, InventoryView> inventoryViews = new ConcurrentHashMap<>();

    private static final class InventoryView {
        InventoryMenu menu;
        ViewableInventory inventory;
        String session;
        String[] contents;
    }

    @Inject
    public SpongeNativePlugin(
            PluginContainer container,
            @ConfigDir(sharedRoot = false) Path directory,
            Logger logger) {
        this.container = container;
        this.directory = directory;
        this.logger = logger;
    }

    private synchronized NativeEngine engine() {
        if (engine == null) {
            try {
                engine = new NativeEngine(this, directory);
            } catch (IOException e) {
                throw new IllegalStateException("Cannot initialise PlayerManager", e);
            }
        }
        return engine;
    }

    @Listener
    public void register(RegisterCommandEvent<Command.Raw> event) {
        engine();
        event.register(container, this, "playermanager", "pm");
    }

    @Listener
    public void start(StartedEngineEvent<Server> event) {
        for (ServerPlayer player : Sponge.server().onlinePlayers())
            knownOnline.add(player.uniqueId());
        engine().start();
        registerLeaveEvent();
    }

    @Listener
    public void stop(StoppingEngineEvent<Server> event) {
        if (engine != null) engine.close();
    }

    @Listener
    public void join(ServerSideConnectionEvent.Join event) {
        knownOnline.add(event.player().uniqueId());
        engine().joined(new SpongeActor(event.player(), null));
    }

    @Listener
    public void disconnect(ServerSideConnectionEvent.Disconnect event) {
        Object player = invokeOptional(event, "player");
        if (player instanceof ServerPlayer) {
            ServerPlayer p = (ServerPlayer) player;
            leave(p);
        }
    }

    private void leave(ServerPlayer player) {
        if (!knownOnline.remove(player.uniqueId())) return;
        menus.remove(player.uniqueId());
        inventoryViews.remove(player.uniqueId());
        engine().left(new SpongeActor(player, null));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void registerLeaveEvent() {
        try {
            Class<?> type =
                    Class.forName(
                            "org.spongepowered.api.event.network.ServerSideConnectionEvent$Leave");
            Sponge.eventManager()
                    .registerListener(
                            org.spongepowered.api.event.EventListenerRegistration.builder(
                                            (Class<org.spongepowered.api.event.Event>) type)
                                    .plugin(container)
                                    .order(org.spongepowered.api.event.Order.DEFAULT)
                                    .listener(
                                            event -> {
                                                Object value = invokeOptional(event, "player");
                                                if (value instanceof ServerPlayer) {
                                                    ServerPlayer p = (ServerPlayer) value;
                                                    leave(p);
                                                }
                                            })
                                    .build());
        } catch (ClassNotFoundException ignored) {
        }
    }

    private static java.lang.reflect.Method findInterfaceMethod(
            Class<?> type, String name, Class<?>[] parameters) {
        for (Class<?> iface : type.getInterfaces()) {
            try {
                return iface.getMethod(name, parameters);
            } catch (NoSuchMethodException ignored) {
            }
            for (java.lang.reflect.Method candidate : iface.getMethods()) {
                if (!candidate.getName().equals(name)
                        || candidate.getParameterTypes().length != parameters.length) continue;
                Class<?>[] declared = candidate.getParameterTypes();
                boolean matches = true;
                for (int i = 0; i < declared.length; i++)
                    if (!declared[i].isAssignableFrom(parameters[i])) matches = false;
                if (matches) return candidate;
            }
            java.lang.reflect.Method method = findInterfaceMethod(iface, name, parameters);
            if (method != null) return method;
        }
        return type.getSuperclass() == null
                ? null
                : findInterfaceMethod(type.getSuperclass(), name, parameters);
    }

    private static Object invokeOptional(Object source, String method) {
        return invokeApi(source, method, new Class<?>[0]);
    }

    private static Object invokeApi(
            Object source, String method, Class<?>[] parameters, Object... arguments) {
        try {
            java.lang.reflect.Method selected =
                    findInterfaceMethod(source.getClass(), method, parameters);
            if (selected == null) selected = source.getClass().getMethod(method, parameters);
            return selected.invoke(source, arguments);
        } catch (NoSuchMethodException e) {
            return null;
        } catch (Exception e) {
            throw new IllegalStateException("Sponge API invocation failed: " + method, e);
        }
    }

    @Listener
    public void auth(ServerSideConnectionEvent.Auth event) {
        Object value = invokeOptional(event, "profile");
        if (value == null) value = invokeOptional(event.connection(), "profile");
        if (!(value instanceof org.spongepowered.api.profile.GameProfile))
            throw new IllegalStateException("Missing authenticated profile");
        UUID id = ((org.spongepowered.api.profile.GameProfile) value).uniqueId();
        String address = event.connection() != null && event.connection().address() != null
                ? event.connection().address().getAddress().getHostAddress()
                : "unknown";
        if (engine().banned(id, address)) {
            event.setCancelled(true);
            event.setMessage(component(engine().denialMessage()));
        }
    }

    @Listener
    public void chat(PlayerChatEvent event) {
        if (!(event instanceof org.spongepowered.api.event.Cancellable)) return;
        Object source = invokeOptional(event, "player");
        Optional<ServerPlayer> player =
                source instanceof Optional
                        ? (Optional<ServerPlayer>) source
                        : event.cause().first(ServerPlayer.class);
        if (!player.isPresent()) return;
        UUID id = player.get().uniqueId();
        if (engine().noteChat(
                                id,
                                PlainTextComponentSerializer.plainText()
                                        .serialize(event.originalMessage()))
                || engine().blockedChat(id))
            ((org.spongepowered.api.event.Cancellable) event).setCancelled(true);
    }

    @Listener
    public void move(MoveEntityEvent event) {
        if (!(event.entity() instanceof ServerPlayer)) return;
        ServerPlayer p = (ServerPlayer) event.entity();
        NativePlatform.Position position =
                new NativePlatform.Position(
                        event instanceof org.spongepowered.api.event.entity.ChangeEntityWorldEvent
                                ? ((org.spongepowered.api.event.entity.ChangeEntityWorldEvent)
                                                event)
                                        .destinationWorld()
                                        .key()
                                        .asString()
                                : p.world().key().asString(),
                        event.destinationPosition().x(),
                        event.destinationPosition().y(),
                        event.destinationPosition().z());
        if (engine().blockedMove(p.uniqueId(), position)) event.setCancelled(true);
    }

    @Listener
    public void changeWorld(org.spongepowered.api.event.entity.ChangeEntityWorldEvent.Pre event) {
        if (!(event.entity() instanceof ServerPlayer)) return;
        ServerPlayer player = (ServerPlayer) event.entity();
        if (engine().blockedWorld(player.uniqueId(), event.destinationWorld().key().asString()))
            event.setCancelled(true);
    }

    @Listener
    public void damage(org.spongepowered.api.event.entity.DamageEntityEvent event) {
        if (event.isCancelled()) return;
        if (event.entity() instanceof ServerPlayer) engine().combat(event.entity().uniqueId());
        for (ServerPlayer player : event.cause().allOf(ServerPlayer.class))
            engine().combat(player.uniqueId());
    }

    public CommandResult process(CommandCause cause, ArgumentReader.Mutable arguments) {
        engine().command(
                        new SpongeActor(
                                cause.cause().first(ServerPlayer.class).orElse(null), cause),
                        tokens(arguments.remaining()));
        return CommandResult.success();
    }

    public List<CommandCompletion> complete(CommandCause cause, ArgumentReader.Mutable arguments) {
        if (!cause.hasPermission("playermanager.admin")
                && !cause.hasPermission("playermanager.gui")) return Collections.emptyList();
        String raw = arguments.remaining();
        String[] parts = raw.split("\\s+", -1);
        String prefix = parts.length == 0 ? "" : parts[parts.length - 1].toLowerCase(Locale.ROOT);
        List<CommandCompletion> result = new ArrayList<>();
        for (String s : engine().completion(parts))
            if (s.toLowerCase(Locale.ROOT).startsWith(prefix)) result.add(CommandCompletion.of(s));
        return result;
    }

    public boolean canExecute(CommandCause cause) {
        return true;
    }

    public Optional<Component> shortDescription(CommandCause cause) {
        return Optional.of(Component.text("PlayerManager"));
    }

    public Optional<Component> extendedDescription(CommandCause cause) {
        return Optional.empty();
    }

    public Component usage(CommandCause cause) {
        return Component.text("gui | reload | teleport <player> | notes <player> | tags <player>");
    }

    private static String[] tokens(String text) {
        return text.trim().isEmpty() ? new String[0] : text.trim().split("\\s+");
    }

    private static Component component(String text) {
        return LegacyComponentSerializer.legacyAmpersand().deserialize(text);
    }

    public void actor(UUID id, Consumer<Actor> action, Runnable offline) {
        if (closed) return;
        if (id == null) {
            Sponge.server()
                    .scheduler()
                    .submit(
                            Task.builder()
                                    .plugin(container)
                                    .execute(
                                            () -> {
                                                if (!closed)
                                                    action.accept(
                                                            new SpongeActor(
                                                                    null, CommandCause.create()));
                                            })
                                    .build());
            return;
        }
        Sponge.server()
                .scheduler()
                .submit(
                        Task.builder()
                                .plugin(container)
                                .execute(
                                        () -> {
                                            if (closed) return;
                                            Optional<ServerPlayer> p = Sponge.server().player(id);
                                            if (p.isPresent()) {
                                                try {
                                                    action.accept(new SpongeActor(p.get(), null));
                                                } catch (Throwable e) {
                                                    error(e);
                                                }
                                            } else offline.run();
                                        })
                                .build());
    }

    public String codec() {
        return "sponge";
    }

    public boolean pluginAvailable(String name) {
        return Sponge.pluginManager().plugin(name.toLowerCase(Locale.ROOT)).isPresent();
    }

    public void dispatch(String command, Consumer<Boolean> completed) {
        Sponge.server()
                .scheduler()
                .submit(
                        Task.builder()
                                .plugin(container)
                                .execute(
                                        () -> {
                                            try (org.spongepowered.api.event.CauseStackManager
                                                            .StackFrame
                                                    frame =
                                                            Sponge.server()
                                                                    .causeStackManager()
                                                                    .pushCauseFrame()) {
                                                frame.pushCause(Sponge.systemSubject());
                                                CommandResult result =
                                                        (CommandResult)
                                                                NativeReflection.call(
                                                                        Sponge.server()
                                                                                .commandManager(),
                                                                        "process",
                                                                        Sponge.systemSubject(),
                                                                        command);
                                                completed.accept(result.isSuccess());
                                            } catch (Exception error) {
                                                error(error);
                                                completed.accept(false);
                                            }
                                        })
                                .build());
    }

    public List<UUID> online() {
        return new ArrayList<>(knownOnline);
    }

    private ViewableInventory inventory(int rows) {
        Object step =
                ViewableInventory.builder()
                        .type(
                                rows <= 1
                                        ? ContainerTypes.GENERIC_9X1
                                        : rows == 2
                                                ? ContainerTypes.GENERIC_9X2
                                                : rows == 3
                                                        ? ContainerTypes.GENERIC_9X3
                                                        : rows == 4
                                                                ? ContainerTypes.GENERIC_9X4
                                                                : rows == 5
                                                                        ? ContainerTypes.GENERIC_9X5
                                                                        : ContainerTypes
                                                                                .GENERIC_9X6)
                        .completeStructure()
                        .plugin(container);
        return (ViewableInventory) invokeOptional(step, "build");
    }

    private ItemStack icon(Button button) {
        ItemType type;
        try {
            type =
                    Sponge.game()
                            .registry(RegistryTypes.ITEM_TYPE)
                            .value(ResourceKey.minecraft(button.material.toLowerCase(Locale.ROOT)));
        } catch (Exception e) {
            type = ItemTypes.PAPER.get();
        }
        ItemStack item = ItemStack.of(type, 1);
        if (button.profile != null) {
            org.spongepowered.api.profile.GameProfile profile =
                    org.spongepowered.api.profile.GameProfile.of(button.profile);
            if (button.texture != null)
                profile =
                        profile.withProperty(
                                org.spongepowered.api.profile.property.ProfileProperty.of(
                                        "textures", button.texture));
            item.offer(Keys.GAME_PROFILE, profile);
        }
        item.offer(Keys.CUSTOM_NAME, component(button.label));
        List<Component> lore = new ArrayList<>();
        for (String s : button.lore) lore.add(component(s));
        item.offer(Keys.LORE, lore);
        return item;
    }

    public void menu(Actor viewer, String title, List<Button> buttons) {
        ServerPlayer player = ((SpongeActor) viewer).player;
        if (player == null) return;
        ViewableInventory inv = inventory(Math.max(1, Math.min(6, (buttons.size() + 8) / 9)));
        for (int i = 0; i < buttons.size() && i < inv.slots().size(); i++)
            if (buttons.get(i) != null)
                invokeApi(
                        inv,
                        "set",
                        new Class<?>[] {int.class, ItemStack.class},
                        i,
                        icon(buttons.get(i)));
        InventoryMenu menu = inv.asMenu();
        menu.setTitle(component(title));
        menu.setReadOnly(true);
        menu.registerKeySwap((cause, c, slot, index, type, other) -> false);
        menu.registerClick((cause, c, type) -> false);
        menu.registerSlotClick(
                (cause, c, slot, index, type) -> {
                    if (index >= inv.slots().size())
                        return Objects.equals(
                                        type,
                                        org.spongepowered.api.item.inventory.menu.ClickTypes
                                                .CLICK_LEFT
                                                .get())
                                || Objects.equals(
                                        type,
                                        org.spongepowered.api.item.inventory.menu.ClickTypes
                                                .CLICK_RIGHT
                                                .get());
                    boolean ordinary =
                            Objects.equals(
                                            type,
                                            org.spongepowered.api.item.inventory.menu.ClickTypes
                                                    .CLICK_LEFT
                                                    .get())
                                    || Objects.equals(
                                            type,
                                            org.spongepowered.api.item.inventory.menu.ClickTypes
                                                    .CLICK_RIGHT
                                                    .get())
                                    || Objects.equals(
                                            type,
                                            org.spongepowered.api.item.inventory.menu.ClickTypes
                                                    .SHIFT_CLICK_RIGHT
                                                    .get());
                    if (!ordinary) return false;
                    Optional<ServerPlayer> clicked = cause.first(ServerPlayer.class);
                    if (clicked.isPresent()
                            && clicked.get().uniqueId().equals(player.uniqueId())
                            && index >= 0
                            && index < buttons.size()
                            && buttons.get(index) != null)
                        actor(
                                player.uniqueId(),
                                a -> {
                                    if (menus.get(player.uniqueId()) == menu) {
                                        Button button = buttons.get(index);
                                        Object right =
                                                org.spongepowered.api.item.inventory.menu.ClickTypes
                                                        .CLICK_RIGHT
                                                        .get();
                                        Object shift =
                                                org.spongepowered.api.item.inventory.menu.ClickTypes
                                                        .SHIFT_CLICK_RIGHT
                                                        .get();
                                        Runnable action =
                                                Objects.equals(type, shift)
                                                                && button.shifted != null
                                                        ? button.shifted
                                                        : Objects.equals(type, right)
                                                                        && button.right != null
                                                                ? button.right
                                                                : button.action;
                                        action.run();
                                    }
                                },
                                () -> {});
                    return false;
                });
        menu.registerClose((cause, c) -> menus.remove(player.uniqueId(), menu));
        menus.put(player.uniqueId(), menu);
        if (!menu.open(player).isPresent()) menus.remove(player.uniqueId(), menu);
    }

    public void closeMenu(Actor actor) {
        if (actor.id() != null) ((SpongeActor) actor).player.closeInventory();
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
        ServerPlayer player = ((SpongeActor) viewer).player;
        if (player == null) return;
        int controlStart = controls.isEmpty() ? ((contents.length + 8) / 9) * 9 : 45;
        ViewableInventory inv =
                inventory(
                        Math.max(
                                1, Math.min(6, (controlStart + (controls.isEmpty() ? 0 : 9)) / 9)));
        for (int i = 0; i < contents.length && i < inv.slots().size(); i++)
            invokeApi(
                    inv,
                    "set",
                    new Class<?>[] {int.class, ItemStack.class},
                    i,
                    decode(contents[i]));
        for (int i = contents.length; i < controlStart; i++)
            invokeApi(
                    inv,
                    "set",
                    new Class<?>[] {int.class, ItemStack.class},
                    i,
                    icon(
                            new Button(
                                    contents.length == 27
                                            ? "BLACK_STAINED_GLASS_PANE"
                                            : "GRAY_STAINED_GLASS_PANE",
                                    " ",
                                    Collections.emptyList(),
                                    () -> {})));
        for (int i = 0; i < controls.size() && controlStart + i < inv.slots().size(); i++)
            if (controls.get(i) != null)
                invokeApi(
                        inv,
                        "set",
                        new Class<?>[] {int.class, ItemStack.class},
                        controlStart + i,
                        icon(controls.get(i)));
        InventoryMenu menu = inv.asMenu();
        menu.setTitle(component(title));
        menu.setReadOnly(true);
        menu.registerKeySwap((cause, c, slot, index, type, other) -> false);
        menu.registerClick((cause, c, type) -> false);
        menu.registerSlotClick(
                (cause, c, slot, index, type) -> {
                    if (index >= inv.slots().size())
                        return Objects.equals(
                                        type,
                                        org.spongepowered.api.item.inventory.menu.ClickTypes
                                                .CLICK_LEFT
                                                .get())
                                || Objects.equals(
                                        type,
                                        org.spongepowered.api.item.inventory.menu.ClickTypes
                                                .CLICK_RIGHT
                                                .get());
                    Optional<ServerPlayer> clicked = cause.first(ServerPlayer.class);
                    if (clicked.isPresent() && clicked.get().uniqueId().equals(player.uniqueId())) {
                        if (index >= controlStart && index - controlStart < controls.size()) {
                            Button button = controls.get(index - controlStart);
                            if (button != null)
                                actor(
                                        player.uniqueId(),
                                        a -> {
                                            if (menus.get(player.uniqueId()) == menu)
                                                button.action.run();
                                        },
                                        () -> {});
                        } else if (editable
                                && index >= 0
                                && index < contents.length
                                && (Objects.equals(
                                                type,
                                                org.spongepowered.api.item.inventory.menu.ClickTypes
                                                        .CLICK_LEFT
                                                        .get())
                                        || Objects.equals(
                                                type,
                                                org.spongepowered.api.item.inventory.menu.ClickTypes
                                                        .CLICK_RIGHT
                                                        .get()))) {
                            String replacement =
                                    Objects.equals(
                                                    type,
                                                    org.spongepowered.api.item.inventory.menu
                                                            .ClickTypes.CLICK_RIGHT
                                                            .get())
                                            ? null
                                            : encode(c.cursor().orElse(ItemStack.empty()));
                            actor(
                                    player.uniqueId(),
                                    a -> {
                                        if (menus.get(player.uniqueId()) == menu)
                                            edits.accept(new Edit(index, replacement));
                                    },
                                    () -> {});
                        }
                    }
                    return false;
                });
        InventoryView view = new InventoryView();
        view.menu = menu;
        view.inventory = inv;
        view.session = session;
        view.contents = contents.clone();
        menu.registerClose(
                (cause, c) -> {
                    menus.remove(player.uniqueId(), menu);
                    inventoryViews.remove(player.uniqueId(), view);
                });
        menus.put(player.uniqueId(), menu);
        inventoryViews.put(player.uniqueId(), view);
        if (!menu.open(player).isPresent()) {
            menus.remove(player.uniqueId(), menu);
            inventoryViews.remove(player.uniqueId(), view);
        }
    }

    public boolean refreshInventoryMenu(Actor actor, String session, String[] contents) {
        InventoryView view = inventoryViews.get(actor.id());
        if (view == null
                || !Objects.equals(view.session, session)
                || menus.get(actor.id()) != view.menu) return false;
        for (int i = 0; i < contents.length && i < view.contents.length; i++)
            if (!Objects.equals(contents[i], view.contents[i])) {
                invokeApi(
                        view.inventory,
                        "set",
                        new Class<?>[] {int.class, ItemStack.class},
                        i,
                        decode(contents[i]));
                view.contents[i] = contents[i];
            }
        return true;
    }

    public void repeat(Runnable task, long ticks) {
        Sponge.server()
                .scheduler()
                .submit(
                        Task.builder()
                                .plugin(container)
                                .interval(Ticks.of(ticks))
                                .execute(
                                        () -> {
                                            if (!closed) {
                                                try {
                                                    task.run();
                                                } catch (Throwable e) {
                                                    error(e);
                                                }
                                            }
                                        })
                                .build());
    }

    public void close() {
        closed = true;
        for (org.spongepowered.api.scheduler.ScheduledTask task :
                Sponge.server().scheduler().tasks(container)) task.cancel();
        menus.clear();
        inventoryViews.clear();
        knownOnline.clear();
    }

    public void error(Throwable error) {
        logger.error("PlayerManager native operation failed", error);
    }

    private static String encode(ItemStack item) {
        if (item.isEmpty()) return null;
        try {
            return DataFormats.JSON.get().write(item.toContainer());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ItemStack decode(String value) {
        if (value == null) return ItemStack.empty();
        if (value.length() > 2000000) throw new IllegalArgumentException("Item too large");
        try {
            return ItemStack.builder().fromContainer(DataFormats.JSON.get().read(value)).build();
        } catch (Exception e) {
            throw new IllegalArgumentException("Cannot decode item", e);
        }
    }

    private final class SpongeActor implements Actor {
        final ServerPlayer player;
        final CommandCause cause;

        SpongeActor(ServerPlayer player, CommandCause cause) {
            this.player = player;
            this.cause = cause;
        }

        public UUID id() {
            return player == null ? null : player.uniqueId();
        }

        public String name() {
            return player == null
                    ? "console"
                    : player.profile().name().orElse(player.uniqueId().toString());
        }

        public String locale() {
            return player == null ? "en_us" : player.locale().toString();
        }

        public boolean allowed(String permission) {
            return player != null
                    ? player.hasPermission(permission)
                    : cause != null && cause.hasPermission(permission);
        }

        public void send(String message) {
            if (player != null) player.sendMessage(component(message));
            else if (cause != null) cause.audience().sendMessage(component(message));
        }

        public void suggest(String message, String value, String hover) {
            player.sendMessage(
                    component(message)
                            .clickEvent(
                                    net.kyori.adventure.text.event.ClickEvent.suggestCommand(value))
                            .hoverEvent(
                                    net.kyori.adventure.text.event.HoverEvent.showText(
                                            component(hover))));
        }

        public Map<String, String> details() {
            Map<String, String> values = new LinkedHashMap<>();
            values.put("health", String.valueOf(player.get(Keys.HEALTH).orElse(0D)));
            values.put("max-health", String.valueOf(player.get(Keys.MAX_HEALTH).orElse(20D)));
            values.put("level", String.valueOf(player.get(Keys.EXPERIENCE_LEVEL).orElse(0)));
            values.put("hunger", String.valueOf(player.get(Keys.FOOD_LEVEL).orElse(0)));
            values.put("world", player.world().key().asString());
            Object mode = player.get(Keys.GAME_MODE).orElse(null);
            Object modeKey = NativeReflection.call(mode, "key");
            values.put(
                    "gamemode", modeKey == null ? String.valueOf(mode) : String.valueOf(modeKey));
            Map<org.spongepowered.api.statistic.Statistic, Long> statistics =
                    player.get(Keys.STATISTICS).orElse(Collections.emptyMap());
            for (String name :
                    new String[] {
                        "deaths", "mob-kills", "player-kills", "playtime", "distance-walked"
                    }) values.put(name, "0");
            for (Map.Entry<org.spongepowered.api.statistic.Statistic, Long> entry :
                    statistics.entrySet()) {
                Optional<ResourceKey> key =
                        Sponge.game()
                                .registry(RegistryTypes.STATISTIC)
                                .findValueKey(entry.getKey());
                if (!key.isPresent()) continue;
                String id = key.get().asString();
                if (id.endsWith(":deaths")) values.put("deaths", String.valueOf(entry.getValue()));
                if (id.endsWith(":mob_kills"))
                    values.put("mob-kills", String.valueOf(entry.getValue()));
                if (id.endsWith(":player_kills"))
                    values.put("player-kills", String.valueOf(entry.getValue()));
                if (id.endsWith(":play_one_minute") || id.endsWith(":play_time"))
                    values.put("playtime", String.valueOf(entry.getValue() / 20));
                if (id.endsWith(":walk_one_cm"))
                    values.put("distance-walked", String.valueOf(entry.getValue() / 100D));
            }
            long mined = 0;
            Optional<org.spongepowered.api.statistic.StatisticCategory> category =
                    Sponge.game()
                            .registry(RegistryTypes.STATISTIC_CATEGORY)
                            .findValue(ResourceKey.minecraft("mined"));
            if (!category.isPresent())
                category =
                        Sponge.game()
                                .registry(RegistryTypes.STATISTIC_CATEGORY)
                                .findValue(ResourceKey.minecraft("blocks_broken"));
            if (category.isPresent())
                for (org.spongepowered.api.statistic.Statistic statistic :
                        category.get().statistics())
                    mined += statistics.getOrDefault(statistic, 0L);
            values.put("blocks-broken", String.valueOf(mined));
            return values;
        }

        public List<String> effects() {
            List<String> values = new ArrayList<>();
            for (org.spongepowered.api.effect.potion.PotionEffect effect :
                    player.get(Keys.POTION_EFFECTS).orElse(Collections.emptyList()))
                values.add(
                        String.valueOf(NativeReflection.first(effect.type(), "key", "name"))
                                + " | "
                                + (effect.amplifier() + 1)
                                + " | "
                                + effect.duration());
            return values;
        }

        public String texture() {
            Object property = player.get(Keys.SKIN_PROFILE_PROPERTY).orElse(null);
            Object value = NativeReflection.first(property, "value", "getValue");
            return value instanceof String
                    ? (String) value
                    : NativeReflection.skin(player.profile());
        }

        public boolean reserveCursor(String expected) {
            org.spongepowered.api.item.inventory.Container inv =
                    player.openInventory().orElse(null);
            if (inv == null) return expected == null;
            String cursor = encode(inv.cursor().orElse(ItemStack.empty()));
            if (!Objects.equals(cursor, expected)) return false;
            return Boolean.TRUE.equals(
                    invokeApi(
                            inv, "setCursor", new Class<?>[] {ItemStack.class}, ItemStack.empty()));
        }

        public boolean giveItem(String encoded) {
            ItemStack item = decode(encoded);
            if (item.isEmpty()) return true;
            org.spongepowered.api.item.inventory.Container inv =
                    player.openInventory().orElse(null);
            if (inv != null && inv.cursor().orElse(ItemStack.empty()).isEmpty())
                return Boolean.TRUE.equals(
                        invokeApi(inv, "setCursor", new Class<?>[] {ItemStack.class}, item));
            Object result =
                    invokeApi(
                            player.inventory(),
                            "offer",
                            new Class<?>[] {ItemStack[].class},
                            (Object) new ItemStack[] {item});
            if (result
                    instanceof
                    org.spongepowered.api.item.inventory.transaction.InventoryTransactionResult) {
                org.spongepowered.api.item.inventory.transaction.InventoryTransactionResult tx =
                        (org.spongepowered.api.item.inventory.transaction
                                        .InventoryTransactionResult)
                                result;
                if (tx.type()
                        == org.spongepowered.api.item.inventory.transaction
                                .InventoryTransactionResult.Type.SUCCESS) return true;
                tx.revert();
            }
            return false;
        }

        public void freezeEffects(boolean active) {
            List<org.spongepowered.api.effect.potion.PotionEffect> effects =
                    new ArrayList<>(
                            player.get(Keys.POTION_EFFECTS).orElse(Collections.emptyList()));
            org.spongepowered.api.effect.potion.PotionEffectType blind =
                    org.spongepowered.api.effect.potion.PotionEffectTypes.BLINDNESS.get();
            org.spongepowered.api.effect.potion.PotionEffectType slow =
                    org.spongepowered.api.effect.potion.PotionEffectTypes.SLOWNESS.get();
            effects.removeIf(
                    effect ->
                            (Objects.equals(effect.type(), blind)
                                            || Objects.equals(effect.type(), slow))
                                    && effect.duration().ticks() > Integer.MAX_VALUE / 2
                                    && (effect.amplifier() == 0 || effect.amplifier() == 10));
            if (active) {
                effects.add(
                        org.spongepowered.api.effect.potion.PotionEffect.builder()
                                .potionType(blind)
                                .duration(Ticks.of(Integer.MAX_VALUE))
                                .amplifier(0)
                                .showParticles(false)
                                .build());
                effects.add(
                        org.spongepowered.api.effect.potion.PotionEffect.builder()
                                .potionType(slow)
                                .duration(Ticks.of(Integer.MAX_VALUE))
                                .amplifier(10)
                                .showParticles(false)
                                .build());
            }
            player.offer(Keys.POTION_EFFECTS, effects);
        }

        public String address() {
            Object connection = invokeOptional(player, "connection");
            return ((org.spongepowered.api.network.RemoteConnection) connection)
                    .address()
                    .getAddress()
                    .getHostAddress();
        }

        private Inventory nativeInventory(boolean ender) {
            return ender ? player.enderChestInventory() : player.inventory();
        }

        public String[] inventory(boolean ender) {
            List<Slot> slots = nativeInventory(ender).slots();
            String[] result = new String[slots.size()];
            for (int i = 0; i < slots.size(); i++) result[i] = encode(slots.get(i).peek());
            return result;
        }

        public boolean setSlot(boolean ender, int index, String expected, String replacement) {
            List<Slot> slots = nativeInventory(ender).slots();
            if (index < 0
                    || index >= slots.size()
                    || !Objects.equals(encode(slots.get(index).peek()), expected)) return false;
            org.spongepowered.api.item.inventory.transaction.InventoryTransactionResult result =
                    (org.spongepowered.api.item.inventory.transaction.InventoryTransactionResult)
                            invokeApi(
                                    slots.get(index),
                                    "set",
                                    new Class<?>[] {ItemStack.class},
                                    decode(replacement));
            boolean success =
                    result.type()
                            == org.spongepowered.api.item.inventory.transaction
                                    .InventoryTransactionResult.Type.SUCCESS;
            if (!success) result.revert();
            return success;
        }

        public Position position() {
            return new Position(
                    player.world().key().asString(),
                    player.position().x(),
                    player.position().y(),
                    player.position().z());
        }

        public void teleport(Position position, Consumer<Boolean> complete) {
            String key =
                    position.world.equals("world")
                            ? "minecraft:overworld"
                            : position.world.equals("world_nether")
                                    ? "minecraft:the_nether"
                                    : position.world.equals("world_the_end")
                                            ? "minecraft:the_end"
                                            : position.world;
            Optional<ServerWorld> world;
            try {
                world = Sponge.server().worldManager().world(ResourceKey.resolve(key));
            } catch (IllegalArgumentException error) {
                Object result = null;
                try {
                    result =
                            NativeReflection.call(
                                    Sponge.server().worldManager(), "world", UUID.fromString(key));
                } catch (IllegalArgumentException ignored) {
                }
                world =
                        result instanceof Optional
                                ? (Optional<ServerWorld>) result
                                : Optional.empty();
            }
            if (!world.isPresent()) {
                complete.accept(false);
                return;
            }
            complete.accept(
                    player.setLocation(
                            ServerLocation.of(world.get(), position.x, position.y, position.z)));
        }

        public void heal() {
            player.offer(Keys.HEALTH, player.get(Keys.MAX_HEALTH).orElse(20D));
            player.offer(Keys.FOOD_LEVEL, 20);
        }

        public void kill() {
            player.offer(Keys.HEALTH, 0D);
        }

        public void gameMode(String mode) {
            player.offer(
                    Keys.GAME_MODE,
                    mode.equals("creative")
                            ? GameModes.CREATIVE.get()
                            : mode.equals("adventure")
                                    ? GameModes.ADVENTURE.get()
                                    : mode.equals("spectator")
                                            ? GameModes.SPECTATOR.get()
                                            : GameModes.SURVIVAL.get());
        }

        public void kick(String reason) {
            engine().kicked(player.uniqueId(), engine().banned(player.uniqueId(), null));
            player.kick(component(reason));
        }
    }
}
