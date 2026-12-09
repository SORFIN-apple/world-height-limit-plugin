package ru.sorfin.worldheightlimit.core;

public record DimensionSpec(
    boolean enabled,
    int minY,
    int targetMaxY,
    int height,
    int logicalHeight,
    Double cloudHeight
) {
    public static final int MIN_Y_LIMIT = -2032;
    public static final int MAX_UPPER_BOUNDARY = 2032;
    public static final int MAX_TARGET_Y = MAX_UPPER_BOUNDARY - 1; // 2031
    public static final int MAX_TOTAL_HEIGHT = 4064;

    public static DimensionSpec create(
        String name,
        boolean enabled,
        int minY,
        int targetMaxY,
        int configuredLogicalHeight,
        Double cloudHeight
    ) {
        if (!enabled) {
            return new DimensionSpec(false, minY, targetMaxY, 0, 0, cloudHeight);
        }
        if (minY % 16 != 0) {
            throw new IllegalArgumentException(name + ".min-y must be divisible by 16, but was " + minY + ".");
        }
        if (minY < MIN_Y_LIMIT) {
            throw new IllegalArgumentException(name + ".min-y must be at least " + MIN_Y_LIMIT + ", but was " + minY + ".");
        }
        if (targetMaxY < minY) {
            throw new IllegalArgumentException(name + " target-max-y (" + targetMaxY + ") must be >= min-y (" + minY + ").");
        }
        if (targetMaxY > MAX_TARGET_Y) {
            throw new IllegalArgumentException(name + " target-max-y (" + targetMaxY + ") exceeds Minecraft's stable limit of " + MAX_TARGET_Y + ".");
        }
        if (configuredLogicalHeight < 16) {
            throw new IllegalArgumentException(name + ".logical-height must be at least 16, but was " + configuredLogicalHeight + ".");
        }

        int requestedHeight = targetMaxY - minY + 1;
        int generatedHeight = Math.max(16, roundUpToSection(requestedHeight));
        if (minY + generatedHeight > MAX_UPPER_BOUNDARY) {
            throw new IllegalArgumentException(
                name + " generated upper boundary (" + (minY + generatedHeight - 1)
                    + ") exceeds Minecraft's limit of " + MAX_TARGET_Y + "."
            );
        }
        if (generatedHeight > MAX_TOTAL_HEIGHT) {
            throw new IllegalArgumentException(
                name + " total height (" + generatedHeight + ") exceeds Minecraft's maximum height of " + MAX_TOTAL_HEIGHT + "."
            );
        }

        int generatedLogicalHeight = Math.min(generatedHeight, Math.max(16, roundUpToSection(configuredLogicalHeight)));
        return new DimensionSpec(true, minY, targetMaxY, generatedHeight, generatedLogicalHeight, cloudHeight);
    }

    public int effectiveMaxY() {
        return enabled ? (minY + height - 1) : targetMaxY;
    }

    public int upperBoundary() {
        return enabled ? (minY + height) : (targetMaxY + 1);
    }

    public static int roundUpToSection(int value) {
        if (value <= 0) {
            return 16;
        }
        return ((value + 15) / 16) * 16;
    }
}
