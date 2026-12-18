# Copperbrew: instructions for Claude

The owner does not write code; Claude writes all of it. Explain results in plain words.

The design and milestones are in the Claude Doc "Copperbrew milestone plan: Waystones to Twilight
Forest" (https://claude.ai/artifact/H4Xshb93uRBBnBAygwvCvx). Follow it; record new findings there.

## Folder layout on the owner's machine

```
project/
  jars/        mod jars from the owner (read only)
  copperbrew/  this repository
  upstream/    clones of hfc, Horizon, Pumpkin and Ristretto, for reference and patching
  cache/       runtime caches built during testing
```

## Rules

- `jars/` is read only: never move, rename, edit or delete anything in it.
- Nothing from `jars/`, `upstream/` or `cache/` goes into git. Before every commit, check that no
  `.jar`, decompiled mod source, Minecraft file or cache file is staged.
- Never distribute mod jars, decompiled mod code, Minecraft files, Mojang mappings or filled caches.
  Minecraft and its mappings are downloaded from Mojang on the player's machine at install.
- Horizon (LGPL-3.0) and Pumpkin (GPL-3.0) are not shipped. Changes to them are source patches that
  the installer applies to the player's own copy; offer every patch upstream.
- Mods run as their original bytecode through the interpreter. Do not port mods to Rust.

## Current state

- M0 analyser: `copperbrew scan` (jar facts and dependency checks), `copperbrew horizon-index`,
  `copperbrew mixins` (mixin coverage against Horizon) and `copperbrew calls` (Minecraft and loader
  members each mod calls, against Horizon). See README.
- `bench/`: interpreter workloads and `run.py`, which compares engines with the real JVM; four
  of them run libraries bundled in the owner's mods (Lucene, Kotlin, night-config, javassist).
- `runtime/`: the start of M1, a separate workspace on Ristretto: `copperbrew-run call` runs a
  static method, `copperbrew-run link` tries to load each Fabric mod's entrypoint classes and names
  what is missing; `copperbrew-run fabric` starts Fabric mods through Copperbrew's own Fabric
  front end (`runtime/fabric/`, Java: the Fabric Loader API mods call, a game class loader that
  applies mods' access wideners and mixins, and Minecraft's bootstrap). It turns on the JDK's native reflection accessors (`--mh-reflection` turns them
  off). See `runtime/README.md`.
- `scripts/setup_upstream.py` clones hfc, Horizon, Pumpkin and Ristretto at the pinned commits in
  `upstream.json` and applies `patches/`; `scripts/build_bench.py` builds the benchmark jars.
- GitHub Actions (`.github/workflows/ci.yml`) builds and tests the tools on every push.
- Results so far: `docs/results/`. Decision for M1: build the interpreter on Ristretto
  (theseus-rs/ristretto); speed up its invokedynamic and method-handle paths and offer the work
  upstream. Recheck the benchmarks with Minecraft's Java 25 runtime on this machine.
- Ristretto pins Rust 1.100.1; with an older toolchain it needs `RUSTC_BOOTSTRAP=1` and
  `patches/ristretto/0000-build-with-rust-1.97.patch`. Prefer installing Rust 1.100.1.
- Ristretto patches (`patches/ristretto/README.md`, all ready to offer upstream): 0001 string
  joining and 0002 record methods (37 and 227 times faster in the interpreter), 0003 cheaper
  safepoints, 0004 to 0006 JIT fixes (a per-call class lookup, a 2 µs slow path after an inlining
  guard misses, slow hashing), 0007 lambda call sites linked in Rust (12 times faster to set up),
  0008 background first compiles (15% faster in JIT mode on the owner's 24 threads; applied by
  default since 17 December 2026),
  0009 native reflection checks and converts arguments as the JVM does (so the runtime can use it:
  `Method.invoke` 12 times faster), 0010 helpful NullPointerException messages name variables,
  0011 pattern-matching `switch` call sites matched in Rust (about 200 times faster), 0012
  `ClassLoader.getResource` finds the JDK's own class files (javassist and Mixin read them), 0013
  a panic inside Cranelift leaves the method interpreted instead of ending the VM, 0014
  `VarHandle` calls passing `null` or a reference for an `Object` field take the direct path (about
  5 times faster; the JDK's concurrent collections do this on nearly every update), 0015 the
  garbage collector's class-unloading hooks read weak references without the lock the collector
  holds (a deadlock that froze Minecraft's start).
  Output matches the JVM on every workload and conformance check in both modes. The patches are
  generated from clean source by `patches/ristretto/stages/`; give any second Ristretto checkout
  its own `CARGO_TARGET_DIR`, because cargo reuses build outputs across checkouts of one crate.
- `patches/horizon/0001`: `replaceable` markers on the 21 Horizon functions the analysed mods'
  mixins need (reachable changes 37% to 43%).
- Findings so far: mixin coverage (`docs/results/2026-12-16-mixin-coverage.md`), what mods call in
  Minecraft (`...-vanilla-calls.md`: the bridge must work at the level of objects, not methods),
  interpreters (`...-interpreters.md`), Pumpkin worldgen (`...-pumpkin-worldgen.md`), hfc's
  built-ins (`...-hfc-builtins.md`), Ristretto's JIT and lambdas (`...-ristretto-jit.md`:
  compiles block the calling thread; lambda set-up fixed by patch 0007), Ristretto's reflection
  (`...-ristretto-reflection.md`: method handles cost about 550,000 instructions per reflective
  field read, which every field access takes on Java 25; caching is the fix), pattern-matching
  `switch` (`...-ristretto-switch.md`: about 1 ms per `switch` before patch 0011, 4 µs after),
  libraries from the owner's mods (`...-mod-libraries.md`: night-config and javassist match the
  JVM after patch 0012; load-time code runs 5 to 8 times slower than the JVM's interpreter, and
  slower still with the JIT).

