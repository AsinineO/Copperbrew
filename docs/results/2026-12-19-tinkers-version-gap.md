# Tinkers' Construct 1.20.1 against Minecraft 26.3 (19 December 2026)

Tinkers' Construct 3.11.2.166 and Mantle 1.11.128 are Forge mods for Minecraft 1.20.1. Copperbrew
so far runs mods built for 26.3, the version Horizon plays. Running these needs the 1.20.1 version
pack the plan describes (a Forge 1.20.1 front end, plus tables that translate 1.20.1's game into
26.3's). This is the first measurement for it: every Minecraft class, field and method the two jars
reference, looked up in 26.3.

How: `scripts/version_gap.py` reads the jars' class files. It turns Forge's numbered member names
(`m_12345_`, `f_12345_`) into Mojang's through Mojang's 1.20.1 mappings and Forge's MCPConfig
`joined.tsrg`, downloaded from Mojang and Forge's Maven into `../cache/version-packs/1.20.1`
(never committed: Mojang's licence forbids redistributing the mappings). It then looks each
reference up in 26.3's client jar and libraries, through superclasses and interfaces.

```
python scripts/version_gap.py TConstruct.jar Mantle.jar --mojang client.txt --srg joined.tsrg \
    --target "$(cat ../cache/mc-26.3-classpath.txt)" --out report.md
```

## Results

| Kind | Distinct | Same in 26.3 | Moved | Signature changed | Gone or renamed | Owner gone |
| --- | --- | --- | --- | --- | --- | --- |
| Classes | 957 | 742 (78%) | 67 (7%) | | 148 (15%) | |
| Fields | 1,707 | 1,284 (75%) | | | 335 (20%) | 88 (5%) |
| Methods | 2,973 | 1,519 (51%) | 52 (2%) | 601 (20%) | 530 (18%) | 271 (9%) |

"Moved" means a class of the same simple name exists in another package. "Signature changed" means
a method of that name exists but with other parameter or return types, often only because a type
in its signature was renamed (for example `ResourceLocation`, now `Identifier`). "Owner gone" means
the class itself was not found.

What dominates:

- **Renamed classes the mod uses everywhere**: `ResourceLocation` (391 uses, now `Identifier`),
  `ArmorItem` and `ArmorItem$Type` (equipment was reworked), `GuiGraphics`, `BakedModel`,
  `MultiBufferSource`, `ItemOverrides` (the model and rendering systems were rebuilt),
  `PotionUtils`, `UseAnim`, `InteractionResultHolder`.
- **Item data moved to components**: `ItemStack.of`, `getTag`, `getOrCreateTag` (NBT on stacks
  became data components in 1.20.5), `Ingredient.getItems`, `Ingredient.EMPTY`.
- **Network and registry changes**: `FriendlyByteBuf.getVarIntSize` and `readResourceLocation`,
  `ResourceKey.location`, `DefaultedRegistry.getKey`.
- **Forge's own API**: `BlockEntity.getCapability` and `Fluid.getFluidType` (Forge patches, not
  vanilla: capabilities were replaced by NeoForge's capability system).

## What it means

About three quarters of the classes and fields, and half the methods, can be linked by name
unchanged. A single rename table covers much of the rest (one class rename such as
`ResourceLocation` accounts for over 600 uses, and fixes many "signature changed" methods with it).
The hard part is the reworked systems: item data components, equipment, rendering and models, and
Forge's capabilities and fluids, which need translation code, not renames. That agrees with the
plan's estimate that the smeltery's fluids, the tool system and its runtime-built models are the
hard parts.

Next steps for the 1.20.1 pack:

1. Teach the script to apply known renames (class moves between versions, from 1.20.1 to 1.21.1 to
   26.3 Mojang mappings) and recount, so "gone" means really gone.
2. Download the Forge 1.20.1 installer again (the copy in `jars/` is cut off: not a valid zip).
3. Start the Forge 1.20.1 front end: Forge's event bus and registries on Minecraft 1.20.1's own
   classes in the Java process, with blocks and items handed to Horizon as the NeoForge front end
   does now.
