package ru.stepanyaa.playerManager.staff;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import java.io.File;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Level;

public final class StaffStore {
    public static final class Note {
        public final UUID id, target, author;
        public final String authorName, text;
        public final long created;
        public Note(UUID id, UUID target, UUID author, String authorName, String text, long created) {
            this.id = Objects.requireNonNull(id);
            this.target = Objects.requireNonNull(target);
            this.author = Objects.requireNonNull(author);
            this.authorName = Objects.requireNonNull(authorName);
            this.text = Objects.requireNonNull(text);
            this.created = created;
        }
    }
    public static final class Page {
        public final List<Note> notes;
        public final int page;
        public final long total;
        public Page(List<Note> notes, int page, long total) {
            this.notes = Collections.unmodifiableList(notes);
            this.page = page;
            this.total = total;
        }
    }
    private final Plugin plugin;
    private final Connection connection;
    private final Object lock;
    private final File folder;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(256), r -> {
                Thread t = new Thread(r, "PlayerManager-staff-storage");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.AbortPolicy());
    private volatile boolean closed;
    private volatile Throwable unavailable;

    public StaffStore(Plugin plugin, Connection connection, Object lock) {
        this.plugin = plugin;
        this.connection = connection;
        this.lock = lock;
        this.folder = new File(plugin.getDataFolder(), "staff");
        try {
            synchronized (lock) {
                if (connection != null) {
                    try (Statement s = connection.createStatement()) {
                        s.execute("CREATE TABLE IF NOT EXISTS player_notes (id TEXT PRIMARY KEY, player_uuid TEXT NOT NULL, author_uuid TEXT NOT NULL, author_name TEXT NOT NULL, text TEXT NOT NULL, created INTEGER NOT NULL)");
                        s.execute("CREATE INDEX IF NOT EXISTS player_notes_player_created ON player_notes(player_uuid, created DESC, id DESC)");
                        s.execute("CREATE TABLE IF NOT EXISTS player_tags (player_uuid TEXT NOT NULL, tag_id TEXT NOT NULL, PRIMARY KEY(player_uuid, tag_id))");
                    }
                } else {
                    Files.createDirectories(folder.toPath());
                }
            }
        } catch (Exception e) {
            unavailable = e;
            plugin.getLogger().log(Level.SEVERE, "Staff storage initialization failed; operations disabled", e);
        }
    }

    private <T> CompletableFuture<T> submit(Callable<T> operation) {
        CompletableFuture<T> future = new CompletableFuture<>();
        if (closed || unavailable != null) {
            future.completeExceptionally(new IllegalStateException("Staff storage unavailable", unavailable));
            return future;
        }
        try {
            worker.execute(() -> {
                try {
                    synchronized (lock) {
                        future.complete(operation.call());
                    }
                } catch (Exception e) {
                    plugin.getLogger().log(Level.WARNING, "Staff storage operation failed", e);
                    future.completeExceptionally(e);
                }
            });
        } catch (RejectedExecutionException e) {
            future.completeExceptionally(e);
        }
        return future;
    }

