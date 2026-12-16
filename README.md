# Copperbrew

Runs original Java Minecraft mods (Fabric, NeoForge, Forge, back to 1.7.10) inside Horizon and
Pumpkin through a Java bytecode interpreter with local caches. See the milestone plan for the design.

Ground rules: never commit or distribute mod jars, decompiled mod code, Minecraft files or filled
caches. The `jars/` folder is read only.

## Status

M0, analyser: `copperbrew scan <folder or jars> [--target 26.3] [--json]` reads mod jars without
running them and reports, for each, its loader, the Minecraft version it was built for (and so the
version pack it needs), what it asks of the game (mixins and their kinds, mixin plugins, core
mods, access changes, language providers, OpenGL or Blaze3D rendering, native libraries, nested
jars), and whether its dependencies are present at a matching version.

```
cargo run --release -p copperbrew-cli -- scan ../jars
cargo test
```
