# Patches to Ristretto

Against theseus-rs/ristretto at 7f6924f (15 December 2026). Ristretto is Apache-2.0 or MIT; these
patches are offered under the same terms and are meant to go upstream. `scripts/setup_upstream.py`
applies them in order.

## 0000-build-with-rust-1.97.patch

Only for a Rust older than the 1.100.1 that Ristretto pins (with rustup, the right version installs
itself and this patch is not needed). Enables `c_variadic` in `ristretto_vm` and replaces
`std::fs::set_times` with `File::set_times`. Build with `RUSTC_BOOTSTRAP=1` and
`RUSTFLAGS="-Zcrate-attr=feature(result_option_map_or_default)"`.

## 0001-string-concat-fast-path.patch

javac compiles `"a" + x` into an `invokedynamic` call to `StringConcatFactory`. Ristretto ran the
JDK's method-handle chain for it on every execution, about 0.4 ms per join in the interpreter. The
patch reads each call site's recipe and constants once into a plan and builds the string directly,
in UTF-16 code units, so the result is exact for every string, lone surrogates included. Floats,
doubles and other objects still go through Java (`String.valueOf`) for Java's own formatting and
`toString`. It covers the interpreter and the Fast-JIT's slow path, and adds the shared pieces 0002
uses: a plan cache per call site (keyed by class with a `Weak<Class>`, so a plan can never reach a
different class after unloading), UTF-16 string reading and writing, and `String.valueOf`
formatting. `RISTRETTO_NO_CONCAT_FAST_PATH=1` turns it off, read once at start-up.

## 0002-record-methods-fast-path.patch

Records' `equals`, `hashCode` and `toString` are `invokedynamic` calls to
`java.lang.runtime.ObjectMethods.bootstrap`. The patch reads each call site's component names and
fields once and follows `ObjectMethods`'s rules: `equals` is true for the same object, false unless
the other object has exactly the record's class (records are final), then compares components
(primitives by value, floats and doubles by canonical bits so `-0.0` differs from `0.0` and all NaNs
are equal, objects through `Objects.equals`); `hashCode` is `31 * h + hash(component)` with each
wrapper type's `hashCode` rule and `Objects.hashCode` for objects; `toString` is `Name[a=1, b=2]`.
`RISTRETTO_NO_RECORD_FAST_PATH=1` turns it off.

## 0003-cache-exit-state.patch

`service_safepoints` runs on every call and return. It looked up the VM's exit state each time
through the VM's type-keyed resource map (a SipHash lookup and an `Arc` clone). The patch looks it
up once per thread and keeps it.

## Measured

On a 2-core cloud machine with JDK 21's class library (rerun on the owner's machine with Java 25):

| Workload | Before (interpreter) | After (interpreter) | After (JIT) |
| --- | ---: | ---: | ---: |
| String joining (`Strs`) | 40.8 s | 1.1 s | 1.3 s |
| Records | 84.1 s | 0.37 s | 0.49 s |
| Streams and lambdas | 10.7 s | 2.0 s | 2.5 s |
| Reflection, method handles | 6.5 s | 2.2 s | 3.2 s |

Instructions per call of a trivial native method (`Float.floatToRawIntBits`), counted with
Valgrind: 3,413 before 0003, 2,876 after. Output matches the real JVM on all 13 workloads,
including `StrRules` (lone surrogates, surrogate pairs split across arguments, nulls, a `toString`
that returns null, float and double formatting) and `RecordRules` (every primitive type, `-0.0`,
NaN, nulls, arrays, nested, empty and local records, another record class, records as map keys),
and on all 479 checks of hfc's conformance suite, in both interpreter and JIT modes.

## Suggestions for Ristretto, not patched

- A native method call still costs about 2,900 instructions for a 10-instruction job, mostly in
  the async dispatch path: the dispatch futures are large and get copied on each call (about 670
  instructions of `memcpy` per call), and `service_safepoints` runs twice per loop iteration. A
  synchronous path for resolved `Sync`/`SyncFast` intrinsics that skips the async dispatch would
  remove most of it. The Fast-JIT already avoids this for hot code.
- In JIT mode, exceptions are about 15 times slower than HotSpot's (1.4 s for 100,000 throws) and
  `Thread.currentThread()` takes about 2.2 µs per call; Minecraft calls it constantly to check which
  thread it is on.
- `ObjectMethods` and `StringConcatFactory` are two of the JDK's bootstrap methods; the same
  approach fits `LambdaMetafactory` call sites whose lambdas capture nothing.
