package ru.stepanyaa.playerManager.portable;

import java.util.*;
import java.util.function.Consumer;

public final class NativeProviders {
    private final NativePlatform platform;
    private final NativeMessages messages;

    public NativeProviders(NativePlatform platform, NativeMessages messages) {
        this.platform = platform;
        this.messages = messages;
    }

    private String backend() {
        String forced = String.valueOf(messages.setting("punishments.force-backend", "")).trim();
        if (!forced.isEmpty() && !forced.equalsIgnoreCase("auto")) return forced;
        for (String name :
                new String[] {
                    "LiteBans", "AdvancedBan", "LibertyBans", "BanManager", "CMI", "Essentials"
                })
            if (platform.pluginAvailable(name)
                    || (name.equals("Essentials") && platform.pluginAvailable("EssentialsX")))
                return name;
        return "native";
    }

    public boolean punishment(
            String operation,
            NativeStore.PlayerRecord player,
            String duration,
            String reason,
            Consumer<Boolean> completed) {
        String backend = backend().toLowerCase(Locale.ROOT);
        if (backend.equals("native") || backend.equals("vanilla")) return false;
        String required =
                backend.equals("litebans")
                        ? "LiteBans"
                        : backend.equals("advancedban")
                                ? "AdvancedBan"
                                : backend.equals("libertybans")
                                        ? "LibertyBans"
                                        : backend.equals("banmanager")
                                                ? "BanManager"
                                                : backend.equals("cmi")
                                                        ? "CMI"
                                                        : backend.equals("essentials")
                                                                ? "Essentials"
                                                                : backend;
        if (!platform.pluginAvailable(required)
                && !(backend.equals("essentials") && platform.pluginAvailable("EssentialsX"))) {
            completed.accept(false);
            return true;
        }
        boolean uuid = backend.equals("litebans") || backend.equals("libertybans");
        String target = uuid ? player.id : player.name;
        if (target == null
                || (!uuid && !target.matches("[A-Za-z0-9_]{1,16}"))
                || reason.codePoints().anyMatch(Character::isISOControl)) {
            completed.accept(false);
            return true;
        }
        String prefix =
                backend.equals("litebans")
                        ? "litebans:"
                        : backend.equals("libertybans")
                                ? "libertybans:"
                                : backend.equals("essentials")
                                        ? "essentials:"
                                        : backend.equals("cmi") ? "cmi " : "";
        String action = operation;
        boolean permanentDuration =
                duration == null
                        || duration.equalsIgnoreCase("permanent")
                        || duration.equalsIgnoreCase("perm")
                        || duration.equals("0");
        if (operation.equals("tempban") && (backend.equals("libertybans") || permanentDuration))
            action = "ban";
        if (backend.equals("banmanager"))
            action =
                    operation.equals("unban")
                            ? "bmunban"
                            : operation.equals("tempban")
                                    ? (permanentDuration ? "bmban" : "bmtempban")
                                    : operation.equals("ban")
                                            ? "bmban"
                                            : operation.equals("unmute")
                                                    ? "bmunmute"
                                                    : operation.equals("mute")
                                                            ? "bmmute"
                                                            : operation.equals("warn")
                                                                    ? "bmwarn"
                                                                    : operation.equals("kick")
                                                                            ? "bmkick"
                                                                            : operation;
        if (!Arrays.asList("ban", "tempban", "unban", "mute", "unmute", "warn", "kick")
                .contains(operation)) {
            completed.accept(false);
            return true;
        }
        String command = prefix + action + " " + target;
        if (duration != null
                && !permanentDuration
                && !action.equals("ban")
                && !action.equals("bmban")) command += " " + duration;
        if (!operation.equals("unban") && !operation.equals("unmute")) command += " " + reason;
        platform.dispatch(command.trim(), completed);
        return true;
    }

    public static final class Jail {
        public String name;
        public String plugin;
        public String command;
        public String permanent;
        public String unjail;
        public String format = "short";
        public boolean timed = true;
        public boolean indefinite = true;
        public boolean offline;
        public List<String> jails = new ArrayList<>();
    }

    private Jail configured(String name, Map<String, Object> definition) {
        Jail provider = new Jail();
        provider.name = String.valueOf(definition.getOrDefault("name", name));
        provider.plugin = String.valueOf(definition.getOrDefault("plugin", ""));
        provider.command =
                String.valueOf(
                        definition.getOrDefault(
                                "jail-command", definition.getOrDefault("command", "")));
        provider.permanent =
                String.valueOf(definition.getOrDefault("permanent-command", provider.command));
        provider.unjail = String.valueOf(definition.getOrDefault("unjail-command", ""));
        provider.format = String.valueOf(definition.getOrDefault("time-format", "short"));
        provider.timed = !Boolean.FALSE.equals(definition.get("supports-timed"));
        provider.indefinite = !Boolean.FALSE.equals(definition.get("supports-permanent"));
        provider.offline = Boolean.TRUE.equals(definition.get("supports-offline"));
        Object jails = definition.get("jails");
        if (jails instanceof List)
            for (Object jail : (List<?>) jails)
                if (jail instanceof String) provider.jails.add((String) jail);
        return provider;
    }

