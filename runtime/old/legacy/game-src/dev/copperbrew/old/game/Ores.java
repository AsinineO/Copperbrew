package dev.copperbrew.old.game;

import java.util.HashMap;
import java.util.Map;

/** The old ore dictionary's names as the item tags that took their place ({@code ingotCopper} is {@code c:ingots/copper}). */
final class Ores {
    private Ores() {
    }

    /** A kind and its folder; a name that is all of it stands for its whole tag. */
    private static final Map<String, String> KINDS = new HashMap<>();
    private static final Map<String, String> WHOLE = new HashMap<>();

    static {
        for (String pair : ("ore ores,ingot ingots,nugget nuggets,dust dusts,gem gems,gear gears,plate plates,rod rods,stick rods,block storage_blocks,"
                + "dye dyes,crop crops,seed seeds,wire wires,coin coins,circuit circuits,food foods,bucket buckets,chest chests,nether_ore ores").split(",")) {
            String[] parts = pair.split(" ");
            KINDS.put(parts[0], parts[1]);
        }
        for (String pair : ("plankWood minecraft:planks,logWood minecraft:logs,slabWood minecraft:wooden_slabs,stairWood minecraft:wooden_stairs,"
                + "fenceWood minecraft:wooden_fences,doorWood minecraft:wooden_doors,treeSapling minecraft:saplings,treeLeaves minecraft:leaves,"
                + "stickWood c:rods/wooden,cobblestone c:cobblestones,stone c:stones,sand c:sands,sandstone c:sandstone/blocks,blockGlass c:glass_blocks,"
                + "paneGlass c:glass_panes,gunpowder c:gunpowders,string c:strings,leather c:leathers,feather c:feathers,bone c:bones,slimeball c:slime_balls,"
                + "enderpearl c:ender_pearls,obsidian c:obsidians,netherrack c:netherracks,gravel c:gravels,workbench c:player_workstations/crafting_tables,"
                + "chest c:chests,chestWood c:chests/wooden,chestEnder c:chests/ender,chestTrapped c:chests/trapped,record c:music_discs,"
                + "egg c:eggs,dye c:dyes,netherStar c:nether_stars,gemLapis c:gems/lapis,endstone c:end_stones,"
                + "blockPrismarineBrick c:storage_blocks/prismarine_brick").split(",")) {
            String[] parts = pair.split(" ");
            WHOLE.put(parts[0], parts[1]);
        }
    }

    private static String snake(String camel) {
        return camel.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_]", "_").replaceAll("^_+", "");
    }

    static String tag(String ore) {
        String whole = WHOLE.get(ore);
        if (whole != null) {
            return whole;
        }
        int kind = 0;
        while (kind < ore.length() && !Character.isUpperCase(ore.charAt(kind))) {
            kind++;
        }
        String folder = KINDS.get(ore.substring(0, kind));
        return "c:" + (folder != null && kind < ore.length() ? folder + "/" + snake(ore.substring(kind)) : snake(ore));
    }

    /** A self-check, at every export. */
    static void check() {
        if (!tag("ingotCopper").equals("c:ingots/copper") || !tag("dyeLightBlue").equals("c:dyes/light_blue") || !tag("itemRubber").equals("c:item_rubber")) {
            throw new AssertionError(tag("ingotCopper") + " " + tag("dyeLightBlue") + " " + tag("itemRubber"));
        }
    }
}
