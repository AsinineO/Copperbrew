# Ristretto's JIT and lambdas: four fixes and what is left (16 December 2026)

Why Ristretto's JIT mode ran some workloads slower than its interpreter, measured on a 2-core cloud
machine with JDK 21's class library, Ristretto 7f6924f with patches 0001 to 0003 as the baseline.
Rerun on the owner's machine with Java 25 (`bench/README.md`).

## Fixed (patches 0004 to 0007, `patches/ristretto/README.md`)

1. Every entry into compiled code looked up the Vector API classes by name through the class
   loader chain, under async locks: about 1,500 instructions each time, in programs that never use
   the Vector API. Patch 0004 skips the lookup unless a class was linked or initialised since the
   last one.
2. When the JIT inlines a call for the receiver classes it has seen and a new class turns up, every
   call with the new class re-resolved the method from scratch (about 2 µs each) until a background
   recompile replaced the code, about a second later on this machine. Patch 0005 sends those calls
   through the call site's inline cache instead: 2 million such calls went from 4.1 s to 11 ms.
3. Two maps read on every call from interpreted into compiled code used a slow hash. Patch 0006
   switches them to the fast one the VM already uses elsewhere.

4. Setting up a lambda call site the first time ran the JDK's own Java code that writes a small
   class for each lambda: about 10 million instructions, 1.9 ms in the interpreter against
   0.14 ms on the JVM. Patch 0007 writes that class directly in Rust from the call site's
   constants and defines it the way the JDK does. 400 new call sites now take 74 ms instead of
   888 ms in the interpreter (the JVM's interpreter: 70 ms), and the program's first lambda 5 ms
   instead of 96 ms. Call sites the JDK treats specially (serializable lambdas and a few others)
   keep the JDK's path.

Together, against the 0001-0003 build: stream elements cost 4,660 instructions instead of 7,538;
with the JIT, `Streams` takes 1.6 s instead of 2.3 s, `StreamDrive` 2.5 s instead of 3.9 s, Kotlin's
JSON 1.5 s instead of 2.3 s and `InlineMiss` 0.09 s instead of 4.6 s. Every output still matches the
real JVM (16 workloads, `LambdaRules` included, and 479 conformance checks, interpreter and JIT).

## Left to do

- **Compiles block the thread that needs the code.** The first compile of a method runs on the
  calling thread. JEI's Lucene workload compiled 1,458 methods and took 23 s with the JIT against
  11 s in the interpreter. In Minecraft that would be the game thread stalling while it loads and
  whenever new code gets hot. Experimental patch 0008 moves those compiles to Ristretto's
  background compiler thread: 7% less time over all workloads here, with `LambdaRules` 3 times
  faster but Lucene only 8%, so on two cores most of the gap is not compile waits. It is not
  applied by default; measure it on the owner's machine, which has more cores.
- **Methods with loops compile at their first call.** Outside the JDK, Ristretto compiles any
  method that contains a loop the first time it runs, so long loops in a method called once are
  fast. For load-time library code that is mostly wasted work. An experiment (with patch 0008)
  that left those methods to the usual 16-call threshold, relying on Ristretto's on-stack
  replacement (after 4,096 loop iterations) for long loops, made javassist 2.7 times faster
  (3.8 s to 1.4 s), night-config 30% faster and Kotlin's JSON 23% faster, but `Sieve` 9 times
  and `Alloc` 18 times slower: on-stack replacement does not yet rescue a hot loop as well as an
  early compile. Load-time code and hot loops need a better signal than "has a loop", such as
  counting loop iterations before compiling, as HotSpot does.
- **Lambda set-up with the JIT on.** Patch 0007 brought a new lambda call site down to 0.19 ms
  in the interpreter, but with the JIT it still takes 1.6 ms here, because the JDK methods that
  define each class get compiled on the calling thread (the first point). The 13 Minecraft 26.x
  mods analysed contain these call sites, so this matters while the game loads:

  | Mod | Lambda sites | String joins | Record methods |
  | --- | ---: | ---: | ---: |
  | Twilight Forest | 4,948 | 122 | 779 |
  | JEI | 2,193 | 2,205 | 590 |
  | Fabric API | 1,207 | 245 | 325 |
  | Biomes O' Plenty | 1,107 | 4 | 0 |
  | Waystones | 868 | 53 | 159 |
  | Balm | 824 | 129 | 120 |
  | Cloth Config | 703 | 13 | 0 |
  | YUNG's API | 624 | 26 | 18 |
  | Shogi | 454 | 24 | 279 |
  | TerraBlender, Better End Island, mezz_config, GlitchCore | 902 | 126 | 180 |
  | **Total** | **13,830** | **2,947** | **2,450** |

  Minecraft's own code adds more. Before patch 0007, half of these mods' sites would have cost
  13 s of set-up in the interpreter and 55 s with the JIT on this machine; now about 1.3 s and
  11 s. Background compiling should bring the JIT figure close to the interpreter's.
- **Crossing from interpreted into compiled code is still expensive**, so a stream whose driving
  loop stays interpreted (the JDK compiles its own methods only after 32 or 128 calls) runs faster
  with the JIT off: `StreamDrive` takes 1.9 s in the interpreter and 2.9 s with the JIT.
- Explicit IR verification on every compile is 9% of compile time; it could be limited to debug
  builds once the compiler is trusted.

## How the counts were made

Lambda sites are `invokedynamic` constant-pool entries whose bootstrap method is
`LambdaMetafactory`; string joins use `StringConcatFactory`, record methods `ObjectMethods` (three
per record class). Counted over every class in each jar, nested jars included.
