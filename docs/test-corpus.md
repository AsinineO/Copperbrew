# Test corpus

The mod jars the owner provided, in `../jars` (read only, never committed). Tests and tools refer
to jars by this catalogue, never by guessed file names. A test whose jar is missing or broken is
skipped with a clear message, not failed.

Catalogued 17 December 2026 on the owner's machine. The mod id, version, Minecraft version and licence
come from each jar's own metadata (`fabric.mod.json`, `neoforge.mods.toml`, `mods.toml` or
`mcmod.info`). Where the metadata names no licence, the licence comes from a licence file in the jar
or from the plan. "Not stated" means neither has one: treat it as all rights reserved.

To check a jar against this list: `sha256sum ../jars/<file>`.

## Broken jars

Each of these three starts like a normal jar but is cut off before the end, so it has no zip index
and nothing can open it. Download them again, from their official sources.

| File | Needed for |
| --- | --- |
| `forge-1.20.1-47.4.28-installer.jar` | Forge 1.20.1 loader: Tinkers' Construct, Mantle, Wither Storm |
| `neoforge-26.3.0.119-installer.jar` | NeoForge 26.3 loader: Twilight Forest (M7) |
| `sable-neoforge-1.21.1-2.0.6.jar` | Sable: Create Aeronautics. The plan's analysis recovered its files entry by entry |

## Minecraft 26.x

| File | Mod id | Version | Minecraft | Loader | Licence | SHA-256 |
| --- | --- | --- | --- | --- | --- | --- |
| `waystones-fabric-26.3-26.3.0.4.jar` | waystones | 26.3.0.4 | ~26.3 | Fabric | All Rights Reserved | `9febf8b545df32137f3ce7f7f5cfeb51594b50cf53ee37c2c0cb5012ca0fc030` |
| `balm-fabric-26.3-26.3.0.4.jar` | balm | 26.3.0.4 | ~26.3 | Fabric | All Rights Reserved | `31df3121df5e25cb7382d2c677aeb3ac49f13224400a28b3b324e3367a030aa4` |
| `shogi-fabric-26.3-26.3.0.3.jar` | shogi | 26.3.0.3 | ~26.3 | Fabric | MIT | `83647820a2a12de7098ec44b0382d8fb847c43f20c500c66b88aab230d2099c7` |
| `twilightforest-26.3.0-4.11.4066-universal.jar` | twilightforest | 4.11.4066 | 26.3 | NeoForge | LGPL-2.1 | `8851323177e89e1d63572297700238728f27fa46d192e0d8fab13af265cd36f0` |
| `fabric-api-0.169.4+26.3.jar` | fabric-api | 0.169.4+26.3 | ~26.3 | Fabric | Apache-2.0 | `543fe0bcae4c7a43d49e711460523e3c4f6253a7c668a9f9b09288e90053d475` |
| `BiomesOPlenty-fabric-26.3-26.3.0.0.7.jar` | biomesoplenty | 26.3.0.0.7 | 26.3 | Fabric | All Rights Reserved | `c215e7da221cbe6c6fd9c3eae63214d0d111875a36acec1049bfa1fcb9df4411` |
| `TerraBlender-fabric-26.3-26.3.0.0.9.jar` | terrablender | 26.3.0.0.9 | 26.3 | Fabric | LGPL-3.0 | `209840138dad43f7beb0c7ea199ed0fdb8bf4cf59d3ce4f479da434097d0307e` |
| `GlitchCore-fabric-26.3-26.3.0.0.5.jar` | glitchcore | 26.3.0.0.5 | 26.3 | Fabric | All Rights Reserved | `960fe29b20e2ac54333fa91712eb7be25638765febf38dd36c9234845e45f1b9` |
| `jei-26.3-fabric-31.24.0.132.jar` | jei | 31.24.0.132 | 26.3 (from the file name; not declared) | Fabric | MIT | `6612199c35b0b195829f36814b209a749fe55047a4329fb7b4cf121927138f12` |
| `mezz_config-26.3-fabric-0.7.4.jar` | mezz_config | 0.7.4 | 26.3 | Fabric | MIT | `5cb40d866b6949bb5b7a60259198ea87ad9730a868e9344ee26d6e0310af4007` |
| `mezz_config-26.4-fabric-0.7.4.jar` | mezz_config | 0.7.4 | 26.4 | Fabric | MIT | `0bb31ca4eae8c0b48c13a107f16b6c9022d5f50a8bbba769c97dfeee84aaa13d` |
| `cloth-config-26.1.170.jar` | cloth-config | 26.1.170 | >=26.1 | Fabric | LGPL-3.0 | `4920397d03f9e5f7e7a9fcbc58df373c447bd05abdabb1421fcd18cc56508804` |
| `YungsApi-26.1.2-Fabric-6.1.3.jar` | yungsapi | 26.1.2-Fabric-6.1.3 | >=26.1 | Fabric | LGPL-3.0 | `8a856193e92cfe7d5da022618ef3dc1b9ebff7f02ca45471319d762e3b8165e9` |
| `YungsBetterEndIsland-26.1.2-Fabric-4.1.0.jar` | betterendisland | 26.1.2-Fabric-4.1.0 | >=26.1 | Fabric | LGPL-3.0 | `11c0171501d3ed51a23e3f9c45f22e6d267c92e73e50c5565453eaf799a5d692` |
| `neoforge-26.3.0.119-installer.jar` | (loader installer) | 26.3.0.119 | 26.3 | NeoForge | Not read: jar is broken | `39682ec685e7259c92bb03c185c247c10834c2ebf77974d2db0910ee61882973` |

