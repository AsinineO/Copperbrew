# Copperbrew: instructions for Claude

The owner does not write code; Claude writes all of it. Explain results in plain words.

The design and milestones are in the Claude Doc "Copperbrew milestone plan: Waystones to Twilight
Forest" (https://claude.ai/artifact/H4Xshb93uRBBnBAygwvCvx). Follow it; record new findings there.

## Folder layout on the owner's machine

```
project/
  jars/        mod jars from the owner (read only)
  copperbrew/  this repository
  upstream/    clones of hfc, Horizon and Pumpkin, for reference and patching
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

- M0 analyser: `cargo run --release -p copperbrew-cli -- scan ../jars` (see README).
