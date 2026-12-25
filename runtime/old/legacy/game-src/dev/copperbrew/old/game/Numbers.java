package dev.copperbrew.old.game;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.function.IntConsumer;
import net.minecraftforge.common.DimensionManager;

/**
 * The numbers given to Horizon's dimensions that this game's mods do not have. Each world keeps its
 * own (`dimensions.txt`): the mods' saved data names a dimension by its number.
 */
final class Numbers {
    private static final Map<String, Integer> GIVEN = new HashMap<>();
    private static File file;

    private Numbers() {
    }

    /** A world opens, its mods' own dimensions already in {@code all}. */
    static void open(File world, Map<String, Integer> all, IntConsumer register) throws IOException {
        file = new File(world, "dimensions.txt");
        if (!file.exists()) {
            return;
        }
        for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
            int at = line.lastIndexOf('=');
            if (at < 0) {
                continue;
            }
            int number = Integer.parseInt(line.substring(at + 1).trim());
            String name = line.substring(0, at);
            if (!all.containsKey(name) && !DimensionManager.isDimensionRegistered(number)) { // or a mod added since has either
                register.accept(number);
                all.put(name, number);
                GIVEN.put(name, number);
            }
        }
    }

    static int give(String name, IntConsumer register) {
        int number = DimensionManager.getNextFreeDimId();
        register.accept(number);
        GIVEN.put(name, number);
        StringBuilder out = new StringBuilder();
        GIVEN.forEach((n, i) -> out.append(n).append('=').append(i).append('\n'));
        try {
            Files.write(file.toPath(), out.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return number;
    }

    /** The world closed: the next one has numbers of its own. */
    static void close(Map<String, Integer> all) {
        GIVEN.forEach((name, number) -> {
            all.remove(name);
            DimensionManager.unregisterDimension(number);
        });
        GIVEN.clear();
    }
}
