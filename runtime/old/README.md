# Older versions of Minecraft

Mods for versions far from 26.3 run in that version's own Minecraft, started without a visible
window beside the game, and answer the same requests from Horizon as the 26.3 front ends
(`runtime/fabric`, `runtime/neoforge`). All of them play in the one Horizon world.

`python build.py 1.21.1` installs that version (from Mojang and the loader's Maven, into
`../../../cache/old/VERSION`) and builds the front end from:

- the shared bridge in `runtime/fabric/game-src`, changed by `VERSION/renames.txt`: lines
  `pattern => replacement` under `[File.java]` or `[*]`, `drop NAME` (leave a member out) and
  `put NAME => code` (replace one). A rule that matches nothing is reported.
- the files under `VERSION/game-src`, which replace the shared ones of the same name.
- `VERSION/leave-out.txt`: shared files that version has no use for.

`python build.py check` tests the rules' own code.

`no-gl/` is the OpenGL these games draw with: a library that answers every call and draws nothing, as
nothing they draw is seen. It is built with `rustc` by `build.py` and saves each game the memory and
processor time of a graphics driver.
