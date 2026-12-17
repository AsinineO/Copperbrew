# Java 25 on the owner's machine, 17 December 2026

The first runs on the owner's PC, which CLAUDE.md's "Next steps" asked for: the benchmarks with
Minecraft's Java 25 instead of the cloud's JDK 21, on more cores.

Machine: AMD Ryzen 9 5900X (12 cores, 24 threads), 32 GB, Windows 11. Oracle JDK 25.0.3 as the
class library for every engine. Ristretto at 7f6924f with Copperbrew's patches 0001 to 0007 and
0009 to 0012 (0008 measured separately below), built with Rust 1.100.1. Times are each workload's
own `run()` time in milliseconds, one run per cell unless stated. Peak memory was not recorded
(`psutil` is not installed here).

## Patch 0007 broke every lambda on Java 25

With all patches applied, the first lambda in any program failed, in the interpreter and the JIT:

```
java.lang.NoClassDefFoundError: java.lang.Throwable: Object(class java/lang/ExceptionInInitializerError)
    at java.base@25.0.3/java.lang.invoke.MethodType.invokers(MethodType.java:1151)
```

The same program ran correctly on unpatched Ristretto, and a bisection of the patch series found
0007 (the lambda fast path). The cause: 0007 defines each lambda's class through
`Lookup.defineHiddenClass`, which on JDK 22 and later reads the class with the JDK's class-file
API. That API's static initializer (`ClassFileImpl`) contains lambdas of its own; 0007 linked those
too, which defined another class, which needed `ClassFileImpl` again, until Ristretto's
`StackOverflowError` left the JDK's method-handle classes failed for the rest of the run. JDK 21,
used for every earlier measurement, does not take that path.

The fix (in `patches/ristretto/stages/lambda.rs`): a call site reached while the same thread is
defining another lambda's class takes the JDK's path, and its plan is not stored. A test program
with string joins, records, lambdas, sorting, streams, pattern switches and reflection now gives
the JVM's output in both modes, and so do all 20 workloads below.

This shows why the benchmarks need rerunning on Java 25: the 26.x mods all need it, and the 13
analysed ones have 13,830 lambda call sites.

## Speed and correctness on Java 25

| Workload | JVM JIT | JVM interpreter | Ristretto interpreter | Ristretto JIT | Ristretto interpreter / JVM interpreter |
| --- | ---: | ---: | ---: | ---: | ---: |
| Sieve | 14 | 98 | 289 | 86 | 2.9x |
| Mandel | 8 | 30 | 101 | 77 | 3.4x |
| Alloc | 19 | 148 | 848 | 216 | 5.7x |
| Colls | 121 | 625 | 9,630 | 705 | 15.4x |
| Strs | 57 | 449 | 1,727 | 2,245 | 3.8x |
| Streams | 53 | 217 | 2,275 | 2,947 | 10.5x |
| Records | 53 | 325 | 546 | 586 | 1.7x |
| Threads | 30 | 26 | 419 | 1,443 | 16.1x |
| Reflect | 91 | 149 | 2,747 | 4,328 | 18.4x |
| StrRules | 10 | 8 | 30 | 90 | 3.8x |
| RecordRules | 56 | 69 | 105 | 789 | 1.5x |
| InlineMiss | 16 | 121 | 917 | 689 | 7.6x |
| StreamDrive | 44 | 276 | 2,060 | 3,194 | 7.5x |
| LambdaRules | 54 | 57 | 96 | 1,250 | 1.7x |
| ReflectRules | 84 | 96 | 992 | 3,655 | 10.3x |
| SwitchRules | 60 | 116 | 514 | 976 | 4.4x |
| JEI's Lucene | 767 | 2,065 | 12,893 | 25,436 | 6.2x |
| Kotlin JSON | 137 | 282 | 3,232 | 3,422 | 11.5x |
| night-config TOML | 124 | 341 | 2,484 | 6,156 | 7.3x |
| javassist | 119 | 239 | 1,134 | 7,279 | 4.7x |

