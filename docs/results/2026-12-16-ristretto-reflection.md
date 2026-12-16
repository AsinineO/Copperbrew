# Ristretto's reflection: two fixes, and what is left

16 December 2026, 2-core cloud machine, JDK 21's class library. Patches in
`patches/ristretto/README.md` (0009 and 0010); workload `bench/java/cb/bench/ReflectRules.java`.

## Why it matters

Mods and their libraries use core reflection mostly while the game loads: config libraries set
fields from files, loaders call entrypoints and event handlers they found by name, libraries such
as Reflections and javassist (inside YUNG's API) scan classes, and many mods read or write private
Minecraft fields through `Field`. Some do it every tick. On Ristretto all of this was slow, and
the fast path the JDK keeps for start-up was not safe to use.

## How the JDK does it

Since JDK 18 (JEP 416), `Method.invoke`, `Constructor.newInstance` and `Field.get`/`set` run
through method handles. The JDK still has native accessors for methods and constructors (the VM
calls the target directly). It uses them while `java.lang.invoke` is starting up, and always
when `-Djdk.reflect.useNativeAccessorOnly=true` is set, in JDK 21 and in JDK 25 (Minecraft 26.x's
Java). Fields have no such switch in JDK 25: every reflective field access goes through method
handles. (JDK 18 to 21 also had `-Djdk.reflect.useDirectMethodHandle=false`, which brought back the
old `Unsafe` accessors, fields included; JDK 22 removed it.)

## What was wrong in Ristretto

Ristretto interprets method handles in Rust, and that is slow (below). Its native accessors are
about 12 times faster per call and skip the method-handle set-up the JDK does on each method's
first reflective call, but they trusted their arguments: on the new `ReflectRules` workload they
differed from the JVM on 9 lines. A wrong argument count, a `null` or a `String` for an `int`, or a
`long` for an `int` became an `InternalError` from a broken frame; an `int` passed for a `long` or
`double` parameter was not widened; an `Integer` was accepted for a `boolean`. Loading a method's
parameter and return types also ran their static initializers, which the JVM does not do and
which can change the order in which mods' classes initialize.

Separately, helpful `NullPointerException` messages called variables `<parameter1>` where the JVM
says `obj`, because Ristretto ignored the class file's `LocalVariableTable`.

## Fixed

- **Patch 0009**: the native accessors check and convert arguments as HotSpot does
  (`Reflection::invoke`): argument count, unboxing with widening (JLS 5.1.2) and nothing else,
  `null` for a primitive, reference types, `InstantiationException` for abstract classes, and only
  the declaring class is initialized.
- **Patch 0010**: helpful `NullPointerException` messages use the `LocalVariableTable`.
- **Runtime**: `copperbrew-run` (and `RuntimeConfig::new`) turn on
  `jdk.reflect.useNativeAccessorOnly`; `--mh-reflection` turns it off.

`ReflectRules` now matches the JVM on every line (95 checks: static, virtual, interface, default
and private methods; widening, narrowing and boxing of every primitive type; receivers; varargs;
constructors; field reads and writes with conversions, finals, statics and privates; which classes
get initialized), with and without native accessors, in the interpreter and with the JIT. So do
the other 16 workloads and all 479 conformance checks, also with native accessors on.

| Interpreter (`-Xint`) | Ristretto, handles | Ristretto, native | JVM, handles | JVM, native |
| --- | ---: | ---: | ---: | ---: |
| 20,000 `Method.invoke` calls | 1,863 ms | 147 ms | 21 ms | 12 ms |
| `ReflectRules` | 1,513 ms | 428 ms | 113 ms | 63 ms |
| 20,000 `Field.getInt` calls | 1,953 ms | 1,582 ms | 17 ms | 16 ms |

## Left: method handles

A reflective field read costs about 550,000 instructions in Ristretto (80 to 100 µs), a plain
`MethodHandle.invokeExact` about 107,000. Ristretto walks each `LambdaForm` in Rust and reads the
Java objects that describe it (`LambdaForm`, `Name`, `NamedFunction`, `MemberName`, `MethodType`)
field by field, by name, on every call, then resolves the target method from its class name, name
and descriptor strings. Per field read, counted with Valgrind: finding fields by name about a
fifth, `malloc` and `free` another fifth, and most of the rest converting Java strings to Rust
strings, cloning and dropping object handles, and rooting them.

The fix is caching: each `MemberName`'s resolved target (class, method or field slot) and each
`LambdaForm`'s steps, read once. The caches must not outlive the Java objects they were read
from: clearing them whenever the garbage collector runs would be the simplest safe rule, since
only a collection can free an object and let a new one take its address. That is a larger change
to Ristretto's method-handle code, best discussed with its authors first; it would speed up
`VarHandle`s and everything else built on method handles too.

## To check on the owner's machine

Run `ReflectRules` with Java 25's class library in both modes and both reflection settings
(`bench/README.md`), and the unit tests patches 0009 and 0010 add
(`cargo test -p ristretto_intrinsics reflect` and `nullpointerexception`, which need
`RISTRETTO_JDK_25_HOME`; this machine has only JDK 21).
