package ru.stepanyaa.playerManager.menu;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

public final class MenuHistory implements AutoCloseable {
    public static final class State {
        public final String view, target;
        public final int page;
        public State(String view, int page, String target) {
            this.view = Objects.requireNonNull(view);
            this.page = Math.max(0, page);
            this.target = target;
        }
        @Override public boolean equals(Object other) {
            if (!(other instanceof State)) return false;
            State s = (State) other;
            return page == s.page && view.equals(s.view) && Objects.equals(target, s.target);
        }
        @Override public int hashCode() { return Objects.hash(view, page, target); }
    }
    private final Path directory;
    private final Consumer<Throwable> errors;
    private final Map<UUID, State> states = new HashMap<>();
    private final Map<UUID, State> dirty = new HashMap<>();
    private final ScheduledExecutorService writer;
    private boolean closed;
    public MenuHistory(Path directory, Consumer<Throwable> errors) throws IOException {
        this.directory = directory;
        this.errors = errors;
        Files.createDirectories(directory);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*.properties")) {
            for (Path file : files) {
                try {
                    String filename = file.getFileName().toString();
                    UUID id = UUID.fromString(filename.substring(0, filename.length() - 11));
                    Properties p = new Properties();
                    try (InputStream in = Files.newInputStream(file)) { p.load(in); }
                    states.put(id, new State(p.getProperty("view", "search"),
                            Integer.parseInt(p.getProperty("page", "0")), p.getProperty("target")));
                } catch (IOException | IllegalArgumentException error) { errors.accept(error); }
            }
        }
        writer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "PlayerManager-menu-history");
            thread.setDaemon(true);
            return thread;
        });
        writer.scheduleWithFixedDelay(this::flush, 3, 3, TimeUnit.SECONDS);
    }
    public synchronized State get(UUID viewer) { return states.get(viewer); }
    public synchronized void remember(UUID viewer, State state) {
        if (closed || state.equals(states.get(viewer))) return;
        states.put(viewer, state);
        dirty.put(viewer, state);
    }
    private void flush() {
        Map<UUID, State> batch;
        synchronized (this) { batch = new HashMap<>(dirty); dirty.clear(); }
        for (Map.Entry<UUID, State> entry : batch.entrySet()) {
            try { write(entry.getKey(), entry.getValue()); }
            catch (IOException | RuntimeException error) {
                synchronized (this) { dirty.putIfAbsent(entry.getKey(), entry.getValue()); }
                errors.accept(error);
            }
        }
    }
    private void write(UUID viewer, State state) throws IOException {
        Properties p = new Properties();
        p.setProperty("view", state.view);
        p.setProperty("page", Integer.toString(state.page));
        if (state.target != null) p.setProperty("target", state.target);
        Path temp = Files.createTempFile(directory, viewer.toString(), ".tmp");
        try {
            try (OutputStream out = Files.newOutputStream(temp)) { p.store(out, "PlayerManager last menu"); }
            Path target = directory.resolve(viewer + ".properties");
            try { Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException ignored) { Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }
    @Override public void close() {
        synchronized (this) { if (closed) return; closed = true; }
        
        writer.execute(this::flush);
        writer.shutdown();
        try {
            if (!writer.awaitTermination(30, TimeUnit.SECONDS)) errors.accept(new IOException("Menu history flush timed out"));
        } catch (InterruptedException error) { Thread.currentThread().interrupt(); errors.accept(error); }
        synchronized (this) { if (!dirty.isEmpty()) errors.accept(new IOException("Unsaved menu history: " + dirty.size())); }
    }
}
