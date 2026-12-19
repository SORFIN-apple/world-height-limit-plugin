package ru.sorfin.worldheightlimit.core;

import java.util.Locale;

public enum CompatibilityProfile {
    V1_17_TO_1_17_1("1.17-1.17.1", "1.17.0", "1.17.1", 7, PackFormatStyle.LEGACY, false, false, false, false, false, false),
    V1_18_TO_1_18_1("1.18-1.18.1", "1.18.0", "1.18.1", 8, PackFormatStyle.LEGACY, false, false, false, false, false, false),
    V1_18_2("1.18.2", "1.18.2", "1.18.2", 9, PackFormatStyle.LEGACY, true, false, false, false, false, false),
    V1_19_TO_1_19_3("1.19-1.19.3", "1.19.0", "1.19.3", 10, PackFormatStyle.LEGACY, true, false, false, false, false, false),
    V1_19_4("1.19.4", "1.19.4", "1.19.4", 12, PackFormatStyle.LEGACY, true, false, false, false, false, false),
    V1_20_TO_1_20_1("1.20-1.20.1", "1.20.0", "1.20.1", 15, PackFormatStyle.LEGACY, true, false, false, false, false, false),
    V1_20_2("1.20.2", "1.20.2", "1.20.2", 18, PackFormatStyle.LEGACY, true, false, false, false, false, false),
    V1_20_3_TO_1_20_4("1.20.3-1.20.4", "1.20.3", "1.20.4", 26, PackFormatStyle.LEGACY, true, false, false, false, false, false),
    V1_20_5_TO_1_20_6("1.20.5-1.20.6", "1.20.5", "1.20.6", 41, PackFormatStyle.LEGACY, true, true, false, false, false, false),
    V1_21_TO_1_21_1("1.21-1.21.1", "1.21.0", "1.21.1", 48, PackFormatStyle.LEGACY, true, true, false, false, false, false),
    V1_21_2_TO_1_21_3("1.21.2-1.21.3", "1.21.2", "1.21.3", 57, PackFormatStyle.LEGACY, true, true, false, false, false, false),
    V1_21_4("1.21.4", "1.21.4", "1.21.4", 61, PackFormatStyle.LEGACY, true, true, false, false, false, false),
    V1_21_5("1.21.5", "1.21.5", "1.21.5", 71, PackFormatStyle.LEGACY, true, true, false, false, false, false),
    V1_21_6("1.21.6", "1.21.6", "1.21.6", 80, PackFormatStyle.LEGACY, true, true, true, false, false, false),
    V1_21_7_TO_1_21_8("1.21.7-1.21.8", "1.21.7", "1.21.8", 81, PackFormatStyle.LEGACY, true, true, true, false, false, false),
    V1_21_9_TO_1_21_10("1.21.9-1.21.10", "1.21.9", "1.21.10", 88, PackFormatStyle.MIN_MAX_INT, true, true, true, false, false, false),
    V1_21_11("1.21.11", "1.21.11", "1.21.11", 94, PackFormatStyle.MIN_MINOR_ARRAY, true, true, false, true, false, false),
    V26_1("26.1.x", "26.1.0", "26.1.99", 101, PackFormatStyle.MIN_MINOR_ARRAY, true, true, false, true, true, false),
    V26_2("26.2.x", "26.2.0", "26.2.99", 107, PackFormatStyle.MIN_MINOR_ARRAY, true, true, false, true, true, false),
    V26_3("26.3.x", "26.3.0", "26.3.99", 121, PackFormatStyle.MIN_MAX_INT, true, true, false, true, true, true);

    public enum PackFormatStyle {
        LEGACY,
        MIN_MAX_INT,
        MIN_MINOR_ARRAY
    }

    private final String displayName;
    private final McVersion minVersion;
    private final McVersion maxVersion;
    private final int dataPackFormat;
    private final PackFormatStyle packFormatStyle;
    private final boolean infiniburnTagHash;
    private final boolean flatUniformMonsterLight;
    private final boolean legacyCloudHeightField;
    private final boolean modernDimensionSchema;
    private final boolean mc26Fields;
    private final boolean mc263Fields;

    CompatibilityProfile(
        String displayName,
        String minVersion,
        String maxVersion,
        int dataPackFormat,
        PackFormatStyle packFormatStyle,
        boolean infiniburnTagHash,
        boolean flatUniformMonsterLight,
        boolean legacyCloudHeightField,
        boolean modernDimensionSchema,
        boolean mc26Fields,
        boolean mc263Fields
    ) {
        this.displayName = displayName;
        this.minVersion = McVersion.parse(minVersion);
        this.maxVersion = McVersion.parse(maxVersion);
        this.dataPackFormat = dataPackFormat;
        this.packFormatStyle = packFormatStyle;
        this.infiniburnTagHash = infiniburnTagHash;
        this.flatUniformMonsterLight = flatUniformMonsterLight;
        this.legacyCloudHeightField = legacyCloudHeightField;
        this.modernDimensionSchema = modernDimensionSchema;
        this.mc26Fields = mc26Fields;
        this.mc263Fields = mc263Fields;
    }

