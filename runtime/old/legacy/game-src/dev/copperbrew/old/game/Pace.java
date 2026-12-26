package dev.copperbrew.old.game;

import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.entity.Entity;

/** When a creature is drawn: at a client's pace however fast the world ticks, less often from afar. */
final class Pace {
    private static final Map<Entity, Long> SEEN = new WeakHashMap<>();

    private Pace() {
    }

    static boolean due(Entity twin, List<?> players) {
        double nearest = Double.MAX_VALUE;
        for (Object one : players) {
            Entity player = (Entity) one;
            double x = player.posX - twin.posX, y = player.posY - twin.posY, z = player.posZ - twin.posZ;
            nearest = Math.min(nearest, x * x + y * y + z * z);
        }
        long now = System.nanoTime();
        Long last = SEEN.get(twin);
        if (last != null && now - last < (nearest < 48 * 48 ? 40_000_000L : 140_000_000L)) {
            return false;
        }
        SEEN.put(twin, now);
        return true;
    }
}
