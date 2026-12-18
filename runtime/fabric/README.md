# Copperbrew's Fabric front end

Copperbrew's own implementation of the part of Fabric Loader's API that mods call: the
`net.fabricmc.api` entrypoint types and annotations, `FabricLoader`, `ModContainer`,
`ModMetadata`, `CustomValue`, `Version`, `VersionPredicate` and `MappingResolver`. It is written
from the names and signatures the mods in the test corpus call (listed from their bytecode), not
copied from Fabric Loader. Fabric API itself runs as its original bytecode, like any other mod.

- `src/net/fabricmc/...`: the API, as mods see it.
- `src/dev/copperbrew/fabric/`: the implementation. `CopperbrewLoader` reads each mod's
  `fabric.mod.json` (with its own small JSON reader), orders mods after the mods they depend on and
  creates entrypoints (classes, static fields and methods, as `Class::member`). `GameStart`
  bootstraps Minecraft with its registries left open while mods register, as Fabric API's
  registry-sync module arranges with its patches, and freezes them after. `Launch.run()` runs every
  `main` entrypoint, then every `client` (or `server`) one, and returns one report line per
  entrypoint; one failure does not stop the rest.
- `GameClassLoader` loads Minecraft and the mods; only the front end, Mixin, MixinExtras and ASM
  are on the VM's own classpath. Every game class goes through two steps as it loads, in Fabric
  Loader's order: the mods' access wideners (`AccessWidener`, Copperbrew's reader for the
  `accessWidener` and `classTweaker` formats), then Mixin's transformer, which applies the mods'
  own mixins. Game classes are defined unsigned, as Fabric Loader does: Minecraft's jar is
  signed, and a changed class cannot keep its signature.
- `mixin/`: Copperbrew as Mixin's host (`CopperbrewMixinService`, in the place of Fabric Loader's
  Knot), its property store and its log. `MixinStart` starts Mixin and MixinExtras, adds each mod's
  mixin configs for this side labelled with the mod's id, and moves Mixin to its default phase.
  With Fabric API's mixins applied, `GameStart` runs Minecraft's own `Bootstrap.bootStrap()`: Fabric
  API's patch keeps the registries open for the entrypoints.
- `ClassCache` and `PatchCache`: the first start saves every class the access wideners and
  mixins changed to `<game>/.copperbrew/class-cache/<key>/`; later starts load those as they are
  and never start Mixin. The key covers every jar on both classpaths (path, size, time), the mod
  list and the side, so any change makes a new cache. Before the cache counts as whole, the first
  start has Mixin patch every class any mixin targets (its audit), makes the classes Mixin only
  makes on first use (renamed copies of classes nested in mixins: every name a saved class
  mentions that exists nowhere else), and saves the classes MixinExtras defines for itself, which
  later starts define again. `-Dcopperbrew.fabric.cache=false` turns the cache off.
- `GameClassLoader` reads class files from each jar as a plain zip file, so Java does not check
  Minecraft's jar signature for every class (SHA-512 over each class, a tenth of a start in
  Ristretto, where the JDK's hashing runs as interpreted Java); classes are defined unsigned
  anyway. Other files (`version.json`, mod metadata, mixin configs) are still found and read the
  JDK's way by default. Reading those the plain way too (`-Dcopperbrew.fabric.jarReader=plain`)
  saves another 8% in Ristretto, but with it every first start tried in Ristretto (5 of 5)
  stopped at a random point, every thread waiting and no CPU in use; with the JDK's way none did
  (3 of 3). The cause is in Ristretto and not yet found; the switch reproduces it.
- `Sampler` and `Watchdog`: the profiler and stack dumper behind `-Dcopperbrew.profile` and
  `-Dcopperbrew.watchdog` (`runtime/README.md`).
- Mixin, MixinExtras and ASM are the versions Fabric Loader 0.19.5 lists (Fabric's Mixin
  0.17.4+mixin.0.8.7, MixinExtras 0.5.5, ASM 9.10.1). They are open source (MIT, MIT,
  BSD-3-Clause) and run as their own bytecode; `build.py` expects them in `../cache/mixin-libs`.
- Minecraft 26.x ships unobfuscated, so `MappingResolver` maps every name to itself.

Build with a Java 25 JDK: `python runtime/fabric/build.py` (writes
`../cache/fabric-frontend/copperbrew-fabric.jar`). Run with
`copperbrew-run fabric` (see `runtime/README.md`). `Launch` also has a `main` method, to check the
front end on the real JVM with the same jars.

Not done yet: language adapters (Kotlin mods' `adapter: "kotlin"`), `preLaunch` entrypoints, the
per-mod Mixin compatibility level for mods built for loaders older than 0.17 (every mod gets the
latest), and removing old class caches when the jars change.
