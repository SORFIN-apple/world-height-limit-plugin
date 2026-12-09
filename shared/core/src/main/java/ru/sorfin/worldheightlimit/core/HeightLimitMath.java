package ru.sorfin.worldheightlimit.core;

import java.util.Locale;
import java.util.Map;

public final class HeightLimitMath {

    public enum AccessDecision {
        ALLOWED,
        DENIED_VANILLA_LIMIT,
        DENIED_TARGET_MAX_Y
    }

    private static final Map<String, String> COLOR_TAGS = Map.ofEntries(
        Map.entry("<black>", "\u00a70"),
        Map.entry("<dark_blue>", "\u00a71"),
        Map.entry("<dark_green>", "\u00a72"),
        Map.entry("<dark_aqua>", "\u00a73"),
        Map.entry("<dark_red>", "\u00a74"),
        Map.entry("<dark_purple>", "\u00a75"),
        Map.entry("<gold>", "\u00a76"),
        Map.entry("<gray>", "\u00a77"),
        Map.entry("<dark_gray>", "\u00a78"),
        Map.entry("<blue>", "\u00a79"),
        Map.entry("<green>", "\u00a7a"),
        Map.entry("<aqua>", "\u00a7b"),
        Map.entry("<red>", "\u00a7c"),
        Map.entry("<light_purple>", "\u00a7d"),
        Map.entry("<yellow>", "\u00a7e"),
        Map.entry("<white>", "\u00a7f"),
        Map.entry("<bold>", "\u00a7l"),
        Map.entry("<italic>", "\u00a7o"),
        Map.entry("<underlined>", "\u00a7n"),
        Map.entry("<underline>", "\u00a7n"),
        Map.entry("<strikethrough>", "\u00a7m"),
        Map.entry("<obfuscated>", "\u00a7k"),
        Map.entry("<reset>", "\u00a7r"),
        Map.entry("</black>", "\u00a7r"),
        Map.entry("</dark_blue>", "\u00a7r"),
        Map.entry("</dark_green>", "\u00a7r"),
        Map.entry("</dark_aqua>", "\u00a7r"),
        Map.entry("</dark_red>", "\u00a7r"),
        Map.entry("</dark_purple>", "\u00a7r"),
        Map.entry("</gold>", "\u00a7r"),
        Map.entry("</gray>", "\u00a7r"),
        Map.entry("</dark_gray>", "\u00a7r"),
        Map.entry("</blue>", "\u00a7r"),
        Map.entry("</green>", "\u00a7r"),
        Map.entry("</aqua>", "\u00a7r"),
        Map.entry("</red>", "\u00a7r"),
        Map.entry("</light_purple>", "\u00a7r"),
        Map.entry("</yellow>", "\u00a7r"),
        Map.entry("</white>", "\u00a7r"),
        Map.entry("</bold>", "\u00a7r"),
        Map.entry("</italic>", "\u00a7r"),
        Map.entry("</underlined>", "\u00a7r"),
        Map.entry("</underline>", "\u00a7r"),
        Map.entry("</strikethrough>", "\u00a7r"),
        Map.entry("</obfuscated>", "\u00a7r")
    );

    private HeightLimitMath() {
    }

    public static AccessDecision evaluateAccess(
        boolean restrictionEnabled,
        int y,
        int vanillaMaxY,
        int targetMaxY,
        boolean hasBypass,
        Integer tieredLimitY
    ) {
        if (y > targetMaxY) {
            return AccessDecision.DENIED_TARGET_MAX_Y;
        }
        if (!restrictionEnabled || hasBypass) {
            return AccessDecision.ALLOWED;
        }
        int allowedMaxY = tieredLimitY != null ? Math.max(vanillaMaxY, Math.min(tieredLimitY, targetMaxY)) : vanillaMaxY;
        return y <= allowedMaxY ? AccessDecision.ALLOWED : AccessDecision.DENIED_VANILLA_LIMIT;
    }

    public static Integer resolveHighestTieredLimit(Iterable<String> activePermissions, String prefix) {
        if (activePermissions == null || prefix == null || prefix.isEmpty()) {
            return null;
        }
        String normalizedPrefix = prefix.toLowerCase(Locale.ROOT);
        if (!normalizedPrefix.endsWith(".")) {
            normalizedPrefix = normalizedPrefix + ".";
        }
        Integer highest = null;
        for (String perm : activePermissions) {
            if (perm == null) {
                continue;
            }
            String lower = perm.toLowerCase(Locale.ROOT);
            if (!lower.startsWith(normalizedPrefix)) {
                continue;
            }
            String suffix = lower.substring(normalizedPrefix.length());
            if (suffix.isEmpty()) {
                continue;
            }
            try {
                int parsed = Integer.parseInt(suffix);
                if (highest == null || parsed > highest) {
                    highest = parsed;
                }
            } catch (NumberFormatException ignored) {
                // Ignore non-numeric sibling nodes.
            }
        }
        return highest;
    }

    public static long fillVolume(int x1, int y1, int z1, int x2, int y2, int z2) {
        long dx = Math.abs((long) x2 - (long) x1) + 1L;
        long dy = Math.abs((long) y2 - (long) y1) + 1L;
        long dz = Math.abs((long) z2 - (long) z1) + 1L;
        try {
            return Math.multiplyExact(Math.multiplyExact(dx, dy), dz);
        } catch (ArithmeticException ex) {
            return Long.MAX_VALUE;
        }
    }

    public static String formatMiniTags(String message) {
        if (message == null || message.isEmpty()) {
            return "";
        }
        String formatted = message;
        for (Map.Entry<String, String> entry : COLOR_TAGS.entrySet()) {
            formatted = formatted.replace(entry.getKey(), entry.getValue());
        }
        return formatted;
    }
}
