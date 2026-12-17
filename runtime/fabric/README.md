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
- `GameClassLoader` loads Minecraft and the mods (only the front end is on the VM's own classpath)
  and applies `Hooks` as classes load. A hook provides behaviour that mods rely on and that Fabric
  API adds with its own patches; each names the Fabric patch it stands for. It rewrites one method
  with the JDK's class-file library (`java.lang.classfile`), so the same hook runs on the JVM and in
  Ristretto. The first: `MappedRegistry.register` binds each value as it is registered
  (Fabric API's `MappedRegistryMixin`), which Balm needs to read back what it registers.
- Minecraft 26.x ships unobfuscated, so `MappingResolver` maps every name to itself.

Build with a Java 25 JDK: `python runtime/fabric/build.py` (writes
`../cache/fabric-frontend/copperbrew-fabric.jar`). Run with
`copperbrew-run fabric` (see `runtime/README.md`). `Launch` also has a `main` method, to check the
front end on the real JVM with the same jars.

Not done yet: language adapters (Kotlin mods' `adapter: "kotlin"`), `preLaunch` entrypoints,
access wideners, and Mixin. Mods' mixins are the next layer: the entrypoints that still fail on
the real JVM with this front end are those whose code assumes a patch is in place.
