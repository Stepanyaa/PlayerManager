package ru.stepanyaa.playerManager.portable;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

public final class NativeStore {
    public static final class Note {
        public String id;
        public String author;
        public String authorName;
        public long created;
        public String text;
    }

    public static final class Punishment {
        public String type;
        public String reason;
        public String author;
        public long created;
        public long expires;
        public String cell;
        public String provider;
        public long released;
    }

    public static final class InventoryArchive {
        public String[] inventory;
        public String[] ender;
        public boolean pendingInventory;
        public boolean pendingEnder;
        public List<String> returnedItems = new ArrayList<>();
    }

    public static final class PlayerRecord {
        public String id;
        public String name;
        public String address;
        public long firstJoin;
        public long lastJoin;
        public long lastQuit;
        public NativePlatform.Position position;
        public Map<String, String> details = new LinkedHashMap<>();
        public List<String> effects = new ArrayList<>();
        public String texture;
        public long textureUpdated;
        public String codec;
        public Map<String, InventoryArchive> platformInventories = new LinkedHashMap<>();
        public boolean admin;
        public String quitReason = "disconnected";
        public long combatUntil;
        public List<String> returnedItems = new ArrayList<>();
        public String[] inventory;
        public String[] ender;
        public boolean pendingInventory;
        public boolean pendingEnder;
        public boolean frozen;
        public String jail;
        public long jailUntil;
        public NativePlatform.Position returnPosition;
        public boolean pendingReturn;
        public List<Note> notes = new ArrayList<>();
        public Set<String> tags = new LinkedHashSet<>();
        public List<Punishment> history = new ArrayList<>();
        public Punishment ban;
        public Punishment mute;
    }

    public static final class MenuState {
        public String query = "";
        public String filter = "all";
        public String category = "under_minute";
        public int page;
        public boolean ip;
        public String target;
        public String view = "list";
    }

    public static final class State {
        public int schema = 1;
        public long revision;
        public Map<String, PlayerRecord> players = new LinkedHashMap<>();
        public Map<String, NativePlatform.Position> jails = new LinkedHashMap<>();
        public Map<String, Punishment> bannedAddresses = new LinkedHashMap<>();
        public Map<String, MenuState> menus = new LinkedHashMap<>();
        public Map<String, String> legacyBlobs = new LinkedHashMap<>();
        public Set<String> deletedNotes = new LinkedHashSet<>();
        public boolean legacyImported;
    }

    private final Path file;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private State state;
    private Connection connection;
    private String backend = "json";
    private boolean writesBlocked;
    private NativePlatform platform;