## Minecraft 1.21.1

| File | Mod id | Version | Minecraft | Loader | Licence | SHA-256 |
| --- | --- | --- | --- | --- | --- | --- |
| `create-1.21.1-6.0.10.jar` | create | 6.0.10 | 1.21.1 | NeoForge | Code MIT, assets All Rights Reserved | `ef87fe5709f1ba1f5b8bb20a2925b5afb4669e178fd6d8bf10c167759eefe37a` |
| `create-aeronautics-bundled-1_21_1-1_3_3.jar` | aeronautics_bundled | 1.3.3 | 1.21.1 | NeoForge | Code MIT, assets All Rights Reserved | `f430c52eedc1a20f7458c9f5b07cc212fe90869bd302c69c6dedf7b75a2a5c9f` |
| `sable-neoforge-1.21.1-2.0.6.jar` | sable | 2.0.6 | 1.21.1 | NeoForge | PolyForm Shield 1.0.0 (from the plan; jar is broken) | `8dfc83fa2b73100bc1a57367c9ad501271402770b0e2d80e6d62f9f74a11bf51` |
| `geckolib-fabric-1.21.1-4.9.6.jar` | geckolib | 4.9.6 | >=1.21.1 | Fabric | MIT | `e43820bb3e833aa04d7ceeedbb577e7d09402494920dceb1c782ad5ebb64da8b` |
| `geckolib-neoforge-1.21.1-4.9.6.jar` | geckolib | 4.9.6 | 1.21.1 | NeoForge | MIT | `f1d8bb6beb736d566e1ef5f9cf53ffe32d820668c79ca4599c856c61f4aed9ee` |
| `YungsApi-1.21.1-Fabric-5.1.9.jar` | yungsapi | 1.21.1-Fabric-5.1.9 | >=1.21 | Fabric | LGPL-3.0 | `cd935a9ba45a51bba370fdf77f83db7450cdc533664a4f3d24f2c56f7460f5f3` |

## Minecraft 1.20.x and 1.19.x

| File | Mod id | Version | Minecraft | Loader | Licence | SHA-256 |
| --- | --- | --- | --- | --- | --- | --- |
| `TConstruct-1.20.1-3.11.2.166.jar` | tconstruct | 3.11.2.166 | 1.20.1 | Forge | MIT | `653b49d73481a1325ba78adc7273dee6c765a51bafdf264a7510576d6ef91c43` |
| `Mantle-1.20.1-1.11.128.jar` | mantle | 1.11.128 | 1.20.1 | Forge | MIT | `7006205556fef70b0d8c3dc96f6bc98707168e0b74f580d83a97857580d0c49d` |
| `witherstormmod-1_20_1-4_2_1-all_1.jar` | witherstormmod | 4.2.1 | 1.20.1 | Forge | All Rights Reserved | `a23c019b1465c87ba506ada49aa815866e5353ebdc2be3284d9087ff080018ac` |
| `immersive-portals-5.2.0-mc1.20.1-fabric.jar` | immersive_portals | 5.2.0 | 1.20, 1.20.1 | Fabric | Apache-2.0 | `e1a318c696a16158b93855da9d4fcd4f606fc6b1053f08328d013b9cf23fa76e` |
| `kotlinforforge-4.13.0-all.jar` | kotlinforforge (language provider) | 4.13.0 | 1.19.3 to 1.20.x (from the plan) | Forge and NeoForge | Not stated | `519df112f1341b6d715c53a86700ce9ae448b6ce48ca9f5b67c470344d9d3e5e` |
| `forge-1.20.1-47.4.28-installer.jar` | (loader installer) | 47.4.28 | 1.20.1 | Forge | Not read: jar is broken | `17a63f413c7de30009bc225584845ac3f97470c21c12ec6b8d851cd56ba0655b` |

