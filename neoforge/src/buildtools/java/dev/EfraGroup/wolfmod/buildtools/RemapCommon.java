package dev.EfraGroup.wolfmod.buildtools;

import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.tinyremapper.OutputConsumerPath;
import net.fabricmc.tinyremapper.TinyRemapper;
import net.fabricmc.tinyremapper.TinyUtils;

/**
 * Remaps the Yarn-named :common jar to Mojang names in two chained passes:
 * named -> intermediary (Yarn mappings), then intermediary -> mojang (the
 * NeoForge layered mappings). This is what lets the NeoForge module compile
 * against the Mojang-named Minecraft while the shared sources stay in Yarn.
 *
 * <p>Invoked by the {@code remapCommonToMojang} Gradle task in
 * neoforge/build.gradle.
 */
public final class RemapCommon {

    private RemapCommon() {
    }

    public static void main(String[] args) throws Exception {
        Path input = Path.of(args[0]);
        Path output = Path.of(args[1]);
        Path yarn = Path.of(args[2]);
        Path mojang = Path.of(args[3]);
        Path mcJar = Path.of(args[4]);

        Path intermediate = output.resolveSibling(output.getFileName() + ".intermediate.jar");
        remap(input, intermediate, yarn, "named", "intermediary", mcJar);
        remap(intermediate, output, mojang, "intermediary", "mojang", mcJar);
        Files.deleteIfExists(intermediate);
    }

    private static void remap(Path from, Path to, Path mappings, String sourceNs, String targetNs, Path mcJar)
            throws Exception {
        TinyRemapper remapper = TinyRemapper.newRemapper()
                .withMappings(TinyUtils.createTinyMappingProvider(mappings, sourceNs, targetNs))
                .ignoreConflicts(true)
                .build();
        try (OutputConsumerPath consumer = new OutputConsumerPath.Builder(to).build()) {
            consumer.addNonClassFiles(from);
            remapper.readInputsAsync(from);
            remapper.readClassPathAsync(mcJar);
            remapper.apply(consumer);
        } finally {
            remapper.finish();
        }
    }
}
