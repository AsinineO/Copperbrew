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
