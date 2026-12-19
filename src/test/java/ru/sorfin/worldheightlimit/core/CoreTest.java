package ru.sorfin.worldheightlimit.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CoreTest {

    @Test
    void parsesVersionsAndDetectsProfilesAcrossFullRange() {
        assertNull(CompatibilityProfile.detect("1.16.5"));
        assertEquals(CompatibilityProfile.V1_17_TO_1_17_1, CompatibilityProfile.detect("1.17.1-R0.1-SNAPSHOT"));
        assertEquals(CompatibilityProfile.V1_18_TO_1_18_1, CompatibilityProfile.detect("1.18.1"));
        assertEquals(CompatibilityProfile.V1_18_2, CompatibilityProfile.detect("1.18.2"));
        assertEquals(CompatibilityProfile.V1_19_TO_1_19_3, CompatibilityProfile.detect("1.19.3"));
        assertEquals(CompatibilityProfile.V1_19_4, CompatibilityProfile.detect("1.19.4"));
        assertEquals(CompatibilityProfile.V1_20_TO_1_20_1, CompatibilityProfile.detect("1.20.1"));
        assertEquals(CompatibilityProfile.V1_20_2, CompatibilityProfile.detect("1.20.2"));
        assertEquals(CompatibilityProfile.V1_20_3_TO_1_20_4, CompatibilityProfile.detect("1.20.4"));
        assertEquals(CompatibilityProfile.V1_20_5_TO_1_20_6, CompatibilityProfile.detect("1.20.6"));
        assertEquals(CompatibilityProfile.V1_21_TO_1_21_1, CompatibilityProfile.detect("1.21.1"));
        assertEquals(CompatibilityProfile.V1_21_9_TO_1_21_10, CompatibilityProfile.detect("1.21.10"));
        assertEquals(CompatibilityProfile.V1_21_11, CompatibilityProfile.detect("1.21.11"));
        assertEquals(CompatibilityProfile.V26_1, CompatibilityProfile.detect("26.1.2"));
        assertEquals(CompatibilityProfile.V26_1, CompatibilityProfile.detect("26.1.3"));
        assertEquals(CompatibilityProfile.V26_2, CompatibilityProfile.detect("26.2"));
        assertEquals(CompatibilityProfile.V26_2, CompatibilityProfile.detect("26.2.1"));
        assertEquals(CompatibilityProfile.V26_3, CompatibilityProfile.detect("26.3"));
        assertEquals(CompatibilityProfile.V26_3, CompatibilityProfile.detect("26.3.1"));
        assertNull(CompatibilityProfile.detect("27.0"));
    }

    @Test
    void generatesValidJsonForEveryProfileAndDimension() {
        DimensionSpec overworld = DimensionSpec.create("overworld", true, -64, 2031, 2096, 256.5);
        DimensionSpec overworld117 = DimensionSpec.create("overworld", true, 0, 2031, 2032, 192.33);
        DimensionSpec nether = DimensionSpec.create("nether", true, 0, 511, 512, null);
        DimensionSpec end = DimensionSpec.create("end", true, 0, 1023, 1024, null);

        for (CompatibilityProfile profile : CompatibilityProfile.values()) {
            DimensionSpec ow = profile == CompatibilityProfile.V1_17_TO_1_17_1 ? overworld117 : overworld;
            JsonObject meta = JsonParser.parseString(profile.packMcmetaJson()).getAsJsonObject();
            assertTrue(meta.has("pack"), "pack.mcmeta missing pack for " + profile);

            JsonObject owJson = JsonParser.parseString(profile.buildOverworldJson(ow)).getAsJsonObject();
            JsonObject netherJson = JsonParser.parseString(profile.buildNetherJson(nether)).getAsJsonObject();
            JsonObject endJson = JsonParser.parseString(profile.buildEndJson(end)).getAsJsonObject();

            assertEquals(ow.height(), owJson.get("height").getAsInt(), "overworld height for " + profile);
            assertEquals(nether.height(), netherJson.get("height").getAsInt(), "nether height for " + profile);
            assertEquals(end.height(), endJson.get("height").getAsInt(), "end height for " + profile);

            // Infiniburn hash prefix check: 1.17-1.18.1 has no #, 1.18.2+ has #
            String infiniburn = owJson.get("infiniburn").getAsString();
            if (profile == CompatibilityProfile.V1_17_TO_1_17_1 || profile == CompatibilityProfile.V1_18_TO_1_18_1) {
                assertFalse(infiniburn.startsWith("#"), "Expected no # for " + profile);
            } else {
                assertTrue(infiniburn.startsWith("#"), "Expected # for " + profile);
            }

            // 1.21.6-1.21.10 must respect configured cloudHeight (rounded)
            if (profile == CompatibilityProfile.V1_21_6
                || profile == CompatibilityProfile.V1_21_7_TO_1_21_8
                || profile == CompatibilityProfile.V1_21_9_TO_1_21_10) {
                assertEquals(257, owJson.get("cloud_height").getAsInt(), "cloud_height for " + profile);
            }

            // 1.21.9-1.21.10 End flash lighting fields (introduced in 25w33a)
            if (profile == CompatibilityProfile.V1_21_9_TO_1_21_10) {
                assertEquals(0.25, endJson.get("ambient_light").getAsDouble(), 1e-6);
                assertTrue(endJson.get("has_skylight").getAsBoolean());
                assertEquals(15, endJson.get("monster_spawn_light_level").getAsInt());
            }

            // MIN_MINOR_ARRAY pack.mcmeta must start at minor 0 (e.g. [94, 0], not [94, 1])
            if (profile == CompatibilityProfile.V1_21_11 || profile == CompatibilityProfile.V26_1 || profile == CompatibilityProfile.V26_2) {
                JsonObject pack = meta.getAsJsonObject("pack");
                assertEquals(0, pack.getAsJsonArray("min_format").get(1).getAsInt(), "min_format minor for " + profile);
            }

            // 26.x must include default_clock, has_ender_dragon_fight, ambient_light_color, and End sky_light_color
            if (profile == CompatibilityProfile.V26_1 || profile == CompatibilityProfile.V26_2 || profile == CompatibilityProfile.V26_3) {
                assertEquals("minecraft:overworld", owJson.get("default_clock").getAsString());
                assertEquals("minecraft:the_end", endJson.get("default_clock").getAsString());
                assertFalse(owJson.get("has_ender_dragon_fight").getAsBoolean());
                assertFalse(netherJson.get("has_ender_dragon_fight").getAsBoolean());
                assertTrue(endJson.get("has_ender_dragon_fight").getAsBoolean());

                JsonObject owAttrs = owJson.getAsJsonObject("attributes");
                JsonObject netherAttrs = netherJson.getAsJsonObject("attributes");
                JsonObject endAttrs = endJson.getAsJsonObject("attributes");

                assertEquals("#0a0a0a", owAttrs.get("minecraft:visual/ambient_light_color").getAsString());
                assertEquals("#302821", netherAttrs.get("minecraft:visual/ambient_light_color").getAsString());
                assertEquals("#3f473f", endAttrs.get("minecraft:visual/ambient_light_color").getAsString());
                assertEquals("#ac60cd", endAttrs.get("minecraft:visual/sky_light_color").getAsString());

                JsonObject netherBed = netherAttrs.getAsJsonObject("minecraft:gameplay/bed_rule");
                JsonObject endBed = endAttrs.getAsJsonObject("minecraft:gameplay/bed_rule");
                if (profile == CompatibilityProfile.V26_3) {
                    assertTrue(netherBed.get("destroy_on_use").getAsBoolean());
                    assertFalse(netherBed.has("explodes"));
                    assertTrue(endBed.get("destroy_on_use").getAsBoolean());
                    assertFalse(endBed.has("explodes"));

                    JsonObject owStraw = owAttrs.getAsJsonObject("minecraft:gameplay/straw_bed_rule");
                    assertEquals("never", owStraw.get("can_set_spawn").getAsString());
                    assertEquals("when_dark", owStraw.get("can_sleep").getAsString());
                    assertTrue(owStraw.get("destroy_on_leave").getAsBoolean());
                    assertEquals("block.minecraft.bed.no_sleep", owStraw.getAsJsonObject("error_message").get("translate").getAsString());

                    JsonObject netherStraw = netherAttrs.getAsJsonObject("minecraft:gameplay/straw_bed_rule");
                    assertTrue(netherStraw.get("destroy_on_use").getAsBoolean());
                    JsonObject endStraw = endAttrs.getAsJsonObject("minecraft:gameplay/straw_bed_rule");
                    assertTrue(endStraw.get("destroy_on_use").getAsBoolean());
                } else {
                    assertTrue(netherBed.get("explodes").getAsBoolean());
                    assertFalse(netherBed.has("destroy_on_use"));
                    assertTrue(endBed.get("explodes").getAsBoolean());
                    assertFalse(endBed.has("destroy_on_use"));
                    assertFalse(owAttrs.has("minecraft:gameplay/straw_bed_rule"));
                    assertFalse(netherAttrs.has("minecraft:gameplay/straw_bed_rule"));
                    assertFalse(endAttrs.has("minecraft:gameplay/straw_bed_rule"));
                }
            } else if (profile == CompatibilityProfile.V1_21_11) {
                JsonObject endAttrs = endJson.getAsJsonObject("attributes");
                assertEquals("#e580ff", endAttrs.get("minecraft:visual/sky_light_color").getAsString());
                assertTrue(netherJson.getAsJsonObject("attributes").getAsJsonObject("minecraft:gameplay/bed_rule").get("explodes").getAsBoolean());
                assertTrue(endAttrs.getAsJsonObject("minecraft:gameplay/bed_rule").get("explodes").getAsBoolean());
                assertFalse(endJson.has("default_clock"));
            }

            // monster_spawn_light_level schema check
            JsonElement light = owJson.get("monster_spawn_light_level");
            assertTrue(light.isJsonObject());
            if (profile.ordinal() <= CompatibilityProfile.V1_20_3_TO_1_20_4.ordinal()) {
                assertTrue(light.getAsJsonObject().has("value"), "Expected value wrapper for " + profile);
            } else {
                assertFalse(light.getAsJsonObject().has("value"), "Expected flat uniform for " + profile);
            }
        }
    }

    @Test
    void validatesDimensionBoundsStrictly() {
        DimensionSpec spec = DimensionSpec.create("overworld", true, -64, 500, 2096, 192.33);
        assertEquals(576, spec.height()); // 500 - (-64) + 1 = 565 -> rounded up to 576
        assertEquals(511, spec.effectiveMaxY());
        assertEquals(576, spec.logicalHeight()); // clamped to height

        assertThrows(IllegalArgumentException.class, () -> DimensionSpec.create("overworld", true, -65, 500, 512, null));
        assertThrows(IllegalArgumentException.class, () -> DimensionSpec.create("overworld", true, -2048, 500, 512, null));
        assertThrows(IllegalArgumentException.class, () -> DimensionSpec.create("overworld", true, -64, 2032, 2096, null));
        assertThrows(IllegalArgumentException.class, () -> DimensionSpec.create("overworld", true, -64, 500, 0, null));

        // Max valid range: minY=-2032, targetMaxY=2031 -> height=4064
        DimensionSpec full = DimensionSpec.create("overworld", true, -2032, 2031, 4064, null);
        assertEquals(4064, full.height());
        assertEquals(2031, full.effectiveMaxY());
    }

    @Test
    void datapackWriterCreatesUpdatesAndDeletesDisabledDimensions(@TempDir Path tempDir) throws Exception {
        DimensionSpec ow = DimensionSpec.create("overworld", true, -64, 1023, 1088, 192.33);
        DimensionSpec nether = DimensionSpec.create("nether", true, 0, 511, 512, null);
        DimensionSpec end = DimensionSpec.create("end", true, 0, 511, 512, null);

        assertTrue(DatapackWriter.syncDatapack(tempDir, "test-pack", CompatibilityProfile.V26_3, ow, nether, end));
        assertFalse(DatapackWriter.syncDatapack(tempDir, "test-pack", CompatibilityProfile.V26_3, ow, nether, end));

        Path dimDir = tempDir.resolve("datapacks/test-pack/data/minecraft/dimension_type");
        assertTrue(Files.exists(dimDir.resolve("overworld.json")));
        assertTrue(Files.exists(dimDir.resolve("the_nether.json")));
        assertTrue(Files.exists(dimDir.resolve("the_end.json")));

        // Corrupt overworld.json with invalid UTF-8 bytes -> syncDatapack must self-heal instead of throwing
        Files.write(dimDir.resolve("overworld.json"), new byte[] { (byte) 0xFF, (byte) 0xFE, 0x00 });
        assertTrue(DatapackWriter.syncDatapack(tempDir, "test-pack", CompatibilityProfile.V26_3, ow, nether, end));
        assertFalse(DatapackWriter.syncDatapack(tempDir, "test-pack", CompatibilityProfile.V26_3, ow, nether, end));

        // Disable Nether -> file must be deleted and sync must return true
        DimensionSpec netherDisabled = DimensionSpec.create("nether", false, 0, 511, 512, null);
        assertTrue(DatapackWriter.syncDatapack(tempDir, "test-pack", CompatibilityProfile.V26_3, ow, netherDisabled, end));
        assertFalse(Files.exists(dimDir.resolve("the_nether.json")));
        assertFalse(DatapackWriter.syncDatapack(tempDir, "test-pack", CompatibilityProfile.V26_3, ow, netherDisabled, end));

        // Disable all three dimensions -> entire generated datapack directory must be deleted cleanly
        DimensionSpec owDisabled = DimensionSpec.create("overworld", false, -64, 1023, 1088, 192.33);
        DimensionSpec endDisabled = DimensionSpec.create("end", false, 0, 511, 512, null);
        assertTrue(DatapackWriter.syncDatapack(tempDir, "test-pack", CompatibilityProfile.V26_3, owDisabled, netherDisabled, endDisabled));
        assertFalse(Files.exists(tempDir.resolve("datapacks/test-pack")));
        assertFalse(DatapackWriter.syncDatapack(tempDir, "test-pack", CompatibilityProfile.V26_3, owDisabled, netherDisabled, endDisabled));
    }

    @Test
    void accessDecisionAndTieredPermissionsWorkCorrectly() {
        // Admin above targetMaxY is denied with DENIED_TARGET_MAX_Y (not vanilla limit!)
        assertEquals(
            HeightLimitMath.AccessDecision.DENIED_TARGET_MAX_Y,
            HeightLimitMath.evaluateAccess(true, 501, 319, 500, true, null)
        );
        // Even with restriction disabled, targetMaxY is still enforced
        assertEquals(
            HeightLimitMath.AccessDecision.DENIED_TARGET_MAX_Y,
            HeightLimitMath.evaluateAccess(false, 501, 319, 500, false, null)
        );
        // Regular player blocked above vanillaMaxY
        assertEquals(
            HeightLimitMath.AccessDecision.DENIED_VANILLA_LIMIT,
            HeightLimitMath.evaluateAccess(true, 320, 319, 2031, false, null)
        );
        // VIP player with tiered limit 512 allowed at 512, blocked at 513
        assertEquals(
            HeightLimitMath.AccessDecision.ALLOWED,
            HeightLimitMath.evaluateAccess(true, 512, 319, 2031, false, 512)
        );
        assertEquals(
            HeightLimitMath.AccessDecision.DENIED_VANILLA_LIMIT,
            HeightLimitMath.evaluateAccess(true, 513, 319, 2031, false, 512)
        );
        // Tiered permission parser picks highest numeric suffix
        Integer highest = HeightLimitMath.resolveHighestTieredLimit(
            List.of("worldheightlimit.limit.400", "worldheightlimit.limit.640", "worldheightlimit.limit.abc", "other.perm.9999"),
            "worldheightlimit.limit"
        );
        assertEquals(640, highest);
    }

    @Test
    void formatMiniTagsPreservesCommandPlaceholders() {
        String formatted = HeightLimitMath.formatMiniTags(
            "<yellow>/whl set [all|overworld|nether|end] <maxY> [confirm] <gray>- change height"
        );
        assertTrue(formatted.contains("<maxY>"));
        assertTrue(formatted.startsWith("\u00a7e/whl set "));
        assertTrue(formatted.contains("\u00a77- change height"));
    }
}
