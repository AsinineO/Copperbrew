# copperbrew-runtime

The start of milestone M1: mod bytecode running in Ristretto. A separate Cargo workspace, because it
builds Ristretto from `../upstream/ristretto` (cloned and patched by `scripts/setup_upstream.py`);
Ristretto needs Rust 1.100.1, which `rust-toolchain.toml` here asks rustup for.

```
cd runtime
cargo build --release
# Run a static method returning a String (default method: run()Ljava/lang/String;):
target/release/copperbrew-run call --java 25 --cp ../../cache/bench/bench.jar cb.bench.Sieve
# Try to load and link every Fabric mod's entrypoint classes in a folder:
target/release/copperbrew-run link --java 25 --cp <minecraft client jar>:<its libraries> ../../jars
# Start Fabric mods with Copperbrew's Fabric front end (first: python ../scripts/fetch_mixin_libs.py
# and python fabric/build.py); --frontend takes the front end and the jars in ../../cache/mixin-libs:
target/release/copperbrew-run fabric --java 25 --cp <minecraft client jar>:<its libraries> \
    --frontend ../../cache/fabric-frontend/copperbrew-fabric.jar:<mixin-libs jars> \
    --game <game folder> <mod jars...>
```

`--java` picks the Java class library; set `RISTRETTO_JDK_25_HOME` to a local Java 25 JDK, or
Ristretto downloads one. Ristretto's audio feature is off (Minecraft's sound is the game engine's).

The runtime sets `jdk.reflect.useNativeAccessorOnly=true`, so `Method.invoke` and
`Constructor.newInstance` call their targets directly instead of through method handles, which
Ristretto interprets slowly: about 12 times faster per call, with no set-up on first use. Ristretto
patch 0009 makes these accessors check and convert arguments exactly as the JVM does; without it,
do not use them. `--mh-reflection` goes back to the JDK's default. Field access always goes through
method handles on Java 25 and is still slow (`docs/results/2026-12-16-ristretto-reflection.md`).

More `fabric` options: `-Dname=value` sets a system property; `--xbatch` compiles methods on the
thread that wants them instead of in the background (Ristretto's `-Xbatch`), to rule background
compiles in or out when something goes wrong. Properties the front end reads:

- `-Dcopperbrew.profile=FILE` samples the main thread's stack every 5 ms
  (`copperbrew.profile.interval`) and writes where the time went: the methods on top, the methods
  anywhere on the stack, the first frame outside the JDK and the hottest three-frame paths. It
  runs in Java, so it works the same in Ristretto and on the JVM; it costs about 4% in Ristretto.
- `-Dcopperbrew.watchdog=FILE` writes every thread's stack to FILE every 5 s
  (`copperbrew.watchdog.interval`), so a start that stops making progress shows where it was.
- `-Dcopperbrew.fabric.cache=false` turns the class cache off; `-Dcopperbrew.fabric.jarReader=plain`
  reads resources the faster way that makes Ristretto hang (see `runtime/fabric/README.md`).

## What `fabric` reports with mixins (17 December 2026, later)

All 40 entrypoints of Fabric API, Balm, Shogi and Waystones run, in Ristretto as on the JVM, with
the mods' access wideners and mixins applied. The first start saves the patched classes in the
game folder (253 s in Ristretto, 8.9 s on the JVM); later starts load them and skip Mixin (164 to
175 s and 4.8 s, after the profiling of 18 December 2026). See
`docs/results/2026-12-17-fabric-frontend.md`.

## What `fabric` reported on 17 December 2026 (before mixins) (owner's machine, Java 25, Minecraft 26.3)

Fabric API, Balm, Shogi and Waystones (51 jars with the bundled ones): 32 of 40 entrypoints run,
exactly as on the real JVM with the same front end, including Balm and Shogi. The other 8 need
Fabric's patches (mixins and access wideners), Waystones among them. Ristretto takes 202 s, the
JVM 3.7 s, mostly Minecraft's bootstrap. Details: `docs/results/2026-12-17-fabric-frontend.md`.

## What `link` reported on 17 December 2026 (owner's machine, Java 25, Minecraft 26.3)

With the Minecraft 26.3 client jar and its libraries on `--cp` (on Windows, separate entries with
`;`), 8 of the 38 entrypoints link; the others stop at Fabric Loader's `ModInitializer` and
`ClientModInitializer`. With stand-ins for Fabric Loader's five entrypoint types, 30 link,
including Waystones, Balm and Shogi; the other 8 are optional integrations with mods that are not
installed, Fabric's data generator, and two classes that sit in another jar. Details:
`docs/results/2026-12-17-java25-owner-machine.md`. Before that, every lambda failed on Java 25
until Ristretto patch 0007 was fixed.

## What `link` reported on 16 December 2026 (2-core cloud machine, Java 21 only)

- The 26.x mods stop at `UnsupportedClassVersionError: class file version 69.0 is not supported by
  this JVM (max 65.0)`: they are built for Java 25. Run with `--java 25`.
- The 1.21.1 Fabric mods (GeckoLib, YUNG's API) stop at
  `NoClassDefFoundError: net/fabricmc/api/ModInitializer`: Fabric Loader's API is not on the
  classpath. Next steps: put Fabric Loader and the Minecraft client jar with its libraries on
  `--cp` to see how far each mod links, then replace Fabric Loader's start-up with Copperbrew's
  own, as the plan describes.

`call` was checked against the real JVM: `Sieve`, `StrRules` and `RecordRules` give identical output.
