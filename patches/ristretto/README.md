# Patches to Ristretto

Against theseus-rs/ristretto at 7f6924f (15 December 2026). Ristretto is Apache-2.0 or MIT;
these patches are offered under the same terms and should go upstream.

- `0000-build-with-rust-1.97.patch`: only needed with a Rust older than the pinned 1.100.1.
  Enables the `c_variadic` feature in `ristretto_vm` and replaces `std::fs::set_times` with
  `File::set_times`. Build with `RUSTC_BOOTSTRAP=1` and
  `RUSTFLAGS="-Zcrate-attr=feature(result_option_map_or_default)"`. Not needed with Rust 1.100.1.
- `0001-string-concat-fast-path.patch`: an experiment for Copperbrew's M1. javac compiles
  `"a" + x` into an `invokedynamic` call to `StringConcatFactory`; Ristretto ran the JDK's
  method-handle chain for it on every execution (about 0.4 ms per join). The patch reads each call
  site's recipe once and builds the string directly in Rust, in the interpreter and the Fast-JIT.
  Set `RISTRETTO_NO_CONCAT_FAST_PATH=1` to turn it off for comparisons.

  Measured with `bench/` (interpreter mode, same machine, same session): string joining
  40.8 s to 1.4 s; streams and lambdas 10.7 s to 2.2 s; reflection 6.5 s to 2.5 s; collections
  11.6 s to 8.0 s. Output still matches the real JVM on all workloads and on hfc's 479-check
  conformance suite, in both interpreter and JIT modes.

  Before upstreaming: keep lone surrogates (it reads strings through a lossy UTF-16 to UTF-8
  conversion), handle a `char` argument that is half of a surrogate pair, accept non-string
  constants in the recipe, key the plan cache on the existing call-site cache instead of the class
  pointer, and read the environment switch once rather than per call.

- `0002-record-methods-fast-path.patch` (on top of 0001): records' `equals`, `hashCode` and
  `toString` are `invokedynamic` calls to `java.lang.runtime.ObjectMethods`, which Ristretto ran
  as a method-handle chain on every call. The patch reads each call site's record class,
  component names and component fields once, and does the work directly with `ObjectMethods`'s
  rules: `hashCode` as `31 * h + hash(component)`, floats and doubles compared and hashed by their
  canonical bits (so `-0.0` differs from `0.0` and every NaN is equal), objects through
  `Objects.equals` and `Objects.hashCode`, and `toString` as `Name[a=1, b=2]`. It also moves the
  per-value formatting into one helper shared with 0001. Set `RISTRETTO_NO_RECORD_FAST_PATH=1` to
  turn it off.

  Measured: the Records workload went from 84.1 s to 0.55 s in interpreter mode and from 85.5 s to
  0.63 s in JIT mode. A new edge-case workload (`RecordRules`: every primitive type, `-0.0`, NaN,
  nulls, arrays, nested, empty and local records, a different record class, records as `HashMap`
  keys) matches the real JVM line for line, as do all other workloads and hfc's 479 checks in both
  modes.

  Before upstreaming: compare classes by identity (class and loader), not by name, in `equals`;
  the same plan-cache keying as 0001; `getSimpleName` is approximated from the class name (right
  for nested and local records, not checked for hidden classes).

Apply with `git apply` from the Ristretto checkout, in order (0000 only if needed).
