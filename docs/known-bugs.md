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
- **Waystones' screens do not open.** Right-clicking runs Waystones' own code (activation, its
  message and sound work), but its menus and the packets it sends players are for its client-side
  code, which Copperbrew does not run yet. The bridge says so in chat instead.
- **Block entity data is not kept in Horizon.** Copperbrew holds the mods' block entities in memory,
  so a waystone's block-side data is gone after Horizon restarts (Waystones' own list of waystones is
  saved in `waystones.dat` and survives).
- **Mod-defined item components are left out** (`waystones:blank_scroll`, `waystones:description`,
  `waystones:return_scroll`): Horizon refuses component types it does not know.

## Ristretto

- **Rare crash on a cached start in plain mode**: tokio `rwlock.rs:441` "entered unreachable code",
  then a segfault (1 of 6 runs, 17 December 2026). Cause unknown; plain mode stays off by default.