    public Jail jailProvider() {
        List<Jail> providers = new ArrayList<>();
        Map<String, Object> custom =
                NativeLegacyMigration.map(
                        messages.setting("jail.custom-jails", Collections.emptyMap()));
        for (Map.Entry<String, Object> entry : custom.entrySet())
            providers.add(configured(entry.getKey(), NativeLegacyMigration.map(entry.getValue())));
        Object simple = messages.setting("jail.providers", Collections.emptyList());
        if (simple instanceof List)
            for (Object item : (List<?>) simple) {
                Map<String, Object> config = NativeLegacyMigration.map(item);
                providers.add(
                        configured(String.valueOf(config.getOrDefault("name", "custom")), config));
            }
        String[][] builtin = {
            {
                "EssentialsX",
                "Essentials",
                "essentials:jail %player% %jail% %time%",
                "essentials:jail %player% %jail%",
                "essentials:unjail %player%"
            },
            {
                "CMI",
                "CMI",
                "cmi jail %player% %jail% %time% -s",
                "cmi jail %player% %jail% -s",
                "cmi unjail %player% -s"
            },
            {
                "DeluxeJails",
                "DeluxeJails",
                "djail %player% %jail% %time% %reason%",
                "djail %player% %jail% permanent %reason%",
                "dunjail %player%"
            },
            {
                "Jails",
                "Jails",
                "jails jail %player% %jail% %time% %reason%",
                "jails jail %player% %jail% -1 %reason%",
                "jails unjail %player%"
            },
            {
                "JailSystem",
                "JailSystem",
                "jailsystem jail %player% %jail% %time%",
                "jailsystem jail %player% %jail% -1",
                "jailsystem unjail %player%"
            },
            {
                "AdvancedBan",
                "AdvancedBan",
                "tempmute %player% %time% [JAIL:%jail%] %reason%",
                "mute %player% [JAIL:%jail%] %reason%",
                "unmute %player%"
            },
            {
                "LiteBans",
                "LiteBans",
                "litebans:mute %player% %time% [JAIL:%jail%] %reason%",
                "litebans:mute %player% [JAIL:%jail%] %reason%",
                "litebans:unmute %player%"
            },
            {
                "Prison",
                "Prison",
                "prison jail %player% %jail% %time% %reason%",
                "prison jail %player% %jail% permanent %reason%",
                "prison unjail %player%"
            }
        };
        for (String[] definition : builtin) {
            Map<String, Object> config = new LinkedHashMap<>();
            config.put("plugin", definition[1]);
            config.put("jail-command", definition[2]);
            config.put("permanent-command", definition[3]);
            config.put("unjail-command", definition[4]);
            config.putAll(
                    NativeLegacyMigration.map(
                            messages.setting(
                                    "jail.overrides." + definition[0], Collections.emptyMap())));
            providers.add(configured(definition[0], config));
        }
        String forced = String.valueOf(messages.setting("jail.force-provider", "")).trim();
        if (!forced.isEmpty()
                && !forced.equalsIgnoreCase("auto")
                && !forced.equalsIgnoreCase("native")) {
            for (Jail provider : providers)
                if (provider.name.equalsIgnoreCase(forced) && available(provider)) return provider;
            Jail unavailable = new Jail();
            unavailable.name = forced;
            return unavailable;
        }
        if (forced.equalsIgnoreCase("native")) return null;
        Object priority = messages.setting("jail.provider-priority", Collections.emptyList());
        if (priority instanceof List)
            for (Object preferred : (List<?>) priority)
                for (Jail provider : providers)
                    if (provider.name.equalsIgnoreCase(String.valueOf(preferred))
                            && available(provider)) return provider;
        for (Jail provider : providers) if (available(provider)) return provider;
        return null;
    }

    private boolean available(Jail provider) {
        return provider.command != null
                && !provider.command.trim().isEmpty()
                && (provider.plugin.isEmpty()
                        || platform.pluginAvailable(provider.plugin)
                        || (provider.plugin.equals("Essentials")
                                && platform.pluginAvailable("EssentialsX")));
    }

    public boolean jail(
            String operation,
            NativeStore.PlayerRecord player,
            String cell,
            long seconds,
            String reason,
            String admin,
            Consumer<Boolean> completed) {
        Jail provider = jailProvider();
        if (provider == null) return false;
        boolean online = platform.online().contains(UUID.fromString(player.id));
        if (!available(provider)
                || (!online && !provider.offline)
                || (operation.equals("jail")
                        && ((seconds == 0 && !provider.indefinite)
                                || (seconds > 0 && !provider.timed)))) {
            completed.accept(false);
            return true;
        }
        String template =
                operation.equals("unjail")
                        ? provider.unjail
                        : seconds == 0 ? provider.permanent : provider.command;
        if (template == null
                || template.trim().isEmpty()
                || player.name == null
                || !player.name.matches("[A-Za-z0-9_]{1,16}")
                || !cell.matches("[A-Za-z0-9_-]{0,64}")
                || reason.codePoints().anyMatch(Character::isISOControl)) {
            completed.accept(false);
            return true;
        }
        String time =
                seconds == 0
                        ? "permanent"
                        : provider.format.equals("seconds")
                                ? String.valueOf(seconds)
                                : provider.format.equals("minutes")
                                        ? String.valueOf(Math.max(1, (seconds + 59) / 60))
                                        : provider.format.equals("ticks")
                                                ? String.valueOf(Math.multiplyExact(seconds, 20))
                                                : seconds + "s";
        String command =
                template.replace("%player%", player.name)
                        .replace("%uuid%", player.id)
                        .replace("%jail%", cell)
                        .replace("%time%", time)
                        .replace("%seconds%", String.valueOf(seconds))
                        .replace("%minutes%", String.valueOf(seconds / 60))
                        .replace("%reason%", reason)
                        .replace("%admin%", admin)
                        .trim();
        if (command.startsWith("/")) command = command.substring(1);
        if (command.codePoints().anyMatch(Character::isISOControl)) {
            completed.accept(false);
            return true;
        }
        platform.dispatch(command, completed);
        return true;
    }
}
