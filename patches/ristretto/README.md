# Patches to Ristretto

Against theseus-rs/ristretto at 7f6924f (15 December 2026). Ristretto is Apache-2.0 or MIT; these
patches are offered under the same terms and are meant to go upstream. `scripts/setup_upstream.py`
applies them in order. Every line they add passes Ristretto's own lint rules (its
workspace's clippy settings, checked with clippy 1.97: the patched files show no warnings on added
lines) and is formatted with rustfmt; recheck with clippy for Rust 1.100.1 before offering them.

Each patch that changes behaviour also adds a case to Ristretto's own conformance suite
(`tests/conformance/...`, listed in `docs/conformance/...toml`), which Ristretto's harness runs
against OpenJDK in the interpreter and with the JIT: 0001 `JLS.15.18.STRING_CONCAT_EDGES`, 0002
`JLS.8.10.RECORD_METHOD_EDGES`, 0007 `JLS.15.27.LAMBDA_LINKAGE_EDGES`, 0009
`API.REFLECT.NATIVE_ACCESSOR_ARGUMENTS`, 0010 `API.LANG.HELPFUL_NPE_LOCAL_NAMES`, 0011
`JLS.14.11.SWITCH_LABEL_KINDS`, 0012 `API.LANG.SYSTEM_RESOURCES_FROM_MODULES` and 0014
`VH.NULL.ARGUMENTS`. Most come from
Copperbrew's correctness workloads (`stages/conformance/make_tests.py`). They are declared for Java 21
and later, the versions they were checked on; widen them once checked on older ones. Run them with

```sh
CONFORMANCE_SUITE='jls/modern_features' CONFORMANCE_JAVA='21,25' \
  cargo test --profile release-tests -p ristretto_vm --test conformance -- --exact conformance_tests --nocapture
```

## 0000-build-with-rust-1.97.patch

Only for a Rust older than the 1.100.1 that Ristretto pins (with rustup, the right version installs
itself and this patch is not needed). Enables `c_variadic` in `ristretto_vm` and replaces
`std::fs::set_times` with `File::set_times`. Build with `RUSTC_BOOTSTRAP=1`,
`RUSTFLAGS="-Zcrate-attr=feature(result_option_map_or_default) -Zcrate-attr=allow(stable_features)
-Zcrate-attr=allow(unused_features)"` (one line) and `cargo build --ignore-rust-version`.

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

## 0004-skip-vector-type-refresh.patch

Every entry into Fast-JIT code ran `refresh_vector_type_ids`, which looks up
`jdk/internal/vm/vector/VectorSupport` by name through the whole class loader chain (an async
`RwLock` read per loader, a string conversion and a hash lookup), even in programs that never touch
the Vector API: about 1,500 instructions per crossing from the interpreter into compiled code. The
patch remembers the class-state generation (classes linked plus classes initialized, two counters
the VM already keeps) at the last refresh and skips the refresh while it has not moved. Nothing the
refresh reads can change in between: a class must be linked before it has a `type_id` and field
offsets, and initialized before `$assertionsDisabled` holds its value. The two counters are now
bumped with `Release`, so a thread that sees a new count also sees the linked class and what
`<clinit>` stored. A skipped refresh could only delay the SIMD fast paths, which fall back to
bytecode on a `0` entry.

## 0005-inline-cache-on-guard-miss.patch

When the JIT inlines a virtual or interface call for the receiver classes it profiled, a receiver
of any other class goes to a miss block. That block called `invoke_slow` every time. The slow path
resolves the method again, fills the call site's inline cache and runs the callee, but nothing read
that cache afterwards, so every later call with the new class paid the full resolution again
(about 2 µs here) until a background Tier-2 recompile replaced the code (about a second on this
machine; Tier-2 allows two attempts per method). The patch makes the miss block probe the site's own
inline cache first, with the same direct, PIC and megamorphic checks `emit_invoke` emits, and call
the cached compiled target; `invoke_slow` runs only when the cache has no entry for the class.

## 0006-ahash-for-jit-method-maps.patch

`fast_cache` (compiled code by method) is read twice on every call from the register interpreter
into compiled code, and `fast_invocations` counts calls to methods not yet compiled. Both are keyed
by method pointers and used SipHash; the patch switches them to ahash, which the VM already uses for
similar maps. `evict_cache_for_unloaded` now accepts any hasher.

