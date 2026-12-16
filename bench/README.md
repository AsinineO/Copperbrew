# Interpreter benchmarks

Small Java workloads (`java/cb/bench`, our own code) and four workloads that call library code
bundled in mod jars (`modlibs/cb/modlib`): the Lucene search engine inside JEI, Kotlin's standard
library and kotlinx.serialization inside Kotlin for Forge, night-config's TOML parser and writer
(inside GlitchCore, Biomes O' Plenty and TerraBlender; NeoForge's configs use it too), and
javassist (inside YUNG's API). The mod jars are only put on the classpath at run time from
`../jars`; libraries a mod bundles as a jar inside its own are copied out into
`../cache/modlibs/nested` for that. Nothing from them is copied into this repository.

`run.py` runs each workload as its own process on each engine, records the workload's own time
(`time_ms`, measured inside `run()`), wall time and peak memory, and compares every output line with
the real JVM's. Engines: `jvm`, `jvm-int` (`-Xint`), `ristretto`, `ristretto-int` (`-Xint`), `hfc`.

```
python scripts/build_bench.py        # compiles bench.jar (and modlibs.jar if JEI and Kotlin for
                                     # Forge are in ../jars), then prints the classpath to use
python bench/run.py --jar <classpath printed above> --engines jvm,jvm-int,ristretto,ristretto-int,hfc \
    --ristretto ../upstream/ristretto/target/release/java \
    --hfc ../upstream/hfc/target/release/examples/hfc_bench \
    --out ../cache/bench/results.json Sieve Mandel Alloc Colls Strs Streams Records Threads Reflect \
    StrRules RecordRules InlineMiss StreamDrive LambdaRules ReflectRules SwitchRules \
    cb.modlib.JeiLucene cb.modlib.KotlinJson cb.modlib.NightConfigToml cb.modlib.JavassistBytecode
```

On Windows, `run.py` reports peak memory only if `psutil` is installed (`pip install psutil`).

Ristretto finds the Java class library through `RISTRETTO_JDK_<version>_HOME` (set by `run.py` from
`--jdk`, default `$JAVA_HOME`); without it, it tries to download a JDK. `hfc_bench.rs` is the runner
for hfc; `scripts/setup_upstream.py` puts it in place through `patches/hfc/0001`, then build it in
`../upstream/hfc` with `cargo build --release -p hfc-runtime --example hfc_bench`.

`StrRules`, `RecordRules`, `LambdaRules`, `ReflectRules` and `SwitchRules` are correctness
workloads: edge cases of string concatenation, of records' `equals`, `hashCode` and `toString`, of
lambdas and method references, of core reflection (`Method.invoke`, `Constructor.newInstance`,
`Field`), and of pattern-matching `switch`, compared line by line with the real JVM. Run `ReflectRules` a second time with
`--java-arg=-Djdk.reflect.useNativeAccessorOnly=true`, the setting Copperbrew's runtime uses.

`InlineMiss` and `StreamDrive` test Ristretto's JIT rather than its interpreter. `InlineMiss` has a
call site that meets a new receiver class after its method was compiled (Ristretto patch 0005).
`StreamDrive` runs stream pipelines a few times each, so the JDK's loop that drives each stream
stays in the interpreter while the lambdas it calls are compiled (patches 0004 to 0006). Compare
them in both modes (`ristretto` and `ristretto-int`).

Results: `docs/results/2026-12-16-interpreters.md`.
