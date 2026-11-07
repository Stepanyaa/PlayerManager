package ru.stepanyaa.playerManager.portable;

import com.google.gson.GsonBuilder;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

public final class NativeLegacyMigration {
    private final Path directory;
    private final NativePlatform platform;
    private final List<Path> inputs = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();

    public NativeLegacyMigration(Path directory, NativePlatform platform) {
        this.directory = directory;
        this.platform = platform;
    }

    public void migrate(NativeStore store) throws IOException {
        if (store.snapshot().legacyImported) return;
        NativeStore.State next = store.snapshot();
        Path players = directory.resolve("player_data.yml");
        if (Files.exists(players)) {
            inputs.add(players);
            for (Map.Entry<String, Object> entry : map(read(players).get("players")).entrySet()) {
                UUID id = uuid(entry.getKey());
                if (id == null) {
                    warnings.add("Invalid player UUID: " + entry.getKey());
                    continue;
                }
                Map<String, Object> data = map(entry.getValue());
                NativeStore.PlayerRecord p = NativeStore.record(next, id);
                if (p.name == null) p.name = text(data.get("name"), id.toString());
                if (p.address == null) p.address = text(data.get("ip"), null);
                if (p.firstJoin == 0) p.firstJoin = number(data.get("first_played"));
                if (p.lastJoin == 0) p.lastJoin = number(data.get("last_login"));
                if (p.lastQuit == 0) p.lastQuit = number(data.get("last_logout"));
                if (Boolean.TRUE.equals(data.get("isAdmin"))) p.admin = true;
                if (Boolean.TRUE.equals(data.get("banned"))) p.details.put("legacy-banned", "true");
                if (p.texture == null) p.texture = text(data.get("head_texture"), null);
                Map<String, Object> quit = map(data.get("last_quit"));
                if (!quit.isEmpty()) {
                    String world = text(quit.get("world"), null);
                    if (world != null && p.position == null)
                        p.position =
                                new NativePlatform.Position(
                                        world,
                                        decimal(quit.get("x")),
                                        decimal(quit.get("y")),
                                        decimal(quit.get("z")));
                    p.quitReason = text(quit.get("reason_key"), p.quitReason);
                    p.lastQuit = Math.max(p.lastQuit, number(quit.get("time")));
                }
                Object history = data.get("jail_history");
                if (history instanceof List)
                    for (Object raw : (List<?>) history) {
                        Map<String, Object> jailEntry = map(raw);
                        long date = number(jailEntry.get("date"));
                        if (date <= 0) {
                            warnings.add("Malformed jail history retained in backup: " + p.id);
                            continue;
                        }
                        NativeStore.Punishment item = new NativeStore.Punishment();
                        item.type = "jail";
                        item.created = date;
                        item.author = text(jailEntry.get("admin"), "?");
                        item.reason = text(jailEntry.get("reason"), "");
                        item.cell = text(jailEntry.get("jail"), "?");
                        item.provider = text(jailEntry.get("provider"), "?");
                        long seconds = number(jailEntry.get("duration"));
                        if (seconds > 0)
                            try {
                                item.expires =
                                        Math.addExact(date, Math.multiplyExact(seconds, 1000L));
                            } catch (ArithmeticException error) {
                                warnings.add("Invalid jail duration retained in backup: " + p.id);
                                continue;
                            }
                        item.released =
                                Boolean.TRUE.equals(jailEntry.get("released"))
                                        ? Math.max(1, number(jailEntry.get("release_time")))
                                        : 0;
                        p.history.add(item);
                    }
                p.pendingInventory |= Boolean.TRUE.equals(data.get("inventory_dirty"));
                p.pendingEnder |= Boolean.TRUE.equals(data.get("enderchest_dirty"));
                for (String type : new String[] {"inventory", "enderchest"})
                    if (data.get(type) instanceof String)
                        next.legacyBlobs.put(p.id + ":" + type, (String) data.get(type));
            }
            for (Map.Entry<String, Object> entry : map(read(players).get("admin")).entrySet()) {
                if (uuid(entry.getKey()) == null) continue;
                Map<String, Object> data = map(entry.getValue());
                if (!next.menus.containsKey(entry.getKey())) {
                    NativeStore.MenuState menu = new NativeStore.MenuState();
                    menu.page = (int) number(data.get("lastPage"));
                    menu.target = text(data.get("lastTarget"), null);
                    menu.view = text(data.get("lastOpenedMenu"), "list");
                    next.menus.put(entry.getKey(), menu);
                }
            }
        }
        Path staff = directory.resolve("staff");
        if (Files.isDirectory(staff))
            try (DirectoryStream<Path> files = Files.newDirectoryStream(staff, "*.yml")) {
                for (Path file : files) {
                    inputs.add(file);
                    String value = file.getFileName().toString().replaceFirst("\\.yml$", "");
                    UUID id = uuid(value);
                    if (id == null) {
                        warnings.add("Invalid staff filename: " + value);
                        continue;
                    }
                    Map<String, Object> data;
                    try {
                        data = read(file);
                    } catch (IOException error) {
                        warnings.add("Malformed staff file retained: " + file.getFileName());
                        continue;
                    }
                    Object declared = data.get("player-uuid");
                    if (declared != null && !id.toString().equals(declared)) {
                        warnings.add("Mismatched staff UUID: " + value);
                        continue;
                    }
                    NativeStore.PlayerRecord p = NativeStore.record(next, id);
                    if (p.name == null) p.name = id.toString();
                    for (Map.Entry<String, Object> note : map(data.get("notes")).entrySet())
                        importNote(next, p, note.getKey(), map(note.getValue()));
                    Object tags = data.get("tags");
                    if (tags instanceof List)
                        for (Object tag : (List<?>) tags)
                            if (tag instanceof String) p.tags.add((String) tag);
                }
            }
        Path skins = directory.resolve("skins.yml");
        if (Files.exists(skins)) {
            inputs.add(skins);
            for (Map.Entry<String, Object> entry : map(read(skins).get("skins")).entrySet()) {
                UUID id = uuid(entry.getKey());
                if (id == null) continue;
                Map<String, Object> value = map(entry.getValue());
                NativeStore.PlayerRecord p = NativeStore.record(next, id);
                if (p.texture == null) p.texture = text(value.get("texture"), null);
                p.textureUpdated = Math.max(p.textureUpdated, number(value.get("updated")));
            }
        }
        Path blobs = directory.resolve("inventories.yml");
        if (Files.exists(blobs)) {
            inputs.add(blobs);
            for (Map.Entry<String, Object> entry : map(read(blobs).get("blobs")).entrySet())
                for (Map.Entry<String, Object> type : map(entry.getValue()).entrySet()) {
                    Object encoded = map(type.getValue()).get("data");
                    if (encoded instanceof String)
                        next.legacyBlobs.put(
                                entry.getKey() + ":" + type.getKey(), (String) encoded);
                }
        }
        Path database = directory.resolve("playermanager.db");
        if (Files.exists(database)) {
            inputs.add(database);
            for (String suffix : new String[] {"-wal", "-shm"})
                if (Files.exists(directory.resolve("playermanager.db" + suffix)))
                    inputs.add(directory.resolve("playermanager.db" + suffix));
            importSql(database, next);
        }
        for (Map.Entry<String, String> blob : next.legacyBlobs.entrySet()) {
            String[] key = blob.getKey().split(":", 2);
            if (key.length != 2 || uuid(key[0]) == null) continue;
            NativeStore.PlayerRecord p = NativeStore.record(next, UUID.fromString(key[0]));
            if ((key[1].equals("inventory") && p.inventory != null)
                    || (key[1].equals("enderchest") && p.ender != null)) continue;
            String[] decoded;
            try {
                decoded = platform.decodeLegacyInventory(blob.getValue());
            } catch (RuntimeException error) {
                warnings.add("Inventory snapshot conversion failed: " + blob.getKey());
                continue;
            }
            if (decoded == null) {
                warnings.add(
                        "Inventory codec conversion unavailable; raw snapshot retained: "
                                + blob.getKey());
                continue;
            }
            p.codec = platform.codec();
            if (key[1].equals("inventory")) p.inventory = decoded;
            else if (key[1].equals("enderchest")) p.ender = decoded;
        }
        Path backup =
                directory
                        .resolve("migration-backups")
                        .resolve(System.currentTimeMillis() + "-" + UUID.randomUUID());
        if (!inputs.isEmpty()) {
            for (Path file : inputs) {
                Path destination = backup.resolve(directory.relativize(file));
                Files.createDirectories(destination.getParent());
                Files.copy(file, destination, StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
        next.legacyImported = true;
        final NativeStore.State imported = next;
        store.change(
                state -> {
                    state.players = imported.players;
                    state.menus = imported.menus;
                    state.legacyBlobs = imported.legacyBlobs;
                    state.legacyImported = true;
                });
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("backup", inputs.isEmpty() ? null : directory.relativize(backup).toString());
        report.put("players", next.players.size());
        report.put("legacyFiles", inputs.size());
        report.put("warnings", warnings);
        report.put("timestamp", System.currentTimeMillis());
        NativeStore.writeAtomic(
                directory.resolve("migration-report.json"),
                new GsonBuilder()
                        .setPrettyPrinting()
                        .create()
                        .toJson(report)
                        .getBytes(StandardCharsets.UTF_8));
    }

    private void importSql(Path database, NativeStore.State state) throws IOException {
        try {
            Class.forName("org.sqlite.JDBC");
            try (Connection connection =
                    DriverManager.getConnection(
                            "jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=ro")) {
                if (table(connection, "player_notes"))
                    try (Statement query = connection.createStatement();
                            ResultSet rows =
                                    query.executeQuery(
                                            "SELECT"
                                                + " id,player_uuid,author_uuid,author_name,text,created"
                                                + " FROM player_notes")) {
                        while (rows.next()) {
                            UUID id = uuid(rows.getString("player_uuid"));
                            if (id == null) continue;
                            Map<String, Object> note = new LinkedHashMap<>();
                            note.put("author-uuid", rows.getString("author_uuid"));
                            note.put("author-name", rows.getString("author_name"));
                            note.put("text", rows.getString("text"));
                            note.put("created", rows.getLong("created"));
                            importNote(
                                    state,
                                    NativeStore.record(state, id),
                                    rows.getString("id"),
                                    note);
                        }
                    }
                if (table(connection, "player_tags"))
                    try (Statement query = connection.createStatement();
                            ResultSet rows =
                                    query.executeQuery(
                                            "SELECT player_uuid,tag_id FROM player_tags")) {
                        while (rows.next()) {
                            UUID id = uuid(rows.getString(1));
                            if (id != null && rows.getString(2) != null)
                                NativeStore.record(state, id).tags.add(rows.getString(2));
                        }
                    }
                if (table(connection, "skins"))
                    try (Statement query = connection.createStatement();
                            ResultSet rows =
                                    query.executeQuery(
                                            "SELECT uuid,name,texture,updated FROM skins")) {
                        while (rows.next()) {
                            UUID id = uuid(rows.getString(1));
                            if (id == null) continue;
                            NativeStore.PlayerRecord p = NativeStore.record(state, id);
                            if (p.name == null) p.name = rows.getString(2);
                            if (p.texture == null) p.texture = rows.getString(3);
                            p.textureUpdated = Math.max(p.textureUpdated, rows.getLong(4));
                        }
                    }
                if (table(connection, "blobs"))
                    try (Statement query = connection.createStatement();
                            ResultSet rows =
                                    query.executeQuery("SELECT uuid,type,data FROM blobs")) {
                        while (rows.next())
                            if (uuid(rows.getString(1)) != null && rows.getString(3) != null)
                                state.legacyBlobs.put(
                                        rows.getString(1) + ":" + rows.getString(2),
                                        rows.getString(3));
                    }
            }
        } catch (Exception e) {
            throw new IOException("Cannot import existing SQLite database without data loss", e);
        }
    }

    private static boolean table(Connection connection, String name) throws SQLException {
        try (ResultSet rows = connection.getMetaData().getTables(null, null, name, null)) {
            return rows.next();
        }
    }

    private void importNote(
            NativeStore.State state,
            NativeStore.PlayerRecord player,
            String id,
            Map<String, Object> data) {
        if (uuid(id) == null
                || uuid(text(data.get("author-uuid"), null)) == null
                || !(data.get("author-name") instanceof String)
                || !(data.get("text") instanceof String)
                || !(data.get("created") instanceof Number)) {
            warnings.add("Malformed note retained in backup: " + id);
            return;
        }
        if (state.deletedNotes.contains(id) || player.notes.stream().anyMatch(n -> n.id.equals(id)))
            return;
        NativeStore.Note note = new NativeStore.Note();
        note.id = id;
        note.author = (String) data.get("author-uuid");
        note.authorName = (String) data.get("author-name");
        note.text = (String) data.get("text");
        note.created = number(data.get("created"));
        player.notes.add(note);
    }

    public static Map<String, Object> read(Path file) throws IOException {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Object value = new Yaml(new SafeConstructor(options)).load(reader);
            if (value == null) return new LinkedHashMap<>();
            if (!(value instanceof Map)) throw new IOException("Expected mapping: " + file);
            return map(value);
        } catch (RuntimeException e) {
            throw new IOException("Malformed YAML: " + file, e);
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : new LinkedHashMap<>();
    }

    private static UUID uuid(String value) {
        if (value == null) return null;
        try {
            UUID id = UUID.fromString(value);
            return id.toString().equalsIgnoreCase(value) ? id : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String text(Object value, String fallback) {
        return value instanceof String ? (String) value : fallback;
    }

    private static long number(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0;
    }

    private static double decimal(Object value) {
        return value instanceof Number ? ((Number) value).doubleValue() : 0;
    }
}