## 0007-lambda-metafactory-fast-path.patch

javac compiles every lambda and method reference into an `invokedynamic` whose bootstrap method is
`LambdaMetafactory.metafactory`. The JDK links each call site by running
`InnerClassLambdaMetafactory`, which writes a small class with its bytecode writer and builds method
handles around it: about 10 million instructions per call site in the interpreter. The new
`instruction/lambda.rs` writes the same class directly from the call site's constant-pool entries:
final and synthetic, named `<caller>$$Lambda`, implementing the interface, one private final `arg$N`
field per captured value, a private constructor that stores them, and the interface method, which
converts its arguments, calls the target and converts the result by the JDK's rules
(`TypeConvertingMethodAdapter`: widening, boxing, unboxing through the wrapper or `Number`, casts to
the instantiated types). The class is defined as the JDK defines its own, as a hidden nestmate of
the caller held strongly by its loader (`MethodHandles.Lookup.defineHiddenClass` with `NESTMATE` and
`STRONG`). A call site that captures nothing returns one shared instance, as in the JDK, held in a
`LAMBDA_INSTANCE$` field (the shape the JDK uses when eager initialization is off). In the JIT, that
instance, or the compiled constructor for capturing lambdas, goes into the site's inline cache as
before.

Call sites the JDK treats specially keep the JDK's path: `altMetafactory` (serializable lambdas,
marker interfaces, bridges), `invokespecial` targets, protected targets in another class, hidden
callers and targets, interfaces that extend `Serializable`, Java versions before 15, and any call
site that does not read as expected (the JDK then reports errors as it normally would).
A call site reached while the same thread is defining another lambda's class also keeps the JDK's
path, and its plan is not stored, so a later call can link it here. With JDK 22 and later,
`defineHiddenClass` reads the new class with the JDK's class-file API, whose static initializers
contain lambdas (`ClassFileImpl`); linking those here again defined another class, which read it
again, until the stack overflowed. With JDK 25 every lambda then failed with
`ExceptionInInitializerError` in `MethodType.invokers` (found on the owner's machine, 17 December
2026; the first measurements used JDK 21, which does not take that path).
`RISTRETTO_NO_LAMBDA_FAST_PATH=1` turns it off. The new `LambdaRules` workload checks identity,
captured values of every type, every kind of method reference, the conversions, exceptions, the
class's shape (name, synthetic, hidden, final, interfaces, nest host) and the special cases.

## 0008-background-first-tier-compile.patch

Ristretto compiles a method on the thread that needs it, once the method has been called often
enough, so that thread waits for Cranelift. This patch hands those compiles to the background
thread Ristretto already runs for Tier 2, while the calling thread keeps interpreting, and lets
the register interpreter keep inlining a method while its compile is queued. Methods outside the
JDK that contain a loop still compile at their first call on the calling thread, because that
call is often the only one. `-Xbatch`, and any VM in which classes may be redefined, keep every
compile on the calling thread.

A first version that queued every compile made hot-loop workloads 3 to 15 times slower: a method
waiting in the queue ran slower than in the plain interpreter, because the register interpreter
stopped inlining it, and loop methods waited behind long queues of JDK methods. With both fixed,
on this 2-core machine (JIT mode, best of two runs), the 16 workloads take 7% less time in total:
`LambdaRules` 1,153 to 366 ms, `StrRules` 96 to 67 ms, `Sieve` 77 to 57 ms, JEI's Lucene 24.0 to
22.0 s, while `Colls`, `Strs`, `Records`, `RecordRules` and `StreamDrive` took 9% to 14% longer,
about the size of run-to-run noise here. Output matches the JVM on all workloads and all 479
conformance checks in both modes. One background thread on two cores is the worst case for this
change.

