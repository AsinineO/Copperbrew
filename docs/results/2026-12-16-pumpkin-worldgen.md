# Does Pumpkin's terrain follow worldgen datapacks? 16 December 2026

Read from Pumpkin's source at 4cea3e6 (15 December 2026). No server was run.

## What a datapack can change today

- **Jigsaw structure pieces.** Template pools and processor lists load from datapacks at runtime
  and take precedence over vanilla's (`register_dynamic_template_pool`,
  `register_dynamic_processor_list` in `pumpkin-world`), so a datapack can replace the pieces of
  existing jigsaw structures such as villages.
- **What clients are told.** Dynamic registries, including `worldgen/biome`,
  `worldgen/density_function` and `worldgen/configured_feature`, are loaded and sent to clients
  during login (`CRegistryData`), along with tags, loot tables and recipes.

## What it cannot change today

The world generator (`VanillaGenerator::new_with_all_settings`) takes everything else from data
compiled into the program by `pumpkin-data`'s build script, chosen only by built-in names:
noise settings (`NoiseSettings::from_name`), the noise router (`BaseNoiseRouters::from_name`),
surface rules (`MaterialRule::from_name`), biomes (`Biome::from_id`), carvers, features and
structure sets (`StructureSet::ALL`). World presets are vanilla's own JSON, built into the program.
So a datapack's own noise settings, density functions, surface rules, biomes, features or new
structures do not affect generated terrain.

## What it would take

The generator already builds its noise system at startup from a description: a flat list of
noise steps (`BaseNoiseRouter::full_component_stack`) that the build script makes from vanilla's
JSON. A patch can run the same conversion on a datapack's JSON when the server starts, and hand
the result to `ProtoNoiseRouters::generate` exactly as today. That covers terrain shape (noise
settings, density functions) and is a self-contained change to offer upstream. Custom biomes,
surface rules and features are larger: biomes are compiled tables with numeric IDs, and features
are Rust code per feature type.

## For Copperbrew

Worldgen mods on Pumpkin (Biomes O' Plenty with TerraBlender, YUNG's, Twilight Forest's
dimensions) need this patch, plus hook points in the generator's code for mods that change
generation in Java (as YUNG's API's `NoiseChunk` and `Beardifier` mixins do).

Horizon's own server already has the data side. Its generator applies a world's data packs over
its built-in worldgen data the way vanilla does, a later pack's file replacing an earlier one's,
for noise settings, density functions and the other folders it reads
(`crates/horizon-world/src/worldgen/overrides.rs`, at 20a7c9e), and it lets mods add density
function types (`mod_density_functions.rs`). So until Pumpkin has the patch, servers with worldgen
mods should run on Horizon's server.