    public static CompatibilityProfile detect(String versionText) {
        McVersion version = McVersion.parse(versionText);
        for (CompatibilityProfile profile : values()) {
            if (version.compareTo(profile.minVersion) >= 0 && version.compareTo(profile.maxVersion) <= 0) {
                return profile;
            }
        }
        return null;
    }

    public static CompatibilityProfile latest() {
        CompatibilityProfile[] all = values();
        return all[all.length - 1];
    }

    public String displayName() {
        return displayName;
    }

    public int dataPackFormat() {
        return dataPackFormat;
    }

    public int defaultOverworldMinY() {
        return this == V1_17_TO_1_17_1 ? 0 : -64;
    }

    public int defaultOverworldVanillaMaxY() {
        return this == V1_17_TO_1_17_1 ? 255 : 319;
    }

    public int minAllowedTargetY() {
        return defaultOverworldVanillaMaxY();
    }

    public String packMcmetaJson() {
        if (packFormatStyle == PackFormatStyle.MIN_MINOR_ARRAY) {
            return """
                {
                  "pack": {
                    "description": "Generated by WorldHeightLimit",
                    "max_format": %d,
                    "min_format": [%d, 0]
                  }
                }
                """.formatted(dataPackFormat, dataPackFormat);
        }
        if (packFormatStyle == PackFormatStyle.MIN_MAX_INT) {
            return """
                {
                  "pack": {
                    "description": "Generated by WorldHeightLimit",
                    "max_format": %d,
                    "min_format": %d
                  }
                }
                """.formatted(dataPackFormat, dataPackFormat);
        }
        return """
            {
              "pack": {
                "description": "Generated by WorldHeightLimit",
                "pack_format": %d
              }
            }
            """.formatted(dataPackFormat);
    }

    public String buildOverworldJson(DimensionSpec settings) {
        String cloudHeight = settings.cloudHeight() == null
            ? "192.33"
            : String.format(Locale.US, "%.2f", settings.cloudHeight());
        if (modernDimensionSchema) {
            String strawBedRuleBlock = mc263Fields
                ? """
                        "minecraft:gameplay/straw_bed_rule": {
                          "can_set_spawn": "never",
                          "can_sleep": "when_dark",
                          "destroy_on_leave": true,
                          "error_message": {
                            "translate": "block.minecraft.bed.no_sleep"
                          }
                        },
                    """
                : "";
            String ambientLightColorLine = mc26Fields ? "    \"minecraft:visual/ambient_light_color\": \"#0a0a0a\",\n" : "";
            String defaultClockLine = mc26Fields ? "  \"default_clock\": \"minecraft:overworld\",\n" : "";
            String dragonFightLine = mc26Fields ? "  \"has_ender_dragon_fight\": false,\n" : "";
            return """
                {
                  "ambient_light": 0.0,
                  "attributes": {
                    "minecraft:audio/ambient_sounds": {
                      "mood": {
                        "block_search_extent": 8,
                        "offset": 2.0,
                        "sound": "minecraft:ambient.cave",
                        "tick_delay": 6000
                      }
                    },
                    "minecraft:audio/background_music": {
                      "creative": {
                        "max_delay": 24000,
                        "min_delay": 12000,
                        "sound": "minecraft:music.creative"
                      },
                      "default": {
                        "max_delay": 24000,
                        "min_delay": 12000,
                        "sound": "minecraft:music.game"
                      }
                    },
                    "minecraft:gameplay/bed_rule": {
                      "can_set_spawn": "always",
                      "can_sleep": "when_dark",
                      "error_message": {
                        "translate": "block.minecraft.bed.no_sleep"
                      }
                    },
                    "minecraft:gameplay/nether_portal_spawns_piglin": true,
                    "minecraft:gameplay/respawn_anchor_works": false,
                %s%s    "minecraft:visual/cloud_color": "#ccffffff",
                    "minecraft:visual/cloud_height": %s,
                    "minecraft:visual/fog_color": "#c0d8ff",
                    "minecraft:visual/sky_color": "#78a7ff"
                  },
                  "coordinate_scale": 1.0,
                %s  "has_ceiling": false,
                %s  "has_skylight": true,
                  "height": %d,
                  "infiniburn": "#minecraft:infiniburn_overworld",
                  "logical_height": %d,
                  "min_y": %d,
                  "monster_spawn_block_light_limit": 0,
                  "monster_spawn_light_level": {
                    "type": "minecraft:uniform",
                    "max_inclusive": 7,
                    "min_inclusive": 0
                  },
                  "timelines": "#minecraft:in_overworld"
                }
                """.formatted(
                strawBedRuleBlock,
                ambientLightColorLine,
                cloudHeight,
                defaultClockLine,
                dragonFightLine,
                settings.height(),
                settings.logicalHeight(),
                settings.minY()
            );
        }

        String optionalCloudHeight = "";
        if (legacyCloudHeightField) {
            long roundedCloudHeight = settings.cloudHeight() == null ? 192L : Math.round(settings.cloudHeight());
            optionalCloudHeight = "  \"cloud_height\": " + roundedCloudHeight + ",\n";
        }
        return """
            {
              "ambient_light": 0.0,
              "bed_works": true,
            %s  "coordinate_scale": 1.0,
              "effects": "minecraft:overworld",
              "has_ceiling": false,
              "has_raids": true,
              "has_skylight": true,
              "height": %d,
              "infiniburn": "%sminecraft:infiniburn_overworld",
              "logical_height": %d,
              "min_y": %d,
              "monster_spawn_block_light_limit": 0,
              "monster_spawn_light_level": %s,
              "natural": true,
              "piglin_safe": false,
              "respawn_anchor_works": false,
              "ultrawarm": false
            }
            """.formatted(
            optionalCloudHeight,
            settings.height(),
            infiniburnPrefix(),
            settings.logicalHeight(),
            settings.minY(),
            uniformMonsterSpawnLightLevelJson()
        );
    }