On the owner's machine (Ryzen 9 5900X, 12 cores and 24 threads, JDK 25.0.3, 17 December 2026; JIT
mode, one run of each of the 20 workloads), the total fell 15%, from 65.6 to 55.8 s, and 17 of the
20 got faster: `LambdaRules` 1,250 to 354 ms, `RecordRules` 789 to 327 ms, `ReflectRules` 3.7 to
2.0 s, javassist 7.3 to 5.3 s, night-config 6.2 to 4.8 s. Repeated three times, two got slower:
`InlineMiss` (median 772 to 1,006 ms; why is not yet measured) and Kotlin's JSON (3,423 to
3,645 ms). Output matches the JVM on every
workload. It is applied by default since then (`upstream.json`). Results:
`docs/results/2026-12-17-java25-owner-machine.md`.

## 0009-native-reflection-arguments.patch

`Method.invoke` and `Constructor.newInstance` end in `NativeMethodAccessorImpl.invoke0` and
`NativeConstructorAccessorImpl.newInstance0` (or their `sun/reflect` and
`DirectMethodHandleAccessor$NativeAccessor` twins) when the JDK uses its native accessors: while
the VM starts, and always with `-Djdk.reflect.useNativeAccessorOnly=true`. In Ristretto's
interpreter these are about 12 times faster per call than the JDK's method-handle accessors, and
they skip the method-handle set-up the JDK does on each method's first reflective call (most of a
second here). But Ristretto's versions trusted their arguments. A wrong argument count, a `null`
or a `String` for an `int`, or a `long` for an `int` reached the callee as a broken frame and
came out as an `InternalError`; an `int` for a `long` or `double` was not widened; an `Integer`
was accepted for a `boolean`; and loading the parameter and return types ran their static
initializers. The patch makes both accessors behave as HotSpot's (`Reflection::invoke`): the
declaring class is initialized and the parameter and return types are only loaded; the argument
count must match ("wrong number of arguments"); a primitive parameter takes its wrapper or one
whose value widens to it (JLS 5.1.2) and gets the unboxed, widened value, while `null` is an
`IllegalArgumentException` without a message and anything else is "argument type mismatch"; a
reference parameter takes `null` or an instance of its type; and `newInstance0` throws
`InstantiationException` for an abstract class or an interface.

The new `ReflectRules` workload checks these rules and more (dispatch, receivers, constructors,
fields, class initialization) against the JVM in both reflection modes. Copperbrew's runtime turns
the native accessors on (`runtime/`).

## 0010-npe-local-variable-names.patch

Helpful `NullPointerException` messages (JEP 358) name the variable that was null. Ristretto
called every parameter `<parameterN>` and every other local `<localN>`, even when the class file
has a `LocalVariableTable`, which the JDK's own classes and most mods do. HotSpot uses the table
when it is there, so the JVM said `because "obj" is null` where Ristretto said
`because "<parameter1>" is null`. The patch looks the slot up in the table at the bytecode offset
of the instruction that loaded it, as HotSpot does, and keeps the old names as the fallback.

## 0011-type-switch-fast-path.patch

