# What mods call in Minecraft, against Horizon, 16 December 2026

Produced by `copperbrew calls` over the 26.x jars sent so far (12 jars; Fabric API's own code is
in nested jars and left out here). Each jar's distinct Minecraft methods are counted once per jar,
from the method references in its class files, and looked up in the Horizon index (Horizon at
20a7c9e).

## Totals

7,759 Minecraft methods called, split by package:

| Group | Methods | Share | Needs Horizon? |
| --- | ---: | ---: | --- |
| Mojang libraries (DataFixerUpper codecs, Brigadier, authlib, logging) | 434 | 6% | No: their bytecode runs in the interpreter from the player's game files |
| Minecraft data types (`core`, `resources`, `util`, `nbt`, `tags`, chat, codecs, math) | 1,262 | 16% | Usually no: plain value classes run as bytecode |
| Minecraft game state (world, entities, blocks, items, server, client, GUI) | 6,063 | 78% | Yes, through the bridge |

Of the 6,063 game-state methods: 912 (15.0%) have a Horizon function whose doc comment cites
them, 317 (5.2%) are mentioned by one, 201 (3.3%) match by name, 644 (10.6%) are constructors,
and 3,989 (65.8%) have no match.

| Mod | Game-state methods | Cited | Not found | Payload classes |
| --- | ---: | ---: | ---: | ---: |
| Twilight Forest | 3,243 | 491 | 2,135 | 28 |
| BiomesOPlenty | 543 | 63 | 321 | 0 |
| JEI | 530 | 83 | 355 | 2 |
| Waystones | 528 | 113 | 329 | 19 |
| Balm | 374 | 42 | 269 | 2 |
| YUNG's API | 260 | 18 | 187 | 0 |

The game-state methods most mods call with no Horizon match: `Minecraft.getInstance` (9 jars),
`GuiGraphicsExtractor.text` (6), and in 5 jars each `BlockState.hasProperty`, `Commands.literal`
and `Commands.argument`, `Item.getDefaultInstance`, `ItemStack.copy`, `ServerLevel.getServer`,
`ServerLevel.getChunkSource` and `Slot.getItem`.

## Reading

- A method-by-method bridge does not scale: two thirds of the game-state methods mods call have
  no one-to-one Horizon function, because Horizon is organised differently from vanilla.
- So the bridge works at the level of objects, as hfc's does: vanilla objects whose data comes
  from Horizon, vanilla's own bytecode for most of their methods (getters, helpers, copies, checks),
  Rust built-ins for the hot ones, and calls into Horizon only where the game state changes
  (placing a block, spawning an entity, sending a packet). The cited and mentioned matches show
  where those entry points already exist.
- The counts are lower bounds. The constant pool names the class at the call site, not the class
  that declares the method (`BlockGetter.getBlockState` instead of `Level.getBlockState`), and the
  index cannot follow inheritance without the vanilla jar. Rerun with the vanilla class hierarchy on
  the owner's machine.
