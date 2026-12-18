# Known bugs

Bugs found while testing, with what is known about each. Newest first.

## Horizon bridge

- **A waystone's top half appears a moment after its bottom half** (seen by the owner, 18 December
  2026, Waystones in Horizon nightly-2026-12-06). Horizon places the bottom half; the top half comes
  from Waystones' own `setPlacedBy`, which runs in Copperbrew after Horizon's `on_block_placed_by`
  notice. Each block read and write it makes is a round trip over the pipe to the Java process.
  Measured on nightly-2026-12-13: the top half was missing in the first read after placing and
  present 0.25 to 0.5 s later, with Copperbrew already started. Not yet profiled; likely causes are the round trips themselves, the bridge's first call waiting for
  Copperbrew to finish starting, or the two writes reaching the client in different ticks. Not
  urgent: fix with speed work (batch the writes, or answer reads from a copy of the area sent with
  the notice).
- **`horizon-launcher play --instance copperbrew-test` started the plain game** after the launcher
  update and a `native-build --update`, though `instance list` names the native build; the world then
  asks for the missing bridge. Workaround: `play --version native-7ec3f5b-…` (the name
  `native-build` prints).
- **Fixed: the two halves of a waystone break separately** (seen by the owner, fixed 18 December
  2026). A mod block whose behaviour differs from its template (the export compares their classes
  and settings) now runs its own `updateShape`, and breaking any mod block runs its own
  `playerWillDestroy` first: breaking either half of a waystone removes both (tested in the game).
- **Fixed: Waystones' screens do not open** (fixed 18 December 2026). The mods' client side now
  runs in Copperbrew beside the server; Waystones' "Edit Waystone" and "Select your destination"
  screens draw in Horizon, take clicks, keys and typing, and teleports are carried out on the
  Horizon player (tested in the game, with Waystones alone and with Biomes O' Plenty loaded).
- **Mods' leashed animals do not travel with a waystone teleport.** Entities live in Horizon and
  the bridge does not carry them yet, so mods' searches for nearby entities find none.
- **Fixed: a mod's scheduled and random ticks run Horizon's template behaviour** (fixed 18 December
  2026). Blocks whose behaviour differs from their template run their own `tick` and `randomTick`
  in Copperbrew, with light from Horizon: a Biomes O' Plenty fir sapling grew into a fir by itself.
  Blocks that behave exactly as their template (fir leaves as spruce leaves) stay on Horizon's code.
- **Fixed: decaying mod leaves fail to drop** (fixed 18 December 2026). The bridge loads the loot
  tables from the mods' and vanilla's data as a server does, and item entities the mods' code adds
  are summoned in Horizon with their full item data, motion and pickup delay. Loot rolls use random
  sequences seeded from 0, not the world's seed (Horizon's seed is not passed yet).
- **Fixed: mods read vanilla's default game rules** (fixed 18 December 2026): Horizon's rules are
  sent when a world opens and whenever one changes. Tested: with `block_drops` off, decaying mod
  leaves drop nothing.
- **Neighbour changes (`neighborChanged`) run the mod block's own code** (18 December 2026), but
  Horizon hands that hook a read-only level, so blocks the code writes there are made at the end of
  the server tick, not at once. None of Waystones, Balm or Biomes O' Plenty uses `neighborChanged`,
  so its effect is untested.
- **Bone meal before the bridge is ready, and on the client's prediction, waits for Copperbrew.**
  Each bone meal asks Copperbrew three questions; a slow answer stalls that tick.
- **Biomes O' Plenty's blood and liquid null blocks have no item** in Horizon: Horizon makes a
  block's item from its template's, and water has none, so the export leaves those two items out.
- **Fixed: block entity data is not kept** (fixed 18 December 2026). The mods' block entities and
  saved data are kept in the world's own folder (`<world>/copperbrew/`), so they travel with the
  world and its backups; written every 5 seconds of activity and when the world closes. Tested: a
  waystone keeps its id across a restart of the game. Horizon itself does not hold this data.
- **Fixed: block entities of vanilla blocks the mods fill stay in Copperbrew** (fixed 18 December
  2026). Data the mods' code gives a vanilla block (a Biomes O' Plenty tree's bee nest and its bees)
  goes to Horizon's copy of the block. Horizon's feature writes make such a block without its data
  (`FeatureContext::block_entity` is "not yet backed"), so the bridge sets the same block again with
  its data, strictly, once its chunk is in the world. A Horizon patch backing that call would be
  cleaner; offer it upstream. Copperbrew does not read the data back from Horizon: mods' code that
  reads a vanilla block's data later sees it empty.
- **Mods' world generation is still slower than Horizon's own** (seen by the owner, 18 December
  2026, Biomes O' Plenty). A mod's own features (trees, decorations) run in Copperbrew one at a
  time, so Horizon's world generation threads queue for the bridge. Since 18 December a feature's
  writes go back with its answer in one message and sections are read by state value: a feature
  takes 5.6 ms in Java on average (23 ms before), about 104 questions (470 before), most of them
  reading 16x16x16 sections. Next: keep sections between features while nothing else wrote to them,
  and run several features at once.
- **Later updates a mod's feature asks for during world generation are dropped**: Horizon's
  worldgen context has no way to schedule them, so leaves placed by a mod's tree don't settle until
  something else updates them.
- **Entities the mods' code adds are summoned in Horizon** with their saved data (18 December 2026),
  but none of the tested mods adds one, so this is untested. A mod's own entity type is summoned as
  the vanilla type of the same class (a mod's boat as a vanilla boat); one with its own class (a mod's
  creature with its own AI) is left out, logged. Creatures with their own code need the Java side to
  run them while Horizon shows them: the main work for Twilight Forest.
- **A mod's boats are vanilla boats in Horizon**: Horizon's entity types copy only a snowball and a
  few mobs, so Biomes O' Plenty's boat items copy a vanilla boat item of the same kind (a chest boat
  copies a chest boat, by the closest name), and place and drop that vanilla boat.
- **A mod's own tint source that mixes biome colours in its own way** (not just grass, foliage, dry
  foliage, water or a fixed colour) is drawn with its colour without a world, with a warning in the
  export. None of the tested mods has one.
- **Mod-defined item components are left out** (`waystones:blank_scroll`, `waystones:description`,
  `waystones:return_scroll`): Horizon refuses component types it does not know.

## Ristretto

- **Rare crash on a cached start in plain mode**: tokio `rwlock.rs:441` "entered unreachable code",
  then a segfault (1 of 6 runs, 17 December 2026). Cause unknown; plain mode stays off by default.