A `switch` with type patterns, record patterns, `case null` or guards compiles to an
`invokedynamic` on `SwitchBootstraps.typeSwitch`, or `enumSwitch` for such a `switch` over an enum
type. The call site takes the selector and a restart index (guards that fail restart the match
after their label) and returns the index of the first matching label. The JDK answers every
execution through method handles: a chain of guards in JDK 21, a generated class reached through a
method handle in JDK 22 and later. Ristretto interprets method handles slowly, so one `switch`
took about 1 ms with JDK 21's class library. The new `instruction/type_switch.rs` reads the call
site's labels once and matches them directly by the JDK's rules: a `Class` label matches an
instance (from JDK 23, one equal to the selector's static type matches anything); a `String` label
an equal string (JDK 21 asks the selector's own `equals`, later JDKs `String.equals`); an `Integer`
label a `Number` whose `intValue()`, or a `Character` whose value, equals it; a qualified enum
constant (`case Color.RED`, a dynamic constant javac builds with `EnumDesc.of`) the constant of
that name whose declaring class is that class; an `enumSwitch` label the constant with that name,
or the enum class itself. The restart index is checked as the JDK checks it
(`IndexOutOfBoundsException`). Call sites with primitive-type labels (a preview feature) or
anything unexpected keep the JDK's path, which reports errors as before.
`RISTRETTO_NO_SWITCH_FAST_PATH=1` turns it off. The new `SwitchRules` workload covers every label
kind, guards and restarts, nested record patterns, arrays, interfaces, enums with constant bodies
and with their own field called `name`, and qualified enum constants.

## 0012-boot-loader-resources-by-name.patch

`ClassLoader.getResource("java/lang/Object.class")` returned null in Ristretto, where the JVM
returns `jrt:/java.base/java/lang/Object.class`, and so did `getResourceAsStream` and
`getResources` for any class file or resource in the JDK's modules. Ristretto builds the boot
module layer without registering each system module with the boot loader's Java object; it
registers a module lazily, the first time `BootLoader.findResource(module, name)` asks for it. A
plain `getResource(name)` goes through `BootLoader.findResource(name)` instead, which looks the
resource's package up among the modules already registered, so it found nothing until something
else had touched that module. Bytecode libraries read JDK class files exactly this way: javassist's
`ClassPool` (inside YUNG's API) could not find `java.lang.Object`, and Mixin and ASM-based
transformers do the same. The patch registers the module that holds the resource's package before
`BootLoader.findResource(name)` and `findResources(name)` run, and leaves the lookup to the JDK's
code. The new `JavassistBytecode` workload failed with `NotFoundException: java.lang.Object`
before it and matches the JVM after it.

## 0013-jit-compile-panic-rejects-method.patch

A panic inside Cranelift while it compiled one method ended the whole VM. On the owner's machine,
starting Minecraft 26.3 with Fabric API's mixins applied, `regalloc2`'s move resolution
(`ion/moves.rs:676`) unwrapped `None`; the panic left the process to crash with a segmentation
fault. It happened in one run of two with the same jars, as background compiles (0008) make the
order of compiles vary. The JIT already handles a compile error by leaving the method to the
interpreter; the patch catches a panic from `Context::compile` and returns it as that same error,
with the panic message and the method's name. The default panic hook still prints the panic, so
it stays visible for a report to Cranelift. Needs the binary built with `panic = "unwind"`
(Ristretto's release profile aborts on panic; Copperbrew's runtime unwinds).

## 0014-varhandle-null-arguments.patch

javac types a `null` argument to a `VarHandle` method as `java.lang.Void`, so
`NEXT.compareAndSet(node, null, newNode)` reaches the handle with call site type
`(Node, Void, Node)` against the access mode type `(Node, Node, Node)`. Ristretto treated any
difference as needing adaptation: every call ran `MethodType.isConvertibleTo` in Java, then the
JDK's own access method (`VarHandleReferences$FieldInstanceReadWrite.compareAndSet` and its
`Class.cast` checks) instead of its direct access in Rust. The same happened for any reference
passed where the field is declared `Object`, as in every generic collection. The JDK's concurrent
collections do both on nearly every update; Guava's caches, which Minecraft uses for block shapes,
add to a `ConcurrentLinkedQueue` on every read. Neither difference can need a conversion or fail a
check, so the patch handles such a call as if the types matched. Exact handles still reject it,
and other differences (a narrower return type, a primitive, a value of a possibly wrong type) keep
the JDK's path. A `compareAndSet` passing `null` takes 3.5 to 5.6 µs instead of 18 to 24 µs, and
one storing a `String` in an `Object` field 5 to 6 µs instead of 15 to 36 µs (interpreter and JIT;
the JVM: under 0.2 µs). The new case checks every update shape with `null` on instance, static and
array handles, and that a null receiver or array, a bad index, a null into a primitive, a value of
the wrong type and an exact handle still fail as on the JVM.

## 0015-gc-hook-weak-reads-without-lock.patch

A deadlock in the garbage collector. During a full collection the collector holds its
`reference_lock` while it runs the class-unloading hooks (`acquire_ref_lock_with_drained_marks`
calls `drain_class_unloading_fixpoint` under it). The VM's hook reads unrooted class metadata
(module objects of custom class loaders, packages, protection domains, static fields, resolved
constants) through `ClassHeapValue::raw_header` and `unrooted_header_raw`, and both asked the weak
handle `is_cleared()`. While concurrent marking is active, `FlatWeak::is_cleared` takes that same
lock. `std::sync::Mutex` is not reentrant, so the collector thread waited on itself, and every
other thread then waited on the collector: 0% CPU, nothing moving. `ClassUnloadingHook`'s own
contract forbids taking that lock in a hook. Every caller of the two methods is collector tracing
and gets back a raw header only the collector can use, so they now ask `target_header_raw()`, the
lock-free read `FlatWeak` provides for collector callbacks (same checks: the cleared flag, then a
null target). Found with `cdb` on a Minecraft start with four Fabric mods, which froze in six of
seven starts when the game class loader read resources as plain zip entries (more short-lived
objects, so more full collections while module objects of custom loaders were live):
`ristretto-gc-3` sat in `ModuleSystem::trace_full_conditional -> FlatWeak::is_cleared ->
Mutex::lock_contended`, the main thread in `Reference.refersTo0` waiting for the same lock. It
has no conformance case: whether a run freezes depends on when full collections happen.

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

Patches 0004 to 0006, measured against a build with 0001 to 0003 on the same machine (JIT mode,
best of two runs; workloads in `bench/`, probes written for this):

| Test (JIT mode) | 0001-0003 | 0001-0006 |
| --- | ---: | ---: |
| `InlineMiss` workload | 4,622 ms | 535 ms |
| of which the 2 million calls after a new receiver class arrives | 4,144 ms | 11 ms |
| `StreamDrive`: stream pipelines, run a few times each | 3,863 ms | 2,899 ms |
| One million stream elements (`IntStream.range(..).sum()`) | 1,005 ms | 585 ms |
| Instructions per stream element (Valgrind) | 7,538 | 4,660 |
| `Reflect` | 3,467 ms | 3,032 ms |

The rest of `InlineMiss` is setting up the first lambda, about 0.5 s (see the suggestions). The
other workloads changed by less than run-to-run noise (about 10% on this machine). Output still
matches the real JVM on all 15 workloads and all 479 conformance checks, in both modes.

Patch 0007, with the same build switched off and on (`RISTRETTO_NO_LAMBDA_FAST_PATH`):

| Test | JDK's path | Patch 0007 | Real JVM |
| --- | ---: | ---: | ---: |
| First use of 400 new lambda call sites, interpreter | 888 ms | 74 ms | 70 ms (`-Xint`) |
| The same, JIT mode | 3,832 ms | 645 ms | 57 ms |
| The program's first lambda, interpreter | 96 ms | 5 ms | 4 ms (`-Xint`) |
| One million capturing lambdas created, interpreter | 8,986 ms | 1,988 ms | 174 ms (`-Xint`) |

Against the 0001-0006 build (JIT mode, best of two runs): `Strs` 1,314 to 781 ms, `Streams`
2,178 to 1,583 ms, `Threads` 1,594 to 1,148 ms, `RecordRules` 605 to 189 ms, `InlineMiss` 535 to
91 ms, `KotlinJson` 2,102 to 1,450 ms and JEI's Lucene 22.6 to 20.8 s; in the interpreter,
`Streams` 2,003 to 1,545 ms. Output matches the real JVM on all 16 workloads, `LambdaRules`
included, and on all 479 conformance checks, in both modes.

Patches 0009 and 0010: what the native accessors they make safe are worth, in the interpreter
(`-Xint` for both VMs; "native" is `-Djdk.reflect.useNativeAccessorOnly=true`, "handles" the
JDK's default method-handle accessors):

| Test | Ristretto, handles | Ristretto, native | JVM, handles | JVM, native |
| --- | ---: | ---: | ---: | ---: |
| 20,000 `Method.invoke` calls of a static method | 1,863 ms | 147 ms | 21 ms | 12 ms |
| `ReflectRules` workload | 1,513 ms | 428 ms | 113 ms | 63 ms |
| `Reflect` workload (one `Method.invoke`; the rest is method handles) | 4,040 ms | 2,171 ms | 120 ms | 80 ms |
| 20,000 `Field.getInt` calls (fields use handles either way) | 1,953 ms | 1,582 ms | 17 ms | 16 ms |

Before 0009, `ReflectRules` differed from the JVM on 9 lines with native accessors (crashes and
missing conversions); after 0009 and 0010 it matches the JVM on every line with and without them,
in both modes, as do the other 16 workloads and all 479 conformance checks (also with native
accessors on).

Patch 0011 (interpreter, JDK 21's class library; real JVM with `-Xint`):

| Test | JDK's path | Patch 0011 | Real JVM |
| --- | ---: | ---: | ---: |
| One type-pattern `switch` over 9 kinds of object | 948 µs | 4.4 µs | 1.6 µs |
| One pattern `switch` over an enum | 834 µs | 2.8 µs | 1.0 µs |
| `SwitchRules` workload | 60.8 s | 0.59 s | 0.27 s |

Output matches the real JVM on all 18 workloads (`SwitchRules` included) and all 479 conformance
checks, in both modes. With patch 0012 too, so do the two new library workloads (night-config's
TOML and javassist, bundled in the owner's mods), 20 in all. With Java 25 the JDK's path is one generated method reached through a method
handle, so the gain there should be smaller but still large (a method-handle call costs about
15 µs in Ristretto); measure it on the owner's machine.

## Suggestions for Ristretto, not patched

- `native.encoding`, `sun.jnu.encoding`, `stdout.encoding` and `stderr.encoding` are always
  UTF-8. The JVM takes them from the locale: with `LANG` unset (the POSIX locale) it reports
  `ANSI_X3.4-1968` and prints `?` for characters outside ASCII where Ristretto prints UTF-8, and on
  Windows it reports the ANSI and console code pages. Output differs only outside UTF-8 locales;
  `file.encoding` (UTF-8 since JDK 18) matches.
- Method handles are interpreted in Rust by walking each `LambdaForm` and reading the Java
  objects that describe it (`MemberName`, `NamedFunction`, `MethodType`) field by field, by name,
  on every call: about 550,000 instructions for one `Field.getInt` through the JDK's
  method-handle field accessor (80 µs; 0.9 µs on the JVM's interpreter) and 107,000 for a plain
  `invokeExact`. Field lookups by name are about a fifth of that, `malloc` another fifth, and
  converting Java strings to Rust strings, cloning object handles and rooting them most of the
  rest. JDK 25 has no native field accessors, so this is the path every reflective field access
  takes on Minecraft's Java. Caching each `MemberName`'s resolved target and each `LambdaForm`'s
  steps (invalidated when the collector runs, or held by the objects themselves) would remove most
  of it.
- A native method call still costs about 2,900 instructions for a 10-instruction job, mostly in
  the async dispatch path: the dispatch futures are large and get copied on each call (about 670
  instructions of `memcpy` per call), and `service_safepoints` runs twice per loop iteration. A
  synchronous path for resolved `Sync`/`SyncFast` intrinsics that skips the async dispatch would
  remove most of it. The Fast-JIT already avoids this for hot code.
- In JIT mode, exceptions are about 15 times slower than HotSpot's (1.4 s for 100,000 throws) and
  `Thread.currentThread()` takes about 2.2 µs per call; Minecraft calls it constantly to check which
  thread it is on.
- First-tier compiles run on the thread that needs the code (`compile_fast_eager`), so that thread
  waits for Cranelift. JEI's Lucene workload compiled 1,458 methods and took 23 s with the JIT
  against 11 s interpreted, plus 11 s of CPU time on other threads. Experimental patch 0008 moves
  these compiles to the background thread, but on two cores that saved only 8% of Lucene's time, so
  most of the gap is elsewhere (next point). HotSpot also orders its compile queue by hotness and
  runs several compiler threads; Ristretto has one. Explicit IR verification (`verify_function` on
  every compile, even in release builds) was 9% of compile time in one profile.
- Crossing from interpreted code into compiled code is still expensive (frame materialisation,
  async dispatch): a stream element costs about 4,700 instructions when the loop driving the stream
  is interpreted and the lambdas it calls are compiled. JDK methods compile after 32 or 128 calls,
  so a stream's driving loop, reached through rarely-called JDK frames, stays interpreted:
  `StreamDrive` is still faster in the interpreter (1.9 s) than with the JIT (2.9 s).
- With patch 0007, linking a lambda call site in JIT mode still takes about 1.6 ms here, against
  0.19 ms in the interpreter: the JDK methods that define the class get hot and are compiled on the
  calling thread (the first suggestion above). Defining the class directly instead of through
  `Lookup.defineHiddenClass` would save about 0.08 ms of the 0.19 ms in the interpreter.