    public CompletableFuture<Page> page(UUID target, int requested, int size) {
        if (size < 1 || size > 100) throw new IllegalArgumentException("page size");
        return submit(() -> {
            if (connection == null) {
                List<Note> all = readNotes(target, load(target));
                all.sort(Comparator.comparingLong((Note n) -> n.created).reversed()
                        .thenComparing(n -> n.id.toString(), Comparator.reverseOrder()));
                int p = clamp(requested, all.size(), size);
                return new Page(new ArrayList<>(all.subList(p * size, Math.min(all.size(), (p + 1) * size))), p, all.size());
            }
            long total;
            try (PreparedStatement s = connection.prepareStatement("SELECT COUNT(*) FROM player_notes WHERE player_uuid=?")) {
                s.setString(1, target.toString());
                try (ResultSet r = s.executeQuery()) { r.next(); total = r.getLong(1); }
            }
            int p = clamp(requested, total, size);
            List<Note> notes = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement("SELECT * FROM player_notes WHERE player_uuid=? ORDER BY created DESC, id DESC LIMIT ? OFFSET ?")) {
                s.setString(1, target.toString()); s.setInt(2, size); s.setLong(3, (long)p * size);
                try (ResultSet r = s.executeQuery()) {
                    while (r.next()) {
                        Note n = fromRow(r);
                        if (n != null) notes.add(n);
                    }
                }
            }
            return new Page(notes, p, total);
        });
    }
    private int clamp(int p, long total, int size) {
        return (int)Math.max(0, Math.min(p, Math.min(Integer.MAX_VALUE / size - 1, Math.max(0, (total - 1) / size))));
    }
    public CompletableFuture<Note> get(UUID target, UUID id) {
        return submit(() -> {
            if (connection == null) {
                for (Note n : readNotes(target, load(target))) if (n.id.equals(id)) return n;
                return null;
            }
            try (PreparedStatement s = connection.prepareStatement("SELECT * FROM player_notes WHERE player_uuid=? AND id=?")) {
                s.setString(1, target.toString()); s.setString(2, id.toString());
                try (ResultSet r = s.executeQuery()) { return r.next() ? fromRow(r) : null; }
            }
        });
    }
    public CompletableFuture<Boolean> add(Note n) {
        return submit(() -> {
            if (connection == null) {
                YamlConfiguration y = load(n.target);
                String key = "notes." + n.id;
                if (y.contains(key)) return false;
                y.set(key + ".author-uuid", n.author.toString());
                y.set(key + ".author-name", n.authorName);
                y.set(key + ".text", n.text);
                y.set(key + ".created", n.created);
                save(n.target, y);
                return true;
            }
            try (PreparedStatement s = connection.prepareStatement("INSERT OR IGNORE INTO player_notes(id,player_uuid,author_uuid,author_name,text,created) VALUES(?,?,?,?,?,?)")) {
                s.setString(1, n.id.toString()); s.setString(2, n.target.toString());
                s.setString(3, n.author.toString()); s.setString(4, n.authorName);
                s.setString(5, n.text); s.setLong(6, n.created);
                return s.executeUpdate() == 1;
            }
        });
    }
    public CompletableFuture<Boolean> delete(UUID target, UUID id) {
        return submit(() -> {
            if (connection == null) {
                YamlConfiguration y = load(target);
                if (!y.contains("notes." + id)) return false;
                y.set("notes." + id, null); save(target, y); return true;
            }
            try (PreparedStatement s = connection.prepareStatement("DELETE FROM player_notes WHERE player_uuid=? AND id=?")) {
                s.setString(1, target.toString()); s.setString(2, id.toString());
                return s.executeUpdate() == 1;
            }
        });
    }
    public CompletableFuture<Set<String>> tags(UUID target) {
        return submit(() -> readTags(target));
    }
    private Set<String> readTags(UUID target) throws Exception {
        Set<String> result = new TreeSet<>();
        if (connection == null) result.addAll(load(target).getStringList("tags"));
        else try (PreparedStatement s = connection.prepareStatement("SELECT tag_id FROM player_tags WHERE player_uuid=?")) {
            s.setString(1, target.toString());
            try (ResultSet r = s.executeQuery()) { while (r.next()) result.add(r.getString(1)); }
        }
        return result;
    }
    public CompletableFuture<Boolean> tag(UUID target, String id, boolean assign) {
        if (id == null || !id.matches("[a-z0-9_-]{1,64}")) throw new IllegalArgumentException("tag id");
        return submit(() -> {
            if (connection == null) {
                YamlConfiguration y = load(target);
                Set<String> tags = new TreeSet<>(y.getStringList("tags"));
                boolean changed = assign ? tags.add(id) : tags.remove(id);
                if (changed) { y.set("tags", new ArrayList<>(tags)); save(target, y); }
                return changed;
            }
            try (PreparedStatement s = connection.prepareStatement(assign
                    ? "INSERT OR IGNORE INTO player_tags(player_uuid,tag_id) VALUES(?,?)"
                    : "DELETE FROM player_tags WHERE player_uuid=? AND tag_id=?")) {
                s.setString(1, target.toString()); s.setString(2, id);
                return s.executeUpdate() == 1;
            }
        });
    }
    private YamlConfiguration load(UUID target) throws Exception {
        File f = new File(folder, target + ".yml");
        YamlConfiguration y = new YamlConfiguration();
        if (f.exists()) y.load(f);
        String stored = y.getString("player-uuid");
        if (stored != null && !target.toString().equals(stored)) throw new IllegalStateException("Mismatched staff UUID");
        if (y.contains("notes") && !y.isConfigurationSection("notes")) throw new IllegalStateException("Malformed notes section");
        if (y.contains("tags") && (!y.isList("tags") || y.getList("tags").stream().anyMatch(v -> !(v instanceof String))))
            throw new IllegalStateException("Malformed tags list");
        return y;
    }
    private void save(UUID target, YamlConfiguration y) throws Exception {
        y.set("schema-version", 1); y.set("player-uuid", target.toString());
        Path destination = new File(folder, target + ".yml").toPath();
        Path temporary = Files.createTempFile(folder.toPath(), target + "-", ".tmp");
        try {
            Files.write(temporary, y.saveToString().getBytes(StandardCharsets.UTF_8));
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
            try { Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
    }
    private List<Note> readNotes(UUID target, YamlConfiguration y) {
        List<Note> result = new ArrayList<>();
        ConfigurationSection section = y.getConfigurationSection("notes");
        if (section != null) for (String id : section.getKeys(false)) {
            try {
                ConfigurationSection n = section.getConfigurationSection(id);
                if (n == null || !n.isString("author-uuid") || !n.isString("author-name") || !n.isString("text") || !n.isLong("created") && !n.isInt("created"))
                    throw new IllegalArgumentException("Malformed note");
                result.add(new Note(UUID.fromString(id), target, UUID.fromString(n.getString("author-uuid")),
                        n.getString("author-name"), n.getString("text"), n.getLong("created")));
            } catch (Exception e) { plugin.getLogger().warning("Skipping malformed staff note " + id + " for " + target); }
        }
        return result;
    }
    private Note fromRow(ResultSet r) throws SQLException {
        try { return new Note(UUID.fromString(r.getString("id")), UUID.fromString(r.getString("player_uuid")),
                UUID.fromString(r.getString("author_uuid")), r.getString("author_name"), r.getString("text"), r.getLong("created")); }
        catch (IllegalArgumentException | NullPointerException e) { plugin.getLogger().warning("Skipping malformed database staff note"); return null; }
    }
    public void shutdown() {
        closed = true;
        worker.shutdown();
        try {
            if (!worker.awaitTermination(30, TimeUnit.SECONDS)) {
                plugin.getLogger().severe("Staff storage shutdown timed out");
                for (Runnable ignored : worker.shutdownNow()) { }
            }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); worker.shutdownNow(); }
    }
}