## Owner's machine (done 17 December 2026)

Windows 11, Ryzen 9 5900X (24 threads), 32 GB. Rust 1.100.1, Oracle JDK 25.0.3 (`JAVA_HOME`),
Python 3.12 (`python`; `python3` is only the Store placeholder, so run `make_patches.sh` with
`PYTHON=python`). Upstream clones are in `../upstream`; `../upstream/ristretto-clean` is a scratch
worktree for `make_patches.sh` and bisecting, built into `../cache/ristretto-clean-target`.
Minecraft 26.3's client jar and libraries are in the Horizon launcher's folder
(`%APPDATA%\horizon-launcher\minecraft`); `../cache/mc-26.3-classpath.txt` holds the classpath.
Never commit or upload them. Catalogue of the jars: `docs/test-corpus.md` (three are cut off and
need downloading again: the Forge 1.20.1 and NeoForge 26.3 installers, and Sable).

Done from the list below: steps 1 to 3, the Java 25 benchmarks and 0008 from step 4 (results:
`docs/results/2026-12-17-java25-owner-machine.md`; patch 0007 had broken every lambda on Java 25
and is fixed), and the first part of step 6 (`link` with Minecraft 26.3: 30 of 38 entrypoints link
once Fabric Loader's entrypoint types exist). The Fabric front end runs Fabric API, Balm, Shogi and Waystones: all 40 entrypoints, in
Ristretto (267 s) as on the JVM (7 s), with the mods' own mixins and access wideners applied by
Fabric's Mixin library running as bytecode (`docs/results/2026-12-17-fabric-frontend.md`; fetch
the libraries with `python scripts/fetch_mixin_libs.py`). Patched classes are saved on the first
start, so later starts skip Mixin. Profiling the start (`-Dcopperbrew.profile=FILE`) led to plain
jar reads for classes and patch 0014: later starts now take 164 to 175 s in Ristretto (from 189 s),
4.8 s on the JVM. A freeze in Ristretto (a garbage-collector thread waiting on a lock it held)
was found with Microsoft's `cdb` (WinDbg, installed on the owner's machine) and fixed by patch 0015.
Owner's order of work (18 December 2026): get Fabric mods working in Horizon first (the bridge:
world, ticking, rendering), even if slow; then speed (Minecraft's block shape loop, DataFixerUpper,
Guava's cache, `VarHandle` and atomics about 20 times slower than the JVM's); then Forge. Push all
work to GitHub (AsinineO/Copperbrew). Still to do: Ristretto's unit tests for the patched
files and its conformance suite with Java 25 (step 4), step 5, and the rest of step 6.

## Next steps (first session on the owner's PC)

Ask the owner before installing anything; explain each step in plain words.

1. Set up the machine as `docs/SETUP.md` describes: Git, Rust through rustup, a Java 25 JDK, Python 3.
2. Run `python scripts/setup_upstream.py`: it clones hfc, Horizon, Pumpkin and Ristretto into
   `../upstream` at the pinned commits and applies `patches/`. Never commit anything from there.
3. Run `copperbrew scan ../jars` and tell the owner about any problem it reports (missing or
   mismatched dependencies, duplicate mods, jars built for newer Minecraft than 26.3).
4. Build Ristretto with Rust 1.100.1 (the setup script skips `0000` unless given `--old-rust`) and
   rerun the benchmarks with Java 25 in both modes (`bench/README.md`), including `InlineMiss`,
   `StreamDrive`, `LambdaRules`, `ReflectRules` (also with
   `--java-arg=-Djdk.reflect.useNativeAccessorOnly=true`), `SwitchRules` and JEI's Lucene, to see
   whether the JIT pays off on this machine's cores. Run Ristretto's unit tests for the patched files
   (`cargo test -p ristretto_intrinsics` with `RISTRETTO_JDK_25_HOME` set), which could not run in
   the cloud without Java 25. Then apply the experimental `patches/ristretto/0008` (background
   compiles), rebuild and rerun: if it helps here, add it to `upstream.json`. Record the results
   in `docs/results/` and the plan.
5. Find the owner's Minecraft 26.3 game files (from the launcher; never commit or upload them), run
   Horizon's `tools/port_ledger.py build` with them, and rerun `copperbrew mixins` and
   `copperbrew calls` with the vanilla class hierarchy to replace today's lower bounds.
6. Continue M1 in `runtime/` (built on Ristretto at `../upstream/ristretto`, patched by
   `scripts/setup_upstream.py`): run `copperbrew-run link` with the Minecraft 26.3 client jar and
   its libraries on `--cp` to see how far each mod's entrypoints get, then start the object-level
   bridge with the Minecraft classes hfc already bridges (`docs/results/2026-12-16-hfc-builtins.md`).
   hfc's Java built-ins do not carry over (it replaces JDK classes with its own objects); further
   Java speed-ups come from profiling real mods, as patches 0001, 0002 and 0007 did
   (`docs/results/2026-12-16-ristretto-jit.md`).
7. Record findings in the plan doc after each step.
