# Interpreter comparison, 16 December 2026 (M1 decision input)

Machine: a 2-core cloud workspace, no GPU, OpenJDK 21.0.13 as the class library for every engine
(Minecraft 26.3 ships Java 25, so rerun on the owner's machine with that runtime). One run per
cell; times are each workload's own `run()` time in milliseconds, not process start-up.

- hfc: horizon-fabric-compatibility at 6ec2a32 (13 Nov 2026), `hfc-runtime` built alone.
- Ristretto: theseus-rs/ristretto at 7f6924f (15 Dec 2026), `ristretto_java` without the audio
  feature. It pins Rust 1.100.1; built here with 1.97 and three local, behaviour-neutral fixes
  (enable `result_option_map_or_default` and `c_variadic`, replace `std::fs::set_times` with
  `File::set_times`).

## Correctness

| Test | Ristretto | hfc |
| --- | --- | --- |
| hfc's own conformance suite (14 classes, 479 labelled checks) | 479 of 479 | 359 of 479 |
| Workloads below (11) | 11 of 11 | 7 of 11 |

hfc's own `known_divergences.toml` lists 4 failures for its intended runtime (Java 25). On the
JDK 21 library, most of the extra failures come from two problems: a decimal number joined into a
string comes out empty (`"round_" + 0.145` gives `round_`), and the `Jdk` case's class fails to
initialise. Its workload failures: records' `equals`/`hashCode` (wrong count), threads (no real
threads: the thread pool waits forever), method handles and ServiceLoader (missing
`MethodHandleNatives`), and JEI's Lucene (missing `AtomicLong.VMSupportsCS8`).

## Speed (ms) and memory

| Workload | JVM JIT | JVM interpreter | Ristretto interpreter | Ristretto JIT | hfc |
| --- | ---: | ---: | ---: | ---: | ---: |
| Sieve (int loops, arrays) | 26 | 85 | 353 | 633 | 900 |
| Mandel (float loops) | 19 | 35 | 148 | 420 | 182 |
| Alloc (3M short-lived objects) | 37 | 196 | 860 | 620 | 3,712 |
| Colls (HashMap, sort, TreeMap) | 309 | 596 | 11,644 | 4,308 | 179,821 |
| Strs (concatenation, split, format) | 113 | 457 | 38,375 | 45,808 | 166 |
| Streams (lambdas, collectors) | 104 | 309 | 9,408 | 11,451 | 6,514 |
| Records (equals/hashCode) | 78 | 326 | 84,066 | 90,703 | wrong |
| Threads (pool, atomics, locks) | 87 | 94 | 696 | 2,728 | hangs |
| Reflect (ServiceLoader, handles, CAS) | 62 | 94 | 5,299 | 6,155 | fails |
| JEI's Lucene (index 20k names, wildcard search) | 719 | 2,145 | 13,016 | 27,886 | fails |
| Kotlin JSON (parse 3k objects) | 295 | 289 | 2,776 | 3,828 | 61,152 |

Peak memory: Ristretto's interpreter used 82 to 155 MB per workload, 424 MB for Lucene (602 MB
with its JIT); the JVM 37 to 98 MB. hfc used 15 to 81 MB, except Alloc: 1,327 MB, because it never
frees memory.

## Reading

- Ristretto is correct everywhere tested, has threads, a garbage collector and JNI, and runs mod
  library code (Lucene, Kotlin) unchanged. Against the JVM's own interpreter, plain loops and
  allocation run about 4 times slower; real mod library code 6 times (Lucene) and 10 times
  (Kotlin JSON); collections 20 times, lambdas 30 times, reflection and method handles 56 times,
  string concatenation 84 times and records 258 times. The slowest are all `invokedynamic` and
  method handles: one area to fix, upstream.
- hfc's strength is its Rust builtins for common JDK methods: string work ran faster than the JVM's
  interpreter and close to its JIT. Its collections ran 300 times slower than the JVM's
  interpreter, and it lacks threads, a garbage collector and method handles.
- Ristretto's JIT was slower than its interpreter on these short runs (compile time on 2 cores);
  judge it on long game sessions instead.
