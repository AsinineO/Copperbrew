package dev.copperbrew.old.game;

import java.util.List;
import java.util.Map;

/** Vanilla's particles and kinds of damage, by the names they have now. */
final class Words {
    private Words() {
    }

    private static final Map<String, String> PARTICLES = Map.ofEntries(Map.entry("explode", "poof"), Map.entry("largeexplode", "explosion"),
            Map.entry("hugeexplosion", "explosion_emitter"), Map.entry("fireworksSpark", "firework"), Map.entry("bubble", "bubble"), Map.entry("splash", "splash"),
            Map.entry("wake", "fishing"), Map.entry("suspended", "underwater"), Map.entry("depthsuspend", "mycelium"), Map.entry("crit", "crit"),
            Map.entry("magicCrit", "enchanted_hit"), Map.entry("smoke", "smoke"), Map.entry("largesmoke", "large_smoke"), Map.entry("spell", "effect"),
            Map.entry("instantSpell", "instant_effect"), Map.entry("witchMagic", "witch"), Map.entry("dripWater", "dripping_water"), Map.entry("dripLava", "dripping_lava"),
            Map.entry("angryVillager", "angry_villager"), Map.entry("happyVillager", "happy_villager"), Map.entry("townaura", "mycelium"), Map.entry("note", "note"),
            Map.entry("portal", "portal"), Map.entry("enchantmenttable", "enchant"), Map.entry("flame", "flame"), Map.entry("lava", "lava"), Map.entry("cloud", "cloud"),
            Map.entry("snowballpoof", "item_snowball"), Map.entry("snowshovel", "poof"), Map.entry("slime", "item_slime"), Map.entry("heart", "heart"),
            Map.entry("droplet", "rain"), Map.entry("dragonbreath", "dragon_breath"), Map.entry("endRod", "end_rod"), Map.entry("damageIndicator", "damage_indicator"),
            Map.entry("sweepAttack", "sweep_attack"), Map.entry("totem", "totem_of_undying"), Map.entry("spit", "spit"));

    /** The particle's name now, or null where there is none like it. */
    static String particle(String name) {
        String now = name.equals("reddust") ? "dust{color:[1.0,0.0,0.0],scale:1.0}" : PARTICLES.get(name);
        return now == null ? null : "minecraft:" + now;
    }

    private static final String[][] DAMAGES = {{"inFire", "in_fire"}, {"onFire", "on_fire"}, {"lightningBolt", "lightning_bolt"}, {"hotFloor", "hot_floor"},
        {"inWall", "in_wall"}, {"outOfWorld", "out_of_world"}, {"outOfWorld", "generic_kill"}, {"flyIntoWall", "fly_into_wall"}, {"dragonBreath", "dragon_breath"}, {"fallingBlock", "falling_block"},
        {"mob", "mob_attack"}, {"player", "player_attack"}, {"indirectMagic", "indirect_magic"}, {"explosion.player", "player_explosion"}, {"anvil", "falling_anvil"}};
    private static final List<String> SAME = java.util.Arrays.asList("lava", "cramming", "drown", "starve", "cactus", "fall", "generic", "magic", "wither", "arrow", "thrown",
            "thorns", "explosion", "fireworks", "fireball");

    /** The damage type that is 26.3's for a hit of an old game. */
    static String damage(String type, boolean unblockable) {
        for (String[] pair : DAMAGES) {
            if (pair[0].equals(type)) {
                return "minecraft:" + pair[1];
            }
        }
        return "minecraft:" + (SAME.contains(type) ? type : unblockable ? "magic" : "generic");
    }

    /** What an old game calls a damage type of 26.3's. */
    static String was(String type) {
        String old = type.substring(type.indexOf(':') + 1);
        for (String[] pair : DAMAGES) {
            old = old.equals(pair[1]) ? pair[0] : old;
        }
        return old;
    }
}
