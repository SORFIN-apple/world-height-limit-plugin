package ru.sorfin.worldheightlimit.fabric;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.BlockHitResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.sorfin.worldheightlimit.core.CompatibilityProfile;
import ru.sorfin.worldheightlimit.core.DatapackWriter;
import ru.sorfin.worldheightlimit.core.DimensionSpec;
import ru.sorfin.worldheightlimit.core.HeightLimitMath;
import ru.sorfin.worldheightlimit.core.HeightLimitMath.AccessDecision;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class WorldHeightLimitFabric implements ModInitializer {
    private static final String MOD_ID = "worldheightlimit";
    private static final String PACK_NAME = "world-height-limit";
    private static final String CONFIG_FILE = "world-height-limit.json";
    private static final int VANILLA_MIN_TARGET_MAX_Y = 319;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldHeightLimit");
    private static final Map<UUID, Long> LAST_DENIED_AT = new ConcurrentHashMap<>();

    private static volatile MinecraftServer server;
    private static volatile ModConfig config;
    private static volatile CompatibilityProfile compatibilityProfile;
    private static volatile Path lastPackRoot;

    @Override
    public void onInitialize() {
        reloadConfig();

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            registerCommand(dispatcher, "worldheightlimit");
            registerCommand(dispatcher, "highbuildlimit");
            registerCommand(dispatcher, "whl");
        });

        ServerLifecycleEvents.SERVER_STARTED.register(startedServer -> {
            server = startedServer;
            ensureConfig();
            compatibilityProfile = detectProfile(startedServer.getServerVersion());
            boolean changed = writeDatapack(startedServer, config, compatibilityProfile);
            if (changed) {
                LOGGER.warn("Datapack files changed. Fully restart the server or reload the world to apply world height changes.");
            } else {
                LOGGER.info("Datapack is already up to date.");
            }
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(stoppedServer -> {
            server = null;
            lastPackRoot = null;
            LAST_DENIED_AT.clear();
        });

        UseBlockCallback.EVENT.register(WorldHeightLimitFabric::onUseBlock);
        PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, blockEntity) -> onBlockBreak(world, player, pos));
    }

    private static InteractionResult onUseBlock(Player player, Level world, InteractionHand hand, BlockHitResult hitResult) {
        if (world.isClientSide() || !(world instanceof ServerLevel serverLevel) || !(player instanceof ServerPlayer serverPlayer)) {
            return InteractionResult.PASS;
        }
        if (serverPlayer.isSpectator()) {
            return InteractionResult.PASS;
        }
        Item item = serverPlayer.getItemInHand(hand).getItem();
        boolean isBlock = item instanceof BlockItem;
        boolean isBucket = item instanceof BucketItem;
        if (!isBlock && !isBucket) {
            return InteractionResult.PASS;
        }

        ensureConfig();
        ModConfig current = config;
        if (isBlock && !current.restrictions.blockPlace) {
            return InteractionResult.PASS;
        }
        if (isBucket && !current.restrictions.buckets) {
            return InteractionResult.PASS;
        }

        BlockPos targetPos = hitResult.getBlockPos().relative(hitResult.getDirection());
        AccessDecision decision = evaluatePlayerAccess(current, serverPlayer, serverLevel, targetPos.getY());
        if (decision != AccessDecision.ALLOWED) {
            notifyDenied(current, serverPlayer, serverLevel, decision, false);
            return InteractionResult.FAIL;
        }
        return InteractionResult.PASS;
    }

    private static boolean onBlockBreak(Level world, Player player, BlockPos pos) {
        if (world.isClientSide() || !(world instanceof ServerLevel serverLevel) || !(player instanceof ServerPlayer serverPlayer)) {
            return true;
        }
        ensureConfig();
        ModConfig current = config;
        if (!current.restrictions.blockBreak) {
            return true;
        }

        AccessDecision decision = evaluatePlayerAccess(current, serverPlayer, serverLevel, pos.getY());
        if (decision != AccessDecision.ALLOWED) {
            notifyDenied(current, serverPlayer, serverLevel, decision, true);
            return false;
        }
        return true;
    }

    private static AccessDecision evaluatePlayerAccess(ModConfig current, ServerPlayer player, ServerLevel level, int y) {
        int targetMaxY = current.targetMaxYForLevel(level);
        int vanillaMaxY = current.restrictions.vanillaMaxYForLevel(level);
        boolean hasBypass = hasBuildBypass(current, player);
        return HeightLimitMath.evaluateAccess(current.restrictions.enabled, y, vanillaMaxY, targetMaxY, hasBypass, null);
    }

    private static void notifyDenied(ModConfig current, ServerPlayer player, ServerLevel level, AccessDecision decision, boolean isBreak) {
        long now = System.currentTimeMillis();
        long previous = LAST_DENIED_AT.getOrDefault(player.getUUID(), 0L);
        if (now - previous < current.restrictions.notificationCooldownMillis) {
            return;
        }
        LAST_DENIED_AT.put(player.getUUID(), now);

        String message;
        if (decision == AccessDecision.DENIED_TARGET_MAX_Y) {
            message = "You reached the configured world height limit (" + current.targetMaxYForLevel(level) + ").";
        } else if (isBreak) {
            message = "Only admins can break blocks above the normal height limit.";
        } else {
            message = "Only admins can build above the normal height limit.";
        }
        player.displayClientMessage(Component.literal(message).withStyle(ChatFormatting.RED), true);
    }

    private static void registerCommand(CommandDispatcher<CommandSourceStack> dispatcher, String name) {
        LiteralArgumentBuilder<CommandSourceStack> setNode = Commands.literal("set")
            .requires(WorldHeightLimitFabric::hasAdminPermission)
            .then(Commands.argument("maxY", IntegerArgumentType.integer(255, DimensionSpec.MAX_TARGET_Y))
                .executes(context -> handleSet(context.getSource(), "all", IntegerArgumentType.getInteger(context, "maxY"), false))
                .then(Commands.literal("confirm")
                    .executes(context -> handleSet(context.getSource(), "all", IntegerArgumentType.getInteger(context, "maxY"), true))));

        for (String scope : List.of("all", "overworld", "nether", "end")) {
            setNode.then(Commands.literal(scope)
                .then(Commands.argument("maxY", IntegerArgumentType.integer(255, DimensionSpec.MAX_TARGET_Y))
                    .executes(context -> handleSet(context.getSource(), scope, IntegerArgumentType.getInteger(context, "maxY"), false))
                    .then(Commands.literal("confirm")
                        .executes(context -> handleSet(context.getSource(), scope, IntegerArgumentType.getInteger(context, "maxY"), true)))));
        }

        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal(name)
            .then(Commands.literal("reload")
                .requires(WorldHeightLimitFabric::hasAdminPermission)
                .executes(context -> handleReload(context.getSource())))
            .then(Commands.literal("status").executes(context -> handleStatus(context.getSource())))
            .then(Commands.literal("debug").executes(context -> handleDebug(context.getSource())))
            .then(Commands.literal("worlds").executes(context -> handleWorlds(context.getSource())))
            .then(Commands.literal("config")
                .requires(WorldHeightLimitFabric::hasAdminPermission)
                .executes(context -> handleConfig(context.getSource())))
            .then(setNode)
            .then(Commands.literal("help").executes(context -> handleHelp(context.getSource())))
            .executes(context -> handleHelp(context.getSource()));
        dispatcher.register(root);
    }

    private static int handleReload(CommandSourceStack source) {
        if (!hasAdminPermission(source)) {
            error(source, "You need operator permissions to use this command.");
            return 0;
        }
        reloadConfig();
        compatibilityProfile = server == null ? CompatibilityProfile.latest() : detectProfile(server.getServerVersion());
        boolean changed = server != null && writeDatapack(server, config, compatibilityProfile);
        success(source, "World Height Limit reloaded.");
        if (changed) {
            warn(source, "Datapack files changed. Fully restart the server to apply world height changes.");
        }
        return 1;
    }

    private static int handleStatus(CommandSourceStack source) {
        ensureConfig();
        ModConfig current = config;
        DimensionSpec overworld = current.overworldSpec();
        title(source, "World Height Limit");
        info(source, "Server", serverName());
        info(source, "Mod version", modVersion());
        info(source, "Global target max Y", String.valueOf(current.targetMaxY));
        info(source, "Supported max Y range", VANILLA_MIN_TARGET_MAX_Y + "-" + DimensionSpec.MAX_TARGET_Y);
        info(source, "Overworld datapack max Y", overworld.enabled() ? String.valueOf(overworld.effectiveMaxY()) : "disabled");
        info(source, "Build restrictions", current.restrictions.enabled ? "enabled" : "disabled");
        info(source, "Lowering protection", "confirm required");
        state(source, "Datapack on disk", isDatapackOnDisk() ? "present" : "missing", isDatapackOnDisk());
        info(source, "Compatibility", currentProfile().displayName());
        return 1;
    }

    private static int handleDebug(CommandSourceStack source) {
        ensureConfig();
        ModConfig current = config;
        ServerLevel level = source.getLevel();
        DimensionSpec dimension = current.specForLevel(level);
        int loadedMinY = readInt(level, dimension.minY(), "getMinY", "getMinBuildHeight");
        int loadedHeight = readInt(level, dimension.height(), "getHeight");
        int loadedMaxY = loadedMinY + loadedHeight - 1;
        boolean onDisk = isDatapackOnDisk();
        boolean applied = !dimension.enabled() || loadedMaxY == dimension.effectiveMaxY();

        title(source, "World Height Limit Info");
        send(source, "");
        info(source, "Server", serverName());
        info(source, "Mod version", modVersion());
        info(source, "World", worldDisplayName(level));
        send(source, "");
        info(source, "Configured target max Y", String.valueOf(current.targetMaxYForLevel(level)));
        info(source, "Datapack effective max Y", dimension.enabled() ? String.valueOf(dimension.effectiveMaxY()) : "disabled");
        info(source, "Loaded world height range", loadedMinY + " to " + loadedMaxY);
        info(source, "Datapack total height", dimension.enabled() ? String.valueOf(dimension.height()) : "disabled");
        info(source, "Build restrictions", current.restrictions.enabled
            ? "enabled (vanilla max Y=" + current.restrictions.vanillaMaxYForLevel(level) + ")"
            : "disabled");
        send(source, "");
        state(source, "Datapack on disk", onDisk ? "present" : "missing", onDisk);
        info(source, "Dimension", dimensionKey(level));
        info(source, "Compatibility", currentProfile().displayName());
        if (!onDisk) {
            state(source, "Status", "Datapack missing", false);
        } else if (!applied) {
            warn(source, "Status: Restart required (loaded max Y=" + loadedMaxY + ", datapack max Y=" + dimension.effectiveMaxY() + ")");
        } else {
            state(source, "Status", "OK", true);
        }
        return 1;
    }

    private static int handleWorlds(CommandSourceStack source) {
        ensureConfig();
        if (server == null) {
            error(source, "Server is not ready yet.");
            return 0;
        }
        ModConfig current = config;
        title(source, "World Height Limit Worlds");
        for (ServerLevel level : server.getAllLevels()) {
            DimensionSpec spec = current.specForLevel(level);
            int minY = readInt(level, spec.minY(), "getMinY", "getMinBuildHeight");
            int height = readInt(level, spec.height(), "getHeight");
            int maxY = minY + height - 1;
            info(source, worldDisplayName(level), minY + " to " + maxY);
        }
        return 1;
    }

    private static int handleSet(CommandSourceStack source, String scope, int maxY, boolean confirmed) {
        if (!hasAdminPermission(source)) {
            error(source, "You need operator permissions to use this command.");
            return 0;
        }
        ensureConfig();
        ModConfig current = config;
        int minAllowed = scope.equals("nether") || scope.equals("end") ? 255 : VANILLA_MIN_TARGET_MAX_Y;
        if (maxY < minAllowed || maxY > DimensionSpec.MAX_TARGET_Y) {
            error(source, "Target max Y for " + scope + " must be between " + minAllowed + " and " + DimensionSpec.MAX_TARGET_Y + ".");
            return 0;
        }

        int previousMaxY = current.targetMaxYForScope(scope);
        boolean lowering = maxY < previousMaxY;
        if (lowering && !confirmed) {
            error(source, "Refusing to lower " + scope + " height from " + previousMaxY + " to " + maxY + ".");
            warn(source, "Lowering a live world can hide or break blocks above the new limit.");
            String cmd = scope.equals("all")
                ? "/worldheightlimit set " + maxY + " confirm"
                : "/worldheightlimit set " + scope + " " + maxY + " confirm";
            warn(source, "Run " + cmd + " if you made a backup.");
            return 0;
        }

        Integer previousOverride = current.getScopeRawValue(scope);
        current.setScopeValue(scope, maxY);
        try {
            validateConfig(current);
            saveConfig();
        } catch (IllegalArgumentException | IOException ex) {
            current.restoreScopeRawValue(scope, previousOverride);
            error(source, "Could not save height: " + ex.getMessage());
            return 0;
        }

        compatibilityProfile = server == null ? CompatibilityProfile.latest() : detectProfile(server.getServerVersion());
        boolean changed = server != null && writeDatapack(server, current, compatibilityProfile);
        DimensionSpec preview = switch (scope) {
            case "nether" -> current.netherSpec();
            case "end" -> current.endSpec();
            default -> current.overworldSpec();
        };

        success(source, "Updated " + scope + " target max Y to " + maxY + ".");
        if (lowering) {
            warn(source, "Height was lowered. Blocks above the new generated max Y may become inaccessible.");
        }
        if (preview.enabled()) {
            info(source, "Effective datapack max Y", String.valueOf(preview.effectiveMaxY()));
            info(source, "Total generated height", String.valueOf(preview.height()));
        }
        if (changed) {
            warn(source, "Datapack files changed. Fully restart the server to apply world height changes.");
        } else {
            warn(source, "Datapack already matched this height. Restart is still required if the world is not using it yet.");
        }
        return 1;
    }

    private static int handleConfig(CommandSourceStack source) {
        if (!hasAdminPermission(source)) {
            error(source, "You need operator permissions to use this command.");
            return 0;
        }
        ensureConfig();
        title(source, "World Height Limit Config");
        info(source, "Config file", String.valueOf(configPath()));
        return 1;
    }

    private static int handleHelp(CommandSourceStack source) {
        title(source, "World Height Limit Commands");
        info(source, "Height range", VANILLA_MIN_TARGET_MAX_Y + "-" + DimensionSpec.MAX_TARGET_Y);
        command(source, "/worldheightlimit status", "Show current height status");
        command(source, "/worldheightlimit debug", "Show detailed world info");
        command(source, "/worldheightlimit worlds", "List loaded world heights");
        if (hasAdminPermission(source)) {
            command(source, "/worldheightlimit config", "Show config path");
            command(source, "/worldheightlimit reload", "Reload config and datapack");
            command(source, "/worldheightlimit set [all|overworld|nether|end] <maxY>", "Change target height");
            command(source, "/worldheightlimit set [scope] <maxY> confirm", "Confirm lowering height");
        }
        return 1;
    }

    private static void ensureConfig() {
        if (config == null) {
            reloadConfig();
        }
    }

    private static void reloadConfig() {
        Path path = configPath();
        try {
            Files.createDirectories(path.getParent());
            if (Files.notExists(path)) {
                config = ModConfig.defaults();
                Files.writeString(path, GSON.toJson(config), StandardCharsets.UTF_8);
                LOGGER.info("Created default config at {}", path);
                return;
            }
            ModConfig loaded = Objects.requireNonNullElse(
                GSON.fromJson(Files.readString(path, StandardCharsets.UTF_8), ModConfig.class),
                ModConfig.defaults()
            );
            loaded.fillMissing();
            validateConfig(loaded);
            config = loaded;
            LOGGER.info("Loaded config from {}", path);
        } catch (IOException | JsonSyntaxException | IllegalArgumentException ex) {
            LOGGER.error("Failed to load config. Falling back to defaults.", ex);
            config = ModConfig.defaults();
            try {
                saveConfig();
            } catch (IOException saveEx) {
                LOGGER.error("Failed to save repaired default config.", saveEx);
            }
        }
    }

    private static void saveConfig() throws IOException {
        Path path = configPath();
        Files.createDirectories(path.getParent());
        Files.writeString(path, GSON.toJson(config), StandardCharsets.UTF_8);
        LOGGER.info("Saved config to {}", path);
    }

    private static Path configPath() {
        return FabricLoader.getInstance().getConfigDir().resolve(CONFIG_FILE);
    }

    private static void validateConfig(ModConfig loaded) {
        if (loaded.targetMaxY < VANILLA_MIN_TARGET_MAX_Y || loaded.targetMaxY > DimensionSpec.MAX_TARGET_Y) {
            throw new IllegalArgumentException(
                "targetMaxY must be between " + VANILLA_MIN_TARGET_MAX_Y + " and " + DimensionSpec.MAX_TARGET_Y + "."
            );
        }
        loaded.overworldSpec();
        loaded.netherSpec();
        loaded.endSpec();
        if (loaded.restrictions.notificationCooldownMillis < 0L) {
            throw new IllegalArgumentException("restrictions.notificationCooldownMillis must be 0 or greater.");
        }
    }

    private static CompatibilityProfile detectProfile(String versionText) {
        CompatibilityProfile detected = CompatibilityProfile.detect(versionText);
        if (detected != null) {
            return detected;
        }
        CompatibilityProfile fallback = CompatibilityProfile.latest();
        LOGGER.warn("Unrecognized Minecraft version '{}'; falling back to {} datapack profile.", versionText, fallback.displayName());
        return fallback;
    }

    private static boolean writeDatapack(MinecraftServer minecraftServer, ModConfig loaded, CompatibilityProfile profile) {
        Path saveRoot = minecraftServer.getWorldPath(LevelResource.ROOT);
        lastPackRoot = saveRoot.resolve("datapacks").resolve(PACK_NAME);
        try {
            return DatapackWriter.syncDatapack(
                saveRoot,
                PACK_NAME,
                profile,
                loaded.overworldSpec(),
                loaded.netherSpec(),
                loaded.endSpec()
            );
        } catch (IOException ex) {
            LOGGER.error("Failed to sync datapack in {}", saveRoot, ex);
            return false;
        }
    }

    private static void send(CommandSourceStack source, String text) {
        source.sendSystemMessage(Component.literal(text));
    }

    private static void title(CommandSourceStack source, String text) {
        source.sendSystemMessage(Component.literal(text).withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD));
    }

    private static void info(CommandSourceStack source, String key, String value) {
        source.sendSystemMessage(Component.literal(key + ": ").withStyle(ChatFormatting.GRAY)
            .append(Component.literal(value).withStyle(ChatFormatting.WHITE)));
    }

    private static void state(CommandSourceStack source, String key, String value, boolean good) {
        source.sendSystemMessage(Component.literal(key + ": ").withStyle(ChatFormatting.GRAY)
            .append(Component.literal(value).withStyle(good ? ChatFormatting.GREEN : ChatFormatting.RED)));
    }

    private static void command(CommandSourceStack source, String command, String description) {
        source.sendSystemMessage(Component.literal(command).withStyle(ChatFormatting.AQUA)
            .append(Component.literal(" - ").withStyle(ChatFormatting.DARK_GRAY))
            .append(Component.literal(description).withStyle(ChatFormatting.GRAY)));
    }

    private static void success(CommandSourceStack source, String text) {
        source.sendSystemMessage(Component.literal(text).withStyle(ChatFormatting.GREEN));
    }

    private static void warn(CommandSourceStack source, String text) {
        source.sendSystemMessage(Component.literal(text).withStyle(ChatFormatting.YELLOW));
    }

    private static void error(CommandSourceStack source, String text) {
        source.sendSystemMessage(Component.literal(text).withStyle(ChatFormatting.RED));
    }

    private static boolean isDatapackOnDisk() {
        return lastPackRoot != null && Files.exists(lastPackRoot.resolve("pack.mcmeta"));
    }

    private static CompatibilityProfile currentProfile() {
        return compatibilityProfile == null ? CompatibilityProfile.latest() : compatibilityProfile;
    }

    private static String serverName() {
        return server == null ? "unknown" : "Fabric " + server.getServerVersion();
    }

    private static String modVersion() {
        return FabricLoader.getInstance().getModContainer(MOD_ID)
            .map(container -> container.getMetadata().getVersion().getFriendlyString())
            .orElse("2.0.0");
    }

    private static String worldDisplayName(ServerLevel level) {
        if (level.dimension().equals(Level.OVERWORLD)) {
            return "world";
        }
        if (level.dimension().equals(Level.NETHER)) {
            return "world_nether";
        }
        if (level.dimension().equals(Level.END)) {
            return "world_the_end";
        }
        return resourceKeyId(level.dimension());
    }

    private static String dimensionKey(ServerLevel level) {
        if (level.dimension().equals(Level.OVERWORLD)) {
            return "overworld";
        }
        if (level.dimension().equals(Level.NETHER)) {
            return "the_nether";
        }
        if (level.dimension().equals(Level.END)) {
            return "the_end";
        }
        return resourceKeyId(level.dimension());
    }

    private static int readInt(Object target, int fallback, String... methodNames) {
        for (String methodName : methodNames) {
            try {
                Method method = target.getClass().getMethod(methodName);
                Object result = method.invoke(target);
                if (result instanceof Number number) {
                    return number.intValue();
                }
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return fallback;
    }

    private static String resourceKeyId(Object resourceKey) {
        for (String methodName : List.of("identifier", "location")) {
            try {
                Method method = resourceKey.getClass().getMethod(methodName);
                return String.valueOf(method.invoke(resourceKey));
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return String.valueOf(resourceKey);
    }

    private static boolean hasBuildBypass(ModConfig current, ServerPlayer player) {
        if (current.restrictions.singleplayerOwnerBypass && isSingleplayerHost(player)) {
            return true;
        }
        if (checkFabricPermissionApi(player, current.restrictions.bypassPermission)) {
            return true;
        }
        return hasAdminPermission(player.createCommandSourceStack());
    }

    private static boolean checkFabricPermissionApi(ServerPlayer player, String permission) {
        if (permission == null || permission.isBlank()) {
            return false;
        }
        try {
            Class<?> permsClass = Class.forName("me.lucko.fabric.api.permissions.v0.Permissions");
            Method check = permsClass.getMethod("check", net.minecraft.world.entity.Entity.class, String.class, boolean.class);
            Object result = check.invoke(null, player, permission, false);
            return result instanceof Boolean allowed && allowed;
        } catch (ReflectiveOperationException | LinkageError ignored) {
            return false;
        }
    }

    private static boolean isSingleplayerHost(ServerPlayer player) {
        MinecraftServer srv = server;
        if (srv == null || !srv.isSingleplayer()) {
            return false;
        }
        Object ownerProfile = invokeNoArg(srv, "getSingleplayerProfile");
        String ownerName = extractProfileName(ownerProfile);
        String playerName = extractProfileName(player.getGameProfile());
        if (ownerName != null && ownerName.equalsIgnoreCase(playerName)) {
            return true;
        }
        for (Method m : srv.getClass().getMethods()) {
            if (m.getName().equals("isSingleplayerOwner") && m.getParameterCount() == 1) {
                try {
                    Class<?> paramType = m.getParameterTypes()[0];
                    Object arg = paramType.isInstance(player.getGameProfile()) ? player.getGameProfile() : null;
                    if (arg != null) {
                        Object res = m.invoke(srv, arg);
                        if (res instanceof Boolean b) {
                            return b;
                        }
                    }
                } catch (ReflectiveOperationException ignored) {
                }
            }
        }
        return false;
    }

    private static Object invokeNoArg(Object target, String methodName) {
        if (target == null) {
            return null;
        }
        try {
            return target.getClass().getMethod(methodName).invoke(target);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static String extractProfileName(Object profile) {
        if (profile == null) {
            return null;
        }
        for (String methodName : List.of("name", "getName")) {
            Object value = invokeNoArg(profile, methodName);
            if (value instanceof String s && !s.isBlank()) {
                return s;
            }
        }
        return null;
    }

    private static boolean hasAdminPermission(CommandSourceStack source) {
        if (source.getEntity() == null) {
            return true;
        }
        if (source.getEntity() instanceof ServerPlayer player && isSingleplayerHost(player)) {
            return true;
        }
        for (String methodName : List.of("hasPermission", "hasPermissionLevel")) {
            try {
                Method method = source.getClass().getMethod(methodName, int.class);
                Object result = method.invoke(source, 2);
                if (result instanceof Boolean allowed) {
                    return allowed;
                }
            } catch (ReflectiveOperationException ignored) {
            }
        }
        try {
            Object permissionSet = source.getClass().getMethod("permissions").invoke(source);
            Class<?> permissionsClass = Class.forName("net.minecraft.server.permissions.Permissions");
            Object gameMasterPermission = permissionsClass.getField("COMMANDS_GAMEMASTER").get(null);
            Method hasPermission = permissionSet.getClass().getMethod("hasPermission", Class.forName("net.minecraft.server.permissions.Permission"));
            Object result = hasPermission.invoke(permissionSet, gameMasterPermission);
            if (result instanceof Boolean allowed) {
                return allowed;
            }
        } catch (ReflectiveOperationException ignored) {
        }
        return false;
    }

    private static final class ModConfig {
        int targetMaxY = DimensionSpec.MAX_TARGET_Y;
        DimensionConfig overworld = new DimensionConfig(true, null, -64, 2096, 192.33);
        DimensionConfig nether = new DimensionConfig(true, null, 0, 2032, null);
        DimensionConfig end = new DimensionConfig(true, null, 0, 2032, null);
        RestrictionConfig restrictions = new RestrictionConfig();

        static ModConfig defaults() {
            return new ModConfig();
        }

        void fillMissing() {
            if (overworld == null) {
                overworld = new DimensionConfig(true, null, -64, 2096, 192.33);
            }
            if (nether == null) {
                nether = new DimensionConfig(true, null, 0, 2032, null);
            }
            if (end == null) {
                end = new DimensionConfig(true, null, 0, 2032, null);
            }
            if (restrictions == null) {
                restrictions = new RestrictionConfig();
            }
            if (restrictions.bypassPermission == null || restrictions.bypassPermission.isBlank()) {
                restrictions.bypassPermission = "highbuildlimit.bypass";
            }
        }

        DimensionSpec overworldSpec() {
            return overworld.toSpec("overworld", targetMaxY);
        }

        DimensionSpec netherSpec() {
            return nether.toSpec("nether", targetMaxY);
        }

        DimensionSpec endSpec() {
            return end.toSpec("end", targetMaxY);
        }

        DimensionSpec specForLevel(ServerLevel level) {
            if (level.dimension().equals(Level.NETHER)) {
                return netherSpec();
            }
            if (level.dimension().equals(Level.END)) {
                return endSpec();
            }
            return overworldSpec();
        }

        int targetMaxYForLevel(ServerLevel level) {
            if (level.dimension().equals(Level.NETHER)) {
                return nether.targetMaxY != null ? nether.targetMaxY : targetMaxY;
            }
            if (level.dimension().equals(Level.END)) {
                return end.targetMaxY != null ? end.targetMaxY : targetMaxY;
            }
            return overworld.targetMaxY != null ? overworld.targetMaxY : targetMaxY;
        }

        int targetMaxYForScope(String scope) {
            return switch (scope) {
                case "overworld" -> overworld.targetMaxY != null ? overworld.targetMaxY : targetMaxY;
                case "nether" -> nether.targetMaxY != null ? nether.targetMaxY : targetMaxY;
                case "end" -> end.targetMaxY != null ? end.targetMaxY : targetMaxY;
                default -> targetMaxY;
            };
        }

        Integer getScopeRawValue(String scope) {
            return switch (scope) {
                case "overworld" -> overworld.targetMaxY;
                case "nether" -> nether.targetMaxY;
                case "end" -> end.targetMaxY;
                default -> targetMaxY;
            };
        }

        void setScopeValue(String scope, int value) {
            switch (scope) {
                case "overworld" -> overworld.targetMaxY = value;
                case "nether" -> nether.targetMaxY = value;
                case "end" -> end.targetMaxY = value;
                default -> targetMaxY = value;
            }
        }

        void restoreScopeRawValue(String scope, Integer previous) {
            switch (scope) {
                case "overworld" -> overworld.targetMaxY = previous;
                case "nether" -> nether.targetMaxY = previous;
                case "end" -> end.targetMaxY = previous;
                default -> targetMaxY = previous != null ? previous : DimensionSpec.MAX_TARGET_Y;
            }
        }
    }

    private static final class DimensionConfig {
        boolean enabled;
        Integer targetMaxY;
        int minY;
        int logicalHeight;
        Double cloudHeight;

        DimensionConfig(boolean enabled, Integer targetMaxY, int minY, int logicalHeight, Double cloudHeight) {
            this.enabled = enabled;
            this.targetMaxY = targetMaxY;
            this.minY = minY;
            this.logicalHeight = logicalHeight;
            this.cloudHeight = cloudHeight;
        }

        DimensionSpec toSpec(String name, int globalTargetMaxY) {
            int effectiveTarget = targetMaxY != null ? targetMaxY : globalTargetMaxY;
            return DimensionSpec.create(name, enabled, minY, effectiveTarget, logicalHeight, cloudHeight);
        }
    }

    private static final class RestrictionConfig {
        boolean enabled = true;
        boolean singleplayerOwnerBypass = true;
        String bypassPermission = "highbuildlimit.bypass";
        int overworldVanillaMaxY = 319;
        int netherVanillaMaxY = 255;
        int endVanillaMaxY = 255;
        boolean blockPlace = true;
        boolean blockBreak = true;
        boolean buckets = true;
        long notificationCooldownMillis = 1500L;

        int vanillaMaxYForLevel(ServerLevel level) {
            if (level.dimension().equals(Level.NETHER)) {
                return netherVanillaMaxY;
            }
            if (level.dimension().equals(Level.END)) {
                return endVanillaMaxY;
            }
            return overworldVanillaMaxY;
        }
    }
}
