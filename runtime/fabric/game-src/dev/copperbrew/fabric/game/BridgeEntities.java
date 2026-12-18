package dev.copperbrew.fabric.game;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;

/**
 * Vanilla entity types by the class of entity they make, for a mod's entity type Horizon cannot
 * declare: one whose entities are a vanilla class (a mod's boat is a {@code Boat}) is spawned in
 * Horizon as the vanilla type of that class, the one whose name ends most like the mod's.
 */
final class BridgeEntities {
    private static Map<Class<?>, List<EntityType<?>>> byClass;

    private BridgeEntities() {
    }

    static synchronized EntityType<?> vanillaOf(Entity entity, Level level) {
        if (byClass == null) {
            byClass = new HashMap<>();
            for (EntityType<?> type : BuiltInRegistries.ENTITY_TYPE) {
                if (!"minecraft".equals(BuiltInRegistries.ENTITY_TYPE.getKey(type).getNamespace())) {
                    continue;
                }
                try {
                    Entity made = type.create(level, EntitySpawnReason.LOAD);
                    if (made != null) {
                        byClass.computeIfAbsent(made.getClass(), c -> new ArrayList<>()).add(type);
                    }
                } catch (Throwable e) {
                    // a type the bridge's level cannot make (one that needs a real server)
                }
            }
        }
        List<EntityType<?>> candidates = byClass.get(entity.getClass());
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        String path = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).getPath();
        EntityType<?> best = candidates.get(0);
        int bestScore = -1;
        for (EntityType<?> c : candidates) {
            int score = commonSuffix(path, BuiltInRegistries.ENTITY_TYPE.getKey(c).getPath());
            if (score > bestScore) {
                best = c;
                bestScore = score;
            }
        }
        return best;
    }

    /** The length of the longest common ending of two names. */
    static int commonSuffix(String a, String b) {
        int n = 0;
        while (n < a.length() && n < b.length() && a.charAt(a.length() - 1 - n) == b.charAt(b.length() - 1 - n)) {
            n++;
        }
        return n;
    }
}