## Minecraft 1.12.2 and 1.7.10

| File | Mod id | Version | Minecraft | Loader | Licence | SHA-256 |
| --- | --- | --- | --- | --- | --- | --- |
| `buildcraft-all-8.0.0.jar` | buildcraftlib, buildcraftcore and seven more modules | 8.0.0 | 1.12.2 | Forge | Minecraft Mod Public License 1.0.1 (`LICENSE.BUILDCRAFT` in the jar) | `f617279f8148a9140ab86c0e4aa4c54fe8a94515d2cf487a47cbd928160b88aa` |
| `MysticalAgriculture-1.12.2-1.7.5.jar` | mysticalagriculture | 1.7.5 (file name); `mcmod.info` says 1.7.3 | 1.12.2 | Forge | Not stated | `e84a70bbcb5dc559d28c7bc65f1ef1af512485097ad89c6748249b173019975c` |
| `Cucumber-1.12.2-1.1.2.jar` | cucumber | 1.1.2 | 1.12.2 | Forge | Not stated | `6215fb088278044cf1f70c6c8056ed084511f0fd4500b8fb5f9145fb9f1534ee` |
| `witchery-1.7.10-0.24.1.jar` | witchery | 0.24.1 | 1.7.10 | Forge | Not stated | `68c331f624cea6c0827a31e96a6dce2e75461227c42da70f11ba765a8c6a8cec` |
| `Thaumcraft-1.7.10-4.2.3.5.jar` | Thaumcraft | 4.2.3.5 | 1.7.10 | Forge | Not stated | `3dba9786966974701578a658d1bb369bf35bdf5f363079f5ac9c4910a39113be` |
| `Baubles-1.7.10-1.0.1.10.jar` | Baubles | 1.0.1.10 | 1.7.10 | Forge | Not stated | `05ae8f11b8f9012ebebbf179227b010829739c6284e30da5dd3db220ee682f8a` |
| `MutantCreatures-1.7.10-1.4.9.jar` | MutantCreatures | 1.4.9 | 1.7.10 | Forge | Not stated | `8ec0fc2b41a02ca05e65b3200dfe08379299d4460fbc6cd34f3de95b6afd0b6d` |
| `AnimationAPI-1.7.10-1.2.4.jar` | AnimationAPI | 1.2.4 | 1.7.10 | Forge | Not stated | `57e68a303740e7b09ee05ed1fd6da342a1c2dc7d3f14ae283d71cbd35673f7b6` |

## Notes

- **Dependencies are present** for every mod in the list, apart from the broken jars: Waystones
  needs Balm and Shogi; Biomes O' Plenty needs TerraBlender and GlitchCore; JEI needs mezz_config
  26.3; Better End Island needs YUNG's API 6.1.3 and Cloth Config; Tinkers needs Mantle; Thaumcraft
  needs Baubles; Mystical Agriculture needs Cucumber; Mutant Creatures needs AnimationAPI; Create
  Aeronautics needs Create and Sable.
- **`mezz_config-26.4-fabric-0.7.4.jar` does not fit JEI 26.3.** It declares Minecraft 26.4 only.
  Use the 26.3 build.
- **`YungsApi-1.21.1-Fabric-5.1.9.jar` does not fit Better End Island**, which needs 6.1.3. It is
  kept as the 1.21.1 half of a matched pair for testing translation tables.
- **Bundled jars.** Fabric API holds 45 module jars; the Aeronautics jar holds Create Aeronautics,
  Create Simulated and Offroad; Create holds Flywheel, Ponder and Registrate; Wither Storm holds
  CrackersLib. Tools that read a mod's classes must also read its bundled jars.
