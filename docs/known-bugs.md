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
- **The two halves of a waystone break separately** (seen by the owner, 18 December 2026):
  breaking the top leaves the bottom, and breaking the bottom leaves the top, as if they were two
  unrelated blocks. In Minecraft, Waystones' `playerWillDestroy` removes the other half, and its
  `updateShape` turns a half whose partner is gone into air. Neither crosses the bridge yet: Horizon
  breaks the half it was asked to and tells Copperbrew nothing. Fix after the functionality: bridge
  breaking (`playerWillDestroy`, `playerDestroy`) and neighbour shape updates (`updateShape`), and
  the drops, which should come from one half only.
- **Fixed: Waystones' screens do not open** (fixed 18 December 2026). The mods' client side now
  runs in Copperbrew beside the server; Waystones' "Edit Waystone" and "Select your destination"
  screens draw in Horizon, take clicks, keys and typing, and teleports are carried out on the
  Horizon player (tested in the game, with Waystones alone and with Biomes O' Plenty loaded).
- **Mods' leashed animals do not travel with a waystone teleport.** Entities live in Horizon and
  the bridge does not carry them yet, so mods' searches for nearby entities find none.
- **A mod's scheduled tick runs Horizon's template behaviour, not the mod's.** Scheduled ticks
  reach Horizon (fir leaves after a tree grows), but when one fires, Horizon runs its template
  block's code (oak leaves for fir leaves). Fix: bridge `tick_block` and `random_tick` too (also
  needed for saplings growing on their own).
- **Bone meal before the bridge is ready, and on the client's prediction, waits for Copperbrew.**
  Each bone meal asks Copperbrew three questions; a slow answer stalls that tick.
- **Biomes O' Plenty's blood and liquid null blocks have no item** in Horizon: Horizon makes a
  block's item from its template's, and water has none, so the export leaves those two items out.
- **Block entity data is not kept in Horizon.** Copperbrew holds the mods' block entities in memory,
  so a waystone's block-side data is gone after Horizon restarts (Waystones' own list of waystones is
  saved in `waystones.dat` and survives).
- **Mods' world generation is slow** (seen by the owner, 18 December 2026, Biomes O' Plenty). A mod's
  own features (trees, decorations) run in Copperbrew, one at a time across Horizon's worldgen
  threads, and every block a feature reads or writes is a round trip over the pipe; the game ran at
  about 30 frames a second while generating and 160 after. Fix with speed work: send the region's
  blocks with the request and the writes back in one answer, and run several features at once.
- **Later updates a mod's feature asks for during world generation are dropped**: Horizon's
  worldgen context has no way to schedule them, so leaves placed by a mod's tree don't settle until
  something else updates them.
- **Entities a mod's feature adds during world generation are left out** (logged), as are those it
  adds anywhere else: entities are not bridged yet.
- **A mod's own tint source that mixes biome colours in its own way** (not just grass, foliage, dry
  foliage, water or a fixed colour) is drawn with its colour without a world, with a warning in the
  export. None of the tested mods has one.
- **Mod-defined item components are left out** (`waystones:blank_scroll`, `waystones:description`,
  `waystones:return_scroll`): Horizon refuses component types it does not know.

## Ristretto

- **Rare crash on a cached start in plain mode**: tokio `rwlock.rs:441` "entered unreachable code",
  then a segfault (1 of 6 runs, 17 December 2026). Cause unknown; plain mode stays off by default.
