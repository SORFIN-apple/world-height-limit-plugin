package ru.sorfin.worldheightlimit;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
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
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import ru.sorfin.worldheightlimit.core.CompatibilityProfile;
import ru.sorfin.worldheightlimit.core.DatapackWriter;
import ru.sorfin.worldheightlimit.core.DimensionSpec;
import ru.sorfin.worldheightlimit.core.HeightLimitMath;
import ru.sorfin.worldheightlimit.core.HeightLimitMath.AccessDecision;
import ru.sorfin.worldheightlimit.metrics.MetricsBootstrap;

import java.io.IOException;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

public final class WorldHeightLimitPlugin extends JavaPlugin implements Listener {

    private static final String PACK_NAME = "high-build-limit-generated";
    private static final String DEFAULT_BYPASS_PERMISSION = "highbuildlimit.bypass";
    private static final String DEFAULT_RELOAD_PERMISSION = "highbuildlimit.reload";
    private static final String DEFAULT_STATUS_PERMISSION = "highbuildlimit.status";
    private static final String DEFAULT_SET_PERMISSION = "highbuildlimit.set";
    private static final String DEFAULT_FILL_PERMISSION = "highbuildlimit.fill";
    private static final String DEFAULT_LIMIT_PERMISSION_PREFIX = "worldheightlimit.limit";

    private final Map<UUID, Long> lastDeniedNoticeAt = new ConcurrentHashMap<>();

    private volatile PluginSettings settings;
    private volatile Object installedLogFilter;

