# Fabric and NeoForge mods in one game

Today a Copperbrew game runs one Java process with one loader: the Fabric front end
(`runtime/fabric`) or the NeoForge front end (`runtime/neoforge`). Real modpacks mix both. This is
the plan to run both front ends in one game, without per-mod code.

## Why two processes, not one

Fabric Loader and NeoForge's FML each own the game they start: their own class loader, Minecraft
patched or mixed their own way, their own registries and event buses. Putting both in one process
means rewriting one loader on top of the other (what Sinytra Connector does for Fabric mods on
NeoForge, years of work). Two processes keep each loader exactly as on Java, which is Copperbrew's
rule: mods run as their original bytecode on their real loader.

## How

1. **One process per loader group.** The bridge config holds a list of commands instead of one,
   each named by its loader and with its own mods. Each gets its own helpers for world generation.
2. **Ownership by namespace.** The export of each process lists its blocks, items, features,
   structures, dimensions, creatures and portals by id. The packer (`horizon_pack.py`) merges the
   exports into one Horizon pack and writes an owner table: namespace -> process.
3. **Routing.** The bridge sends a request to the process owning what it names: a block hook to the
   block's owner, a feature to the feature's owner, a creature tick to the creature's owner, a
   dimension's terrain to the dimension's owner. Events every mod hears (server tick, rules, world
   open, save, player join) go to every process.
4. **Stand-ins for the other side's content.** A Fabric mod's code may meet a NeoForge mod's block
   (a Waystone placed in the Twilight Forest, a Tinkers tool used on a Biomes O' Plenty log). Each
   process registers plain stand-in blocks and items for the other processes' ids, with the states,
   shape, hardness and tags from their export, so `get` answers and item stacks always decode. A
   stand-in has no behaviour of its own: anything that needs the real block's code (its use, its
   tick) is routed to its owner by step 3.
5. **Shared data stays in Horizon.** Blocks, block entities' saved data and items live in Horizon's
   world, which both processes read and write through the existing questions, so neither keeps a
   private copy that could disagree.

## Costs and limits

- Memory: one more Java process (and its world generation helpers), about 1 to 2 GB.
- A call from one loader's mod straight into another loader's mod's classes (an API one mod offers
  another) cannot cross processes. Such mods are rare across loaders, since a mod built against
  another's API ships for the same loader.
- Order of events across processes is per tick, not per call.

## Steps

1. Bridge: several links, an owner table, routing by namespace, broadcast events.
2. Packer: merge several exports; write the owner table and the stand-in lists.
3. Java (shared game-src): register stand-ins from a list at start-up.
4. Test: Waystones and Biomes O' Plenty (Fabric) with Twilight Forest and Tinkers (NeoForge).

## Status (19 December 2026)

Steps 1, 2 and 4 are done and tested (`docs/known-bugs.md`, "Fabric and NeoForge mods together").
Step 3 is done in its simplest form: another loader's block reads as bedrock and another loader's
item as a placeholder carrying it, rather than stand-ins with the real shapes and tags. Run the
packer with one export, `--loader` and `--bridge` per loader:

```
python scripts/horizon_pack.py fabric-export.json neoforge-export.json \
  --loader fabric --bridge "$(cat fabric-command.json)" --loader neoforge --bridge "$(cat neoforge-command.json)" \
  --jar ... --id copperbrew_mixed --disable copperbrew_fabric --disable copperbrew_neoforge --instance ...
```

