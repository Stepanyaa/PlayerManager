package ru.stepanyaa.playerManager.staff;

import java.util.*;
import java.util.function.BiFunction;

public final class TagTranslations {
    private static final Map<String, String[]> DEFAULTS = new HashMap<>();
    static {
        DEFAULTS.put("under_observation", new String[]{"Under Observation", "Monitor this player."});
        DEFAULTS.put("report_received", new String[]{"Report Received", "A report awaits investigation."});
        DEFAULTS.put("rule_violation", new String[]{"Rule Violation", "A rule violation was recorded."});
        DEFAULTS.put("trusted_player", new String[]{"Trusted Player", "A trusted community member."});
        DEFAULTS.put("needs_review", new String[]{"Needs Review", "Staff review is required."});
    }
    private TagTranslations() { }
    public static String text(String id, String field, String configured, BiFunction<String, String, String> message) {
        String[] defaults = DEFAULTS.get(id);
        int index = "display-name".equals(field) ? 0 : 1;
        if (defaults == null || !Objects.equals(defaults[index], configured)) return configured;
        return message.apply("staff.tag-definitions." + id + "." + field, configured);
    }
}
