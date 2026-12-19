package ru.sorfin.worldheightlimit.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Comparator;
import java.util.function.Supplier;
import java.util.stream.Stream;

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
        if (!overworld.enabled() && !nether.enabled() && !end.enabled()) {
            return deleteDirectoryIfExists(packRoot);
        }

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
        Path parent = path.getParent();
        Files.createDirectories(parent);
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (Files.exists(path) && Arrays.equals(Files.readAllBytes(path), bytes)) {
            return false;
        }
        Path tmp = Files.createTempFile(parent, "." + path.getFileName() + "-", ".tmp");
        boolean moved = false;
        try {
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException | UnsupportedOperationException ex) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
        return true;
    }

    private static boolean deleteDirectoryIfExists(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return false;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
        return true;
    }
}
