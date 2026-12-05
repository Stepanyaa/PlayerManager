package ru.stepanyaa.playerManager.portable;

import com.google.gson.*;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

public final class NativeBackground implements AutoCloseable {
    private final ScheduledExecutorService worker =
            Executors.newSingleThreadScheduledExecutor(
                    r -> {
                        Thread thread = new Thread(r, "PlayerManager-storage-and-profile-worker");
                        thread.setDaemon(true);
                        return thread;
                    });
    private final Set<UUID> fetching = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> retry = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public void work(Runnable action) {
        if (!closed)
            worker.execute(
                    () -> {
                        if (!closed) action.run();
                    });
    }

    public boolean eligibleSkin(UUID id) {
        return !closed
                && !fetching.contains(id)
                && retry.getOrDefault(id, 0L) <= System.currentTimeMillis();
    }

    public void skin(UUID id, Consumer<String> success, Consumer<Throwable> failure) {
        if (closed) return;
        if (retry.getOrDefault(id, 0L) > System.currentTimeMillis() || !fetching.add(id)) {
            failure.accept(new IOException("Skin lookup is pending or rate limited"));
            return;
        }
        work(
                () -> {
                    try {
                        JsonObject profile =
                                read("https://sessionserver.mojang.com/session/minecraft/profile/"
                                                + id.toString().replace("-", ""))
                                        .getAsJsonObject();
                        if (profile.has("properties"))
                            for (JsonElement entry : profile.getAsJsonArray("properties")) {
                                JsonObject property = entry.getAsJsonObject();
                                if ("textures".equals(property.get("name").getAsString())) {
                                    success.accept(property.get("value").getAsString());
                                    return;
                                }
                            }
                        retry.put(id, System.currentTimeMillis() + 1800000L);
                        failure.accept(new IOException("Skin not found"));
                    } catch (Exception error) {
                        retry.put(id, System.currentTimeMillis() + 600000L);
                        failure.accept(error);
                    } finally {
                        fetching.remove(id);
                    }
                });
    }

    public void updates(String current, Consumer<String> success, Consumer<Throwable> failure) {
        work(
                () -> {
                    try {
                        String latest = current;
                        for (JsonElement value :
                                read("https://api.modrinth.com/v2/project/playermanager/version")
                                        .getAsJsonArray()) {
                            JsonObject version = value.getAsJsonObject();
                            if (!"release".equals(version.get("version_type").getAsString()))
                                continue;
                            String name = version.get("version_number").getAsString();
                            if (name.matches("[0-9]+(?:\\.[0-9]+){1,3}") && newer(name, latest))
                                latest = name;
                        }
                        if (newer(latest, current)) success.accept(latest);
                    } catch (Exception error) {
                        failure.accept(error);
                    }
                });
    }

    public static boolean newer(String a, String b) {
        String[] left = a.replaceFirst("[-+].*", "").split("\\.");
        String[] right = b.replaceFirst("[-+].*", "").split("\\.");
        for (int i = 0; i < Math.max(left.length, right.length); i++) {
            long l = i < left.length ? Long.parseLong(left[i]) : 0;
            long r = i < right.length ? Long.parseLong(right[i]) : 0;
            if (l != r) return l > r;
        }
        return false;
    }

    private static JsonElement read(String address) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        connection.setRequestProperty("User-Agent", "PlayerManager/2.1.1-platform-port");
        connection.setInstanceFollowRedirects(false);
        try {
            int code = connection.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            try (InputStream input = connection.getInputStream();
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int size;
                while ((size = input.read(buffer)) != -1) {
                    if (bytes.size() + size > 2000000) throw new IOException("Response too large");
                    bytes.write(buffer, 0, size);
                }
                return JsonParser.parseString(
                        new String(bytes.toByteArray(), StandardCharsets.UTF_8));
            }
        } finally {
            connection.disconnect();
        }
    }

    public void close() {
        closed = true;
        worker.shutdown();
        try {
            if (!worker.awaitTermination(10, TimeUnit.SECONDS)) worker.shutdownNow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            worker.shutdownNow();
        }
    }
}
