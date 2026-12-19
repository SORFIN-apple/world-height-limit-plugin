package ru.sorfin.heightprobe;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Locale;

public final class BlockObserver extends JavaPlugin implements Listener {
    @Override
    public void onEnable() {
        getServer().getPluginManager().registerEvents(this, this);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onPlace(BlockPlaceEvent event) {
        if (event.getBlockPlaced().getY() >= 1900) {
            getLogger().info("HEIGHT_PROBE_PLACE player=" + event.getPlayer().getName()
                + " y=" + event.getBlockPlaced().getY()
                + " cancelled=" + event.isCancelled()
                + " bypass=" + event.getPlayer().hasPermission("highbuildlimit.bypass"));
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length < 2) {
            getLogger().info("HPROBE_ERR usage");
            return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        World world = Bukkit.getWorld(args[1]);
        if (world == null) {
            getLogger().info("HPROBE_ERR unknown world=" + args[1]);
            return true;
        }
        try {
            switch (sub) {
                case "dim" -> probeDimension(world, args.length > 2 ? args[2] : "dim");
                case "chunk" -> probeChunk(world, Integer.parseInt(args[2]), Integer.parseInt(args[3]), args.length > 4 ? args[4] : "chunk");
                case "block" -> probeBlock(world, Integer.parseInt(args[2]), Integer.parseInt(args[3]), Integer.parseInt(args[4]), args.length > 5 ? args[5] : "blk");
                case "fill" -> testFill(
                    world,
                    Integer.parseInt(args[2]), Integer.parseInt(args[3]), Integer.parseInt(args[4]),
                    Integer.parseInt(args[5]), Integer.parseInt(args[6]), Integer.parseInt(args[7]),
                    Material.valueOf(args[8].toUpperCase(Locale.ROOT)),
                    args.length > 9 ? args[9] : "fill"
                );
                case "platform" -> testPlatform(
                    world,
                    Integer.parseInt(args[2]), Integer.parseInt(args[3]), Integer.parseInt(args[4]),
                    Integer.parseInt(args[5]),
                    Material.valueOf(args[6].toUpperCase(Locale.ROOT)),
                    args.length > 7 ? args[7] : "platform"
                );
                default -> getLogger().info("HPROBE_ERR unknown sub=" + sub);
            }
        } catch (Throwable t) {
            getLogger().severe("HPROBE_EX " + sub + ": " + t);
        }
        return true;
    }

    private void probeDimension(World world, String tag) throws Exception {
        Object serverLevel = world.getClass().getMethod("getHandle").invoke(world);
        Object dimType = serverLevel.getClass().getMethod("dimensionType").invoke(serverLevel);
        String attrs = "";
        String hasAmbientColor = "n/a";
        try {
            Object a = dimType.getClass().getMethod("attributes").invoke(dimType);
            attrs = String.valueOf(a);
            Class<?> envAttrsClass = Class.forName("net.minecraft.world.attribute.EnvironmentAttributes");
            Class<?> envAttrClass = Class.forName("net.minecraft.world.attribute.EnvironmentAttribute");
            Object ambientKey = envAttrsClass.getField("AMBIENT_LIGHT_COLOR").get(null);
            hasAmbientColor = String.valueOf(a.getClass().getMethod("contains", envAttrClass).invoke(a, ambientKey));
        } catch (Throwable ignored) {
        }
        String clock = "n/a";
        try {
            clock = String.valueOf(dimType.getClass().getMethod("defaultClock").invoke(dimType));
        } catch (Throwable ignored) {
        }
        getLogger().info("HPROBE_DIM tag=" + tag
            + " world=" + world.getName()
            + " env=" + world.getEnvironment()
            + " minY=" + world.getMinHeight()
            + " maxY=" + (world.getMaxHeight() - 1)
            + " hasSky=" + dimType.getClass().getMethod("hasSkyLight").invoke(dimType)
            + " ambient=" + dimType.getClass().getMethod("ambientLight").invoke(dimType)
            + " logicalH=" + dimType.getClass().getMethod("logicalHeight").invoke(dimType)
            + " hasAmbientColor=" + hasAmbientColor
            + " clock=" + clock
            + " attrs=" + attrs);
    }

    private void probeChunk(World world, int cx, int cz, String tag) {
        world.getChunkAt(cx, cz);
        int bx = (cx << 4) + 8;
        int bz = (cz << 4) + 8;
        int minY = world.getMinHeight();
        int maxY = world.getMaxHeight() - 1;
        int highestY = world.getHighestBlockYAt(bx, bz);
        StringBuilder sb = new StringBuilder();
        sb.append("HPROBE_CHUNK tag=").append(tag)
            .append(" world=").append(world.getName())
            .append(" c=").append(cx).append(",").append(cz)
            .append(" range=").append(minY).append("..").append(maxY)
            .append(" highestY=").append(highestY);
        int[] ys = new int[] { highestY + 1, 64, 100, 128, 255, 256, 319, 320, 350, 500, 1000, 1999, 2000 };
        for (int y : ys) {
            if (y < minY || y > maxY) continue;
            Block b = world.getBlockAt(bx, y, bz);
            sb.append(" y").append(y).append("=")
                .append(b.getLightFromSky()).append("/")
                .append(b.getLightFromBlocks()).append("/")
                .append(b.getLightLevel()).append("(").append(b.getType().name()).append(")");
        }
        getLogger().info(sb.toString());
    }

    private void probeBlock(World world, int x, int y, int z, String tag) {
        Block b = world.getBlockAt(x, y, z);
        getLogger().info("HPROBE_BLK tag=" + tag
            + " world=" + world.getName()
            + " xyz=" + x + "," + y + "," + z
            + " type=" + b.getType()
            + " sky=" + b.getLightFromSky()
            + " blk=" + b.getLightFromBlocks()
            + " lvl=" + b.getLightLevel());
    }

    private void testFill(World world, int x1, int y1, int z1, int x2, int y2, int z2, Material material, String tag) {
        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minY = Math.max(world.getMinHeight(), Math.min(y1, y2));
        int maxY = Math.min(world.getMaxHeight() - 1, Math.max(y1, y2));
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
        int changed = 0;
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    world.getBlockAt(x, y, z).setType(material, true);
                    changed++;
                }
            }
        }
        getLogger().info("HPROBE_FILL tag=" + tag + " world=" + world.getName() + " changed=" + changed);
    }

    private void testPlatform(World world, int cx, int y, int cz, int radius, Material material, String tag) {
        testFill(world, cx - radius, y, cz - radius, cx + radius, y, cz + radius, material, tag);
    }
}
