package ru.stepanyaa.playerManager.portable;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public final class NativeMessages {
    private final Map<String, Map<String, Object>> locales = new HashMap<>();
    private final Map<String, Object> config;
    private final String fallback;
    private final boolean auto;

    public NativeMessages(Path directory) throws IOException {
        Files.createDirectories(directory);
        Path cfg = directory.resolve("config.yml");
        install("config.yml", cfg);
        config = read(cfg);
        String language = String.valueOf(value(config, "language", "auto"));
        auto =
                "auto".equals(language)
                        || Boolean.parseBoolean(
                                String.valueOf(value(config, "auto-language", true)));
        fallback =
                normalise(
                        "auto".equals(language)
                                ? String.valueOf(value(config, "fallback-language", "en_us"))
                                : language);
        for (String locale :
                new String[] {"en_us", "ru_ru", "de_de", "fr_fr", "pl_pl", "tr_tr", "pt_br"}) {
            Path path = directory.resolve("lang/" + locale + ".yml");
            install("lang/" + locale + ".yml", path);
            Map<String, Object> existing = read(path);
            Map<String, Object> bundled;
            try (InputStream stream =
                    getClass().getClassLoader().getResourceAsStream("lang/" + locale + ".yml")) {
                if (stream == null) throw new IOException("Missing language: " + locale);
                bundled =
                        map(
                                new Yaml(new SafeConstructor(new LoaderOptions()))
                                        .load(
                                                new InputStreamReader(
                                                        stream, StandardCharsets.UTF_8)));
            }
            if (merge(existing, bundled, "")) {
                Path temp = Files.createTempFile(path.getParent(), "pm-language-", ".tmp");
                try {
                    try (Writer writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
                        new Yaml().dump(existing, writer);
                    }
                    try {
                        Files.move(
                                temp,
                                path,
                                StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException error) {
                        Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(temp);
                }
            }
            locales.put(locale, existing);
        }
    }

    private static boolean merge(
            Map<String, Object> into, Map<String, Object> from, String prefix) {
        boolean changed = false;
        for (Map.Entry<String, Object> e : from.entrySet()) {
            String key = prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey();
            Object old = into.get(e.getKey());
            if (old instanceof Map && e.getValue() instanceof Map)
                changed |= merge(map(old), map(e.getValue()), key);
            else if (old == null
                    || (Arrays.asList(
                                            "ban.duration.1m",
                                            "ban.duration.5m",
                                            "ban.duration.10m",
                                            "ban.duration.30m")
                                    .contains(key)
                            && key.equals(old))) {
                into.put(e.getKey(), e.getValue());
                changed = true;
            }
        }
        return changed;
    }

    private void install(String resource, Path file) throws IOException {
        if (Files.exists(file)) return;
        Files.createDirectories(file.getParent());
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(resource)) {
            if (in == null) throw new IOException("Missing resource: " + resource);
            Files.copy(in, file);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map)) throw new IllegalArgumentException("Expected YAML map");
        return (Map<String, Object>) value;
    }

    private static Map<String, Object> read(Path path) throws IOException {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            return map(new Yaml(new SafeConstructor(options)).load(reader));
        } catch (RuntimeException e) {
            throw new IOException("Invalid YAML: " + path, e);
        }
    }

    private static Object value(Map<String, Object> map, String key, Object fallback) {
        Object v = map;
        for (String part : key.split("\\.")) {
            if (!(v instanceof Map)) return fallback;
            v = ((Map<?, ?>) v).get(part);
        }
        return v == null ? fallback : v;
    }

    public Object setting(String key, Object fallback) {
        return value(config, key, fallback);
    }

    public String message(
            NativePlatform.Actor actor, String key, String fallback, String... replacements) {
        String locale = auto && actor != null ? normalise(actor.locale()) : this.fallback;
        Object value = value(locales.getOrDefault(locale, locales.get(this.fallback)), key, null);
        if (value == null) value = value(locales.get("en_us"), key, fallback);
        String text = String.valueOf(value);
        for (int i = 0; i + 1 < replacements.length; i += 2)
            text = text.replace("%" + replacements[i] + "%", replacements[i + 1]);
        return text;
    }

    private static String normalise(String locale) {
        String lang =
                locale == null
                        ? "en"
                        : locale.toLowerCase(Locale.ROOT).replace('-', '_').split("_")[0];
        if (Arrays.asList("ru", "uk", "be", "kk").contains(lang)) return "ru_ru";
        if ("de".equals(lang)) return "de_de";
        if ("fr".equals(lang)) return "fr_fr";
        if ("pl".equals(lang)) return "pl_pl";
        if ("pt".equals(lang)) return "pt_br";
        if ("tr".equals(lang)) return "tr_tr";
        return "en_us";
    }
}
