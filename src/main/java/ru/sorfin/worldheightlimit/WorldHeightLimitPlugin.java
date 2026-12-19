package ru.sorfin.worldheightlimit;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.Directional;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.block.BlockGrowEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.BlockSpreadEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.plugin.java.JavaPlugin;
import ru.sorfin.worldheightlimit.core.CompatibilityProfile;
import ru.sorfin.worldheightlimit.core.DatapackWriter;
import ru.sorfin.worldheightlimit.core.DimensionSpec;
import ru.sorfin.worldheightlimit.core.HeightLimitMath;
import ru.sorfin.worldheightlimit.core.HeightLimitMath.AccessDecision;
import ru.sorfin.worldheightlimit.metrics.MetricsBootstrap;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.logging.Level;
import java.util.stream.Stream;

public final class WorldHeightLimitPlugin extends JavaPlugin implements Listener {

    private static final String PACK_NAME = "high-build-limit-generated";
    private static final String DEFAULT_BYPASS_PERMISSION = "highbuildlimit.bypass";
    private static final String DEFAULT_RELOAD_PERMISSION = "highbuildlimit.reload";
    private static final String DEFAULT_STATUS_PERMISSION = "highbuildlimit.status";
    private static final String DEFAULT_SET_PERMISSION = "highbuildlimit.set";
    private static final String DEFAULT_RELIGHT_PERMISSION = "highbuildlimit.relight";
    private static final String DEFAULT_LIMIT_PERMISSION_PREFIX = "worldheightlimit.limit";
    private static final int DEFAULT_RELIGHT_RADIUS = 8;
    private static final int MAX_RELIGHT_RADIUS = 32;
    private static final int MAX_RELIGHT_CHUNKS_PER_WORLD = 4096;

    private final Map<UUID, Long> lastDeniedNoticeAt = new ConcurrentHashMap<>();
    private final Set<String> relightingWorlds = ConcurrentHashMap.newKeySet();

    private volatile PluginSettings settings;
    private volatile boolean datapackUpdatedThisSession;
    private volatile boolean lastDatapackSyncFailed;

