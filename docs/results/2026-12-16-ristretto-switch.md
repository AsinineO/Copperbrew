# Pattern-matching `switch` in Ristretto: 200 times faster with patch 0011

16 December 2026, 2-core cloud machine, JDK 21's class library. Patch in
`patches/ristretto/README.md` (0011); workload `bench/java/cb/bench/SwitchRules.java`.

## Why it matters

Java 21 made pattern matching for `switch` final: `switch (shape) { case Circle c -> ...; case
Square s when s.side() > 10 -> ... }`, record patterns, `case null`, and qualified enum constants.
Each such `switch` is an `invokedynamic` call site on `SwitchBootstraps.typeSwitch` (or
`enumSwitch` over an enum type), and every execution goes through it. The 26.x mods analysed have
39 of them (Balm 12, Shogi 11, Fabric API 8, JEI 5, Twilight Forest 3); Minecraft 26.3 itself, built
with Java 25, will add more (count them on the owner's machine with the game jar).

## What was wrong

Ristretto ran the JDK's own implementation: in JDK 21 a chain of method-handle guards, in JDK 22
and later a generated class reached through a method handle. Ristretto interprets method handles
in Rust and slowly (`2026-12-16-ristretto-reflection.md`), so one `switch` took about 1 ms, 580 times
the JVM's interpreter. A `switch` like that in code that runs for every entity every tick would
cost seconds per tick.

## Fixed

Patch 0011 reads each call site's labels once and matches them in Rust by the JDK's rules, for
every label kind javac emits: classes, strings, integers and characters, qualified enum constants,
enum constant names, the enum class, and guards (which restart the match). Only primitive-type
labels, a preview feature, keep the JDK's path.

| Interpreter (`-Xint`) | Before | Patch 0011 | Real JVM |
| --- | ---: | ---: | ---: |
| One type-pattern `switch` over 9 kinds of object | 948 µs | 4.4 µs | 1.6 µs |
| One pattern `switch` over an enum | 834 µs | 2.8 µs | 1.0 µs |
| `SwitchRules` workload | 60.8 s | 0.59 s | 0.27 s |

`SwitchRules` (77 checks) matches the JVM line by line in the interpreter and with the JIT, as do
the other 17 workloads and all 479 conformance checks.

## To check on the owner's machine

With Java 25's class library the JDK's path is cheaper than JDK 21's (one generated method behind
one method handle, about 15 µs here), so rerun `SwitchRules` and the probe numbers above there, and
count the `typeSwitch` sites in Minecraft 26.3's own classes.
