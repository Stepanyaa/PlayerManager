package ru.stepanyaa.playerManager.portable;

import java.util.*;
import java.util.function.Consumer;

public interface NativePlatform {
    interface Actor {
        UUID id();

        String name();

        String locale();

        boolean allowed(String permission);

        void send(String message);

        default void suggest(String message, String value, String hover) {
            send(message);
        }

        String[] inventory(boolean ender);

        boolean setSlot(boolean ender, int slot, String expected, String replacement);

        Position position();

        void teleport(Position position, Consumer<Boolean> completion);

        void gameMode(String mode);

        default void heal() {
            throw new UnsupportedOperationException("heal");
        }

        default void kill() {
            throw new UnsupportedOperationException("kill");
        }

        void kick(String reason);

        String address();

        default Map<String, String> details() {
            return Collections.emptyMap();
        }

        default List<String> effects() {
            return Collections.emptyList();
        }

        default String texture() {
            return null;
        }

        default void freezeEffects(boolean active) {}

        default boolean reserveCursor(String expected) {
            return expected == null;
        }

        default boolean giveItem(String encoded) {
            return encoded == null;
        }
    }

    final class Position {
        public String world;
        public double x;
        public double y;
        public double z;

        public Position() {}

        public Position(String world, double x, double y, double z) {
            this.world = world;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    final class Button {
        public final String material;
        public final String label;
        public final List<String> lore;
        public final Runnable action;
        public Runnable right;
        public Runnable shifted;
        public UUID profile;
        public String texture;

        public Button right(Runnable value) {
            right = value;
            return this;
        }

        public Button shifted(Runnable value) {
            shifted = value;
            return this;
        }

        public Button profile(UUID id, String texture) {
            profile = id;
            this.texture = texture;
            return this;
        }

        public Button(String material, String label, List<String> lore, Runnable action) {
            this.material = material;
            this.label = label;
            this.lore = lore;
            this.action = action;
        }
    }

    void actor(UUID id, Consumer<Actor> action, Runnable offline);

    List<UUID> online();

    void menu(Actor viewer, String title, List<Button> buttons);

    void inventoryMenu(
            Actor viewer, String title, String[] contents, boolean editable, Consumer<Edit> edits);

    final class Edit {
        public final int slot;
        public final String replacement;

        public Edit(int slot, String replacement) {
            this.slot = slot;
            this.replacement = replacement;
        }
    }

    default String cachedSkin(UUID player, String name) {
        return null;
    }

    default void closeMenu(Actor actor) {}

    default String codec() {
        return "unknown";
    }

    default String[] decodeLegacyInventory(String blob) {
        return null;
    }

    default String encodeLegacyInventory(String[] contents) {
        return null;
    }

    default boolean pluginAvailable(String name) {
        return false;
    }

    default void dispatch(String command, Consumer<Boolean> completed) {
        completed.accept(false);
    }

    default boolean refreshInventoryMenu(Actor actor, String session, String[] contents) {
        return false;
    }

    default void inventoryMenu(
            Actor viewer,
            String title,
            String[] contents,
            boolean editable,
            Consumer<Edit> edits,
            List<Button> controls,
            String session) {
        inventoryMenu(viewer, title, contents, editable, edits);
    }

    void repeat(Runnable task, long ticks);

    void close();

    void error(Throwable error);
}
