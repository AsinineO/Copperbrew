package dev.copperbrew.fabric.game;

import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;

/** Damage was an object with a word for a name; 26.3 has damage types with names. */
final class OldDamage {
    private OldDamage() {
    }

    /** The words that became another name than their own with underscores. */
    private static final Map<String, String> NAMES = Map.of("player", "player_attack", "mob", "mob_attack", "explosion", "explosion",
            "explosion.player", "player_explosion", "anvil", "falling_anvil", "fireball", "fireball", "thrown", "thrown", "even_more_magic", "magic");
    private static final Map<String, DamageSource> KNOWN = new HashMap<>();

    static {
        for (var field : DamageSource.class.getFields()) {
            if (Modifier.isStatic(field.getModifiers()) && field.getType() == DamageSource.class) {
                try {
                    DamageSource source = (DamageSource) field.get(null);
                    KNOWN.put(type(source), source);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
    }

    /** What 26.3 calls it; a mod's own kind has no counterpart, so it hurts as plain damage. */
    static String type(DamageSource source) {
        String word = source.msgId;
        String name = NAMES.getOrDefault(word, word.replaceAll("([A-Z])", "_$1").toLowerCase(Locale.ROOT));
        return "minecraft:" + (KNOWN.isEmpty() || KNOWN.containsKey("minecraft:" + name) || NAMES.containsValue(name) || name.equals("arrow")
                || name.equals("trident") || name.equals("sting") || name.equals("thorns") || name.equals("indirect_magic") ? name : "generic");
    }

    /** A hit of 26.3's damage type {@code type} from {@code attacker}. */
    static DamageSource of(String type, Entity attacker) {
        if (attacker instanceof Player player) {
            return DamageSource.playerAttack(player);
        }
        if (attacker instanceof LivingEntity living) {
            return DamageSource.mobAttack(living);
        }
        return KNOWN.getOrDefault(type, DamageSource.GENERIC);
    }
}
