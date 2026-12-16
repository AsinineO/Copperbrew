# Mixin coverage against Horizon, 16 December 2026

Horizon at 20a7c9e (15 Dec 2026). Mods: the 26.x jars sent so far (Fabric API 0.169.4, Balm, Shogi,
Waystones, GlitchCore, TerraBlender, Biomes O' Plenty, JEI, YUNG's API 6.1.3, YUNG's Better End
Island; Twilight Forest, Cloth Config and mezz_config have no mixins). Produced by
`copperbrew horizon-index` and `copperbrew mixins`.

## Horizon's side

5,946 source files; 8,947 functions open their doc comment with the vanilla method they port.
6,330 of them can take a native mixin today: 6,326 of the 6,563 in the game crate (`horizon_client`)
and the 4 marked `replaceable` below it. 826 have a shape the mixin tool refuses (332 inside a
generic `impl`, 233 generic, 143 taking `impl Trait`, 64 taking `self` by value, and a few others).

## The mods' side

1,106 mixin changes in total, 828 of them Fabric API's.

| Outcome | Mods without Fabric API | Fabric API |
| --- | ---: | ---: |
| Changes another mod's or a library's class: applied inside the interpreter | 20 | 0 |
| Accessor or invoker: a bridge, no hook | 70 | 102 |
| Changes a Minecraft method: | 188 | 726 |
| - Horizon ports it, and a native mixin can reach it today | 70 | 200 |
| - Horizon ports it below the game crate: needs a `replaceable` marker | 11 | 32 |
| - Horizon ports it in a shape the mixin tool refuses | 8 | 5 |
| - Horizon names it only inside a related function | 21 | 51 |
| - Java-only: lambda body, static initialiser, constructor | 10 | 127 |
| - No Horizon function found by doc comment or name | 68 | 311 |

The 43 marker cases name 23 distinct Horizon functions, 38 of the 43 in `horizon_client_render`.
37 changes have no Horizon mixin kind: 13 `@WrapMethod`, 21 changes to a field access
(`@Redirect`, `@Inject`, `@ModifyExpressionValue` or `@WrapOperation` at `FIELD`), and 3 MixinExtras
expression selectors.

## Reading

- About 37% of the mods' changes to Minecraft methods (70 of 188) can become native mixin rows on
  today's Horizon; with the 23 markers, 43%.
- The biggest group, 68 not found plus 21 only mentioned, is where Horizon's code is organised
  differently from vanilla's. These need a hook placed by hand at the right Horizon function, or the
  full port ledger (`tools/port_ledger.py`, which needs the vanilla jar) to find more matches. Adding
  doc-comment citations to those Horizon functions is a cheap upstream contribution that also
  improves Horizon's own ledger.
- Fabric API's mixins are its patch layer. Copperbrew replaces that layer with bridges onto
  Horizon's mod API (`docs/fabric-ledger.md` in Horizon) instead of running Fabric API's mixins, so
  its 726 Minecraft changes measure the bridge work, not mixin rows.
- The index finds ports by doc comment and a simple name rule only, so every count of "found" is a
  lower bound.