    @Override
    public void onEnable() {
        boolean freshConfig = !Files.exists(getDataFolder().toPath().resolve("config.yml"));
        saveDefaultConfig();

        String minecraftVersion = resolveMinecraftVersion();
        CompatibilityProfile compatibilityProfile = CompatibilityProfile.detect(minecraftVersion);
        if (compatibilityProfile == null) {
            getLogger().severe("Unsupported Minecraft version: " + minecraftVersion + ". Supported versions: 1.17 through 26.3.");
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
            settings = reloadPluginSettings(compatibilityProfile);
        } catch (IllegalArgumentException ex) {
            getLogger().log(Level.SEVERE, "Invalid config.yml: " + ex.getMessage());
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        syncOptionalLogFilters(settings.loggingSettings().suppressHeightmapWarnings());
        Bukkit.getPluginManager().registerEvents(this, this);
        applyDatapackChanges(settings, true);
        MetricsBootstrap.start(this);
    }

    @Override
    public void onDisable() {
        syncOptionalLogFilters(false);
        lastDeniedNoticeAt.clear();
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
        if (shouldBlockPiston(event.getBlock(), event.getDirection(), event.getBlocks())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (shouldBlockPiston(event.getBlock(), event.getDirection(), event.getBlocks())) {
            event.setCancelled(true);
        }
    }

    private boolean shouldBlockPiston(Block piston, BlockFace direction, List<Block> movedBlocks) {
        PluginSettings current = settings;
        World world = piston.getWorld();
        RestrictionRule rule = current.restrictions().forWorld(world);
        if (!rule.pistons()) {
            return false;
        }

        int targetMaxY = current.targetMaxYForWorld(world);
        boolean pistonBelowVanilla = rule.enabled() && piston.getY() <= rule.vanillaMaxY();
        int headY = piston.getRelative(direction).getY();
        if (headY > targetMaxY || (pistonBelowVanilla && headY > rule.vanillaMaxY())) {
            return true;
        }
        for (Block moved : movedBlocks) {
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
        if (shouldBlockGrowth(event.getBlock().getWorld(), event.getBlock().getY() - 1, event.getBlock().getY())) {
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
            case "debug" -> handleDebug(sender);
            case "worlds" -> handleWorlds(sender);
            case "set" -> handleSet(sender, label, args);
            case "fill" -> handleFill(sender, args);
            case "platform" -> handlePlatform(sender, args);
            default -> {
                sendMessage(sender, "<yellow>Usage: /" + label + " <reload|status|debug|worlds|set|fill|platform|help>");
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
            if (sender.hasPermission(current.messages().fillPermission())) {
                subs.add("fill");
                subs.add("platform");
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

        if (sub.equals("fill") && sender.hasPermission(current.messages().fillPermission())) {
            if (args.length >= 2 && args.length <= 7) {
                return List.of("~");
            }
            if (args.length == 8) {
                return filterBlockMaterials(args[7]);
            }
        }

        if (sub.equals("platform") && sender.hasPermission(current.messages().fillPermission())) {
            if (args.length == 2) {
                return filterPrefix(List.of("3", "5", "10", "20"), args[1]);
            }
            if (args.length == 3) {
                return filterBlockMaterials(args[2]);
            }
            if (args.length == 4 && sender instanceof Player player) {
                return filterPrefix(List.of(String.valueOf(player.getLocation().getBlockY() - 1), "~"), args[3]);
            }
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

    private List<String> filterBlockMaterials(String prefix) {
        String lower = prefix.toLowerCase(Locale.ROOT).replace("minecraft:", "");
        List<String> matches = new ArrayList<>();
        for (Material material : Material.values()) {
            if (!material.isBlock()) {
                continue;
            }
            String name = material.name().toLowerCase(Locale.ROOT);
            if (name.startsWith(lower)) {
                matches.add(name);
                if (matches.size() >= 40) {
                    break;
                }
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

        reloadConfig();
        PluginSettings reloaded;
        try {
            reloaded = reloadPluginSettings(current.compatibilityProfile());
        } catch (IllegalArgumentException ex) {
            sendMessage(sender, "<red>Config reload failed: " + ex.getMessage());
            return true;
        }

        settings = reloaded;
        syncOptionalLogFilters(reloaded.loggingSettings().suppressHeightmapWarnings());
        boolean changedAny = applyDatapackChanges(reloaded, false);
        sendMessage(sender, reloaded.messages().reloadSuccessMessage());
        if (changedAny) {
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
            updated = reloadPluginSettings(current.compatibilityProfile());
        } catch (IllegalArgumentException ex) {
            getConfig().set(configPath, previousRaw);
            sendMessage(sender, "<red>Could not apply height: " + ex.getMessage());
            return true;
        }

        saveConfig();
        settings = updated;
        boolean changedAny = applyDatapackChanges(updated, false);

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
        if (changedAny) {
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
        sendMessage(sender, "<gray>Suppress heightmap warnings:</gray> <white>" + current.loggingSettings().suppressHeightmapWarnings());
        sendMessage(sender, "<gray>Max admin fill blocks:</gray> <white>" + current.adminTools().maxFillBlocks());
        sendMessage(sender, describeRestriction("Overworld", current.restrictions().overworld()));
        sendMessage(sender, describeRestriction("Nether", current.restrictions().nether()));
        sendMessage(sender, describeRestriction("End", current.restrictions().end()));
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

    private boolean handleDebug(CommandSender sender) {
        PluginSettings current = settings;
        if (!sender.hasPermission(current.messages().statusPermission())) {
            sendMessage(sender, current.messages().noPermissionMessage());
            return true;
        }

        World world = resolveWorld(sender);
        if (world == null) {
            sendMessage(sender, "<red>No loaded worlds were found.");
            return true;
        }

        DimensionSpec dimension = current.dimensionForWorld(world);
        RestrictionRule rule = current.restrictions().forWorld(world);
        int loadedMinY = getWorldMinY(world);
        int loadedMaxY = getWorldMaxYInclusive(world);
        boolean datapackOnDisk = isDatapackOnDisk(world);
        boolean heightApplied = !dimension.enabled() || loadedMaxY == dimension.effectiveMaxY();

        String status;
        if (!datapackOnDisk) {
            status = "<red>Datapack missing";
        } else if (!heightApplied) {
            status = "<yellow>Restart required (loaded max Y=" + loadedMaxY + ", datapack max Y=" + dimension.effectiveMaxY() + ")";
        } else {
            status = "<green>OK";
        }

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
        sendMessage(sender, "");
        sendMessage(sender, "<gray>Vanilla player limit:</gray> <white>" + (rule.enabled() ? "enabled (Y=" + rule.vanillaMaxY() + ")" : "disabled"));
        sendMessage(sender, "<gray>Bypass permission:</gray> <white>" + current.messages().bypassPermission());
        sendMessage(sender, "");
        sendMessage(sender, "<gray>Datapack on disk:</gray> <white>" + (datapackOnDisk ? "present" : "missing"));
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
            sendMessage(sender, "<gray>" + world.getName() + ":</gray> <white>" + getWorldMinY(world) + " to " + getWorldMaxYInclusive(world));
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
        sendMessage(sender, "<yellow>/" + label + " debug <gray>- show detailed world height diagnostics");
        sendMessage(sender, "<yellow>/" + label + " worlds <gray>- list loaded world height ranges");
        sendMessage(sender, "<yellow>/" + label + " set [all|overworld|nether|end] <maxY> [confirm] <gray>- change target height");
        sendMessage(sender, "<yellow>/" + label + " reload <gray>- reload config and sync datapack files");
        sendMessage(sender, "<yellow>/" + label + " fill <x1> <y1> <z1> <x2> <y2> <z2> <block> <gray>- fill an area");
        sendMessage(sender, "<yellow>/" + label + " platform <radius> <block> [y] <gray>- create a square platform around you");
        sendMessage(sender, "<yellow>/" + label + " help <gray>- show this help");
    }

    private PluginSettings reloadPluginSettings(CompatibilityProfile compatibilityProfile) {
        PluginMessages messages = loadMessages();
        AdminTools adminTools = loadAdminTools();
        LoggingSettings loggingSettings = loadLoggingSettings();

        int globalTargetMaxY = getConfig().getInt("target-max-y", DimensionSpec.MAX_TARGET_Y);
        int minGlobalTarget = compatibilityProfile.minAllowedTargetY();
        if (globalTargetMaxY < minGlobalTarget || globalTargetMaxY > DimensionSpec.MAX_TARGET_Y) {
            throw new IllegalArgumentException("target-max-y must be between " + minGlobalTarget + " and " + DimensionSpec.MAX_TARGET_Y + ".");
        }

        DimensionSpec overworld = loadDimensionSpec("overworld", globalTargetMaxY, compatibilityProfile.defaultOverworldMinY(), 2096, true);
        DimensionSpec nether = loadDimensionSpec("nether", globalTargetMaxY, 0, 2032, false);
        DimensionSpec end = loadDimensionSpec("end", globalTargetMaxY, 0, 2032, false);

        RestrictionSettings restrictions = loadRestrictions(compatibilityProfile);
        Map<String, Integer> worldTargetOverrides = loadWorldTargetOverrides();
        lastDeniedNoticeAt.clear();

        return new PluginSettings(
            globalTargetMaxY,
            overworld,
            nether,
            end,
            restrictions,
            worldTargetOverrides,
            messages,
            adminTools,
            loggingSettings,
            compatibilityProfile
        );
    }

    private PluginMessages loadMessages() {
        String bypassPermission = getConfig().getString("bypass-permission", DEFAULT_BYPASS_PERMISSION);
        String reloadPermission = getConfig().getString("reload-permission", DEFAULT_RELOAD_PERMISSION);
        String statusPermission = getConfig().getString("status-permission", DEFAULT_STATUS_PERMISSION);
        String setPermission = getConfig().getString("set-permission", getConfig().contains("reload-permission") ? reloadPermission : DEFAULT_SET_PERMISSION);
        String fillPermission = getConfig().getString("fill-permission", DEFAULT_FILL_PERMISSION);
        String limitPermissionPrefix = getConfig().getString("limit-permission-prefix", DEFAULT_LIMIT_PERMISSION_PREFIX);

        String deniedBuild = getConfig().getString("messages.denied-build", "<red>Only admins can build above the normal height limit.");
        String deniedBreak = getConfig().getString("messages.denied-break", "<red>Only admins can break blocks above the normal height limit.");
        String deniedTargetMax = getConfig().getString("messages.denied-target-max", "<red>You reached the configured world height limit (<white><max></white>).");
        String noPermission = getConfig().getString("messages.no-permission", "<red>You do not have permission to use this command.");
        String reloadSuccess = getConfig().getString("messages.reload-success", "<green>WorldHeightLimit config reloaded.");
        String reloadNoDatapackChanges = getConfig().getString("messages.reload-no-datapack-changes", "<yellow>Player restrictions were updated. World height changes still need a full restart.");
        String restartRequired = getConfig().getString("messages.restart-required", "<yellow>Datapack files changed. Fully restart the server to apply world height changes.");
        String fillSuccess = getConfig().getString("messages.fill-success", "<green>Filled <white><count></white> blocks.");
        String fillScheduled = getConfig().getString("messages.fill-scheduled", "<green>Scheduled fill of <white><count></white> blocks across <white><chunks></white> chunks (Folia).");
        String platformSuccess = getConfig().getString("messages.platform-success", "<green>Platform created with <white><count></white> blocks.");
        String fillTooLarge = getConfig().getString("messages.fill-too-large", "<red>That area is too large. Limit: <white><limit></white> blocks.");
        String invalidBlock = getConfig().getString("messages.invalid-block", "<red>Unknown or unsupported block: <white><input></white>");
        String playersOnly = getConfig().getString("messages.players-only", "<red>This command can only be used by a player.");
        String invalidNumber = getConfig().getString("messages.invalid-number", "<red>Invalid number: <white><input></white>");

        NotificationMode mode = NotificationMode.fromString(getConfig().getString("messages.notification-mode", "CHAT"));
        long cooldownMillis = getConfig().getLong("messages.notification-cooldown-millis", 1500L);
        if (cooldownMillis < 0L) {
            throw new IllegalArgumentException("messages.notification-cooldown-millis must be 0 or greater.");
        }

        return new PluginMessages(
            bypassPermission,
            reloadPermission,
            statusPermission,
            setPermission,
            fillPermission,
            limitPermissionPrefix == null ? "" : limitPermissionPrefix.trim(),
            deniedBuild,
            deniedBreak,
            deniedTargetMax,
            noPermission,
            reloadSuccess,
            reloadNoDatapackChanges,
            restartRequired,
            fillSuccess,
            fillScheduled,
            platformSuccess,
            fillTooLarge,
            invalidBlock,
            playersOnly,
            invalidNumber,
            mode,
            cooldownMillis
        );
    }

    private AdminTools loadAdminTools() {
        ConfigurationSection section = getConfig().getConfigurationSection("admin-tools");
        int maxFillBlocks = section != null ? section.getInt("max-fill-blocks", 200000) : 200000;
        if (maxFillBlocks <= 0) {
            throw new IllegalArgumentException("admin-tools.max-fill-blocks must be positive.");
        }
        return new AdminTools(maxFillBlocks);
    }

    private LoggingSettings loadLoggingSettings() {
        ConfigurationSection section = getConfig().getConfigurationSection("logging");
        boolean suppressHeightmapWarnings = section == null || section.getBoolean("suppress-heightmap-warnings", true);
        return new LoggingSettings(suppressHeightmapWarnings);
    }

    private RestrictionSettings loadRestrictions(CompatibilityProfile profile) {
        ConfigurationSection root = getConfig().getConfigurationSection("build-restrictions");
        RestrictionRule overworld = loadRestrictionRule(root, "overworld", profile.defaultOverworldVanillaMaxY());
        RestrictionRule nether = loadRestrictionRule(root, "nether", 255);
        RestrictionRule end = loadRestrictionRule(root, "end", 255);

        Map<String, RestrictionRule> overrides = new LinkedHashMap<>();
        ConfigurationSection overrideRoot = getConfig().getConfigurationSection("world-overrides");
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

    private Map<String, Integer> loadWorldTargetOverrides() {
        Map<String, Integer> overrides = new LinkedHashMap<>();
        ConfigurationSection overrideRoot = getConfig().getConfigurationSection("world-overrides");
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
        String key,
        int globalTargetMaxY,
        int defaultMinY,
        int defaultLogicalHeight,
        boolean supportsCloudHeight
    ) {
        ConfigurationSection section = getConfig().getConfigurationSection("dimensions." + key);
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
        boolean hasBypass = player.hasPermission(current.messages().bypassPermission());
        Integer tieredLimit = null;
        if (!hasBypass && rule.enabled() && !current.messages().limitPermissionPrefix().isEmpty()) {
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

    private void syncOptionalLogFilters(boolean enable) {
        if (enable && installedLogFilter != null) {
            return;
        }
        if (!enable && installedLogFilter == null) {
            return;
        }

        try {
            Class<?> logManagerClass = Class.forName("org.apache.logging.log4j.LogManager");
            Object context = logManagerClass.getMethod("getContext", boolean.class).invoke(null, false);
            Object configuration = context.getClass().getMethod("getConfiguration").invoke(context);
            Object rootLoggerConfig = configuration.getClass().getMethod("getRootLogger").invoke(configuration);
            Class<?> filterClass = Class.forName("org.apache.logging.log4j.core.Filter");

            if (enable) {
                @SuppressWarnings({"unchecked", "rawtypes"})
                Class<Enum> resultClass = (Class<Enum>) Class.forName("org.apache.logging.log4j.core.Filter$Result");
                @SuppressWarnings("unchecked")
                Object deny = Enum.valueOf(resultClass, "DENY");
                @SuppressWarnings("unchecked")
                Object neutral = Enum.valueOf(resultClass, "NEUTRAL");

                Class<?> regexFilterClass = Class.forName("org.apache.logging.log4j.core.filter.RegexFilter");
                Method createFilter = regexFilterClass.getMethod("createFilter", String.class, String[].class, Boolean.class, resultClass, resultClass);
                Object filter = createFilter.invoke(null, ".*Ignoring heightmap data for chunk.*", null, Boolean.FALSE, deny, neutral);

                rootLoggerConfig.getClass().getMethod("addFilter", filterClass).invoke(rootLoggerConfig, filter);
                context.getClass().getMethod("updateLoggers").invoke(context);
                installedLogFilter = filter;
                getLogger().info("Installed filter for heightmap warning spam.");
            } else {
                rootLoggerConfig.getClass().getMethod("removeFilter", filterClass).invoke(rootLoggerConfig, installedLogFilter);
                context.getClass().getMethod("updateLoggers").invoke(context);
                installedLogFilter = null;
                getLogger().info("Removed filter for heightmap warning spam.");
            }
        } catch (ReflectiveOperationException ex) {
            getLogger().warning("Could not update heightmap warning filter: " + ex.getMessage());
        }
    }

    private boolean handleFill(CommandSender sender, String[] args) {
        PluginSettings current = settings;
        if (!sender.hasPermission(current.messages().fillPermission())) {
            sendMessage(sender, current.messages().noPermissionMessage());
            return true;
        }
        if (args.length != 8) {
            sendMessage(sender, "<yellow>Usage: /worldheightlimit fill <x1> <y1> <z1> <x2> <y2> <z2> <block>");
            return true;
        }

        World world = resolveWorld(sender);
        if (world == null) {
            sendMessage(sender, current.messages().playersOnlyMessage());
            return true;
        }

        Player player = sender instanceof Player p ? p : null;
        Integer x1 = parseCoordinate(sender, args[1], player != null ? player.getLocation().getBlockX() : null);
        Integer y1 = parseCoordinate(sender, args[2], player != null ? player.getLocation().getBlockY() : null);
        Integer z1 = parseCoordinate(sender, args[3], player != null ? player.getLocation().getBlockZ() : null);
        Integer x2 = parseCoordinate(sender, args[4], player != null ? player.getLocation().getBlockX() : null);
        Integer y2 = parseCoordinate(sender, args[5], player != null ? player.getLocation().getBlockY() : null);
        Integer z2 = parseCoordinate(sender, args[6], player != null ? player.getLocation().getBlockZ() : null);
        if (x1 == null || y1 == null || z1 == null || x2 == null || y2 == null || z2 == null) {
            return true;
        }

        BlockData blockData = parseBlockData(sender, args[7]);
        if (blockData == null) {
            return true;
        }

        int worldMinY = getWorldMinY(world);
        int worldMaxY = getWorldMaxYInclusive(world);
        FillSelection selection = FillSelection.of(x1, y1, z1, x2, y2, z2).clampY(worldMinY, worldMaxY);
        if (selection == null) {
            sendMessage(sender, "<red>Selection is completely outside the loaded world height (" + worldMinY + " to " + worldMaxY + ").");
            return true;
        }
        if (selection.volume() > current.adminTools().maxFillBlocks()) {
            sendMessage(sender, current.messages().fillTooLargeMessage()
                .replace("<limit>", String.valueOf(current.adminTools().maxFillBlocks())));
            return true;
        }

        executeFill(sender, world, selection, blockData, false);
        return true;
    }

    private boolean handlePlatform(CommandSender sender, String[] args) {
        PluginSettings current = settings;
        if (!sender.hasPermission(current.messages().fillPermission())) {
            sendMessage(sender, current.messages().noPermissionMessage());
            return true;
        }
        if (!(sender instanceof Player player)) {
            sendMessage(sender, current.messages().playersOnlyMessage());
            return true;
        }
        if (args.length != 3 && args.length != 4) {
            sendMessage(sender, "<yellow>Usage: /worldheightlimit platform <radius> <block> [y]");
            return true;
        }

        Integer radius = parseInt(sender, args[1]);
        if (radius == null) {
            return true;
        }
        if (radius < 0) {
            sendMessage(sender, current.messages().invalidNumberMessage().replace("<input>", args[1]));
            return true;
        }

        BlockData blockData = parseBlockData(sender, args[2]);
        if (blockData == null) {
            return true;
        }

        Integer y = args.length == 4
            ? parseCoordinate(sender, args[3], player.getLocation().getBlockY())
            : player.getLocation().getBlockY() - 1;
        if (y == null) {
            return true;
        }

        World world = player.getWorld();
        int worldMinY = getWorldMinY(world);
        int worldMaxY = getWorldMaxYInclusive(world);
        if (y < worldMinY || y > worldMaxY) {
            sendMessage(sender, "<red>Target Y (" + y + ") is outside the loaded world height (" + worldMinY + " to " + worldMaxY + ").");
            return true;
        }

        int x = player.getLocation().getBlockX();
        int z = player.getLocation().getBlockZ();
        FillSelection selection = FillSelection.of(x - radius, y, z - radius, x + radius, y, z + radius);
        if (selection.volume() > current.adminTools().maxFillBlocks()) {
            sendMessage(sender, current.messages().fillTooLargeMessage()
                .replace("<limit>", String.valueOf(current.adminTools().maxFillBlocks())));
            return true;
        }

        executeFill(sender, world, selection, blockData, true);
        return true;
    }

    private void executeFill(CommandSender sender, World world, FillSelection selection, BlockData blockData, boolean isPlatform) {
        PluginSettings current = settings;
        Object regionScheduler = findFoliaRegionScheduler();
        if (regionScheduler != null) {
            int chunksScheduled = scheduleFoliaFill(regionScheduler, world, selection, blockData);
            sendMessage(sender, current.messages().fillScheduledMessage()
                .replace("<count>", String.valueOf(selection.volume()))
                .replace("<chunks>", String.valueOf(chunksScheduled)));
            return;
        }

        long changed = fillRange(world, selection.minX(), selection.maxX(), selection.minY(), selection.maxY(), selection.minZ(), selection.maxZ(), blockData);
        String template = isPlatform ? current.messages().platformSuccessMessage() : current.messages().fillSuccessMessage();
        sendMessage(sender, template.replace("<count>", String.valueOf(changed)));
    }

    private Object findFoliaRegionScheduler() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return Bukkit.getServer().getClass().getMethod("getRegionScheduler").invoke(Bukkit.getServer());
        } catch (ReflectiveOperationException | LinkageError ex) {
            return null;
        }
    }

    private int scheduleFoliaFill(Object regionScheduler, World world, FillSelection selection, BlockData blockData) {
        int minChunkX = selection.minX() >> 4;
        int maxChunkX = selection.maxX() >> 4;
        int minChunkZ = selection.minZ() >> 4;
        int maxChunkZ = selection.maxZ() >> 4;
        int scheduled = 0;

        try {
            Method execute = regionScheduler.getClass().getMethod("execute", Plugin.class, World.class, int.class, int.class, Runnable.class);
            for (int cx = minChunkX; cx <= maxChunkX; cx++) {
                int xStart = Math.max(selection.minX(), cx << 4);
                int xEnd = Math.min(selection.maxX(), (cx << 4) + 15);
                for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                    int zStart = Math.max(selection.minZ(), cz << 4);
                    int zEnd = Math.min(selection.maxZ(), (cz << 4) + 15);
                    final int fx1 = xStart;
                    final int fx2 = xEnd;
                    final int fz1 = zStart;
                    final int fz2 = zEnd;
                    Runnable task = () -> fillRange(world, fx1, fx2, selection.minY(), selection.maxY(), fz1, fz2, blockData);
                    execute.invoke(regionScheduler, this, world, cx, cz, task);
                    scheduled++;
                }
            }
        } catch (ReflectiveOperationException ex) {
            getLogger().log(Level.SEVERE, "Failed to schedule Folia region fill", ex);
        }
        return scheduled;
    }

    private long fillRange(World world, int minX, int maxX, int minY, int maxY, int minZ, int maxZ, BlockData blockData) {
        long changed = 0L;
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    Block block = world.getBlockAt(x, y, z);
                    if (block.getBlockData().matches(blockData)) {
                        continue;
                    }
                    block.setBlockData(blockData, false);
                    changed++;
                }
            }
        }
        return changed;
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

    private int getWorldMinY(World world) {
        try {
            Object value = world.getClass().getMethod("getMinHeight").invoke(world);
            if (value instanceof Integer minY) {
                return minY;
            }
        } catch (ReflectiveOperationException ignored) {
        }
        return 0;
    }

    private int getWorldMaxYInclusive(World world) {
        return world.getMaxHeight() - 1;
    }

    private boolean isDatapackOnDisk(World world) {
        Path primaryRoot = resolvePrimarySaveRoot(world);
        return Files.exists(primaryRoot.resolve("datapacks").resolve(PACK_NAME).resolve("pack.mcmeta"));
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

    private Integer parseCoordinate(CommandSender sender, String input, Integer base) {
        if (input.startsWith("~")) {
            if (base == null) {
                sendMessage(sender, settings.messages().playersOnlyMessage());
                return null;
            }
            if (input.length() == 1) {
                return base;
            }
            Integer offset = parseInt(sender, input.substring(1));
            return offset == null ? null : base + offset;
        }
        return parseInt(sender, input);
    }

    private Integer parseInt(CommandSender sender, String input) {
        try {
            return Integer.parseInt(input);
        } catch (NumberFormatException ex) {
            sendMessage(sender, settings.messages().invalidNumberMessage().replace("<input>", input));
            return null;
        }
    }

    private BlockData parseBlockData(CommandSender sender, String input) {
        try {
            BlockData data = Bukkit.createBlockData(input.toLowerCase(Locale.ROOT));
            if (data.getMaterial().isBlock()) {
                return data;
            }
        } catch (IllegalArgumentException ignored) {
            // Fall through to Material.matchMaterial for uppercase or alias forms.
        }
        Material material = Material.matchMaterial(input);
        if (material == null || !material.isBlock()) {
            sendMessage(sender, settings.messages().invalidBlockMessage().replace("<input>", input));
            return null;
        }
        return material.createBlockData();
    }

    private boolean applyDatapackChanges(PluginSettings current, boolean logNoChangesMessage) {
        Set<Path> saveRoots = discoverSaveRoots();
        if (saveRoots.isEmpty()) {
            getLogger().warning("No world save folders were found. Nothing to update.");
            return false;
        }

        boolean changedAny = false;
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
                getLogger().log(Level.SEVERE, "Failed to write datapack into " + saveRoot, ex);
            }
        }

        if (changedAny) {
            getLogger().warning("Build height files were created or changed. Fully restart the server to apply them.");
        } else if (logNoChangesMessage) {
            getLogger().info("No changes were needed. If you just installed the plugin, a normal server restart is still required.");
        }
        return changedAny;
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
        // Since MC 26.3, dimension folders can point to <world>/dimensions/<namespace>/<dimension>.
        // Only treat "dimensions" as the save layout when it is exactly 2 levels above the world folder.
        Path namespaceDir = normalized.getParent();
        Path dimensionsDir = namespaceDir != null ? namespaceDir.getParent() : null;
        if (dimensionsDir != null
            && dimensionsDir.getFileName() != null
            && dimensionsDir.getFileName().toString().equals("dimensions")
            && dimensionsDir.getParent() != null) {
            return dimensionsDir.getParent();
        }

        Path current = normalized;
        for (int i = 0; i < 4 && current != null; i++) {
            if (Files.exists(current.resolve("level.dat"))) {
                return current;
            }
            current = current.getParent();
        }
        return normalized;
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
        AdminTools adminTools,
        LoggingSettings loggingSettings,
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
        String fillPermission,
        String limitPermissionPrefix,
        String deniedBuildMessage,
        String deniedBreakMessage,
        String deniedTargetMaxMessage,
        String noPermissionMessage,
        String reloadSuccessMessage,
        String reloadNoDatapackChangesMessage,
        String restartRequiredMessage,
        String fillSuccessMessage,
        String fillScheduledMessage,
        String platformSuccessMessage,
        String fillTooLargeMessage,
        String invalidBlockMessage,
        String playersOnlyMessage,
        String invalidNumberMessage,
        NotificationMode notificationMode,
        long notificationCooldownMillis
    ) {
    }

    private record AdminTools(int maxFillBlocks) {
    }

    private record LoggingSettings(boolean suppressHeightmapWarnings) {
    }

    private record FillSelection(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        private static FillSelection of(int x1, int y1, int z1, int x2, int y2, int z2) {
            return new FillSelection(
                Math.min(x1, x2),
                Math.min(y1, y2),
                Math.min(z1, z2),
                Math.max(x1, x2),
                Math.max(y1, y2),
                Math.max(z1, z2)
            );
        }

        private FillSelection clampY(int worldMinY, int worldMaxY) {
            int clampedMinY = Math.max(minY, worldMinY);
            int clampedMaxY = Math.min(maxY, worldMaxY);
            if (clampedMinY > clampedMaxY) {
                return null;
            }
            return new FillSelection(minX, clampedMinY, minZ, maxX, clampedMaxY, maxZ);
        }

        private long volume() {
            return HeightLimitMath.fillVolume(minX, minY, minZ, maxX, maxY, maxZ);
        }
    }
}
