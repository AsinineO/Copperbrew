# Copperbrew's Fabric front end: first start of Fabric API, Balm, Shogi and Waystones

17 December 2026, owner's machine (Ryzen 9 5900X, Windows 11), Java 25.0.3, Minecraft 26.3 client
jar and libraries, Ristretto with patches 0001 to 0012.

## What was built

- `runtime/fabric/`: Copperbrew's own implementation of the Fabric Loader API that the mods call
  (24 Java files; see its README). The list of what to implement came from the mods' bytecode:
  Waystones, Balm and Shogi call 7 `FabricLoader` methods, `ModContainer.findPath` and
  `getMetadata`, and `ModMetadata`'s id, name and version; Fabric API's 45 modules also use
  entrypoint containers, custom values, version ranges, the mapping resolver and contained mods.
- `copperbrew-run fabric`: copies the jars bundled in each mod out to the game folder, puts
  everything on the classpath and runs the front end's `Launch.run()` in Ristretto.
- Minecraft's start-up: Fabric API patches `Bootstrap.bootStrap()` so the built-in registries stay
  open while mods register their blocks and items, and freezes them after the entrypoints. The
  front end does the same steps itself (`GameStart`) instead of patching Minecraft. Without that
  step only 25 of 40 entrypoints ran on the JVM; with it, 32.

## Results

The four mods bring 47 bundled jars (Fabric API's 45 modules, Balm's Kuma API, and others), 51
jars in all. 40 entrypoints: 21 `main`, 19 `client`.

| | Real JVM (Java 25) | Ristretto |
|---|---|---|
| Entrypoints that run | 32 of 40 | 32 of 40 (the same ones) |
| Minecraft bootstrap, registry freeze and checks | 3.5 s | 173 s |
| The 40 entrypoints | 0.27 s | 29 s |

Balm and Shogi start, both `main` and `client`. Ristretto matches the JVM entrypoint for
entrypoint, and fails the same 8 for the same reasons (only the exception wording differs).
Ristretto is about 50 times slower than the JVM here, and over 100 times on the entrypoints,
which are mostly first-time class loading and static initialisers.

## The 8 that fail, and why

Each needs a patch (mixin, or access widener) that Fabric API or Balm would have applied:

- Waystones `main` and `client`: Balm reads a registry value right after registering it. Vanilla
  26.3 binds registry values only when the registry freezes; Fabric API's
  `MappedRegistryMixin` binds each value as it is registered. Waystones' client failure follows
  from its main one.
- fabric-menu-api: the same registry binding, or Fabric's registry events, which are also added by
  a mixin.
- fabric-data-attachment-api (`main` and `client`): an `@Accessor` mixin that is not applied
  ("Implemented via mixin"); the client one then misses the payload type the main one registers.
- fabric-recipe-api: extends Minecraft's `Ingredient`, which is `final` until a Fabric patch
  (access widener or mixin) opens it.
- fabric-renderer-api: calls a private Minecraft method that Fabric's access widener opens.
- fabric-renderer-indigo: its mixin config plugin needs the Mixin library's classes.

## What this means