    public String buildNetherJson(DimensionSpec settings) {
        if (modernDimensionSchema) {
            // Minecraft 26.3 renamed bed_rule.explodes to destroy_on_use and added straw_bed_rule.
            String bedExplodeField = mc263Fields ? "destroy_on_use" : "explodes";
            String strawBedRuleBlock = mc263Fields
                ? """
                        "minecraft:gameplay/straw_bed_rule": {
                          "can_set_spawn": "never",
                          "can_sleep": "never",
                          "destroy_on_use": true
                        },
                    """
                : "";
            String ambientLightColorLine = mc26Fields ? "    \"minecraft:visual/ambient_light_color\": \"#302821\",\n" : "";
            String dragonFightLine = mc26Fields ? "  \"has_ender_dragon_fight\": false,\n" : "";
            return """
                {
                  "ambient_light": 0.1,
                  "attributes": {
                    "minecraft:gameplay/bed_rule": {
                      "can_set_spawn": "never",
                      "can_sleep": "never",
                      "%s": true
                    },
                    "minecraft:gameplay/can_start_raid": false,
                    "minecraft:gameplay/fast_lava": true,
                    "minecraft:gameplay/piglins_zombify": false,
                    "minecraft:gameplay/respawn_anchor_works": true,
                    "minecraft:gameplay/sky_light_level": 4.0,
                    "minecraft:gameplay/snow_golem_melts": true,
                %s    "minecraft:gameplay/water_evaporates": true,
                %s    "minecraft:visual/default_dripstone_particle": {
                      "type": "minecraft:dripping_dripstone_lava"
                    },
                    "minecraft:visual/fog_end_distance": 96.0,
                    "minecraft:visual/fog_start_distance": 10.0,
                    "minecraft:visual/sky_light_color": "#7a7aff",
                    "minecraft:visual/sky_light_factor": 0.0
                  },
                  "cardinal_light": "nether",
                  "coordinate_scale": 8.0,
                  "has_ceiling": true,
                %s  "has_fixed_time": true,
                  "has_skylight": false,
                  "height": %d,
                  "infiniburn": "#minecraft:infiniburn_nether",
                  "logical_height": %d,
                  "min_y": %d,
                  "monster_spawn_block_light_limit": 15,
                  "monster_spawn_light_level": 7,
                  "skybox": "none",
                  "timelines": "#minecraft:in_nether"
                }
                """.formatted(
                bedExplodeField,
                strawBedRuleBlock,
                ambientLightColorLine,
                dragonFightLine,
                settings.height(),
                settings.logicalHeight(),
                settings.minY()
            );
        }
        return """
            {
              "ambient_light": 0.1,
              "bed_works": false,
              "coordinate_scale": 8.0,
              "effects": "minecraft:the_nether",
              "fixed_time": 18000,
              "has_ceiling": true,
              "has_raids": false,
              "has_skylight": false,
              "height": %d,
              "infiniburn": "%sminecraft:infiniburn_nether",
              "logical_height": %d,
              "min_y": %d,
              "monster_spawn_block_light_limit": 15,
              "monster_spawn_light_level": 7,
              "natural": false,
              "piglin_safe": true,
              "respawn_anchor_works": true,
              "ultrawarm": true
            }
            """.formatted(settings.height(), infiniburnPrefix(), settings.logicalHeight(), settings.minY());
    }

