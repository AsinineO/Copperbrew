# Copperbrew

Runs original Java Minecraft mods (Fabric, NeoForge, Forge, back to 1.7.10) inside Horizon and
Pumpkin through a Java bytecode interpreter with local caches. See the milestone plan for the design.

Ground rules: never commit or distribute mod jars, decompiled mod code, Minecraft files or filled
caches. The `jars/` folder is read only.

## Setting up

`docs/SETUP.md` is the guide for a new machine. In short: `python scripts/setup_upstream.py` clones
hfc, Horizon, Pumpkin and Ristretto into `../upstream` at the commits Copperbrew was tested with
(`upstream.json`) and applies `patches/`; `python scripts/build_bench.py` builds the benchmark jars.

## Testing mods in the test game

Put Fabric or NeoForge jars for Minecraft 26.3 in `../test-mods` (made by
`python scripts/test_mods.py --setup`, with the mods tested so far), close the game, and run
`Build test game.bat` there (or `python scripts/test_mods.py`). It reads what the mods add, packs
it into the `copperbrew-test` Horizon instance and builds the bridge; then start it with
`Play test game.bat` (`--play`). The launcher's own Play button starts plain Horizon without the
mods since its update of 20 December 2026, even though the instance is set to the Copperbrew build.

## Runtime

`runtime/` is a separate workspace: Copperbrew's runtime on Ristretto (`runtime/README.md`).

## Status

M0, analyser: `copperbrew scan <folder or jars> [--target 26.3] [--json]` reads mod jars without
running them and reports, for each, its loader, the Minecraft version it was built for (and so the
version pack it needs), what it asks of the game (mixins and their kinds, mixin plugins, core
mods, access changes, language providers, OpenGL or Blaze3D rendering, native libraries, nested
jars), and whether its dependencies are present at a matching version.

Mixin coverage against Horizon: `copperbrew horizon-index <horizon checkout> --out index.json`
indexes every Horizon function whose doc comment opens with the vanilla method it ports (Horizon's
house style), with the path a `[[native.mixin]]` row would name and whether Horizon's mixin tool
accepts it. `copperbrew mixins <folder or jars> --horizon index.json [--rows] [--json]` then reads
each mod's mixins (targets, kinds, injection points) and reports, per change to a vanilla method:
reachable today, needs a `replaceable` marker in Horizon, shape refused by the mixin tool, only
mentioned by a related function, a Java-only construct (lambda body, static initialiser,
constructor), not found, applied inside the interpreter (another mod's class), or a bridge
(accessor or invoker). It also names the Horizon mixin kind for each change, or why there is none.

`copperbrew calls <folder or jars> --horizon index.json [--top N] [--json]` lists, per jar, the
Minecraft methods its code calls, split into Mojang libraries, Minecraft data types and game state,
and how many game-state methods Horizon has a function for; plus loader API members used and
network payload classes, and the unmatched game-state methods most jars call.

```
cargo run --release -p copperbrew-cli -- scan ../jars
cargo run --release -p copperbrew-cli -- horizon-index ../upstream/horizon --out ../cache/horizon-index.json
cargo run --release -p copperbrew-cli -- mixins ../jars --horizon ../cache/horizon-index.json --rows
cargo run --release -p copperbrew-cli -- calls ../jars --horizon ../cache/horizon-index.json
cargo test
```

The index finds ports by doc comment, plus a simple by-name rule, so its counts are a lower bound.
Horizon's own `tools/port_ledger.py` matches more, but needs the vanilla jar and decompiled sources,
so it runs on the owner's machine, not in CI.
