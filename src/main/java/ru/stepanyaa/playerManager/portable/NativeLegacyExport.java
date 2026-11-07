package ru.stepanyaa.playerManager.portable;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public final class NativeLegacyExport {
    private NativeLegacyExport() {}

    public static void write(Path directory, NativeStore.State state, NativePlatform platform)
            throws IOException {
        Path playersFile = directory.resolve("player_data.yml");
        Map<String, Object> root =
                Files.exists(playersFile)
                        ? NativeLegacyMigration.read(playersFile)
                        : new LinkedHashMap<>();
        Map<String, Object> players = section(root, "players");
        Map<String, Object> admins = section(root, "admin");
        for (NativeStore.PlayerRecord p : state.players.values()) {
            Map<String, Object> record = section(players, p.id);
            if (p.name != null) record.put("name", p.name);
            if (p.address != null) record.put("ip", p.address);
            record.put("first_played", p.firstJoin);
            record.put("last_login", p.lastJoin);
            record.put("last_logout", p.lastQuit);
            record.put("isAdmin", p.admin);
            record.put("banned", NativeStore.active(p.ban));
            if (platform.codec().equals(p.codec)) {
                record.put("inventory_dirty", p.pendingInventory);
                record.put("enderchest_dirty", p.pendingEnder);
            }
            if (p.position != null) {
                Map<String, Object> quit = section(record, "last_quit");
                quit.put("time", p.lastQuit);
                quit.put("world", p.position.world);
                quit.put("x", p.position.x);
                quit.put("y", p.position.y);
                quit.put("z", p.position.z);
                quit.put("reason_key", p.quitReason);
                quit.put("reason", p.quitReason);
                quit.put("server", p.details.getOrDefault("quit-server", ""));
                quit.put("in_combat", "true".equals(p.details.get("quit-in-combat")));
            }
            List<Object> history = new ArrayList<>();
            Object existingHistory = record.get("jail_history");
            if (existingHistory instanceof List)
                for (Object raw : (List<?>) existingHistory)
                    if (!(raw instanceof Map)
                            || !(NativeLegacyMigration.map(raw).get("date") instanceof Number))
                        history.add(raw);
            for (NativeStore.Punishment entry : p.history)
                if (entry.type.equals("jail")) {
                    Map<String, Object> value = new LinkedHashMap<>();
                    value.put("date", entry.created);
                    value.put("admin", entry.author);
                    value.put("jail", entry.cell);
                    value.put(
                            "duration",
                            entry.expires == 0 ? -1 : (entry.expires - entry.created) / 1000);
                    value.put("reason", entry.reason);
                    value.put("release_time", entry.released);
                    value.put("provider", entry.provider);
                    value.put("released", entry.released > 0);
                    history.add(value);
                }
            if (!history.isEmpty()) record.put("jail_history", history);
            NativeStore.MenuState menu = state.menus.get(p.id);
            if (menu != null) {
                Map<String, Object> admin = section(admins, p.id);
                admin.put("lastPage", menu.page);
                admin.put("lastOpenedMenu", menu.view);
                if (menu.target != null) admin.put("lastTarget", menu.target);
            }
            Path staffFile = directory.resolve("staff").resolve(p.id + ".yml");
            Map<String, Object> staff =
                    Files.exists(staffFile)
                            ? NativeLegacyMigration.read(staffFile)
                            : new LinkedHashMap<>();
            Object declared = staff.get("player-uuid");
            if (declared != null && !declared.equals(p.id))
                throw new IOException("Staff UUID mismatch: " + staffFile);
            staff.put("schema-version", 1);
            staff.put("player-uuid", p.id);
            Map<String, Object> notes = section(staff, "notes");
            for (String deleted : state.deletedNotes) notes.remove(deleted);
            for (NativeStore.Note note : p.notes) {
                Map<String, Object> value = section(notes, note.id);
                value.put("author-uuid", note.author);
                value.put("author-name", note.authorName);
                value.put("text", note.text);
                value.put("created", note.created);
            }
            staff.put("tags", new ArrayList<>(p.tags));
            save(staffFile, staff);
        }
        if ("bukkit".equals(platform.codec())) save(playersFile, root);
        else save(directory.resolve("native-player-data-export.yml"), root);
        Path skinsFile = directory.resolve("skins.yml");
        Map<String, Object> skinsRoot =
                Files.exists(skinsFile)
                        ? NativeLegacyMigration.read(skinsFile)
                        : new LinkedHashMap<>();
        Map<String, Object> skins = section(skinsRoot, "skins");
        Path inventoryFile = directory.resolve("inventories.yml");
        Map<String, Object> inventoryRoot =
                Files.exists(inventoryFile)
                        ? NativeLegacyMigration.read(inventoryFile)
                        : new LinkedHashMap<>();
        Map<String, Object> blobs = section(inventoryRoot, "blobs");
        for (NativeStore.PlayerRecord p : state.players.values()) {
            if (p.texture != null) {
                Map<String, Object> skin = section(skins, p.id);
                skin.put("name", p.name);
                skin.put("texture", p.texture);
                skin.put("updated", p.textureUpdated);
            }
            if (platform.codec().equals(p.codec))
                for (String type : new String[] {"inventory", "enderchest"}) {
                    String[] items = type.equals("inventory") ? p.inventory : p.ender;
                    if (items == null) continue;
                    String encoded = platform.encodeLegacyInventory(items);
                    if (encoded != null) {
                        Map<String, Object> blob = section(section(blobs, p.id), type);
                        blob.put("data", encoded);
                        blob.put("updated", System.currentTimeMillis());
                    }
                }
        }
        save(skinsFile, skinsRoot);
        if ("bukkit".equals(platform.codec())) save(inventoryFile, inventoryRoot);
    }

    private static Map<String, Object> section(Map<String, Object> root, String key)
            throws IOException {
        Object value = root.get(key);
        if (value != null && !(value instanceof Map))
            throw new IOException("Expected YAML mapping: " + key);
        Map<String, Object> result = NativeLegacyMigration.map(value);
        root.put(key, result);
        return result;
    }

    private static void save(Path path, Map<String, Object> value) throws IOException {
        NativeStore.writeAtomic(path, new Yaml().dump(value).getBytes(StandardCharsets.UTF_8));
    }
}