    public NativeStore(Path file) throws IOException {
        this.file = file;
        Files.createDirectories(file.toAbsolutePath().getParent());
        if (Files.exists(file)) {
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                state = gson.fromJson(reader, State.class);
                validate(state);
            } catch (RuntimeException e) {
                throw new IOException("Cannot read native state: " + file, e);
            }
        } else state = new State();
    }

    public synchronized void activate(String requested, NativePlatform platform)
            throws IOException {
        this.platform = platform;
        if (!Arrays.asList("sqlite", "yaml", "json").contains(requested.toLowerCase(Locale.ROOT)))
            throw new IOException("Unsupported storage.type: " + requested);
        if ("sqlite".equalsIgnoreCase(requested)) {
            try {
                Class.forName("org.sqlite.JDBC");
                connection =
                        DriverManager.getConnection(
                                "jdbc:sqlite:"
                                        + file.resolveSibling("playermanager.db").toAbsolutePath());
                try (Statement sql = connection.createStatement()) {
                    sql.execute("PRAGMA busy_timeout=10000");
                    sql.execute(
                            "CREATE TABLE IF NOT EXISTS pm_native_state (id INTEGER PRIMARY KEY"
                                + " CHECK(id=1), payload TEXT NOT NULL)");
                    sql.execute(
                            "CREATE TABLE IF NOT EXISTS player_notes (id TEXT PRIMARY KEY,"
                                + " player_uuid TEXT NOT NULL, author_uuid TEXT NOT NULL,"
                                + " author_name TEXT NOT NULL, text TEXT NOT NULL, created INTEGER"
                                + " NOT NULL)");
                    sql.execute(
                            "CREATE TABLE IF NOT EXISTS player_tags (player_uuid TEXT NOT NULL,"
                                + " tag_id TEXT NOT NULL, PRIMARY KEY(player_uuid,tag_id))");
                    sql.execute(
                            "CREATE TABLE IF NOT EXISTS blobs (uuid TEXT,type TEXT,data"
                                + " TEXT,updated INTEGER,PRIMARY KEY(uuid,type))");
                    sql.execute(
                            "CREATE TABLE IF NOT EXISTS skins (uuid TEXT PRIMARY KEY,name"
                                + " TEXT,texture TEXT,updated INTEGER)");
                    try (ResultSet rows =
                            sql.executeQuery("SELECT payload FROM pm_native_state WHERE id=1")) {
                        if (rows.next()) {
                            State saved = gson.fromJson(rows.getString(1), State.class);
                            validate(saved);
                            if (saved.revision > state.revision) state = saved;
                        }
                    }
                }
                backend = "sqlite";
            } catch (Exception error) {
                if (connection != null) {
                    try {
                        connection.close();
                    } catch (SQLException close) {
                        error.addSuppressed(close);
                    }
                    connection = null;
                }
                throw new IOException("Cannot activate SQLite storage", error);
            }
        } else if ("yaml".equalsIgnoreCase(requested)) {
            Path yaml = file.resolveSibling("native-state.yml");
            if (Files.exists(yaml)) {
                try (Reader reader = Files.newBufferedReader(yaml, StandardCharsets.UTF_8)) {
                    Object value = new Yaml(new SafeConstructor(new LoaderOptions())).load(reader);
                    if (!(value instanceof Map)
                            || !(((Map<?, ?>) value).get("payload") instanceof String))
                        throw new IOException("Invalid YAML state");
                    State saved =
                            gson.fromJson((String) ((Map<?, ?>) value).get("payload"), State.class);
                    validate(saved);
                    if (saved.revision > state.revision) state = saved;
                } catch (RuntimeException e) {
                    throw new IOException("Cannot read YAML state", e);
                }
            }
            backend = "yaml";
        }
        change(s -> {});
    }

    public synchronized String backend() {
        return backend;
    }

    public synchronized State snapshot() {
        return gson.fromJson(gson.toJson(state), State.class);
    }

    public synchronized MenuState menu(UUID id) {
        MenuState m = state.menus.get(id.toString());
        return m == null ? new MenuState() : gson.fromJson(gson.toJson(m), MenuState.class);
    }

    public synchronized void close() throws IOException {
        IOException failure = null;
        try {
            if (platform != null)
                NativeLegacyExport.write(file.toAbsolutePath().getParent(), snapshot(), platform);
        } catch (IOException e) {
            failure = e;
        }
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException e) {
                throw new IOException(e);
            } finally {
                connection = null;
            }
        }
        if (failure != null) throw failure;
    }

    public synchronized PlayerRecord player(UUID id) {
        PlayerRecord p = state.players.get(id.toString());
        return p == null ? null : gson.fromJson(gson.toJson(p), PlayerRecord.class);
    }

    public synchronized List<PlayerRecord> players() {
        List<PlayerRecord> list = new ArrayList<>();
        for (PlayerRecord p : state.players.values())
            list.add(gson.fromJson(gson.toJson(p), PlayerRecord.class));
        return list;
    }

    public synchronized UUID resolve(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (state.players.containsKey(id.toString())) return id;
        } catch (IllegalArgumentException ignored) {
        }
        for (PlayerRecord p : state.players.values())
            if (p.name != null && p.name.equalsIgnoreCase(value)) return UUID.fromString(p.id);
        return null;
    }

    private static void validate(State value) throws IOException {
        if (value == null
                || value.schema != 1
                || value.revision < 0
                || value.players == null
                || value.jails == null
                || value.bannedAddresses == null
                || value.menus == null
                || value.legacyBlobs == null
                || value.deletedNotes == null) throw new IOException("Invalid native state");
        for (Map.Entry<String, PlayerRecord> entry : value.players.entrySet()) {
            PlayerRecord record = entry.getValue();
            if (record == null
                    || !entry.getKey().equals(record.id)
                    || record.notes == null
                    || record.tags == null
                    || record.history == null
                    || record.details == null
                    || record.effects == null
                    || record.returnedItems == null
                    || record.platformInventories == null)
                throw new IOException("Invalid player record: " + entry.getKey());
            try {
                if (!UUID.fromString(record.id).toString().equals(record.id))
                    throw new IllegalArgumentException();
            } catch (IllegalArgumentException error) {
                throw new IOException("Invalid player UUID: " + record.id, error);
            }
            for (Note note : record.notes)
                if (note == null || note.id == null || note.text == null)
                    throw new IOException("Invalid note in " + record.id);
            for (Punishment punishment : record.history)
                if (punishment == null || punishment.type == null)
                    throw new IOException("Invalid history in " + record.id);
            for (InventoryArchive archive : record.platformInventories.values())
                if (archive == null || archive.returnedItems == null)
                    throw new IOException("Invalid inventory archive in " + record.id);
            validatePosition(record.position);
            validatePosition(record.returnPosition);
        }
        for (NativePlatform.Position position : value.jails.values()) {
            if (position == null) throw new IOException("Invalid jail");
            validatePosition(position);
        }
        for (MenuState menu : value.menus.values())
            if (menu == null
                    || menu.query == null
                    || menu.filter == null
                    || menu.category == null
                    || menu.view == null) throw new IOException("Invalid menu state");
    }

    private static void validatePosition(NativePlatform.Position position) throws IOException {
        if (position != null
                && (position.world == null
                        || Double.isNaN(position.x)
                        || Double.isInfinite(position.x)
                        || Double.isNaN(position.y)
                        || Double.isInfinite(position.y)
                        || Double.isNaN(position.z)
                        || Double.isInfinite(position.z)))
            throw new IOException("Invalid position");
    }

    public synchronized void change(java.util.function.Consumer<State> mutation)
            throws IOException {
        if (writesBlocked)
            throw new IOException(
                    "Storage unavailable after transaction failure; restart required");
        State next = gson.fromJson(gson.toJson(state), State.class);
        mutation.accept(next);
        next.revision = Math.addExact(state.revision, 1);
        validate(next);
        String payload = gson.toJson(next);
        if (connection != null) {
            boolean committed = false;
            try {
                connection.setAutoCommit(false);
                try (PreparedStatement sql =
                        connection.prepareStatement(
                                "INSERT OR REPLACE INTO pm_native_state(id,payload) VALUES(1,?)")) {
                    sql.setString(1, payload);
                    sql.executeUpdate();
                }
                exportSql(next);
                connection.commit();
                committed = true;
                state = next;
            } catch (Exception error) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    writesBlocked = true;
                    error.addSuppressed(rollback);
                }
                throw new IOException("Cannot commit native SQLite state", error);
            } finally {
                try {
                    connection.setAutoCommit(true);
                } catch (SQLException error) {
                    writesBlocked = true;
                    if (committed) reportMirrorFailure(error);
                }
            }
            mirror(payload);
        } else if ("yaml".equals(backend)) {
            Map<String, Object> yaml = new LinkedHashMap<>();
            yaml.put("schema", 1);
            yaml.put("payload", payload);
            writeAtomic(
                    file.resolveSibling("native-state.yml"),
                    new Yaml().dump(yaml).getBytes(StandardCharsets.UTF_8));
            state = next;
            mirror(payload);
        } else {
            writeAtomic(file, payload.getBytes(StandardCharsets.UTF_8));
            state = next;
        }
    }

    private void mirror(String payload) {
        try {
            writeAtomic(file, payload.getBytes(StandardCharsets.UTF_8));
        } catch (IOException error) {
            reportMirrorFailure(error);
        }
    }

    private void reportMirrorFailure(Throwable error) {
        if (platform != null)
            platform.error(
                    new IOException(
                            "State committed to "
                                    + backend
                                    + " but mirror/connection maintenance failed",
                            error));
        else
            java.util.logging.Logger.getLogger(NativeStore.class.getName())
                    .log(java.util.logging.Level.SEVERE, "Committed state mirror failed", error);
    }

    private void exportSql(State next) throws Exception {
        try (PreparedStatement delete =
                connection.prepareStatement("DELETE FROM player_notes WHERE id=?")) {
            for (String id : next.deletedNotes) {
                delete.setString(1, id);
                delete.addBatch();
            }
            delete.executeBatch();
        }
        try (PreparedStatement note =
                        connection.prepareStatement(
                                "INSERT OR REPLACE INTO"
                                    + " player_notes(id,player_uuid,author_uuid,author_name,text,created)"
                                    + " VALUES(?,?,?,?,?,?)");
                PreparedStatement deleteTags =
                        connection.prepareStatement("DELETE FROM player_tags WHERE player_uuid=?");
                PreparedStatement tag =
                        connection.prepareStatement(
                                "INSERT OR IGNORE INTO player_tags(player_uuid,tag_id)"
                                    + " VALUES(?,?)");
                PreparedStatement skin =
                        connection.prepareStatement(
                                "INSERT OR REPLACE INTO skins(uuid,name,texture,updated)"
                                    + " VALUES(?,?,?,?)");
                PreparedStatement blob =
                        connection.prepareStatement(
                                "INSERT OR REPLACE INTO blobs(uuid,type,data,updated)"
                                    + " VALUES(?,?,?,?)")) {
            for (PlayerRecord p : next.players.values()) {
                for (Note n : p.notes) {
                    note.setString(1, n.id);
                    note.setString(2, p.id);
                    note.setString(3, n.author);
                    note.setString(4, n.authorName);
                    note.setString(5, n.text);
                    note.setLong(6, n.created);
                    note.addBatch();
                }
                deleteTags.setString(1, p.id);
                deleteTags.addBatch();
                for (String id : p.tags) {
                    tag.setString(1, p.id);
                    tag.setString(2, id);
                    tag.addBatch();
                }
                if (p.texture != null) {
                    skin.setString(1, p.id);
                    skin.setString(2, p.name);
                    skin.setString(3, p.texture);
                    skin.setLong(4, p.textureUpdated);
                    skin.addBatch();
                }
                if (platform != null && platform.codec().equals(p.codec))
                    for (String type : new String[] {"inventory", "enderchest"}) {
                        String[] items = type.equals("inventory") ? p.inventory : p.ender;
                        if (items == null) continue;
                        String encoded = platform.encodeLegacyInventory(items);
                        if (encoded == null) continue;
                        blob.setString(1, p.id);
                        blob.setString(2, type);
                        blob.setString(3, encoded);
                        blob.setLong(4, System.currentTimeMillis());
                        blob.addBatch();
                    }
            }
            note.executeBatch();
            deleteTags.executeBatch();
            tag.executeBatch();
            skin.executeBatch();
            blob.executeBatch();
        }
    }

    public static void writeAtomic(Path destination, byte[] bytes) throws IOException {
        Files.createDirectories(destination.toAbsolutePath().getParent());
        Path temp =
                Files.createTempFile(
                        destination.toAbsolutePath().getParent(), "pm-commit-", ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(temp.toFile())) {
                out.write(bytes);
                out.getFD().sync();
            }
            try {
                Files.move(
                        temp,
                        destination,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public synchronized Set<String> jails() {
        return new LinkedHashSet<>(state.jails.keySet());
    }

    public synchronized NativePlatform.Position jail(String name) {
        NativePlatform.Position p = state.jails.get(name);
        return p == null ? null : gson.fromJson(gson.toJson(p), NativePlatform.Position.class);
    }

    public synchronized boolean banned(UUID id, String ip) {
        PlayerRecord p = id == null ? null : state.players.get(id.toString());
        return (p != null && active(p.ban)) || active(state.bannedAddresses.get(ip));
    }

    public static boolean active(Punishment p) {
        return p != null && (p.expires == 0 || p.expires > System.currentTimeMillis());
    }

    public static PlayerRecord record(State s, UUID id) {
        PlayerRecord p = s.players.get(id.toString());
        if (p == null) {
            p = new PlayerRecord();
            p.id = id.toString();
            s.players.put(p.id, p);
        }
        return p;
    }
}
