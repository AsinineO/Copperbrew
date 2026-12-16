# Interpreter benchmarks

Small Java workloads (`java/cb/bench`, our own code) and two workloads that call library code
bundled in mod jars (`modlibs/cb/modlib`: the Lucene search engine inside JEI, and Kotlin's
standard library and kotlinx.serialization inside Kotlin for Forge). The mod jars are only put on
the classpath at run time from `../jars`; nothing from them is copied here.

`run.py` runs each workload as its own process on each engine, records the workload's own time
(`time_ms`, measured inside `run()`), wall time and peak memory, and compares every output line with
the real JVM's. Engines: `jvm`, `jvm-int` (`-Xint`), `ristretto`, `ristretto-int` (`-Xint`), `hfc`.

```
# compile (the JDK's javac, or java -m jdk.compiler/com.sun.tools.javac.Main)
javac --release 21 -d ../cache/bench/classes $(find java -name '*.java')
cp -r java/META-INF ../cache/bench/classes/        # the ServiceLoader workload's service file
(cd ../cache/bench/classes && jar cf ../bench.jar .)
javac --release 21 -cp ../jars/jei.jar:../jars/kotlinforforge.jar:../cache/bench/classes \
    -d ../cache/modlibs/classes modlibs/cb/modlib/*.java
(cd ../cache/modlibs/classes && jar cf ../modlibs.jar .)

# run
python3 run.py --jar ../cache/bench/bench.jar --engines jvm,jvm-int,ristretto,ristretto-int,hfc \
    --ristretto ../upstream/ristretto/target/release/java \
    --hfc ../upstream/hfc/target/release/examples/hfc_bench \
    --out ../cache/bench/results.json Sieve Mandel Alloc Colls Strs Streams Records Threads Reflect
```

Ristretto finds the Java class library through `RISTRETTO_JDK_<version>_HOME` (set by `run.py` from
`--jdk`); without it, it tries to download a JDK. `hfc_bench.rs` is the runner for hfc: copy it to
`crates/hfc-runtime/examples/` in an hfc checkout and build it with
`cargo build --release -p hfc-runtime --example hfc_bench`.

Results: `docs/results/2026-12-16-interpreters.md`.
