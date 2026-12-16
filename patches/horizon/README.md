# Patches to Horizon

Against horizon-rust/horizon at 20a7c9e (15 December 2026). Horizon is LGPL-3.0; these patches are
under the same licence and are meant to go upstream. `scripts/setup_upstream.py` applies them.

## 0001-replaceable-markers-for-copperbrew-mods.patch

Adds `#[horizon_mod_api_macros::replaceable]` to the 21 functions below Horizon's game crate that
the analysed 26.x mods change through mixins, each with a doc-comment line naming the mods and
mixin classes, in the style of Horizon's existing markers (the citation stays the comment's first
line). Adds the `horizon-mod-api-macros` dependency to `horizon-gameplay` and `horizon-items`, which
did not have it. The marker has no effect on a plain build; Horizon's stager uses it only when a
native mod replaces the function.

16 of the 21 are in `horizon-client-render`: block entity storage, the chest lid animation, the
camera's field of view, chat layout, data pack and resource pack loading, the HUD's health bar
(GlitchCore, Balm and Fabric API all change it), the options file, transparency rendering and chunk
unloading. The others: boats in liquid, enchantment results, bucket sounds, and the biome debug line
(TerraBlender).

Effect, measured with `copperbrew mixins`: the analysed mods' changes to Minecraft methods that a
native mixin can reach went from 70 of 188 (37%) to 81 (43%), and across all jars including Fabric
API from 270 to 308. Every modified file still parses (checked with `copperbrew horizon-index`);
not compiled here, as building Horizon needs a bigger machine.