    @Override
    public void onEnable() {
        boolean freshConfig = !Files.exists(getDataFolder().toPath().resolve("config.yml"));
        saveDefaultConfig();

        String minecraftVersion = resolveMinecraftVersion();
        CompatibilityProfile compatibilityProfile = CompatibilityProfile.detect(minecraftVersion);
        if (compatibilityProfile == null) {
            getLogger().severe("Unsupported Minecraft version: " + minecraftVersion + ". Supported versions: 1.17 through 26.3.");
            getLogger().severe("Build height restrictions above vanilla height are NOT active while this plugin is disabled.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        try {
            loadValidatedConfigFile();
        } catch (IOException | InvalidConfigurationException ex) {
            getLogger().log(Level.SEVERE, "Invalid YAML in config.yml: " + ex.getMessage());
            getLogger().severe("Build height restrictions above vanilla height are NOT active until config.yml is fixed and the server is restarted.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        if (freshConfig && compatibilityProfile == CompatibilityProfile.V1_17_TO_1_17_1) {
            getConfig().set("dimensions.overworld.min-y", 0);
            getConfig().set("dimensions.overworld.logical-height", 2032);
            getConfig().set("build-restrictions.overworld.vanilla-max-y", 255);
            saveConfig();
        }

        try {
            settings = reloadPluginSettings(getConfig(), compatibilityProfile);
        } catch (IllegalArgumentException ex) {
            getLogger().log(Level.SEVERE, "Invalid config.yml: " + ex.getMessage());
            getLogger().severe("Build height restrictions above vanilla height are NOT active until config.yml is fixed and the server is restarted.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        Bukkit.getPluginManager().registerEvents(this, this);
        DatapackSyncResult syncResult = applyDatapackChanges(settings, true);
        recordDatapackSyncResult(syncResult);
        logLightingDiagnosticsOnEnable(syncResult);
        MetricsBootstrap.start(this);
    }

    @Override
    public void onDisable() {
        lastDeniedNoticeAt.clear();
        relightingWorlds.clear();
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        lastDeniedNoticeAt.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        PluginSettings current = settings;
        World world = event.getBlockPlaced().getWorld();
        RestrictionRule rule = current.restrictions().forWorld(world);
        if (!rule.blockPlace()) {
            return;
        }

        int highestY = event.getBlockPlaced().getY();
        if (event instanceof BlockMultiPlaceEvent multiPlaceEvent) {
            for (BlockState state : multiPlaceEvent.getReplacedBlockStates()) {
                if (state.getY() > highestY) {
                    highestY = state.getY();
                }
            }
        }

        AccessDecision decision = evaluatePlayerAccess(current, event.getPlayer(), world, highestY);
        if (decision != AccessDecision.ALLOWED) {
            notifyDenied(current, event.getPlayer(), world, decision, DenyReason.BUILD);
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        PluginSettings current = settings;
        World world = event.getBlock().getWorld();
        RestrictionRule rule = current.restrictions().forWorld(world);
        if (!rule.blockBreak()) {
            return;
        }

        AccessDecision decision = evaluatePlayerAccess(current, event.getPlayer(), world, event.getBlock().getY());
        if (decision != AccessDecision.ALLOWED) {
            notifyDenied(current, event.getPlayer(), world, decision, DenyReason.BREAK);
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent event) {
        PluginSettings current = settings;
        World world = event.getBlockClicked().getWorld();
        RestrictionRule rule = current.restrictions().forWorld(world);
        if (!rule.buckets()) {
            return;
        }

        int targetY = event.getBlockClicked().getRelative(event.getBlockFace()).getY();
        AccessDecision decision = evaluatePlayerAccess(current, event.getPlayer(), world, targetY);
        if (decision != AccessDecision.ALLOWED) {
            notifyDenied(current, event.getPlayer(), world, decision, DenyReason.BUILD);
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        if (shouldBlockPiston(event.getBlock(), event.getDirection(), event.getBlocks(), true)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (shouldBlockPiston(event.getBlock(), event.getDirection(), event.getBlocks(), false)) {
            event.setCancelled(true);
        }
    }

    private boolean shouldBlockPiston(Block piston, BlockFace direction, List<Block> movedBlocks, boolean extending) {
        PluginSettings current = settings;
        World world = piston.getWorld();
        RestrictionRule rule = current.restrictions().forWorld(world);
        if (!rule.pistons()) {
            return false;
        }

        int targetMaxY = current.targetMaxYForWorld(world);
        boolean pistonBelowVanilla = rule.enabled() && piston.getY() <= rule.vanillaMaxY();
        if (extending) {
            int headY = piston.getRelative(direction).getY();
            if (headY > targetMaxY || (pistonBelowVanilla && headY > rule.vanillaMaxY())) {
                return true;
            }
        }
        for (Block moved : movedBlocks) {
            if (pistonBelowVanilla && moved.getY() > rule.vanillaMaxY()) {
                return true;
            }
            int destY = moved.getRelative(direction).getY();
            if (destY > targetMaxY || (pistonBelowVanilla && destY > rule.vanillaMaxY())) {
                return true;
            }
        }
        return false;
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockDispense(BlockDispenseEvent event) {
        PluginSettings current = settings;
        Block dispenser = event.getBlock();
        World world = dispenser.getWorld();
        RestrictionRule rule = current.restrictions().forWorld(world);
        if (!rule.dispensers()) {
            return;
        }

        if (!(dispenser.getBlockData() instanceof Directional directional)) {
            return;
        }
        int targetY = dispenser.getRelative(directional.getFacing()).getY();
        int targetMaxY = current.targetMaxYForWorld(world);
        if (targetY > targetMaxY || (rule.enabled() && dispenser.getY() <= rule.vanillaMaxY() && targetY > rule.vanillaMaxY())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onStructureGrow(StructureGrowEvent event) {
        PluginSettings current = settings;
        World world = event.getWorld();
        RestrictionRule rule = current.restrictions().forWorld(world);
        if (!rule.growth()) {
            return;
        }

        int targetMaxY = current.targetMaxYForWorld(world);
        int highestY = Integer.MIN_VALUE;
        for (BlockState state : event.getBlocks()) {
            if (state.getY() > highestY) {
                highestY = state.getY();
            }
        }
        if (highestY == Integer.MIN_VALUE) {
            return;
        }
        if (highestY > targetMaxY) {
            event.setCancelled(true);
            return;
        }
        if (!rule.enabled() || highestY <= rule.vanillaMaxY()) {
            return;
        }
        Player player = event.getPlayer();
        if (player != null) {
            AccessDecision decision = evaluatePlayerAccess(current, player, world, highestY);
            if (decision != AccessDecision.ALLOWED) {
                notifyDenied(current, player, world, decision, DenyReason.BUILD);
                event.setCancelled(true);
            }
        } else if (event.getLocation().getBlockY() <= rule.vanillaMaxY()) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockGrow(BlockGrowEvent event) {
        int targetY = event.getBlock().getY();
        Material existingType = event.getBlock().getType();
        Material newType = event.getNewState().getType();
        boolean horizontalFruit = newType == Material.PUMPKIN || newType == Material.MELON;
        boolean growsIntoEmpty = existingType.isAir() || existingType == Material.WATER;
        int sourceY = (growsIntoEmpty && !horizontalFruit) ? targetY - 1 : targetY;
        if (shouldBlockGrowth(event.getBlock().getWorld(), sourceY, targetY)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockSpread(BlockSpreadEvent event) {
        if (shouldBlockGrowth(event.getBlock().getWorld(), event.getSource().getY(), event.getBlock().getY())) {
            event.setCancelled(true);
        }
    }

    private boolean shouldBlockGrowth(World world, int sourceY, int targetY) {
        PluginSettings current = settings;
        RestrictionRule rule = current.restrictions().forWorld(world);
        if (!rule.growth()) {
            return false;
        }
        int targetMaxY = current.targetMaxYForWorld(world);
        if (targetY > targetMaxY) {
            return true;
        }
        return rule.enabled() && sourceY <= rule.vanillaMaxY() && targetY > rule.vanillaMaxY();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!command.getName().equalsIgnoreCase("worldheightlimit")
            && !command.getName().equalsIgnoreCase("highbuildlimit")
            && !command.getName().equalsIgnoreCase("whl")) {
            return false;
        }

        if (args.length == 0 || args[0].equalsIgnoreCase("help")) {
            sendHelp(sender, label);
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        return switch (sub) {
            case "reload" -> handleReload(sender);
            case "status" -> handleStatus(sender);
            case "debug" -> handleDebug(sender, args);
            case "worlds" -> handleWorlds(sender);
            case "set" -> handleSet(sender, label, args);
            case "relight" -> handleRelight(sender, label, args);
            default -> {
                sendMessage(sender, "<yellow>Usage: /" + label + " <reload|status|debug|worlds|set|relight|help>");
                yield true;
            }
        };
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        PluginSettings current = settings;
        if (current == null) {
            return Collections.emptyList();
        }

        if (args.length == 1) {
            List<String> subs = new ArrayList<>();
            subs.add("help");
            if (sender.hasPermission(current.messages().statusPermission())) {
                subs.add("status");
                subs.add("debug");
                subs.add("worlds");
            }
            if (sender.hasPermission(current.messages().reloadPermission())) {
                subs.add("reload");
            }
            if (sender.hasPermission(current.messages().setPermission())) {
                subs.add("set");
            }
            if (sender.hasPermission(current.messages().relightPermission())) {
                subs.add("relight");
            }
            return filterPrefix(subs, args[0]);
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("set") && sender.hasPermission(current.messages().setPermission())) {
            if (args.length == 2) {
                return filterPrefix(List.of("all", "overworld", "nether", "end", "511", "1023", "2031"), args[1]);
            }
            if (args.length == 3) {
                if (isDimensionScope(args[1])) {
                    return filterPrefix(List.of("319", "511", "1023", "2031"), args[2]);
                }
                return filterPrefix(List.of("confirm"), args[2]);
            }
            if (args.length == 4 && isDimensionScope(args[1])) {
                return filterPrefix(List.of("confirm"), args[3]);
            }
        }

        if (sub.equals("debug") && args.length == 2 && sender.hasPermission(current.messages().statusPermission())) {
            List<String> worlds = new ArrayList<>();
            for (World world : Bukkit.getWorlds()) {
                worlds.add(world.getName());
            }
            return filterPrefix(worlds, args[1]);
        }

        if (sub.equals("relight") && args.length == 2 && sender.hasPermission(current.messages().relightPermission())) {
            List<String> options = new ArrayList<>();
            if (sender instanceof Player) {
                options.addAll(List.of("8", "16", "32", "all"));
            } else {
                options.add("all");
            }
            for (World world : Bukkit.getWorlds()) {
                options.add(world.getName());
            }
            return filterPrefix(options, args[1]);
        }

        return Collections.emptyList();
    }

    private List<String> filterPrefix(List<String> candidates, String prefix) {
        String lower = prefix.toLowerCase(Locale.ROOT);
        List<String> matches = new ArrayList<>();
        for (String candidate : candidates) {
            if (candidate.toLowerCase(Locale.ROOT).startsWith(lower)) {
                matches.add(candidate);
            }
        }
        return matches;
    }

    private boolean isDimensionScope(String raw) {
        String lower = raw.toLowerCase(Locale.ROOT);
        return lower.equals("all") || lower.equals("overworld") || lower.equals("nether") || lower.equals("end");
    }

    private boolean handleReload(CommandSender sender) {
        PluginSettings current = settings;
        if (!sender.hasPermission(current.messages().reloadPermission())) {
            sendMessage(sender, current.messages().noPermissionMessage());
            return true;
        }

        YamlConfiguration probe;
        try {
            probe = loadValidatedConfigFile();
        } catch (IOException | InvalidConfigurationException ex) {
            sendMessage(sender, "<red>Config reload failed (invalid YAML): " + ex.getMessage());
            return true;
        }

        PluginSettings reloaded;
        try {
            reloaded = reloadPluginSettings(probe, current.compatibilityProfile());
        } catch (IllegalArgumentException ex) {
            sendMessage(sender, "<red>Config reload failed: " + ex.getMessage());
            return true;
        }

        reloadConfig();
        settings = reloaded;
        DatapackSyncResult syncResult = applyDatapackChanges(reloaded, false);
        recordDatapackSyncResult(syncResult);
        sendMessage(sender, reloaded.messages().reloadSuccessMessage());
        if (syncResult == DatapackSyncResult.FAILED) {
            sendMessage(sender, "<red>Failed to write datapack files. Check the server log for I/O errors.");
        } else if (syncResult == DatapackSyncResult.UPDATED) {
            sendMessage(sender, reloaded.messages().restartRequiredMessage());
        } else {
            sendMessage(sender, reloaded.messages().reloadNoDatapackChangesMessage());
        }
        return true;
    }

    private boolean handleSet(CommandSender sender, String label, String[] args) {
        PluginSettings current = settings;
        if (!sender.hasPermission(current.messages().setPermission())) {
            sendMessage(sender, current.messages().noPermissionMessage());
            return true;
        }

        String scope;
        String valueArg;
        boolean confirmed;

        if (args.length >= 2 && isDimensionScope(args[1])) {
            if (args.length != 3 && args.length != 4) {
                sendMessage(sender, "<yellow>Usage: /" + label + " set [all|overworld|nether|end] <maxY> [confirm]");
                return true;
            }
            scope = args[1].toLowerCase(Locale.ROOT);
            valueArg = args[2];
            confirmed = args.length == 4 && args[3].equalsIgnoreCase("confirm");
            if (args.length == 4 && !confirmed) {
                sendMessage(sender, "<yellow>Usage: /" + label + " set [all|overworld|nether|end] <maxY> [confirm]");
                return true;
            }
        } else {
            if (args.length != 2 && args.length != 3) {
                sendMessage(sender, "<yellow>Usage: /" + label + " set [all|overworld|nether|end] <maxY> [confirm]");
                return true;
            }
            scope = "all";
            valueArg = args[1];
            confirmed = args.length == 3 && args[2].equalsIgnoreCase("confirm");
            if (args.length == 3 && !confirmed) {
                sendMessage(sender, "<yellow>Usage: /" + label + " set [all|overworld|nether|end] <maxY> [confirm]");
                return true;
            }
        }

        Integer newMaxY = parseInt(sender, valueArg);
        if (newMaxY == null) {
            return true;
        }

        int minAllowed = scope.equals("nether") || scope.equals("end")
            ? 255
            : current.compatibilityProfile().minAllowedTargetY();
        if (newMaxY < minAllowed || newMaxY > DimensionSpec.MAX_TARGET_Y) {
            sendMessage(sender, "<red>Target max Y for " + scope + " must be between " + minAllowed + " and " + DimensionSpec.MAX_TARGET_Y + ".");
            return true;
        }

        int previousMaxY = switch (scope) {
            case "overworld" -> current.overworld().targetMaxY();
            case "nether" -> current.nether().targetMaxY();
            case "end" -> current.end().targetMaxY();
            default -> current.targetMaxY();
        };

        boolean lowering = newMaxY < previousMaxY;
        if (lowering && !confirmed) {
            sendMessage(sender, "<red>Refusing to lower " + scope + " height from " + previousMaxY + " to " + newMaxY + ".");
            sendMessage(sender, "<yellow>Lowering a live world can hide or damage blocks above the new limit.");
            String confirmCmd = scope.equals("all")
                ? "/" + label + " set " + newMaxY + " confirm"
                : "/" + label + " set " + scope + " " + newMaxY + " confirm";
            sendMessage(sender, "<yellow>Back up your world and run <white>" + confirmCmd + "</white> to confirm.");
            return true;
        }

        String configPath = scope.equals("all") ? "target-max-y" : "dimensions." + scope + ".target-max-y";
        Object previousRaw = getConfig().get(configPath);
        getConfig().set(configPath, newMaxY);

        PluginSettings updated;
        try {
            updated = reloadPluginSettings(getConfig(), current.compatibilityProfile());
        } catch (IllegalArgumentException ex) {
            getConfig().set(configPath, previousRaw);
            sendMessage(sender, "<red>Could not apply height: " + ex.getMessage());
            return true;
        }

        saveConfig();
        settings = updated;
        DatapackSyncResult syncResult = applyDatapackChanges(updated, false);
        recordDatapackSyncResult(syncResult);

        sendMessage(sender, "<green>Updated " + scope + " target max Y to <white>" + newMaxY + "</white>.");
        if (lowering) {
            sendMessage(sender, "<yellow>Height was lowered. Blocks above the new limit may become inaccessible after restart.");
        }
        DimensionSpec preview = switch (scope) {
            case "nether" -> updated.nether();
            case "end" -> updated.end();
            default -> updated.overworld();
        };
        if (preview.enabled()) {
            sendMessage(sender, "<gray>Effective datapack max Y:</gray> <white>" + preview.effectiveMaxY() + " (height " + preview.height() + ")");
        }
        if (syncResult == DatapackSyncResult.FAILED) {
            sendMessage(sender, "<red>Failed to write datapack files. Check the server log for I/O errors.");
        } else if (syncResult == DatapackSyncResult.UPDATED) {
            sendMessage(sender, updated.messages().restartRequiredMessage());
        } else {
            sendMessage(sender, "<yellow>Datapack files already matched this height. Restart is still required if the world is not using it yet.");
        }
        return true;
    }

    private boolean handleStatus(CommandSender sender) {
        PluginSettings current = settings;
        if (!sender.hasPermission(current.messages().statusPermission())) {
            sendMessage(sender, current.messages().noPermissionMessage());
            return true;
        }

        sendMessage(sender, "<gold><bold>WorldHeightLimit status");
        sendMessage(sender, "<gray>Plugin version:</gray> <white>" + getDescription().getVersion());
        sendMessage(sender, "<gray>Server version:</gray> <white>" + resolveMinecraftVersion());
        sendMessage(sender, "<gray>Compatibility profile:</gray> <white>" + current.compatibilityProfile().displayName());
        sendMessage(sender, "<gray>Global target max Y:</gray> <white>" + current.targetMaxY());
        sendMessage(sender, describeDimension("Overworld", current.overworld()));
        sendMessage(sender, describeDimension("Nether", current.nether()));
        sendMessage(sender, describeDimension("End", current.end()));
        sendMessage(sender, "<gray>Bypass permission:</gray> <white>" + current.messages().bypassPermission());
        if (!current.messages().limitPermissionPrefix().isEmpty()) {
            sendMessage(sender, "<gray>Tiered limit prefix:</gray> <white>" + current.messages().limitPermissionPrefix() + ".<Y>");
        }
        sendMessage(sender, "<gray>Notification mode:</gray> <white>" + current.messages().notificationMode().name()
            + " (" + current.messages().notificationCooldownMillis() + " ms)");
        sendMessage(sender, describeRestriction("Overworld", current.restrictions().overworld()));
        sendMessage(sender, describeRestriction("Nether", current.restrictions().nether()));
        sendMessage(sender, describeRestriction("End", current.restrictions().end()));
        if (datapackUpdatedThisSession) {
            sendMessage(sender, "<yellow>Pending restart: datapack files were updated during this session.");
        }
        sendMessage(sender, "<yellow>Datapack height changes require a full server restart to take effect.");
        return true;
    }

    private String describeDimension(String name, DimensionSpec spec) {
        if (!spec.enabled()) {
            return "<gray>" + name + " datapack:</gray> <white>disabled";
        }
        return "<gray>" + name + " datapack:</gray> <white>target=" + spec.targetMaxY()
            + ", effective=" + spec.effectiveMaxY()
            + " (minY=" + spec.minY() + ", height=" + spec.height() + ")";
    }

    private boolean handleDebug(CommandSender sender, String[] args) {
        PluginSettings current = settings;
        if (!sender.hasPermission(current.messages().statusPermission())) {
            sendMessage(sender, current.messages().noPermissionMessage());
            return true;
        }

        World world;
        if (args.length >= 2) {
            world = findLoadedWorld(args[1]);
            if (world == null) {
                sendMessage(sender, "<red>Unknown loaded world: <white>" + args[1] + "</white>");
                return true;
            }
        } else {
            world = resolveWorld(sender);
            if (world == null) {
                sendMessage(sender, "<red>No loaded worlds were found.");
                return true;
            }
        }

        DimensionSpec dimension = current.dimensionForWorld(world);
        RestrictionRule rule = current.restrictions().forWorld(world);
        int loadedMinY = world.getMinHeight();
        int loadedMaxY = getWorldMaxYInclusive(world);
        boolean datapackOnDisk = isDatapackOnDisk(world, dimension);
        LoadedAmbientLightState ambientLightState = inspectLoadedDimensionLighting(world);
        List<String> otherMissingAmbient = new ArrayList<>();
        for (World other : Bukkit.getWorlds()) {
            if (!other.equals(world) && inspectLoadedDimensionLighting(other) == LoadedAmbientLightState.MISSING) {
                otherMissingAmbient.add(other.getName());
            }
        }
        boolean heightApplied = dimension.enabled()
            ? loadedMinY == dimension.minY() && loadedMaxY == dimension.effectiveMaxY()
            : !isExpandedBeyondVanilla(world, current.compatibilityProfile());

        String status;
        if (lastDatapackSyncFailed) {
            status = "<red>Datapack write failed (check server logs)";
        } else if (ambientLightState == LoadedAmbientLightState.MISSING) {
            status = datapackUpdatedThisSession
                ? "<red>Restart required (loaded dimension is missing ambient_light_color; older or incomplete datapack still active in memory)"
                : "<red>Loaded dimension is missing ambient_light_color (check for conflicting datapacks and restart)";
        } else if (!otherMissingAmbient.isEmpty()) {
            status = "<red>Restart required (other loaded world(s) " + otherMissingAmbient + " are missing ambient_light_color)";
        } else if (dimension.enabled() && !datapackOnDisk) {
            status = "<red>Datapack missing";
        } else if (!dimension.enabled() && datapackOnDisk) {
            status = "<yellow>Disabled dimension JSON still on disk (run /whl reload and restart)";
        } else if (datapackUpdatedThisSession) {
            status = "<yellow>Restart required (datapack files were updated this session; fully restart the server to load them)";
        } else if (!heightApplied) {
            String expectedRange = dimension.enabled()
                ? dimension.minY() + " to " + dimension.effectiveMaxY()
                : "vanilla (datapack disabled)";
            status = "<yellow>Restart required (loaded=" + loadedMinY + " to " + loadedMaxY + ", expected=" + expectedRange + ")";
        } else {
            status = "<green>OK";
        }

        String ambientDisplay = switch (ambientLightState) {
            case PRESENT -> "<green>present";
            case MISSING -> "<red>MISSING (restart required)";
            case NOT_APPLICABLE -> "<gray>n/a";
        };
        String datapackDiskDisplay = dimension.enabled()
            ? (datapackOnDisk ? "present" : "missing")
            : (datapackOnDisk ? "present (stale)" : "disabled");

        sendMessage(sender, "<gold><bold>World Height Limit Info");
        sendMessage(sender, "");
        sendMessage(sender, "<gray>Server:</gray> <white>" + getServerDisplayName());
        sendMessage(sender, "<gray>Plugin version:</gray> <white>" + getDescription().getVersion());
        sendMessage(sender, "<gray>World:</gray> <white>" + world.getName());
        sendMessage(sender, "");
        sendMessage(sender, "<gray>Configured target max Y:</gray> <white>" + current.targetMaxYForWorld(world));
        sendMessage(sender, "<gray>Datapack effective max Y:</gray> <white>" + (dimension.enabled() ? dimension.effectiveMaxY() : "disabled"));
        sendMessage(sender, "<gray>Loaded world height range:</gray> <white>" + loadedMinY + " to " + loadedMaxY);
        sendMessage(sender, "<gray>Datapack total height:</gray> <white>" + (dimension.enabled() ? dimension.height() : "disabled"));
        sendMessage(sender, "<gray>Loaded ambient light:</gray> " + ambientDisplay);
        sendMessage(sender, "");
        sendMessage(sender, "<gray>Vanilla player limit:</gray> <white>" + (rule.enabled() ? "enabled (Y=" + rule.vanillaMaxY() + ")" : "disabled"));
        sendMessage(sender, "<gray>Bypass permission:</gray> <white>" + current.messages().bypassPermission());
        sendMessage(sender, "");
        sendMessage(sender, "<gray>Datapack on disk:</gray> <white>" + datapackDiskDisplay);
        sendMessage(sender, "<gray>Dimension:</gray> <white>" + getDimensionName(world));
        sendMessage(sender, "<gray>Status:</gray> " + status);
        return true;
    }

    private boolean handleWorlds(CommandSender sender) {
        PluginSettings current = settings;
        if (!sender.hasPermission(current.messages().statusPermission())) {
            sendMessage(sender, current.messages().noPermissionMessage());
            return true;
        }

        if (Bukkit.getWorlds().isEmpty()) {
            sendMessage(sender, "<red>No loaded worlds were found.");
            return true;
        }

        sendMessage(sender, "<gold><bold>Loaded worlds");
        for (World world : Bukkit.getWorlds()) {
            sendMessage(sender, "<gray>" + world.getName() + ":</gray> <white>" + world.getMinHeight() + " to " + getWorldMaxYInclusive(world));
        }
        return true;
    }

    private String describeRestriction(String name, RestrictionRule rule) {
        return "<gray>" + name + ":</gray> <white>enabled=" + rule.enabled()
            + ", maxY=" + rule.vanillaMaxY()
            + ", place=" + rule.blockPlace()
            + ", break=" + rule.blockBreak()
            + ", buckets=" + rule.buckets()
            + ", pistons=" + rule.pistons()
            + ", dispensers=" + rule.dispensers()
            + ", growth=" + rule.growth() + "</white>";
    }

    private void sendHelp(CommandSender sender, String label) {
        sendMessage(sender, "<gold><bold>WorldHeightLimit");
        sendMessage(sender, "<yellow>/" + label + " status <gray>- show current settings");
        sendMessage(sender, "<yellow>/" + label + " debug [world] <gray>- show detailed world height and lighting diagnostics");
        sendMessage(sender, "<yellow>/" + label + " worlds <gray>- list loaded world height ranges");
        sendMessage(sender, "<yellow>/" + label + " set [all|overworld|nether|end] <maxY> [confirm] <gray>- change target height");
        sendMessage(sender, "<yellow>/" + label + " relight [radius|all|<world>] <gray>- recalculate lighting for currently loaded chunks only");
        sendMessage(sender, "<yellow>/" + label + " reload <gray>- reload config and sync datapack files");
        sendMessage(sender, "<yellow>/" + label + " help <gray>- show this help");
    }

    private PluginSettings reloadPluginSettings(FileConfiguration config, CompatibilityProfile compatibilityProfile) {
        PluginMessages messages = loadMessages(config);

        int globalTargetMaxY = config.getInt("target-max-y", DimensionSpec.MAX_TARGET_Y);
        int minGlobalTarget = compatibilityProfile.minAllowedTargetY();
        if (globalTargetMaxY < minGlobalTarget || globalTargetMaxY > DimensionSpec.MAX_TARGET_Y) {
            throw new IllegalArgumentException("target-max-y must be between " + minGlobalTarget + " and " + DimensionSpec.MAX_TARGET_Y + ".");
        }

        DimensionSpec overworld = loadDimensionSpec(config, "overworld", globalTargetMaxY, compatibilityProfile.defaultOverworldMinY(), 2096, true);
        DimensionSpec nether = loadDimensionSpec(config, "nether", globalTargetMaxY, 0, 2032, false);
        DimensionSpec end = loadDimensionSpec(config, "end", globalTargetMaxY, 0, 2032, false);

        RestrictionSettings restrictions = loadRestrictions(config, compatibilityProfile);
        Map<String, Integer> worldTargetOverrides = loadWorldTargetOverrides(config);
        lastDeniedNoticeAt.clear();

        return new PluginSettings(
            globalTargetMaxY,
            overworld,
            nether,
            end,
            restrictions,
            worldTargetOverrides,
            messages,
            compatibilityProfile
        );
    }

    private PluginMessages loadMessages(FileConfiguration config) {
        String bypassPermission = config.getString("bypass-permission", DEFAULT_BYPASS_PERMISSION);
        String reloadPermission = config.getString("reload-permission", DEFAULT_RELOAD_PERMISSION);
        String statusPermission = config.getString("status-permission", DEFAULT_STATUS_PERMISSION);
        String setPermission = config.getString("set-permission", config.contains("reload-permission") ? reloadPermission : DEFAULT_SET_PERMISSION);
        String relightPermission = config.getString("relight-permission", DEFAULT_RELIGHT_PERMISSION);
        String limitPermissionPrefix = config.getString("limit-permission-prefix", DEFAULT_LIMIT_PERMISSION_PREFIX);

        String deniedBuild = config.getString("messages.denied-build", "<red>Only admins can build above the normal height limit.");
        String deniedBreak = config.getString("messages.denied-break", "<red>Only admins can break blocks above the normal height limit.");
        String deniedTargetMax = config.getString("messages.denied-target-max", "<red>You reached the configured world height limit (<white><max></white>).");
        String noPermission = config.getString("messages.no-permission", "<red>You do not have permission to use this command.");
        String reloadSuccess = config.getString("messages.reload-success", "<green>WorldHeightLimit config reloaded.");
        String reloadNoDatapackChanges = config.getString("messages.reload-no-datapack-changes", "<yellow>Player restrictions were updated. World height changes still need a full restart.");
        String restartRequired = config.getString("messages.restart-required", "<yellow>Datapack files changed. Fully restart the server to apply world height changes.");
        String invalidNumber = config.getString("messages.invalid-number", "<red>Invalid number: <white><input></white>");

        NotificationMode mode = NotificationMode.fromString(config.getString("messages.notification-mode", "CHAT"));
        long cooldownMillis = config.getLong("messages.notification-cooldown-millis", 1500L);
        if (cooldownMillis < 0L) {
            throw new IllegalArgumentException("messages.notification-cooldown-millis must be 0 or greater.");
        }

        return new PluginMessages(
            bypassPermission,
            reloadPermission,
            statusPermission,
            setPermission,
            relightPermission,
            limitPermissionPrefix == null ? "" : limitPermissionPrefix.trim(),
            deniedBuild,
            deniedBreak,
            deniedTargetMax,
            noPermission,
            reloadSuccess,
            reloadNoDatapackChanges,
            restartRequired,
            invalidNumber,
            mode,
            cooldownMillis
        );
    }

    private RestrictionSettings loadRestrictions(FileConfiguration config, CompatibilityProfile profile) {
        ConfigurationSection root = config.getConfigurationSection("build-restrictions");
        RestrictionRule overworld = loadRestrictionRule(root, "overworld", profile.defaultOverworldVanillaMaxY());
        RestrictionRule nether = loadRestrictionRule(root, "nether", 255);
        RestrictionRule end = loadRestrictionRule(root, "end", 255);

        Map<String, RestrictionRule> overrides = new LinkedHashMap<>();
        ConfigurationSection overrideRoot = config.getConfigurationSection("world-overrides");
        if (overrideRoot != null) {
            for (String worldName : overrideRoot.getKeys(false)) {
                ConfigurationSection sec = overrideRoot.getConfigurationSection(worldName);
                if (sec == null) {
                    continue;
                }
                overrides.put(worldName.toLowerCase(Locale.ROOT), parseRestrictionSection(sec, profile.defaultOverworldVanillaMaxY()));
            }
        }
        return new RestrictionSettings(overworld, nether, end, overrides);
    }

    private Map<String, Integer> loadWorldTargetOverrides(FileConfiguration config) {
        Map<String, Integer> overrides = new LinkedHashMap<>();
        ConfigurationSection overrideRoot = config.getConfigurationSection("world-overrides");
        if (overrideRoot != null) {
            for (String worldName : overrideRoot.getKeys(false)) {
                ConfigurationSection sec = overrideRoot.getConfigurationSection(worldName);
                if (sec != null && sec.isInt("target-max-y")) {
                    int target = sec.getInt("target-max-y");
                    if (target > DimensionSpec.MAX_TARGET_Y) {
                        throw new IllegalArgumentException("world-overrides." + worldName + ".target-max-y cannot exceed " + DimensionSpec.MAX_TARGET_Y + ".");
                    }
                    overrides.put(worldName.toLowerCase(Locale.ROOT), target);
                }
            }
        }
        return overrides;
    }

    private RestrictionRule loadRestrictionRule(ConfigurationSection root, String key, int defaultVanillaMaxY) {
        ConfigurationSection section = root != null ? root.getConfigurationSection(key) : null;
        if (section == null) {
            return new RestrictionRule(true, defaultVanillaMaxY, true, true, true, true, true, true);
        }
        return parseRestrictionSection(section, defaultVanillaMaxY);
    }

    private RestrictionRule parseRestrictionSection(ConfigurationSection section, int defaultVanillaMaxY) {
        boolean enabled = section.getBoolean("enabled", true);
        int vanillaMaxY = section.getInt("vanilla-max-y", defaultVanillaMaxY);
        boolean blockPlace = section.getBoolean("block-place", true);
        boolean blockBreak = section.getBoolean("block-break", true);
        boolean buckets = section.getBoolean("buckets", true);
        boolean pistons = section.getBoolean("pistons", true);
        boolean dispensers = section.getBoolean("dispensers", true);
        boolean growth = section.getBoolean("growth", true);
        return new RestrictionRule(enabled, vanillaMaxY, blockPlace, blockBreak, buckets, pistons, dispensers, growth);
    }

    private DimensionSpec loadDimensionSpec(
        FileConfiguration config,
        String key,
        int globalTargetMaxY,
        int defaultMinY,
        int defaultLogicalHeight,
        boolean supportsCloudHeight
    ) {
        ConfigurationSection section = config.getConfigurationSection("dimensions." + key);
        boolean enabled = section == null || section.getBoolean("enabled", true);
        int minY = section != null ? section.getInt("min-y", defaultMinY) : defaultMinY;
        int dimTargetMaxY = section != null && section.isInt("target-max-y")
            ? section.getInt("target-max-y")
            : globalTargetMaxY;
        int configuredLogicalHeight = section != null ? section.getInt("logical-height", defaultLogicalHeight) : defaultLogicalHeight;
        Double cloudHeight = null;
        if (supportsCloudHeight) {
            cloudHeight = section != null && section.contains("cloud-height")
                ? Double.valueOf(section.getDouble("cloud-height"))
                : Double.valueOf(192.33);
        }

        return DimensionSpec.create("dimensions." + key, enabled, minY, dimTargetMaxY, configuredLogicalHeight, cloudHeight);
    }

    private AccessDecision evaluatePlayerAccess(PluginSettings current, Player player, World world, int y) {
        RestrictionRule rule = current.restrictions().forWorld(world);
        int targetMaxY = current.targetMaxYForWorld(world);
        if (y > targetMaxY) {
            return AccessDecision.DENIED_TARGET_MAX_Y;
        }
        if (!rule.enabled() || y <= rule.vanillaMaxY()) {
            return AccessDecision.ALLOWED;
        }
        boolean hasBypass = player.hasPermission(current.messages().bypassPermission());
        Integer tieredLimit = null;
        if (!hasBypass && !current.messages().limitPermissionPrefix().isEmpty()) {
            List<String> granted = new ArrayList<>();
            for (PermissionAttachmentInfo info : player.getEffectivePermissions()) {
                if (info.getValue()) {
                    granted.add(info.getPermission());
                }
            }
            tieredLimit = HeightLimitMath.resolveHighestTieredLimit(granted, current.messages().limitPermissionPrefix());
        }
        return HeightLimitMath.evaluateAccess(rule.enabled(), y, rule.vanillaMaxY(), targetMaxY, hasBypass, tieredLimit);
    }

    private void notifyDenied(PluginSettings current, Player player, World world, AccessDecision decision, DenyReason denyReason) {
        long now = System.currentTimeMillis();
        long previous = lastDeniedNoticeAt.getOrDefault(player.getUniqueId(), 0L);
        if (now - previous < current.messages().notificationCooldownMillis()) {
            return;
        }
        lastDeniedNoticeAt.put(player.getUniqueId(), now);

        RestrictionRule rule = current.restrictions().forWorld(world);
        int targetMaxY = current.targetMaxYForWorld(world);
        String rawMessage;
        if (decision == AccessDecision.DENIED_TARGET_MAX_Y) {
            rawMessage = current.messages().deniedTargetMaxMessage();
        } else {
            rawMessage = denyReason == DenyReason.BREAK
                ? current.messages().deniedBreakMessage()
                : current.messages().deniedBuildMessage();
        }
        String message = formatMessage(rawMessage
            .replace("<max>", String.valueOf(targetMaxY))
            .replace("<limit>", String.valueOf(rule.vanillaMaxY())));

        switch (current.messages().notificationMode()) {
            case OFF -> {
            }
            case CHAT -> player.sendMessage(message);
            case ACTION_BAR -> sendActionBar(player, message);
            case TITLE -> player.sendTitle("", message, 0, 40, 10);
            case BOTH -> {
                player.sendMessage(message);
                sendActionBar(player, message);
            }
        }
    }

    private void sendMessage(CommandSender sender, String miniMessageText) {
        sender.sendMessage(formatMessage(miniMessageText));
    }

    private void sendActionBar(Player player, String message) {
        try {
            Object spigot = player.getClass().getMethod("spigot").invoke(player);
            Class<?> chatMessageTypeClass = Class.forName("net.md_5.bungee.api.ChatMessageType");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object actionBar = Enum.valueOf((Class<? extends Enum>) chatMessageTypeClass, "ACTION_BAR");
            Class<?> baseComponentClass = Class.forName("net.md_5.bungee.api.chat.BaseComponent");
            Class<?> textComponentClass = Class.forName("net.md_5.bungee.api.chat.TextComponent");
            Object component = textComponentClass.getConstructor(String.class).newInstance(message);
            Object components = Array.newInstance(baseComponentClass, 1);
            Array.set(components, 0, component);
            Method sendMessage = spigot.getClass().getMethod("sendMessage", chatMessageTypeClass, components.getClass());
            sendMessage.invoke(spigot, actionBar, components);
        } catch (ReflectiveOperationException | LinkageError ex) {
            player.sendMessage(message);
        }
    }

    private String formatMessage(String message) {
        return HeightLimitMath.formatMiniTags(message);
    }

    private boolean handleRelight(CommandSender sender, String label, String[] args) {
        PluginSettings current = settings;
        if (!sender.hasPermission(current.messages().relightPermission())) {
            sendMessage(sender, current.messages().noPermissionMessage());
            return true;
        }

        if (isFolia()) {
            sendMessage(sender, "<yellow>Global chunk relighting is not available on Folia.");
            sendMessage(sender, "<yellow>Fully restart the server onto 2.0.2+ first to restore dimension ambient lighting; for any isolated dark spots, trigger local light updates or relight a backup on Paper.");
            return true;
        }

        Player player = sender instanceof Player p ? p : null;
        List<World> targetWorlds = new ArrayList<>();
        Integer radius = null;

        if (args.length == 1) {
            if (player != null) {
                targetWorlds.add(player.getWorld());
                radius = DEFAULT_RELIGHT_RADIUS;
            } else {
                targetWorlds.addAll(Bukkit.getWorlds());
            }
        } else if (args.length == 2) {
            String arg = args[1];
            if (arg.equalsIgnoreCase("all")) {
                targetWorlds.addAll(Bukkit.getWorlds());
            } else {
                World world = findLoadedWorld(arg);
                if (world != null) {
                    targetWorlds.add(world);
                } else {
                    Integer parsed = tryParseInt(arg);
                    if (parsed != null) {
                        if (player == null) {
                            sendMessage(sender, "<yellow>Radius mode requires a player. From console, run /" + label + " relight [all|<world>].");
                            return true;
                        }
                        if (parsed < 0 || parsed > MAX_RELIGHT_RADIUS) {
                            sendMessage(sender, "<red>Relight radius must be between 0 and " + MAX_RELIGHT_RADIUS + ".");
                            return true;
                        }
                        targetWorlds.add(player.getWorld());
                        radius = parsed;
                    } else {
                        sendMessage(sender, "<red>Unknown loaded world: <white>" + arg + "</white>");
                        sendMessage(sender, "<yellow>Usage: /" + label + " relight [radius|all|<world>]");
                        return true;
                    }
                }
            }
        } else {
            sendMessage(sender, "<yellow>Usage: /" + label + " relight [radius|all|<world>]");
            return true;
        }

        if (targetWorlds.isEmpty()) {
            sendMessage(sender, "<red>No loaded worlds were found.");
            return true;
        }

        if (!isStarLightRelightSupported(targetWorlds.get(0))) {
            sendUnsupportedRelightMessage(sender);
            return true;
        }

        List<String> missingAmbientWorlds = new ArrayList<>();
        for (World world : targetWorlds) {
            if (inspectLoadedDimensionLighting(world) == LoadedAmbientLightState.MISSING) {
                missingAmbientWorlds.add(world.getName());
            }
        }
        if (!missingAmbientWorlds.isEmpty()) {
            sendMessage(sender, "<red>Refusing to relight while " + missingAmbientWorlds + " is missing ambient_light_color in memory (older or incomplete datapack still active).");
            sendMessage(sender, "<yellow>Perform ONE MORE full server restart first so Minecraft loads the fixed dimension lighting, then re-run <white>/" + label + " relight</white> if any dark chunks remain.");
            return true;
        }
        if (datapackUpdatedThisSession) {
            sendMessage(sender, "<yellow>Note: Datapack files changed this session. Fully restart the server so updated world height/lighting definitions take effect.");
        }

        int totalQueued = 0;
        for (World world : targetWorlds) {
            String worldName = world.getName();
            if (!relightingWorlds.add(worldName)) {
                sendMessage(sender, "<yellow>A relight is already running for <white>" + worldName + "</white>; skipping duplicate request.");
                continue;
            }

            boolean released = false;
            try {
                List<int[]> chunks = new ArrayList<>();
                if (radius != null && player != null) {
                    int centerX = player.getLocation().getBlockX() >> 4;
                    int centerZ = player.getLocation().getBlockZ() >> 4;
                    for (int dx = -radius; dx <= radius; dx++) {
                        for (int dz = -radius; dz <= radius; dz++) {
                            int cx = centerX + dx;
                            int cz = centerZ + dz;
                            if (world.isChunkLoaded(cx, cz)) {
                                chunks.add(new int[] { cx, cz });
                            }
                        }
                    }
                } else {
                    Chunk[] loadedChunks = world.getLoadedChunks();
                    if (loadedChunks.length > MAX_RELIGHT_CHUNKS_PER_WORLD) {
                        sendMessage(sender, "<yellow>Skipped <white>" + worldName + "</white>: " + loadedChunks.length
                            + " chunks loaded (exceeds safety cap " + MAX_RELIGHT_CHUNKS_PER_WORLD + "). Stand in affected areas and run <white>/" + label + " relight 16</white>.");
                        relightingWorlds.remove(worldName);
                        released = true;
                        continue;
                    }
                    for (Chunk loaded : loadedChunks) {
                        chunks.add(new int[] { loaded.getX(), loaded.getZ() });
                    }
                }

                if (chunks.isEmpty()) {
                    sendMessage(sender, "<gray>Skipped <white>" + worldName + "</white>: 0 loaded chunks.");
                    relightingWorlds.remove(worldName);
                    released = true;
                    continue;
                }

                int queued = relightLoadedChunks(world, chunks, completed -> {
                    relightingWorlds.remove(worldName);
                    if (completed <= 0 || !isEnabled()) {
                        return;
                    }
                    String doneMsg = "<green>Relit <white>" + completed + "</white> loaded chunks in <white>" + worldName + "</white> (no blocks modified).";
                    try {
                        Bukkit.getScheduler().runTask(this, () -> {
                            if (!(sender instanceof Player p) || p.isOnline()) {
                                sendMessage(sender, doneMsg);
                            } else {
                                getLogger().info("Relit " + completed + " loaded chunks in " + worldName + " (no blocks modified).");
                            }
                        });
                    } catch (RuntimeException ignored) {
                        // Plugin disabled concurrently during server shutdown.
                    }
                });
                if (queued > 0) {
                    totalQueued += queued;
                    String skippedNote = queued < chunks.size() ? " (" + (chunks.size() - queued) + " border/unlit skipped)" : "";
                    sendMessage(sender, "<gray>Queued safe relight for <white>" + queued + "</white> loaded chunks in <white>" + worldName + "</white>" + skippedNote + "...");
                } else {
                    relightingWorlds.remove(worldName);
                    released = true;
                    sendMessage(sender, "<gray>Skipped <white>" + worldName + "</white>: 0 loaded chunks were eligible for relighting.");
                }
            } catch (UnsupportedOperationException ex) {
                if (!released) {
                    relightingWorlds.remove(worldName);
                }
                sendUnsupportedRelightMessage(sender);
                return true;
            } catch (RuntimeException ex) {
                if (!released) {
                    relightingWorlds.remove(worldName);
                }
                getLogger().log(Level.WARNING, "Failed to relight chunks in " + worldName, ex);
                sendMessage(sender, "<red>Failed to relight chunks in " + worldName + ": " + ex.getMessage());
                continue;
            }
        }

        if (totalQueued == 0) {
            sendMessage(sender, "<yellow>No loaded chunks were eligible for relighting (unloaded chunks are skipped; stand in the affected area and re-run).");
        }
        return true;
    }

    private void sendUnsupportedRelightMessage(CommandSender sender) {
        if (isPaperServer()) {
            sendMessage(sender, "<yellow>Direct relight requires Paper/Purpur 1.21+. On older Paper builds, run <white>/paper fixlight</white> in-game as an operator.");
        } else {
            sendMessage(sender, "<yellow>Live StarLight relighting requires Paper or Purpur. On Spigot/Bukkit (not Paper 26.x), back up all worlds and start your Spigot or Vanilla server JAR once with <white>--forceUpgrade --eraseCache --nogui</white> (note: Multiverse worlds are not upgraded automatically).");
        }
    }

    private boolean isStarLightRelightSupported(World world) {
        try {
            Object serverLevel = world.getClass().getMethod("getHandle").invoke(world);
            Object chunkSource = serverLevel.getClass().getMethod("getChunkSource").invoke(serverLevel);
            Object lightEngine = chunkSource.getClass().getMethod("getLightEngine").invoke(chunkSource);
            Class.forName("net.minecraft.world.level.ChunkPos").getConstructor(int.class, int.class);
            lightEngine.getClass().getMethod("starlight$serverRelightChunks", Collection.class, Consumer.class, IntConsumer.class);
            return true;
        } catch (ReflectiveOperationException | LinkageError ex) {
            return false;
        }
    }

    private int relightLoadedChunks(World world, List<int[]> chunkCoords, IntConsumer onComplete) {
        try {
            Object serverLevel = world.getClass().getMethod("getHandle").invoke(world);
            Object chunkSource = serverLevel.getClass().getMethod("getChunkSource").invoke(serverLevel);
            Object lightEngine = chunkSource.getClass().getMethod("getLightEngine").invoke(chunkSource);
            Class<?> chunkPosClass = Class.forName("net.minecraft.world.level.ChunkPos");
            Constructor<?> chunkPosCtor = chunkPosClass.getConstructor(int.class, int.class);
            Method relightMethod = lightEngine.getClass().getMethod(
                "starlight$serverRelightChunks",
                Collection.class,
                Consumer.class,
                IntConsumer.class
            );

            List<Object> positions = new ArrayList<>(chunkCoords.size());
            for (int[] coord : chunkCoords) {
                positions.add(chunkPosCtor.newInstance(coord[0], coord[1]));
            }
            return (Integer) relightMethod.invoke(
                lightEngine,
                positions,
                (Consumer<Object>) ignored -> { },
                onComplete
            );
        } catch (InvocationTargetException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new RuntimeException("StarLight relight invocation failed.", cause != null ? cause : ex);
        } catch (ReflectiveOperationException | LinkageError ex) {
            throw new UnsupportedOperationException("StarLight relight API unavailable on this server.", ex);
        }
    }

    private boolean isFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException | LinkageError ex) {
            return false;
        }
    }

    private boolean isPaperServer() {
        try {
            Class.forName("io.papermc.paper.configuration.Configuration");
            return true;
        } catch (ClassNotFoundException | LinkageError ex) {
            try {
                Class.forName("com.destroystokyo.paper.PaperConfig");
                return true;
            } catch (ClassNotFoundException | LinkageError ignored) {
                return false;
            }
        }
    }

    private Integer tryParseInt(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private World findLoadedWorld(String name) {
        World exact = Bukkit.getWorld(name);
        if (exact != null) {
            return exact;
        }
        for (World world : Bukkit.getWorlds()) {
            if (world.getName().equalsIgnoreCase(name)) {
                return world;
            }
        }
        return null;
    }

    private YamlConfiguration loadValidatedConfigFile() throws IOException, InvalidConfigurationException {
        Path configPath = getDataFolder().toPath().resolve("config.yml");
        YamlConfiguration probe = new YamlConfiguration();
        if (Files.exists(configPath)) {
            probe.load(configPath.toFile());
        }
        try (InputStream defaultStream = getResource("config.yml")) {
            if (defaultStream != null) {
                YamlConfiguration defaults = YamlConfiguration.loadConfiguration(new InputStreamReader(defaultStream, StandardCharsets.UTF_8));
                probe.setDefaults(defaults);
            }
        }
        return probe;
    }

    private void recordDatapackSyncResult(DatapackSyncResult result) {
        if (result == DatapackSyncResult.UPDATED) {
            datapackUpdatedThisSession = true;
            lastDatapackSyncFailed = false;
        } else if (result == DatapackSyncResult.FAILED) {
            lastDatapackSyncFailed = true;
        } else {
            lastDatapackSyncFailed = false;
        }
    }

    private void logLightingDiagnosticsOnEnable(DatapackSyncResult syncResult) {
        List<String> brokenAmbientWorlds = new ArrayList<>();
        for (World world : Bukkit.getWorlds()) {
            if (inspectLoadedDimensionLighting(world) == LoadedAmbientLightState.MISSING) {
                brokenAmbientWorlds.add(world.getName());
            }
        }
        if (!brokenAmbientWorlds.isEmpty()) {
            String action = switch (syncResult) {
                case UPDATED -> "Updated datapack files have been written; perform ONE MORE full server restart to restore normal lighting without data loss.";
                case FAILED -> "Datapack sync failed (see error above); fix file permissions, run '/whl reload', and fully restart the server.";
                case UNCHANGED -> "Datapack files on disk were already up to date; check for conflicting datapacks overriding dimension_type and perform a full server restart.";
            };
            getLogger().warning(
                "Loaded world(s) " + brokenAmbientWorlds + " are missing minecraft:visual/ambient_light_color in memory "
                    + "(typically caused by an older or incomplete datapack still active before restart). " + action
            );
        }
        if (syncResult == DatapackSyncResult.UPDATED && hasExistingRegionFiles()) {
            getLogger().warning(
                "Existing region files were detected. Existing blocks are preserved; after restarting, run '/whl relight' "
                    + "(or '/paper fixlight' in-game on older Paper) if any existing chunks still show dark lighting artifacts."
            );
        }
    }

    private LoadedAmbientLightState inspectLoadedDimensionLighting(World world) {
        try {
            Class<?> envAttrsClass = Class.forName("net.minecraft.world.attribute.EnvironmentAttributes");
            Class<?> envAttrClass = Class.forName("net.minecraft.world.attribute.EnvironmentAttribute");
            Object ambientLightColor = envAttrsClass.getField("AMBIENT_LIGHT_COLOR").get(null);
            Object serverLevel = world.getClass().getMethod("getHandle").invoke(world);
            Object dimType = serverLevel.getClass().getMethod("dimensionType").invoke(serverLevel);
            Object attrs = dimType.getClass().getMethod("attributes").invoke(dimType);
            boolean present = (Boolean) attrs.getClass().getMethod("contains", envAttrClass).invoke(attrs, ambientLightColor);
            return present ? LoadedAmbientLightState.PRESENT : LoadedAmbientLightState.MISSING;
        } catch (InvocationTargetException ex) {
            getLogger().log(Level.WARNING, "Failed to inspect loaded ambient_light_color for world " + world.getName(), ex.getCause() != null ? ex.getCause() : ex);
            return LoadedAmbientLightState.NOT_APPLICABLE;
        } catch (ReflectiveOperationException | LinkageError ex) {
            return LoadedAmbientLightState.NOT_APPLICABLE;
        }
    }

    private boolean isExpandedBeyondVanilla(World world, CompatibilityProfile profile) {
        boolean netherOrEnd = world.getEnvironment() == World.Environment.NETHER || world.getEnvironment() == World.Environment.THE_END;
        int vanillaMinY = netherOrEnd ? 0 : profile.defaultOverworldMinY();
        int vanillaMaxY = netherOrEnd ? 255 : profile.defaultOverworldVanillaMaxY();
        return world.getMinHeight() != vanillaMinY || getWorldMaxYInclusive(world) != vanillaMaxY;
    }

    private boolean hasExistingRegionFiles() {
        Set<Path> candidateRegionDirs = new LinkedHashSet<>();
        for (Path saveRoot : discoverSaveRoots()) {
            candidateRegionDirs.add(saveRoot.resolve("region").toAbsolutePath().normalize());
            candidateRegionDirs.add(saveRoot.resolve("dimensions").resolve("minecraft").resolve("overworld").resolve("region").toAbsolutePath().normalize());
            candidateRegionDirs.add(saveRoot.resolve("dimensions").resolve("minecraft").resolve("the_nether").resolve("region").toAbsolutePath().normalize());
            candidateRegionDirs.add(saveRoot.resolve("dimensions").resolve("minecraft").resolve("the_end").resolve("region").toAbsolutePath().normalize());
        }
        for (World world : Bukkit.getWorlds()) {
            Path folder = world.getWorldFolder().toPath().toAbsolutePath().normalize();
            candidateRegionDirs.add(folder.resolve("region"));
            candidateRegionDirs.add(folder.resolve("DIM-1").resolve("region"));
            candidateRegionDirs.add(folder.resolve("DIM1").resolve("region"));
        }
        for (Path regionDir : candidateRegionDirs) {
            if (!Files.isDirectory(regionDir)) {
                continue;
            }
            try (Stream<Path> files = Files.list(regionDir)) {
                if (files.anyMatch(p -> p.getFileName().toString().endsWith(".mca"))) {
                    return true;
                }
            } catch (IOException ignored) {
            }
        }
        return false;
    }

    private World resolveWorld(CommandSender sender) {
        if (sender instanceof Player player) {
            return player.getWorld();
        }
        return Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().get(0);
    }

    private String getServerDisplayName() {
        return Bukkit.getName() + " " + resolveMinecraftVersion();
    }

    private String getDimensionName(World world) {
        return switch (world.getEnvironment()) {
            case NORMAL -> "overworld";
            case NETHER -> "the_nether";
            case THE_END -> "the_end";
            default -> world.getEnvironment().name().toLowerCase(Locale.ROOT);
        };
    }

    private int getWorldMaxYInclusive(World world) {
        return world.getMaxHeight() - 1;
    }

    private boolean isDatapackOnDisk(World world, DimensionSpec dimension) {
        Path primaryRoot = resolvePrimarySaveRoot(world);
        Path packRoot = primaryRoot.resolve("datapacks").resolve(PACK_NAME);
        String dimFile = switch (world.getEnvironment()) {
            case NETHER -> "the_nether.json";
            case THE_END -> "the_end.json";
            default -> "overworld.json";
        };
        Path dimJson = packRoot.resolve("data").resolve("minecraft").resolve("dimension_type").resolve(dimFile);
        if (!dimension.enabled()) {
            return Files.exists(dimJson);
        }
        return Files.exists(packRoot.resolve("pack.mcmeta")) && Files.exists(dimJson);
    }

    private String resolveMinecraftVersion() {
        try {
            Method method = Bukkit.class.getMethod("getMinecraftVersion");
            Object value = method.invoke(null);
            if (value instanceof String version && !version.isBlank()) {
                return version;
            }
        } catch (ReflectiveOperationException ignored) {
        }

        String bukkitVersion = Bukkit.getBukkitVersion();
        int dashIndex = bukkitVersion.indexOf('-');
        return dashIndex >= 0 ? bukkitVersion.substring(0, dashIndex) : bukkitVersion;
    }

    private Integer parseInt(CommandSender sender, String input) {
        try {
            return Integer.parseInt(input);
        } catch (NumberFormatException ex) {
            sendMessage(sender, settings.messages().invalidNumberMessage().replace("<input>", input));
            return null;
        }
    }

    private DatapackSyncResult applyDatapackChanges(PluginSettings current, boolean logNoChangesMessage) {
        Set<Path> saveRoots = discoverSaveRoots();
        if (saveRoots.isEmpty()) {
            getLogger().warning("No world save folders were found. Nothing to update.");
            return DatapackSyncResult.UNCHANGED;
        }

        boolean changedAny = false;
        boolean failedAny = false;
        for (Path saveRoot : saveRoots) {
            try {
                boolean changed = DatapackWriter.syncDatapack(
                    saveRoot,
                    PACK_NAME,
                    current.compatibilityProfile(),
                    current.overworld(),
                    current.nether(),
                    current.end()
                );
                if (changed) {
                    changedAny = true;
                    getLogger().info("Updated datapack in " + saveRoot);
                } else if (logNoChangesMessage) {
                    getLogger().info("Datapack is already up to date in " + saveRoot);
                }
            } catch (IOException ex) {
                failedAny = true;
                getLogger().log(Level.SEVERE, "Failed to write datapack into " + saveRoot, ex);
            }
        }

        if (failedAny) {
            return DatapackSyncResult.FAILED;
        }
        if (changedAny) {
            getLogger().warning("Build height files were created or changed. Fully restart the server to apply them.");
            return DatapackSyncResult.UPDATED;
        }
        if (logNoChangesMessage) {
            getLogger().info("No changes were needed. If you just installed the plugin, a normal server restart is still required.");
        }
        return DatapackSyncResult.UNCHANGED;
    }

    private Set<Path> discoverSaveRoots() {
        Set<Path> roots = new LinkedHashSet<>();
        List<World> worlds = Bukkit.getWorlds();
        if (worlds.isEmpty()) {
            return roots;
        }
        // Bukkit/Spigot/Paper/Folia load datapacks from the primary level-name world folder.
        World primary = worlds.get(0);
        for (World world : worlds) {
            if (world.getEnvironment() == World.Environment.NORMAL) {
                primary = world;
                break;
            }
        }
        roots.add(findSaveRoot(primary.getWorldFolder().toPath()));
        return roots;
    }

    private Path resolvePrimarySaveRoot(World fallback) {
        Set<Path> roots = discoverSaveRoots();
        return roots.isEmpty() ? findSaveRoot(fallback.getWorldFolder().toPath()) : roots.iterator().next();
    }

    private Path findSaveRoot(Path worldFolder) {
        Path normalized = worldFolder.toAbsolutePath().normalize();
        // Check the world folder itself first so parent directory names like /srv/dimensions/... never mislead discovery.
        if (Files.exists(normalized.resolve("level.dat"))) {
            return normalized;
        }
        // MC 26.3+ dimension layout: <saveRoot>/dimensions/<namespace>/<dimension>.
        Path namespaceDir = normalized.getParent();
        Path dimensionsDir = namespaceDir != null ? namespaceDir.getParent() : null;
        if (dimensionsDir != null
            && dimensionsDir.getFileName() != null
            && dimensionsDir.getFileName().toString().equals("dimensions")
            && dimensionsDir.getParent() != null) {
            return dimensionsDir.getParent();
        }
        return normalized;
    }

    private enum DatapackSyncResult {
        UNCHANGED,
        UPDATED,
        FAILED
    }

    private enum LoadedAmbientLightState {
        PRESENT,
        MISSING,
        NOT_APPLICABLE
    }

    private enum DenyReason {
        BUILD,
        BREAK
    }

    private enum NotificationMode {
        OFF,
        CHAT,
        ACTION_BAR,
        TITLE,
        BOTH;

        private static NotificationMode fromString(String value) {
            if (value == null) {
                return CHAT;
            }
            try {
                return NotificationMode.valueOf(value.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("messages.notification-mode must be one of OFF, CHAT, ACTION_BAR, TITLE, BOTH.");
            }
        }
    }

    private record PluginSettings(
        int targetMaxY,
        DimensionSpec overworld,
        DimensionSpec nether,
        DimensionSpec end,
        RestrictionSettings restrictions,
        Map<String, Integer> worldTargetOverrides,
        PluginMessages messages,
        CompatibilityProfile compatibilityProfile
    ) {
        private DimensionSpec dimensionForWorld(World world) {
            return switch (world.getEnvironment()) {
                case NORMAL -> overworld;
                case NETHER -> nether;
                case THE_END -> end;
                default -> overworld;
            };
        }

        private int targetMaxYForWorld(World world) {
            Integer override = worldTargetOverrides.get(world.getName().toLowerCase(Locale.ROOT));
            if (override != null) {
                return override;
            }
            DimensionSpec spec = dimensionForWorld(world);
            return spec.enabled() ? spec.targetMaxY() : targetMaxY;
        }
    }

    private record RestrictionSettings(
        RestrictionRule overworld,
        RestrictionRule nether,
        RestrictionRule end,
        Map<String, RestrictionRule> worldOverrides
    ) {
        private RestrictionRule forWorld(World world) {
            RestrictionRule override = worldOverrides.get(world.getName().toLowerCase(Locale.ROOT));
            if (override != null) {
                return override;
            }
            return switch (world.getEnvironment()) {
                case NORMAL -> overworld;
                case NETHER -> nether;
                case THE_END -> end;
                default -> new RestrictionRule(false, Integer.MAX_VALUE, false, false, false, false, false, false);
            };
        }
    }

    private record RestrictionRule(
        boolean enabled,
        int vanillaMaxY,
        boolean blockPlace,
        boolean blockBreak,
        boolean buckets,
        boolean pistons,
        boolean dispensers,
        boolean growth
    ) {
    }

    private record PluginMessages(
        String bypassPermission,
        String reloadPermission,
        String statusPermission,
        String setPermission,
        String relightPermission,
        String limitPermissionPrefix,
        String deniedBuildMessage,
        String deniedBreakMessage,
        String deniedTargetMaxMessage,
        String noPermissionMessage,
        String reloadSuccessMessage,
        String reloadNoDatapackChangesMessage,
        String restartRequiredMessage,
        String invalidNumberMessage,
        NotificationMode notificationMode,
        long notificationCooldownMillis
    ) {
    }
}
