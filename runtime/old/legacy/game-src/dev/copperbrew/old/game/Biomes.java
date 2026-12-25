package dev.copperbrew.old.game;

/** Vanilla's biomes of the old games and of 26.3. */
final class Biomes {
    private Biomes() {
    }

    /** What each biome of 26.3 was: first its old name, then those it has now. */
    static final String[][] WAS = {
        {"plains", "plains", "meadow"}, {"desert", "desert"}, {"extreme_hills", "windswept_hills", "windswept_gravelly_hills", "stony_peaks"},
        {"extreme_hills_with_trees", "windswept_forest"}, {"forest", "forest", "dappled_forest"}, {"mutated_forest", "flower_forest", "cherry_grove"},
        {"taiga", "taiga"}, {"swampland", "swamp", "mangrove_swamp"}, {"river", "river"}, {"hell", "nether_wastes", "crimson_forest", "warped_forest", "soul_sand_valley", "basalt_deltas"},
        {"sky", "the_end", "end_highlands", "end_midlands", "end_barrens", "small_end_islands"}, {"frozen_ocean", "frozen_ocean", "deep_frozen_ocean"},
        {"frozen_river", "frozen_river"}, {"ice_flats", "snowy_plains", "snowy_slopes"}, {"ice_mountains", "frozen_peaks", "jagged_peaks"},
        {"mutated_ice_flats", "ice_spikes"}, {"mushroom_island", "mushroom_fields"}, {"beaches", "beach"}, {"jungle", "jungle", "bamboo_jungle"},
        {"jungle_edge", "sparse_jungle"}, {"ocean", "ocean", "cold_ocean", "lukewarm_ocean", "warm_ocean"}, {"deep_ocean", "deep_ocean", "deep_cold_ocean", "deep_lukewarm_ocean"},
        {"stone_beach", "stony_shore"}, {"cold_beach", "snowy_beach"}, {"birch_forest", "birch_forest"}, {"mutated_birch_forest", "old_growth_birch_forest"},
        {"roofed_forest", "dark_forest", "pale_garden"}, {"taiga_cold", "snowy_taiga", "grove"}, {"redwood_taiga", "old_growth_pine_taiga"},
        {"mutated_redwood_taiga", "old_growth_spruce_taiga"}, {"savanna", "savanna"}, {"savanna_rock", "savanna_plateau"}, {"mutated_savanna", "windswept_savanna"},
        {"mutated_plains", "sunflower_plains"}, {"mesa", "badlands"}, {"mutated_mesa", "eroded_badlands"}, {"mesa_rock", "wooded_badlands"}};
    /** Their numbers, in the same order. */
    static final int[] NUMBERS = {1, 2, 3, 34, 4, 132, 5, 6, 7, 8, 9, 10, 11, 12, 13, 140, 14, 16, 21, 23, 0, 24, 25, 26, 27, 155, 29, 30, 32, 160, 35, 36, 163, 129, 37, 165, 38};
}