- **Every workload gives the JVM's output** in both Ristretto modes. The one line that differed,
  in `StrRules`, is the console encoding: Windows' JVM writes its own code page when output is
  redirected, Ristretto always writes UTF-8. With `-Dstdout.encoding=UTF-8` the JVM's output
  matches. (Ristretto's fixed UTF-8 encodings are already on the upstream suggestion list.)
- **The patches hold on Java 25.** The cloud's JDK 21 runs before the patches took 38,375 ms for
  `Strs` and 84,066 ms for `Records` in Ristretto's interpreter; here they take 1,727 and 546 ms.
  Ristretto's interpreter is now within 2 to 18 times the JVM's own interpreter on every workload.
- **The JIT is slower than the interpreter on most load-time work**: javassist 7.3 s against
  1.1 s, night-config 6.2 against 2.5 s, JEI's Lucene 25.4 against 12.9 s, `LambdaRules` 1.25 s
  against 0.10 s. It wins on hot loops (`Sieve`, `Alloc`, `Colls`). Mod start-up is load-time
  work, so the first compile on the calling thread is still the main cost, as on the 2-core cloud
  machine.

## Patch 0008 (background compiles) on 24 threads

The same workloads in JIT mode, with 0008 added:

| Workload | Ristretto JIT | With 0008 | Change |
| --- | ---: | ---: | ---: |
| Sieve | 86 | 56 | -35% |
| Mandel | 77 | 55 | -29% |
| Alloc | 216 | 180 | -17% |
| Colls | 705 | 654 | -7% |
| Strs | 2,245 | 1,600 | -29% |
| Streams | 2,947 | 1,990 | -32% |
| Records | 586 | 498 | -15% |
| Threads | 1,443 | 940 | -35% |
| Reflect | 4,328 | 4,116 | -5% |
| StrRules | 90 | 74 | -18% |
| RecordRules | 789 | 327 | -59% |
| InlineMiss | 689 | 980 | +42% |
| StreamDrive | 3,194 | 2,680 | -16% |
| LambdaRules | 1,250 | 354 | -72% |
| ReflectRules | 3,655 | 2,028 | -45% |
| SwitchRules | 976 | 805 | -18% |
| JEI's Lucene | 25,436 | 24,611 | -3% |
| Kotlin JSON | 3,422 | 3,800 | +11% |
| night-config TOML | 6,156 | 4,805 | -22% |
| javassist | 7,279 | 5,272 | -28% |
| **Total** | **65,569** | **55,825** | **-15%** |

Repeated three times (medians): `InlineMiss` 772 to 1,006 ms and Kotlin JSON 3,423 to 3,645 ms
are real slowdowns; `LambdaRules` 1,276 to 356 ms and `Sieve` 81 to 66 ms are real gains; runs
varied by under 10%. Output matches the JVM on every workload. 0008 is in `upstream.json` from
now on. The JIT still loses to Ristretto's own interpreter on load-time work (javassist 5.3 s
against 1.1 s), so the next JIT question is when to compile at all during start-up, not only on
which thread.

## `copperbrew-run link` with Minecraft 26.3

`runtime/`'s `link` loads and links each Fabric mod's entrypoint classes in Ristretto (Java 25,
all patches including the 0007 fix). The classpath was the Minecraft 26.3 client jar and its 74
Windows libraries, as the Horizon launcher downloaded them from Mojang
(`%APPDATA%\horizon-launcher\minecraft`), built from the version's own JSON file. Fabric Loader is
not installed here.

| Classpath | Linked | Failed |
| --- | ---: | ---: |
| Minecraft 26.3 and its libraries | 8 of 38 | 30 |
| The same, plus Fabric Loader's five entrypoint types | 30 of 38 | 8 |

- **Without Fabric Loader**, 22 entrypoints stop only at `net.fabricmc.api.ModInitializer` or
  `ClientModInitializer`. The 8 that link are those that do not implement them (JEI plugins,
  Biomes O' Plenty's GlitchCore and TerraBlender entrypoints, Cloth Config's example).
- **With five one-line stand-ins** for Fabric Loader's entrypoint types (`ModInitializer`,
  `ClientModInitializer`, `DedicatedServerModInitializer`, `EnvType`, `Environment`; compiled into
  `../cache`, not committed), every `main` and `client` entrypoint links: Waystones, Balm, Shogi,
  JEI, mezz_config, GlitchCore, TerraBlender, Biomes O' Plenty, YUNG's API (both builds), Better End
  Island, GeckoLib and Immersive Portals. So beyond those five types, the 26.x mods' start-up
  classes, and everything they reference when they load, are found in the mods and the game's own
  jars.
- **The 8 left are optional or not for the game**: three Mod Menu integrations, Jade and
  JourneyMap (mods not installed), Waystones' Fabric data generator (`fabric-datagen`, run only
  when building the mod), JEI's config-screen plugin (needs mezz_config beside it; `link` loads
  each jar alone) and Immersive Portals' Mod Menu entry (its class is in a bundled jar).

Next: the Fabric front end supplies Fabric Loader's API itself (`FabricLoader`, the entrypoint
types, mod metadata), as the plan says, then `link` goes on to run each `onInitialize`.
