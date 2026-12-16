# Ristretto's JIT: three fixes and what is left (16 December 2026)

Why Ristretto's JIT mode ran some workloads slower than its interpreter, measured on a 2-core cloud
machine with JDK 21's class library, Ristretto 7f6924f with patches 0001 to 0003 as the baseline.
Rerun on the owner's machine with Java 25 (`bench/README.md`).

## Fixed (patches 0004 to 0006, `patches/ristretto/README.md`)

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

Together: stream elements cost 4,660 instructions instead of 7,538, `StreamDrive` takes 2.9 s
instead of 3.9 s and `InlineMiss` 0.5 s instead of 4.6 s. Every output still matches the real JVM
(15 workloads, 479 conformance checks, interpreter and JIT).

## Left to do

- **Compiles block the thread that needs the code.** The first compile of a method runs on the
  calling thread. JEI's Lucene workload compiled 1,458 methods and took 23 s with the JIT against
  11 s in the interpreter. In Minecraft that would be the game thread stalling while it loads and
  whenever new code gets hot. The fix is to compile in the background while the interpreter keeps
  running (Ristretto already does this for its second tier). This is the next Ristretto patch to
  write, with measurements on the owner's machine, which has more and faster cores.
- **Lambda call sites are slow to set up.** The first run of each lambda call site costs about
  10 million instructions: 1.9 ms in the interpreter and 8 ms with the JIT here, against 0.14 ms on
  the JVM. Nearly all of it is the JDK's own Java code that writes a small class for each lambda,
  running in the interpreter. The 13 Minecraft 26.x mods analysed contain these call sites:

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

  Minecraft's own code adds more. If half of these mods' sites run while the game loads, that is
  13 s of set-up in the interpreter and 55 s with the JIT on this machine, before Minecraft's own.
  A Ristretto path that writes the lambda's class
  directly in Rust, from the call site's constant-pool entries, would cut it to a small fraction,
  the same way patches 0001 and 0002 handle string joins and record methods. String joins and
  record methods are already fast.
- **Crossing from interpreted into compiled code is still expensive**, so a stream whose driving
  loop stays interpreted (the JDK compiles its own methods only after 32 or 128 calls) runs faster
  with the JIT off: `StreamDrive` takes 1.9 s in the interpreter and 2.9 s with the JIT.
- Explicit IR verification on every compile is 9% of compile time; it could be limited to debug
  builds once the compiler is trusted.

## How the counts were made

Lambda sites are `invokedynamic` constant-pool entries whose bootstrap method is
`LambdaMetafactory`; string joins use `StringConcatFactory`, record methods `ObjectMethods` (three
per record class). Counted over every class in each jar, nested jars included.