    public String buildEndJson(DimensionSpec settings) {
        if (modernDimensionSchema) {
            String bedExplodeField = mc263Fields ? "destroy_on_use" : "explodes";
            String strawBedRuleBlock = mc263Fields
                ? """
                        "minecraft:gameplay/straw_bed_rule": {
                          "can_set_spawn": "never",
                          "can_sleep": "never",
                          "destroy_on_use": true
                        },
                    """
                : "";
            String ambientLightColorLine = mc26Fields ? "    \"minecraft:visual/ambient_light_color\": \"#3f473f\",\n" : "";
            String skyLightColor = mc26Fields ? "#ac60cd" : "#e580ff";
            String defaultClockLine = mc26Fields ? "  \"default_clock\": \"minecraft:the_end\",\n" : "";
            String dragonFightLine = mc26Fields ? "  \"has_ender_dragon_fight\": true,\n" : "";
            return """
                {
                  "ambient_light": 0.25,
                  "attributes": {
                    "minecraft:audio/ambient_sounds": {
                      "mood": {
                        "block_search_extent": 8,
                        "offset": 2.0,
                        "sound": "minecraft:ambient.cave",
                        "tick_delay": 6000
                      }
                    },
                    "minecraft:audio/background_music": {
                      "default": {
                        "max_delay": 24000,
                        "min_delay": 6000,
                        "replace_current_music": true,
                        "sound": "minecraft:music.end"
                      }
                    },
                    "minecraft:gameplay/bed_rule": {
                      "can_set_spawn": "never",
                      "can_sleep": "never",
                      "%s": true
                    },
                    "minecraft:gameplay/respawn_anchor_works": false,
                %s%s    "minecraft:visual/fog_color": "#181318",
                    "minecraft:visual/sky_color": "#000000",
                    "minecraft:visual/sky_light_color": "%s",
                    "minecraft:visual/sky_light_factor": 0.0
                  },
                  "coordinate_scale": 1.0,
                %s  "has_ceiling": false,
                %s  "has_fixed_time": true,
                  "has_skylight": true,
                  "height": %d,
                  "infiniburn": "#minecraft:infiniburn_end",
                  "logical_height": %d,
                  "min_y": %d,
                  "monster_spawn_block_light_limit": 0,
                  "monster_spawn_light_level": 15,
                  "skybox": "end",
                  "timelines": "#minecraft:in_end"
                }
                """.formatted(
                bedExplodeField,
                strawBedRuleBlock,
                ambientLightColorLine,
                skyLightColor,
                defaultClockLine,
                dragonFightLine,
                settings.height(),
                settings.logicalHeight(),
                settings.minY()
            );
        }
        boolean endFlashLighting = this == V1_21_9_TO_1_21_10;
        String endAmbientLight = endFlashLighting ? "0.25" : "0.0";
        String endHasSkylight = endFlashLighting ? "true" : "false";
        String endMonsterLight = endFlashLighting ? "15" : uniformMonsterSpawnLightLevelJson();
        return """
            {
              "ambient_light": %s,
              "bed_works": false,
              "coordinate_scale": 1.0,
              "effects": "minecraft:the_end",
              "fixed_time": 6000,
              "has_ceiling": false,
              "has_raids": true,
              "has_skylight": %s,
              "height": %d,
              "infiniburn": "%sminecraft:infiniburn_end",
              "logical_height": %d,
              "min_y": %d,
              "monster_spawn_block_light_limit": 0,
              "monster_spawn_light_level": %s,
              "natural": false,
              "piglin_safe": false,
              "respawn_anchor_works": false,
              "ultrawarm": false
            }
            """.formatted(
            endAmbientLight,
            endHasSkylight,
            settings.height(),
            infiniburnPrefix(),
            settings.logicalHeight(),
            settings.minY(),
            endMonsterLight
        );
    }

    private String infiniburnPrefix() {
        return infiniburnTagHash ? "#" : "";
    }

    private String uniformMonsterSpawnLightLevelJson() {
        if (!flatUniformMonsterLight) {
            return """
                {
                    "type": "minecraft:uniform",
                    "value": {
                      "max_inclusive": 7,
                      "min_inclusive": 0
                    }
                  }""";
        }
        return """
            {
                "type": "minecraft:uniform",
                "max_inclusive": 7,
                "min_inclusive": 0
              }""";
    }
}
