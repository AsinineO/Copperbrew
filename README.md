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

Put mod jars (Fabric, Forge or NeoForge, for Minecraft 26.3 to 26.1, 1.21.1, 1.20.1, 1.16.5, 1.12.2
or 1.7.10) in `../test-mods` (made by
`python scripts/test_mods.py --setup`, with the mods tested so far) and press Play. The bridge
sees that the folder changed (`horizon-bridge/src/mods_folder.rs`), closes the game, and has
`scripts/test_mods.py` read what the mods add, pack it into the `copperbrew-test` instance and start
the game again. A small window shows the progress until the game's own is there, and the reason if a
mod keeps it from starting; there is no script to run. Nothing is compiled: Horizon reads a native mod's assets, data and manifest from
files beside the game at each start, so only a change to `horizon-bridge` itself needs a build
(`Build test game.bat`, or the script without arguments, does it when needed).

`Mods report.txt` in the folder lists the mods in the game and why any was left out: made for another
Minecraft, a missing library, or not starting. `python scripts/test_mods_check.py` checks that part.

### Adding mods while playing

"Add mods" in the pause menu, or `/addmods`, opens a mod browser (`horizon-bridge/src/browser.rs`,
`scripts/add_mods.py`): Modrinth's mods with their pictures and descriptions, by category, order and
Minecraft version. Tick any number and press Download: they come with the mods they need. "Play with
them" closes the game, makes the mods ready and opens the same world again. Horizon fixes its list of
blocks, items and creatures when it starts, so a mod that adds any cannot join without that. The
CurseForge button opens CurseForge in the web browser, and mods that arrive in the Downloads folder
in the next 20 minutes are copied in: CurseForge lets programs search it only with a key of their own.

Press Play in the Horizon launcher, with the `copperbrew-test` instance chosen. The bridge is in that
instance's `horizon-native-mods` as one `.hmod` file, which every launcher counts as a mod (a project
folder there is not counted before launcher 0.2.126). It is built for the Horizon build the instance
names, from 20 December 2026 on: an older one lacks parts of the mod interface it uses.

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
