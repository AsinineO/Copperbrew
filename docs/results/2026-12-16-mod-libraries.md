# Libraries from the owner's mods on Ristretto: one bug found and fixed

16 December 2026, 2-core cloud machine, JDK 21's class library. Workloads in `bench/modlibs`;
patch 0012 in `patches/ristretto/README.md`.

## What ran

Four workloads run library code the owner's mods bundle, each compared line by line with the
real JVM:

| Workload | Library | Bundled in | What it does |
| --- | --- | --- | --- |
| `JeiLucene` | Lucene | JEI | builds and searches an index of 20,000 item names |
| `KotlinJson` | Kotlin, kotlinx.serialization | Kotlin for Forge | JSON in and out |
| `NightConfigToml` | night-config 3.6.7 | GlitchCore, Biomes O' Plenty, TerraBlender | every kind of TOML value, comments, edits, writing back, a config spec, configs to objects through reflection |
| `JavassistBytecode` | javassist 3.29.2 | YUNG's API | reads JDK class files, scans annotations as Reflections does, compiles new classes from source, edits a class, defines them all |

NeoForge's own config system is built on night-config, and Mixin, ASM-based transformers and
YUNG's API read class files the way javassist does, so these two stand in for a large part of
what happens while a modded game loads.

## Found and fixed

`JavassistBytecode` failed with `NotFoundException: java.lang.Object`: Ristretto's
`ClassLoader.getResource` did not find the JDK's own class files until something else had
touched their module. Patch 0012 fixes it; all 20 workloads and the 479 conformance checks now
match the JVM in the interpreter and with the JIT.

## Speed

| Workload | JVM | JVM `-Xint` | Ristretto `-Xint` | Ristretto with JIT |
| --- | ---: | ---: | ---: | ---: |
| `NightConfigToml` | 180 ms | 342 ms | 2,687 ms | 3,906 ms |
| `JavassistBytecode` | 141 ms | 245 ms | 1,213 ms | 4,091 ms |

Ristretto's interpreter is 5 to 8 times slower than the JVM's on this load-time code, and its JIT
makes it slower still, because cold library code gets compiled on the thread that needs it
(`2026-12-16-ristretto-jit.md`). For the game's loading phase the runtime may do better with the
JIT held back until loading ends; measure that on the owner's machine together with patch 0008.