The loader layer is done for these mods: everything left is the patch layer. The first host hook
to build is registry binding on register (Fabric's `MappedRegistryMixin`), which unblocks
Waystones; then access wideners (open a final class, a private method), which can be applied while
loading classes. Ristretto's speed on Minecraft's bootstrap (3 minutes) is the next performance
target, for profiling as patches 0001, 0002 and 0007 were.

## Later the same day: the first hook, registry values bound on register

The front end now loads Minecraft and the mods through its own class loader (`GameClassLoader`;
only the front end is on the VM's classpath) and applies Copperbrew's hooks as classes load. The
first hook rewrites `MappedRegistry.register` to bind each value as it is registered, the
behaviour of Fabric API's `MappedRegistryMixin`. It uses the JDK's class-file library, so it runs
unchanged on the JVM and in Ristretto. Minecraft's jar is signed, so the rewritten class keeps its
jar's code source; otherwise the JVM refuses it beside the signed classes of its package.

| | Real JVM | Ristretto |
|---|---|---|
| Entrypoints that run | 32 of 40 | 32 of 40 (the same ones) |
| Whole run | 3.9 s | 165 s (one run; 202 s before, with every jar on the VM's classpath) |

Balm's registrations now read back, and Waystones gets past its items and data components into
its blocks. It stops at the next Fabric API addition: `Registry.addAlias` (Waystones maps its
old block names to new ones), which Fabric adds by making Minecraft's `Registry` interface extend
its `FabricRegistry` (`RegistryMixin`) and implementing aliases in `MappedRegistryMixin`, including
redirects at the start of five lookup methods.

The four mods bring 562 mixin classes (Fabric API's modules, and 46 in Balm) and 34 access
wideners. Writing a hook by hand for each Fabric API patch that a mod needs would go on for a long
time; the alternative is to apply mods' own mixins and access wideners to Minecraft's classes in
this class loader, as Fabric Loader does, with the Mixin library running as bytecode. That is the
decision for the next step.

## Later still: the mods' own mixins and access wideners; all 40 entrypoints run

Instead of writing a hook for each Fabric API patch, the front end now applies the mods' own
patches as Fabric Loader does, so the hand-written registry hook is gone (Fabric API's
`MappedRegistryMixin` now does that job):

- Access wideners (903 entries for 259 classes, from 34 jars), read by Copperbrew's own reader and
  applied with ASM as each class loads.
- Then Mixin: Fabric's build of the Mixin library (0.17.4, Mixin 0.8.7) with MixinExtras 0.5.5 and
  ASM 9.10.1, the versions Fabric Loader 0.19.5 lists, downloaded by
  `scripts/fetch_mixin_libs.py` and checked against Fabric's published hashes. Mixin runs as its
  own bytecode; Copperbrew is its host (`runtime/fabric/src/dev/copperbrew/fabric/mixin/`), in the
  place of Fabric Loader's Knot. 70 mixin configs load (562 mixin classes).
- Game classes are defined unsigned, as Fabric Loader does: Minecraft's jar is signed, and changed
  classes and the classes Mixin generates cannot carry the signature.

| | Real JVM | Ristretto |
|---|---|---|
| Entrypoints that run | **40 of 40** | **40 of 40** |
| Mixin start (configs read) | 0.4 s | 16 s |
| Minecraft bootstrap, freeze and checks | about 6 s | about 229 s |
| The 40 entrypoints | 0.6 s | 22 s |
| Whole run | 6.8 s (3.9 s before mixins) | 267 s (165 s before mixins) |

Waystones, Balm, Shogi and every Fabric API module start, on both, with no Mixin warning or
error. Minecraft's own `Bootstrap.bootStrap()` runs now, as Fabric API's patch keeps registries
open; the registries then freeze and pass Minecraft's checks.

Speed: a mixin is applied once, as its class loads; after that the class is ordinary bytecode,
the same as on a real Fabric install, so play runs at the same speed as with hand-written hooks.
The cost is at start-up: about 100 s more in Ristretto. Saving the patched classes on the first
start (keyed by the jars' hashes) would remove most of it from later starts.

## Saved patched classes: later starts skip Mixin

The first start now saves every class the access wideners and mixins changed, under
`<game>/.copperbrew/class-cache/<key>/`, keyed by every jar on both classpaths (path, size, time),
the mod list and the side. Later starts with the same jars load those classes as they are and
never start Mixin. For the cache to be whole, the first start also:

- has Mixin patch every class any mixin targets, loaded or not (Mixin's audit);
- makes the classes Mixin only makes when first loaded: renamed copies of classes nested in
  mixins (`...$Anonymous$<hash>`). A check of the cache found 7 of these that the first start
  never needed; a cached start would have failed the first time play ran that code. The first
  start now makes and saves every class a saved class names that exists nowhere else;
- saves the 5 classes MixinExtras defines for itself, which later starts define again.

The check of every saved class against everything it refers to now finds nothing missing but one
annotation (`org.jetbrains.annotations.UnmodifiableView`, which the JVM ignores when absent).
609 classes, 12 MB.

| | Real JVM | Ristretto |
|---|---|---|
| First start (fills the cache) | 9.4 s | 281 s |
| Later starts (from the cache) | 5.7 s | 189 s |
| Before mixins, for comparison | 3.9 s | 165 s |

All 40 entrypoints run in every case. Most of what is left in Ristretto is Minecraft's own
bootstrap.

## Ristretto patch 0013: a crash in Cranelift no longer ends the VM

One first start in Ristretto ended with a panic in Cranelift's register allocator
(`regalloc2` `ion/moves.rs:676`, unwrapping `None`), then a segmentation fault; the next run with
the same jars passed, as background compiles change the order of compiles. Patch 0013 catches a
panic from `Context::compile` and treats it like any other compile error: the method stays
interpreted. With it, a later run hit a different panic in a background compile ("register
allocation: EntryLivein", which suggests Ristretto gave Cranelift IR using a value it never
defined) and finished normally. Both are worth reporting to Ristretto with the method that
triggers them; Copperbrew's runtime does not log compiles yet, so that method is not known.

## Profiling Minecraft's start in Ristretto (18 December 2026)

A sampling profiler in the front end (`-Dcopperbrew.profile=FILE`: the main thread's stack every
5 ms, in Java, so it works the same in Ristretto and on the JVM) on a start from the class cache,
189 s in Ristretto:

- 52% is one loop in `Blocks`: every block state builds its shape cache
  (`BlockStateBase.initCache`), comparing voxel shapes (`Shapes.joinIsNotEmpty`) through Guava's
  `LoadingCache` (`Block.isShapeFullBlock`). On the JVM the same loop is 31% of 5 s.
- 22% is loading classes, and half of that was Java checking Minecraft's jar signature: SHA-512
  over every class read (`JarVerifier`), plus the whole signed manifest on the first read of any
  file (`version.json`). The JDK's hashing runs as interpreted Java in Ristretto.
- 16% is `EntityTypes` asking DataFixerUpper for each entity's data type, mostly `hashCode` over
  DFU's type templates; 15% is Guava's cache recording each read in a `ConcurrentLinkedQueue`.

Changes:

1. The game class loader reads class files from each jar as a plain zip file, without the
   signature check (classes are defined unsigned anyway), and a complete class cache lists its
   classes once instead of asking the disk for each class (a tenth of a cached start on the JVM).
2. Ristretto patch 0014: `VarHandle` calls that pass `null` (typed `Void` by javac) or a reference
   for an `Object` field take Ristretto's direct path instead of the JDK's adapter and access code.
   The JDK's concurrent collections do this on nearly every update: a `compareAndSet` passing `null`
   costs 3.5 to 5.6 µs instead of 18 to 24 µs.

| | Real JVM | Ristretto |
|---|---|---|
| First start (fills the cache), before | 9.4 s | 281 s |
| First start, after | 8.9 s | 253 s |
| Later starts, before | 5.7 s | 189 s |
| Later starts, after | 4.8 s | 164 s and 175 s |

All 40 entrypoints run in every case. Ristretto's 42 `VarHandle` conformance cases (with the new
`VH.NULL.ARGUMENTS`) pass in the interpreter and with the JIT.

### A hang in Ristretto, found and fixed (patch 0015)

Reading the other files in the jars (`version.json`, mod metadata, mixin configs) the plain way
too froze Ristretto in six of seven starts, at a random point, every thread waiting and no CPU in
use; with the JDK's way none froze. Microsoft's debugger (`cdb`, from WinDbg, installed with the
owner's permission) attached to a frozen run showed the cause: a garbage-collector thread waiting
for a lock it already held. During a full collection the collector holds its reference-processing
lock while it asks the VM which class metadata is still reachable, and the VM's answer checked weak
references with `is_cleared()`, which takes that same lock while marking runs. A Rust `Mutex`
cannot be taken twice by one thread, so that thread waited for ever, and every other thread waited
for it. Patch 0015 makes those checks lock-free, as Ristretto's own rules for these callbacks
require. The plain way makes more short-lived objects, so more full collections, which is why it
showed the bug. Any program could have hit it.

With the patch, the plain way ran ten starts without freezing (four first starts, six later ones):

| Ristretto, plain reads | First start | Later starts |
|---|---|---|
| JDK's way (default) | 253 s | 164 s and 175 s |
| Plain way, with 0015 | 236 s, 238 s, 240 s, 248 s | 133 s, 156 s to 159 s |

One of the later starts crashed 3 s in instead: tokio's `RwLock` found its semaphore closed, which
cannot happen unless its memory was overwritten, and the process then hit an access violation. It
did not happen again in five more runs with backtraces on. Cause unknown; worth a crash dump if it
recurs. The plain way stays behind `-Dcopperbrew.fabric.jarReader=plain` until that is understood:
it saves 3 to 10%, and the owner's priority is now Fabric mods running in Horizon, not speed.

### What is left

Most of the time is now Minecraft's own Java running slowly in Ristretto: the block shape loop,
DataFixerUpper's hashing and Guava's cache. A `VarHandle` call still costs about 4 µs (the JVM:
under 0.2 µs), and `AtomicInteger.incrementAndGet` 1.5 µs in the interpreter but 6 µs with the
JIT. Measured with the small program in the patch notes; these are the next things to look at.

## Fabric mods' code running in Horizon (18 December 2026)

The first behaviour crosses the bridge. In Horizon nightly-2026-12-13 (first on 12-06: launcher
0.2.109 refused the 12-13 mod tools, `calls.json: unknown asset kind "calls"`; 0.2.110 takes them), with Waystones' blocks declared by
the generated content mod and `horizon-bridge/` built by `horizon-launcher native-build`, placing a
waystone or sharestone runs Waystones' own `setPlacedBy` in Copperbrew (on the JVM for now). It
puts the top half in Horizon's world, creates its block entity and its waystone, and saves
`waystones.dat`; the player sees the full two-block waystone with Waystones' own model.

- The prebuilt game is reused: only the bridge mod compiles (72 to 86 s).
- The mod's `Cargo.lock` must use the game's exact versions of the crates both use: a newer
  `unicode-ident` is refused.
- The launcher's build takes only the mod's Rust sources, so the packer writes the bridge's settings
  as `src/bridge_config.rs`.
- Not yet: using a waystone (needs a stand-in player, then Waystones' screens in Horizon), breaking
  one (the top half stays), block entities kept in Horizon's chunks, and running in Ristretto.
