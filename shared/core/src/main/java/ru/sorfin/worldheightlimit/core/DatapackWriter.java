package ru.sorfin.worldheightlimit.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import java.util.function.Supplier;

public final class DatapackWriter {

    private DatapackWriter() {
    }

    public static boolean syncDatapack(
        Path saveRoot,
        String packName,
        CompatibilityProfile profile,
        DimensionSpec overworld,
        DimensionSpec nether,
        DimensionSpec end
    ) throws IOException {
        Path packRoot = saveRoot.resolve("datapacks").resolve(packName);
        Path dimensionRoot = packRoot.resolve("data").resolve("minecraft").resolve("dimension_type");

        boolean changed = false;
        changed |= writeIfChanged(packRoot.resolve("pack.mcmeta"), profile.packMcmetaJson());
        changed |= syncDimension(dimensionRoot.resolve("overworld.json"), overworld, () -> profile.buildOverworldJson(overworld));
        changed |= syncDimension(dimensionRoot.resolve("the_nether.json"), nether, () -> profile.buildNetherJson(nether));
        changed |= syncDimension(dimensionRoot.resolve("the_end.json"), end, () -> profile.buildEndJson(end));
        return changed;
    }

    private static boolean syncDimension(Path file, DimensionSpec spec, Supplier<String> contentSupplier) throws IOException {
        if (!spec.enabled()) {
            return Files.deleteIfExists(file);
        }
        return writeIfChanged(file, contentSupplier.get());
    }

    private static boolean writeIfChanged(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        String existing = Files.exists(path) ? Files.readString(path, StandardCharsets.UTF_8) : null;
        if (content.equals(existing)) {
            return false;
        }
        Files.writeString(path, content, StandardCharsets.UTF_8);
        return true;
    }
}
