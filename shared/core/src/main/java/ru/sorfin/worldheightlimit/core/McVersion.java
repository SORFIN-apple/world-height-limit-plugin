package ru.sorfin.worldheightlimit.core;

public record McVersion(int major, int minor, int patch) implements Comparable<McVersion> {

    public static McVersion parse(String value) {
        if (value == null || value.isBlank()) {
            return new McVersion(0, 0, 0);
        }
        String trimmed = value.trim();
        int dashIndex = trimmed.indexOf('-');
        if (dashIndex >= 0) {
            trimmed = trimmed.substring(0, dashIndex);
        }
        String[] parts = trimmed.split("\\.");
        int major = parts.length > 0 ? parsePart(parts[0]) : 0;
        int minor = parts.length > 1 ? parsePart(parts[1]) : 0;
        int patch = parts.length > 2 ? parsePart(parts[2]) : 0;
        return new McVersion(major, minor, patch);
    }

    private static int parsePart(String raw) {
        String digits = raw.replaceAll("[^0-9].*$", "");
        if (digits.isEmpty()) {
            return 0;
        }
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    @Override
    public int compareTo(McVersion other) {
        int majorCompare = Integer.compare(major, other.major);
        if (majorCompare != 0) {
            return majorCompare;
        }
        int minorCompare = Integer.compare(minor, other.minor);
        if (minorCompare != 0) {
            return minorCompare;
        }
        return Integer.compare(patch, other.patch);
    }

    @Override
    public String toString() {
        return major + "." + minor + "." + patch;
    }
}
