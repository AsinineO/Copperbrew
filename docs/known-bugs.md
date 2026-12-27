# Known bugs

Bugs found while testing, with what is known about each. Newest first.

## Horizon bridge

- **A waystone's top half appears a moment after its bottom half** (seen by the owner, 18 December
  2026, Waystones in Horizon nightly-2026-12-06). Horizon places the bottom half; the top half comes
  from Waystones' own `setPlacedBy`, which runs in Copperbrew after Horizon's `on_block_placed_by`
  notice. Each block read and write it makes is a round trip over the pipe to the Java process.
  Measured on nightly-2026-12-13: the top half was missing in the first read after placing and
  present 0.25 to 0.5 s later, with Copperbrew already started. Not yet profiled; likely causes are the round trips themselves, the bridge's first call waiting for
  Copperbrew to finish starting, or the two writes reaching the client in different ticks. Not
  urgent: fix with speed work (batch the writes, or answer reads from a copy of the area sent with
  the notice).
- **`horizon-launcher play --instance copperbrew-test` started the plain game** after the launcher
  update and a `native-build --update`, though `instance list` names the native build; the world then
  asks for the missing bridge. Workaround: `play --version native-7ec3f5b-…` (the name
  `native-build` prints).
- **Fixed: the two halves of a waystone break separately** (seen by the owner, fixed 18 December
  2026). A mod block whose behaviour differs from its template (the export compares their classes
  and settings) now runs its own `updateShape`, and breaking any mod block runs its own
  `playerWillDestroy` first: breaking either half of a waystone removes both (tested in the game).
- **Fixed: Waystones' screens do not open** (fixed 18 December 2026). The mods' client side now
  runs in Copperbrew beside the server; Waystones' "Edit Waystone" and "Select your destination"
  screens draw in Horizon, take clicks, keys and typing, and teleports are carried out on the
  Horizon player (tested in the game, with Waystones alone and with Biomes O' Plenty loaded).
- **Mods' leashed animals do not travel with a waystone teleport.** Entities live in Horizon and
  the bridge does not carry them yet, so mods' searches for nearby entities find none.
- **Fixed: a mod's scheduled and random ticks run Horizon's template behaviour** (fixed 18 December
  2026). Blocks whose behaviour differs from their template run their own `tick` and `randomTick`
  in Copperbrew, with light from Horizon: a Biomes O' Plenty fir sapling grew into a fir by itself.
  Blocks that behave exactly as their template (fir leaves as spruce leaves) stay on Horizon's code.
- **Fixed: decaying mod leaves fail to drop** (fixed 18 December 2026). The bridge loads the loot
  tables from the mods' and vanilla's data as a server does, and item entities the mods' code adds
  are summoned in Horizon with their full item data, motion and pickup delay. Loot rolls use random
  sequences seeded from 0, not the world's seed (Horizon's seed is not passed yet).
- **Fixed: mods read vanilla's default game rules** (fixed 18 December 2026): Horizon's rules are
  sent when a world opens and whenever one changes. Tested: with `block_drops` off, decaying mod
  leaves drop nothing.
- **Neighbour changes (`neighborChanged`) run the mod block's own code** (18 December 2026), but
  Horizon hands that hook a read-only level, so blocks the code writes there are made at the end of
  the server tick, not at once. None of Waystones, Balm or Biomes O' Plenty uses `neighborChanged`,
  so its effect is untested.
- **Bone meal before the bridge is ready, and on the client's prediction, waits for Copperbrew.**
  Each bone meal asks Copperbrew three questions; a slow answer stalls that tick.
- **Biomes O' Plenty's blood and liquid null blocks have no item** in Horizon: Horizon makes a
  block's item from its template's, and water has none, so the export leaves those two items out.
- **Fixed: block entity data is not kept** (fixed 18 December 2026). The mods' block entities and
  saved data are kept in the world's own folder (`<world>/copperbrew/`), so they travel with the
  world and its backups; written every 5 seconds of activity and when the world closes. Tested: a
  waystone keeps its id across a restart of the game. Horizon itself does not hold this data.
- **Fixed: block entities of vanilla blocks the mods fill stay in Copperbrew** (fixed 18 December
  2026). Data the mods' code gives a vanilla block (a Biomes O' Plenty tree's bee nest and its bees)
  goes to Horizon's copy of the block. Horizon's feature writes make such a block without its data
  (`FeatureContext::block_entity` is "not yet backed"), so the bridge sets the same block again with
  its data, strictly, once its chunk is in the world. A Horizon patch backing that call would be
  cleaner; offer it upstream. Copperbrew does not read the data back from Horizon: mods' code that
  reads a vanilla block's data later sees it empty.
- **A mod feature that asks the biome in a vanilla dimension gets Java's answer** (19 December
  2026): Horizon does not yet tell a feature the biome, so the bridge works it out with Java's own
  biome source and the world's seed (with TerraBlender's regions, as on Java). It matches
  Horizon's world only for the normal world type, not amplified, large biomes or single biome.
- **Rechecked 19 December 2026 after the Twilight Forest work**: Waystones place, name, list and
  travel 200 blocks; Biomes O' Plenty's biomes and trees generate with no errors. Fixed on the way:
  the Fabric front end compiles again (shared code no longer uses members only NeoForge makes
  public), Fabric API's level tick events (renamed from world) fire, and Biomes O' Plenty's
  features that check the biome (gravel cliffs) no longer fail.
- **Mods' world generation is still slower than Horizon's own** (seen by the owner, 18 December
  2026, Biomes O' Plenty). A mod's own features (trees, decorations) run in Copperbrew one at a
  time, so Horizon's world generation threads queue for the bridge. Since 18 December a feature's
  writes go back with its answer in one message and sections are read by state value: a feature
  takes 5.6 ms in Java on average (23 ms before), about 104 questions (470 before), most of them
  reading 16x16x16 sections. Next: keep sections between features while nothing else wrote to them,
  and run several features at once.
- **Later updates a mod's feature asks for during world generation are dropped**: Horizon's
  worldgen context has no way to schedule them, so leaves placed by a mod's tree don't settle until
  something else updates them.
- **Entities the mods' code adds are summoned in Horizon** with their saved data (18 December 2026),
  but none of the tested mods adds one, so this is untested. A mod's own entity type is summoned as
  the vanilla type of the same class (a mod's boat as a vanilla boat); one with its own class (a mod's
  creature with its own AI) is left out, logged. Creatures with their own code need the Java side to
  run them while Horizon shows them: the main work for Twilight Forest.
- **A mod's boats are vanilla boats in Horizon**: Horizon's entity types copy only a snowball and a
  few mobs, so Biomes O' Plenty's boat items copy a vanilla boat item of the same kind (a chest boat
  copies a chest boat, by the closest name), and place and drop that vanilla boat.
- **A mod's own tint source that mixes biome colours in its own way** (not just grass, foliage, dry
  foliage, water or a fixed colour) is drawn with its colour without a world, with a warning in the
  export. None of the tested mods has one.
- **Mod-defined item components are left out** (`waystones:blank_scroll`, `waystones:description`,
  `waystones:return_scroll`): Horizon refuses component types it does not know.

## Twilight Forest (NeoForge front end, 19 December 2026)

- **Landmarks generate** (hollow hills, Lich Towers, labyrinths, Naga courtyards...), each
  piece placed by the mod's own code. Not bridged yet: a structure's `afterPlace` (none of Twilight
  Forest's has one) and its spawn overrides (the mobs a landmark spawns in its bounds).
- **Creatures run by their own code**: each creature type gets a Horizon body (a copy of a zombie
  for monsters, a wolf for animals, with no AI of its own); a twin of the mod's class in Java ticks
  each server tick and moves the body. They spawn by the mod's own spawn rules, walk, target,
  attack (a Redcap hits for 2), take hits by their own code and drop their own loot. Still to do:
  - 57 of Twilight Forest's 59 creatures are drawn by their own models (their mod's renderer is
    made in Java; its baked model goes to Horizon and is posed each server tick by the mod's own
    `setupAnim`). Render layers are drawn since 20 December (a Bighorn Sheep's wool: each layer's
    own code runs into a recording collector each tick and the models it submits are drawn over
    the body); layers that draw items or need the camera are not yet. NeoForge's
    `EntityRenderersEvent.AddLayers` is posted, so layers mods add to other mods' creatures are
    drawn too (Twilight Forest's shield and ice layers). Multi-part creatures (a Naga's segments, a
    Hydra's heads and necks) are drawn since 20 December: for a creature NeoForge calls multi-part,
    NeoForge's world-drawing events (`ExtractLevelRenderStateEvent`, `SubmitCustomGeometryEvent`)
    are posted each tick with only that creature in the client's entity list, and the models the
    mod submits are drawn from the creature's place. Not yet: renderers that need the client's camera (the Armored Giant and the Giant Miner show as
    zombies), the plateau boss and the roving cube (no model renderer), and poses are 20 a second,
    eased between ticks;
  - their state is saved with their body (a Horizon attachment, refreshed every 5 seconds), so a
    reload can lose up to 5 seconds of a creature's changes;
  - entity events (a swing, a mod's own effects) reach the body only for spawn smoke, teleport
    sparkles and the death poof, since the body's vanilla template reads the numbers its own way;
  - vibrations (sculk) do not hear them; packets a mod sends the players watching a creature are
    not sent; a twin's dimension type is the overworld's (floor and ceiling).
  - Cost: about 0.1 ms a creature a tick since 19 December 2026: 108 creatures take 9.6 ms a server
    tick (28.8 ms before; 60 to 80 ms for 50 to 60 on 18 December). Java keeps its copy of the
    world around them between ticks, refreshed by Horizon's block changes. Found by profiling with
    the JDK's flight recorder: each height check looked the dimension's type up by name, and
    chunk and structure caches keyed by a boxed `Long` (whose hash collides along diagonals) made
    lookups tree searches.
- **The portal works as on Java**: a diamond thrown into a flower-ringed pool lights it (with its
  lightning), and standing in it sends the player to the Twilight Forest and back, where Twilight
  Forest's own code finds or builds the far side's portal (the dimension's scale of 8 applies).
  How: the loaders' tick events (server, level, player) now fire each tick; Horizon's own entities
  near players (dropped items, animals) are visible to the mods' code; each other dimension has a
  stand-in world of its own; a chunk of another dimension the code reads is loaded first (between
  calls, then the code runs again); writes to a dimension nobody is in wait until it wakes. Limits:
  - points of interest (how a portal finds its partner) are only those written while the game
    runs; after a restart Twilight Forest relies on its own saved cache of portal links;
  - a chunk loaded for a portal is held force-loaded for 30 seconds (released when the server
    stops);
  - only entities Horizon reports inside the block (players, mobs, items) use mod portals; the
    portal's wait and cooldown are the block's own (`getPortalTransitionTime`) and vanilla's.
- **The sky is a fixed starry night, close to Java's**: a dimension whose time stands still under a
  timeline of its mod's own is drawn at one time (night when its sky shows stars, else noon), so
  it no longer follows the Overworld's day. Twilight Forest's own sky renderer
  (`neoforge:custom_skybox`, client code) is not run: its star field and its hiding of the moon are
  missing, and the sky is a little less blue than Java's (its timeline's colour tint and its own
  weather renderer are not applied; Horizon's dimensions know only vanilla's cycles).
- **About 30 items and 31 blocks have no model** (trophies, skull candles, armour with trims,
  chests): their models are drawn by Java code (special and animated item models).
- **Mod-coded carvers run only in Twilight Forest chunks** (Java's generator carves them). Horizon
  gets copies of the mod's biomes without those carvers, so the same biomes placed elsewhere have
  no Twilight caves.
- **A mod's replacements of vanilla placed features** (Twilight Forest's tall grass, ferns and
  flower-forest flowers) are used only by the mod's own biomes. Vanilla's biomes keep vanilla's,
  because a mod may not write in Minecraft's namespace.
- **Damage types with a mod's own hurt effect** (`twilightforest:pinch`) use vanilla's default
  effect. **Item rarities a mod added** use the template's rarity.
- **World generation runs in three helper processes beside the main one** (19 December 2026): mod
  features, mod terrain, structures and biomes no longer queue for the one link the game's ticks
  use. Twilight Forest land: 34,000 mod features in 90 seconds, against 9,000 with one link (3.8
  times faster); a feature now takes 23 ms with its wait (44 ms before), 4 ms of it in Java.
  `COPPERBREW_HELPERS` sets how many (0 turns them off). Each helper is a Java process of about
  1 GB. Helpers save nothing: block entities their world generation makes (a spawner, a mod's
  chest) are handed to the main process, which keeps them. Limits: a feature that reads a block
  entity already in the world from a helper finds none; mods' saved data that world generation
  changes in a helper is not kept.
- **Fixed: a world-generation tree next to lava failed** ("EnvironmentAttributeReader" was null):
  the bridge's world now builds the dimension's environment settings, as vanilla's does.
- **The feature placed in a chunk finds its dimension through the chunk the bridge built**: this
  Horizon build does not tell features their dimension. A placed feature of a mod's own placement in
  an ordinary level at the same chunk position as a built Twilight chunk would see Twilight biomes.
- **Fixed: helpers clashed with the main process on start** (19 December 2026): they opened the
  same structure template folder (Minecraft locks it for one process: Twilight Forest structures
  failed with "structure templates not set up"), and on the Fabric side cleared and rewrote the
  patched-class cache while the main process wrote it (classes failed to load after a front end
  rebuild). Helpers now keep their own structure folder and only read a finished class cache.

- **Fixed (general): tiny birds were invisible; ravens, penguins and Tinkers' slimes did not
  animate.** Their renderers worked out a name tag (reading the camera) and the held items (the
  item model resolver), neither of which the bridge gave them; the pose failed and no texture
  came. Renderers now get a dispatcher with no camera (as Minecraft's before a level is drawn,
  so name tags are left out) and leave held items out. A renderer that still fails is logged once.

## Tinkers' Construct (NeoForge port for 26.3, 19 December 2026)

The owner's jar is an unofficial port ("3.11.2.166-port26.3-alpha1", Mantle bundled inside). It
loads beside Twilight Forest: 984 blocks and 613 items, its guidebook given on joining, its blocks
drawn with their own models, the part builder's screen opened with its own code.

- **Fixed (general, NeoForge): client set-up events read `Minecraft.getInstance()`**: the client's
  stand-ins are now made before mods load (Tinkers reads the font there).
- **Fixed (general): spawn rules in the newer form** (`count` as an int provider instead of
  `minCount`/`maxCount`, which Horizon reads) are rewritten by the packer. Horizon reads biome and
  structure modifiers from every layer, so a file the packer rewrites is left out of Horizon's copy
  of the jar (`HOME/jars/<sha512>.jar`); the player's jar is unchanged.
- **Fixed (general): a player's click, block placing and block breaking ran in the Overworld**
  whatever the player's dimension: they now run in the player's dimension (a block entity in the
  Twilight Forest was not found).
- **Fixed (general, NeoForge): the client side had no NeoForge networking**: mods' and NeoForge's
  payloads now reach their handlers (`NeoBridgeNetworking`), NeoForge's client payload handlers and
  the mods' menu screens are registered as a client does at start.
- **Fixed (general): menus' slot contents** (`container_set_content`, `container_set_slot`,
  `container_set_data`) now reach the client's open menu; the client's world reads blocks and block
  entities from the server side's world, as singleplayer's mirrors it.
- **Fixed (general): screens drawing texture atlas sprites** (`Minecraft.getAtlasManager()`):
  stand-in atlases whose sprites draw as their texture.
- **Fixed: empty advancement records** (`PlayerAdvancements` allocated with null collections) made
  any mod that triggers an advancement fail, opening Tinkers' menus among them.
- **Fixed (general): the player's inventory in mods' menus.** Horizon's inventory goes to the Java
  player as item text when it changes; slots the mods' code changes come back and are written into
  Horizon's player. Clicks and buttons in a mod's menu run on the server side's menu (a stand-in
  game mode). Part Builder tested: planks and a pattern in, a part chosen and taken out, the part
  in the real inventory.
- **Fixed (general): the loader's shared tags and the mods' own ingredient kinds.** The `c:` tags
  (`#c:rods/wooden`...) come with NeoForge and Fabric API on Java; the export now writes them as
  Java resolved them, and resolves each custom ingredient (`neoforge:ingredient_type`,
  `fabric:type`) to its items for Horizon's ingredient hook. About 100 refused recipes now load.
- **Better: items whose models are of a mod's own kind** (`tconstruct:material`,
  `mantle:retextured_item`) are drawn as the mod's model resolves in Java (see below); retextured
  tables show their default wood.
- **Open: crafting-grid recipes of a mod's own kind** (about 35: Twilight Forest's traveller's gear
  and repairs, `tconstruct:legacy_conditional`). Horizon's `prepare_item_craft` hook gives no grid
  contents, and a grid with no Horizon recipe hands its ingredients back when taken, so these need
  a Horizon change. The mods' machines (casting, melting, drying, part building) use Java's own
  recipes and work.
- **Open: Mantle's block model loaders** (`mantle:connected` glass): only their plain elements are
  drawn.
- **Fixed (general): mods' menus froze the game (0 FPS).** Each frame measured the menu's
  sprites by indexing every asset file again (32 s a frame in the part builder once its pattern
  list showed); sizes are now read once, the index is built in the background at start and
  shared by every reader (the data index was also built up to four times at start), and
  folders are indexed without a Windows call per file.
- **Fixed (general): clicks and keys lost in mods' screens.** Input that came while the server
  side was using the link to Java (a tick, world generation) was dropped, so a first click or a
  Save press could do nothing; it now waits and is given to the screen in order, closing too.
- **Fixed (general): the mods' data on players was never saved.** The Java side's player was
  made fresh each session, so what mods keep on a player (Waystones' discovered waystones, Balm's
  and Fabric's player data, NeoForge's attachments) was lost: each waystone had to be found again
  after a restart, and its first use only rediscovered it. Each player's data, less what Horizon
  keeps (inventory, place, health...), is now saved in `<world>/copperbrew/playerdata` as
  Minecraft keeps a player's file, and read back when they come again.
- **Fixed (general): the first use of a mod's block after loading could miss its menu**: the
  mods' client side is now set up at the first creature tick, before the player uses anything.
- **Fixed (general): switching quickly between two loaders' screens** could send the first
  screen's queued close to the second; queued input now goes to the screen it was meant for.
- **Fixed (general): mods' screens ticked once a frame** (about eight times too fast at 160 FPS);
  they now tick 20 times a second as on Java. Frames no longer save the mods' data each time.

- **Fixed (general): right-click in every mod's menu acted as a middle click.** Minecraft 26.3
  numbers mouse buttons left 1, middle 2, right 3; Horizon passes GLFW's left 0, right 1,
  middle 2, and the bridge only added one. Right-click now splits a stack and places one item.
- **Fixed (general): Ctrl and Alt reached mods' screens as Shift.** 26.3 keeps a left and a right
  bit per modifier (Shift 3, Ctrl 192, Alt 768); Horizon's bits are now translated.
- **Fixed (general): double-click never collected a stack** (the bridge always said "not a double
  click"); it is now told as Minecraft's own mouse handler tells one, the same button within
  250 ms.
- **Fixed (general): no item tooltips in mods' container screens.** They use a tooltip call
  (with a background and focus) the bridge did not handle; all four missing forms are handled.
  Hovering a spawn egg also failed (the client's world had no level data); it now has some.
- **Fixed (general): the tinker station drew nothing.** Its armour stand preview needs the
  client's entity renderer dispatcher, which the bridge's stand-in client lacked. It now has one;
  the preview itself is not drawn yet (Horizon's screens cannot draw a creature). A screen that
  fails partway through a frame now shows what it drew before the failure, and the failure is
  logged once.
- **Fixed (general): the crafting station's background** (Minecraft's own crafting table texture)
  was sent with a namespace Horizon does not use for its own textures.
- **Fixed (general): names of the other loader's items** are now set on their placeholders, so
  every screen shows them.
- **Open: Horizon's `/give` does not know Tinkers' item components** (`tconstruct:material`).
- **Fixed (general, 20 December 2026): smelting, melting and casting.** Mod block entities
  tick in the bridge: raw iron melts in the smeltery, a faucet pours from the drain into a casting
  table and the metal cools into an ingot, the fuel tank takes lava, and fluids in the smeltery's
  screen can be reordered by clicking (tested in the game).
- **Fixed (general): tools built in the tinker station had no stats** (durability 1, speed 1):
  NeoForge's `TagsUpdatedEvent` (and Fabric's `TAGS_LOADED`) were never sent, and Tinkers builds
  a tool's stats only once tags are loaded. A pickaxe of iron, wood and iron now has durability
  250, mining speed 6 and the iron tier, as on Java.
- **Fixed (general): a mod screen's held item came back only at the next menu.** Horizon names
  every mod's screen "mod" as it closes, which the bridge did not match, so Java's menu was never
  closed: the tool taken from the tinker station vanished until another menu opened.
- **Fixed (general): items whose model the mods' own code decides are drawn grey or not at all**
  (Tinkers' parts and tools, any item with a mod's model type, property or tint source). The pack
  turns such an item's model into a special model the bridge draws as the mod's model resolves
  for that stack in Java (Minecraft's own `ItemModelResolver`): each sprite with its tint and
  place, one flat model per item texture, in the world, the hand, the hotbar and mod screens.
  The stand-in sprites now have their pixels (read from the texture once used), which item layer
  models read. Parts show their material's colour and a tool each of its parts'.
- **Fixed (general): mod screens drew every item by its id**, losing its data (a part's material,
  a tool's parts): items with data of their own are now sent whole. The tinker station's result
  slot shows the tool before it is taken.
- **Fixed (general): NeoForge's client start-up registries were never filled**: model loaders
  (the crafting station's model failed to load), client extensions, tooltip parts, item
  decorations and colour resolvers. The bridge runs those start-up steps after the mods load.
- **Fixed (general): items drawn by a mod's block entity renderer were turned wrongly** (the
  pose's rotation was split from its scale incorrectly), and lost their data. The crafting
  station shows the items left in it on top, at Mantle's size (an eighth of a block), as on Java.
- **Fixed (general): the mods were never told a player joined.** NeoForge's `OnDatapackSyncEvent`
  and `PlayerLoggedInEvent` (Fabric's `SYNC_DATA_PACK_CONTENTS`) are sent once the client side
  follows the player, with the recipe types mods ask NeoForge to sync (Tinkers' material
  recipes reach the client's recipe cache).
- **Fixed (general): the client world handed out the server's block entities.** It now keeps its
  own copy of each, made from the block entity's update tag and refreshed from its update packet
  on each block update, as a client does; client code that checks it runs on the client (a menu
  updating its screen) now works. The client world also has a client's recipe access. The part
  builder's info panel shows the material's stats as on Java.
- **Open: the tinker station's tool preview creature** (Horizon's screens cannot draw a creature
  from the bridge yet; Horizon has `DrawContext::entity` for GUI creatures).
- **Watch: a crafting table appeared in the test inventory** between sessions (likely a save
  rolled back after a forced stop); not reproduced.

## Fabric and NeoForge mods together (19 December 2026)

One game runs both loaders' mods (`docs/design/mixed-loaders.md`): Waystones and Biomes O' Plenty
(Fabric) with Twilight Forest and Tinkers (NeoForge), 1507 blocks and 667 items. Tested in a new
world: Biomes O' Plenty's trees generate, a waystone placed opens its own screen, a part builder
next to it opens its menu, the Twilight Forest generates.

- **How:** one Java process group per loader, each with its own world generation helpers; the
  bridge sends each question to the group owning the block, feature, structure, dimension or
  creature it names, and ticks, rules, saving and the world opening to all. The first group keeps
  `<world>/copperbrew`; others keep `<world>/copperbrew-<loader>`.
- **Another loader's block** reads as bedrock in a process (solid and never replaced, so its world
  generation neither builds into nor over it).
- **Another loader's item** in a player's inventory is a placeholder (a barrier carrying the item)
  in a process's menus, drawn as the real item: moving it moves the real item, with its count; it
  goes back to Horizon as it came. Its tooltip shows the item's name only when this loader's
  language files have it, else its id.
- **Fixed: inventory echoes.** Horizon's item text and Java's differ in quoting, so every slot read
  as changed and was written back; with two processes these echoes could overwrite each other (a
  waystone was lost in testing). Slots are now compared in Java's own text, and each group is sent
  an inventory only when its own copy is out of date.
- **Open: a placeholder dropped on the ground** (a menu closed with it on the cursor and a full
  inventory) would drop as a barrier.
- **Open: stand-in blocks with the other loader's shapes and tags** (the design's step 4) instead
  of bedrock; a call from one loader's mod into another loader's mod's classes cannot cross
  processes.
- **Memory (fixed, general):** each Java process now runs with compact object headers, a 3 GB
  cap, repeated strings stored once and its free heap handed back to Windows; one world
  generation helper per loader when two run (two for one loader), and a helper with no work for
  two minutes is stopped and started again when exploring needs it. Mixed game: Java went from
  5.2 GB (six processes) to 2.1 GB after loading and 1.1 GB once the helpers stop; exploring
  started the Fabric helper again and Biomes O' Plenty's terrain generated.
  `COPPERBREW_HELPERS` and `COPPERBREW_HELPER_IDLE` (seconds, 0 keeps them) change this.

- **Fixed (general, 20 December 2026): using an item on a mod's block from the client side.**
  Horizon's client guesses each click by itself; for a mod's block it guessed "nothing happens",
  so it went on to the item's own use: a lava bucket on a Tinkers fuel tank or gauge filled the
  tank on the server and also poured lava into the world. The client now asks the mods' own
  client-side code (`useItemOn`, then `useWithoutItem`) and keeps the click on the block when the
  mod takes it.
- **Fixed (general, 20 December 2026): a portal's far side read before it existed.** A portal
  into chunks that were not there yet, or into a dimension the server had not opened, read as
  air down to the bottom of the world: Twilight Forest built its return portal at y = -32 and
  the player fell into the void. Such a read now waits until Horizon has the chunk, and a portal
  never sends anyone to the very bottom of a world (it asks again instead). Tested: a first trip
  into new chunks lands on the ground; the trip back works.
- **Fixed (general): arriving in a portal sent the player straight back** after its wait. As on
  Java, an entity a portal sent must step out of the portal it arrives in before it can go back.
- **Open: lighting a Twilight Forest portal inside the Twilight Forest** did nothing in testing
  (lighting one in the Overworld works); not looked into yet.

## The Twilight Forest ran far too slowly (found 20 December 2026, fixed 24 December)

The world's own clock (`/time query gametime`) advanced 0.1 to 0.6 ticks a second there; it is now 12
to 16 while fresh forest loads. (`horizon-ctl status` counts the client's ticks: do not measure the
server with it.) The causes, none special to the Twilight Forest:

- **Every block entity in view was loaded and ticked**, over 5,000 of them. Only those near a player
  tick now, as in Java. Known limit: a machine in a chunk a mod keeps loaded far from players rests.
- **The copies of the world were thrown away every tick** once there were more than 4,096 chunks,
  which a view distance of 32 passes. The limit is now 32,768.
- **What Horizon made in one dimension was told to another** when the first had not ticked.
- **Each block of a copied piece of world was named by itself.** `ServerBlocks` had no `state`/`name`,
  so `section` took its slow path for each 16x16x16 piece the mods read: 4096 names.
- **Each number of that piece was sent by itself.** `Link::send` formatted the message straight into
  the pipe, one system call for each piece of text. With many creatures in fresh forest a tick took
  over a second. The message is now built first and sent in one write.
- **The mods' creatures there were never sent to their code.** Horizon finds an entity by its number
  only in the level it has in place, and the bridge asked at the end of the whole server tick, after
  the last level. Each dimension's creatures now tick at the end of that dimension's own tick
  (`level_tick_post`, where NeoForge has `LevelTickEvent.Post`).
- **Open:** `portals.rs` asks at the end of the server tick too, so a creature or item (not a player)
  standing in a mod's portal inside a mod's dimension may not be sent through.

## Clicks on vanilla blocks and creatures (24 December 2026)

- The loaders' events for using, attacking and breaking a block and using or attacking an entity now
  reach the mods (`BridgeClicks`, op `click`), and the mods' client tick runs (`BridgeTicks.client`).
- **Mods' key bindings** are listed in Horizon's Controls and told to the mods each tick
  (`keys.rs`, `BridgeKeys`): before, no mod's key did anything.
- The stand-in client has a camera at the player's eyes, and its world the server's biomes, time and
  weather, which mods' client ticks read.
- **Carry On works**: sneaking and right-clicking a chest picks it up with its items, it is still
  carried after a restart, and it is set down with them; nothing drops. **Open:** the carried block
  is not drawn in the player's hands. Entities have not been tried.
- **A mod that looked into a vanilla chest got an empty one, and Horizon's was then overwritten with
  it.** Vanilla block entities are now read from Horizon (`q: block_entity`) and written back only
  where the mods' code changed them, in their own dimension.
- The mods' client player is made by Minecraft's own constructor, so what they read of it is there
  (every mod's client tick now runs without failing).
- Jade, Visuality and Cloth Config start with the other mods; what they draw has not been checked.

## Dropping in mods without a build (24 December 2026)

- Tried in the game: adding jars, adding ones that cannot run, taking jars out, starting twice. The
  game closes, prepares and comes back with the new set; nothing is compiled.
- **Slow:** about 7 minutes from the click to the title when the folder changed. Most of it is the
  launcher setting the changed game up twice, not the mods.
- A Fabric mod's patch whose class this Minecraft no longer has is skipped and the mod runs on, where
  Java stops (`SkipMissingTargets`). Not done for NeoForge, whose loader starts Mixin itself.
- YUNG's Better End Island 4.1.0 (made for 26.1.2) cannot run: its patches do not fit 26.3's End.

## Shapes, recipes, time and dropped items of any mod (24 December 2026)

All general, found by adding Traveler's Backpack, Rustling Leaves and others:

- **Models whose shape is made by a mod's code** (a type Horizon has no loader for) were invisible or
  plain: backpacks, castle doors, giant blocks, berry bushes, aurora blocks, clear glass. Java bakes
  them at the export (`BridgeBakedModels`) and the bridge draws them by its own model loader
  (`baked.rs`). Items drawn by code that is not only layers of models are still drawn as before.
- **Crafting table recipes of a mod's own kind** (a backpack keeping its data as it is upgraded, Emperor's
  Cloth, scepter repair, Tinkers' retextured blocks) work in Horizon's crafting table and crafter: the
  mods' code matches and makes them (`crafting.rs`, `BridgeRecipeData.craft`).
- **A mod item on the ground was deleted** when mods of both loaders ran: the other loader's process
  read it as an empty stack, taken for used up.
- **The time of day and the weather** reach the mods (`BridgeLevel.ticked`): asking for either failed.
- **A server that opens a world** has its save folder for the mods, and the registries mods declare
  (`DynamicRegistries`) are loaded with the world's data.
- **Only the newest of a library** bundled by several jars is started, as Fabric does.
- **Heights are read a chunk at a time** and kept until a block changes: one mod asking for the
  ground's height made a third of the tick.
- **Open:** a time or weather a mod sets lasts one tick; it is not sent to Horizon.

## World generation mods, tags and smithing (25 December 2026)

All general, found by adding Terralith and its library Lithostitched:

- **What mods change of vanilla's own data files was ignored** (biomes, terrain, loot tables): Horizon
  reads those from data packs only. `horizon_pack.py` (`vanilla_changes`) collects them, with the files
  the terrain is made of and the damage types, in one data pack the bridge supplies, always on and
  below the player's own (`add_pack_finders`).
- **A biome list a library's code makes** (Lithostitched adds Terralith's biomes to the Overworld at
  load) is exported when it differs from vanilla's (`HorizonExport.biomeLayouts`).
  Terralith's and Biomes O' Plenty's biomes now generate in one world, at 20 ticks a second.
- **A whole vanilla tag was lost when a mod added something Horizon does not know**: `minecraft:arrows`,
  `minecraft:boat` and nearly every damage tag (`is_fire`, `bypasses_armor`), silently. The mods'
  entries are now optional (`forgiving_tags`), which on Java means the same.
- **Stations' slots took nothing in the mods' own menus**: the lists of which items fit were never built
  (`finalizeRecipeLoading`).
- **Smithing recipes of a mod's own kind** (backpack upgrades): Horizon tells no mod what lies in its
  smithing table, so while such a recipe is loaded the table opens Minecraft's own screen
  (`BridgeClicks.ownSmithing`). **Known limits:** with such recipes in mods of both loaders only the
  first loader's work (Twilight Forest's Emperor's Cloth smithing does not, beside Traveler's
  Backpack), and the armour stand in the screen is not drawn.
- **The world generator and the structures at a place** are there for the mods' code: placing some
  features failed, and "is this a village" could not be asked (`HorizonStructures`).
- **A mod's own kind of terrain formula or surface rule** is left out with a note while preparing,
  since Horizon opens no world with one it does not know. None of the tested mods' terrain needs one.
- The mods are handed to the packing step in a file: 21 mods were too many for one command line.
- **Open:** a mod that changes the terrain changes worlds made before it too, from the next new chunk on,
  as on Java. Terralith's structures have not been checked.

## Dimensions, menus and refused files of old mods (25 December 2026)

- **1.7.10 and 1.12.2 mods have their own dimensions**, made by the mods' own generators
  (`runtime/old/legacy/.../Dimensions.java`, and `Lands.java` for each version's classes). Tested in the engines:
  the Aether, The Aurorian and DivineRPG's eight, with what the mods place on the terrain. Limits: vanilla creatures
  do not spawn there by themselves, mods' own biomes in the overworld and skies with a time of their own are left out.
- **Fixed (general): a new dimension could hang the game.** World generation asked for inside a tick (the tick waited
  for that very chunk) used the tick's notes of which chunks are not there, so a mod looking for the ground saw air
  for ever. World generation now starts with no notes, in every engine.
- **Fixed (general): a world would not open for one unreadable data file.** Horizon refuses the world where Minecraft
  leaves the file out. The bridge now reads which files Horizon names in its log, and the game prepares itself again
  without them (`horizon-bridge/src/mods_folder.rs`, `refused` in `scripts/horizon_pack.py`).
- **Fixed (general): menus of old mods without their background**: pictures of a mod that is there in a newer version
  too were left out, Horizon's screen pictures must be under `gui/`, and a menu larger than the screen was cut by OpenGL.
- **Fixed (general): creatures and players in mods' menus** are drawn (Hats' preview), and machines drawn by a mod's code
  are lit by the block beside them.
- **Immersive Portals (1.21.1)**: its portals are see-through since 27 December 2026, see "Windows into other dimensions".

Also fixed: a frame lit while its far side was being made was finished in whichever dimension ticked next; a
new pair broke at once because block changes still waiting for their level were not seen by the mods; a
dimension nobody had been in was opened only by chance, so a portal's first trip could take a minute.

## Every version in one game: memory, ticks and settings (26 December 2026)

- **Fixed (general): every request saved every mod's data.** The front ends wrote the mods' saved data after each
  request, each question of world generation included; a mod whose data always counts as changed (Ad Astra) wrote its
  files hundreds of times a second and world generation waited. Saved every 5 seconds and when Horizon saves.
- **Fixed (general): the engines took most of the memory.** After starting, block states share their neighbour
  tables, baked models go to a file, and the pictures only a screen would draw are let go (`Lean.java`); Java's
  collector gives memory back (`JAVA_MEMORY` in `lib.rs`), and a rested process leaves main memory.
- **Fixed (general): plants hung in the air.** Horizon scatters plants without asking the plant; each mod plant's own
  `canSurvive` is asked for every kind of ground at export (`plant_grounds`) and kept to (`Rooted`).
- **Fixed (general): dimensions with their surface rules written inline did not open** (Ad Astra's planets):
  `whole_terrain` in `horizon_pack.py` gives them files of their own.
- **New: the mods' settings** are on Copperbrew's page in Options > Mods (Config), under each mod's name
  (`settings.rs`): on/off, numbers and choices of `.toml`, `.cfg`, `.json` and `.properties` files. A mod that watches
  its file follows at once, others at the next start. Texts and lists are not shown: edit the file for those.
- **Open:** old dimensions' own sky, clouds and time (the moon has clouds).

## Riding mods' vehicles and creatures (26 December 2026)

- **Riding works for every version's mods** where they seat a player themselves: the twin's passengers
  are the body's (`creatures.rs` `seat`), Horizon's own mounting and sneaking off go back, and seats
  are measured at the export. The rider's keys reach the client's copy of the vehicle, whose steering
  the twin and body follow. Tested: Immersive Aircraft's biplane (26.2), Ad Astra's rover and rocket
  (seats, 1.20.1), Abnormals Core's boat (1.16.5), Witchery's broom and boat (26.1), IC2's boat (1.12.2),
  Mythic Metals' minecart and Create's seat (1.21.1).
- **Fixed: keys of mods made for 26.1 and 26.2 were others than on Java.** 26.3 numbers keys, mouse
  buttons and modifiers as SDL does, those before as GLFW did, and the numbers are in the mods' code:
  space became 3. The translator changes them on the way in and out (`OldKeys`).
- **Fixed: E on a vehicle with its own inventory** opened the player's. The client's own question
  (`isServerControlledInventory`) decides, so mods that answer it with a mixin count too.
- **Fixed: what mods' client side sends the server side** waited for an op that no longer came once
  creatures ticked beside Horizon; the creature tick delivers it now.
- **Fixed: an item in hand was used too** when a mod's creature or vehicle took the right click.
- **Fixed: left clicks were right clicks on every screen of 1.7.10 to 1.21.1 mods**: the bridge sends
  26.3's button numbers (left 1), and those versions count left 0. Each engine changes them on the way in.
- **Fixed: Fabric 1.20.1 mods under Connector got no messages**: Fabric API's mixins ask a connection
  made its own way, so the bridge asks its list of receivers itself (`NeoBridgeNetworking`).
- **Fixed: `/kill` left mods' creatures standing**: the body asked for its dead twin again and got a new one.
- **Fixed: mods sending a player to another dimension** (`changeDimension`, `teleport` with a transition)
  failed; Horizon does the travelling now. Ad Astra's rocket flies, its planet menu opens, and its
  lander comes down on the Moon with the player in it.
- **Fixed: filler blocks of large machines had no shape** (Mekanism's Digital Miner could not be
  clicked, and was walked through): a shape that asks a block entity and gets none is a full cube.
- **Fixed: clouds over dimensions whose mod draws none** (1.16.5 to 1.21.1).
- **Open:** mods sending a creature, not a player, to another dimension themselves;
  only the player whose game it is steers (guests ride along); 1.7.10 and 1.12.2 vehicles'
  own inventory on E; mods calling GLFW itself (`glfwGetMouseButton`, monitors) find no GLFW in 26.3.

## Items between versions' storages (26 December 2026)

- **Works: one version's pipes and machines fill and empty another version's storage.** The block still
  reads as bedrock, but bedrock there has a block entity (`Storages.Far`) whose inventories ask the owning
  process (`"op": "storage"`); the owner's code makes each change, so nothing is lost or doubled. Offered as each
  version's mods look for it: containers, Forge's `IItemHandler`, NeoForge's `ResourceHandler`, Fabric's
  Transfer API. In the old Forge versions bedrock also says it can have a tile entity, because mods ask
  the block before they ask the world.
- Tested with a BuildCraft quarry (1.12.2) and its pipes into an Iron Chest (1.16.5, in the game too),
  Storage Drawers (26.3 Fabric), Twilight Forest (26.3 NeoForge), BetterEnd (1.21.1), Modern
  Industrialization (1.20.1) and Divine RPG (1.7.10): `python scripts/storage_test.py 1.16.5 ironchest:iron_chest`.
  The other way too: Create's smart chute (1.21.1) empties one Divine RPG chest (1.7.10) into another.
- **Fixed on the way: mods that pick up what they just dropped** (the quarry breaks a block, then takes the item
  entity within the same call) found nothing: drops went straight to Horizon. They now stay in the mod's
  world until its request ends.
- **Fixed: white items in 1.16.5 windows.** Those are drawn as a picture, without the item textures; items
  are now Horizon's to draw, between what the window draws before its last item and after it.
- **Fixed: dark parts away from a solid block** (the quarry's arm): lit from where they are.
- **Open:** energy and fluids do not cross between versions; a storage with more than 2048 slots shows its first ones.

## Commands, added hooks, portals and faster starts (26 December 2026)

- **Mods' chat commands work, from every version** (125 with the test mods): each front end lists its
  mods' command tree, Horizon registers it and hands the typed line back. `execute as` is not told to
  the mod yet: the command runs as the player who typed it.
- **What mods add to Minecraft methods the bridge does not run is run** (`BridgeMixins`): making a
  server, creating its worlds, the client's tick. Seen running for TerraBlender, WorldWeaver, Fabric API,
  Immersive Portals and others.
- **Immersive Portals (1.21.1): a portal made with `/portal make_portal` takes the player** to the place and
  facing its own numbers give, both ways between the Overworld and the Nether. The view through it: see above.
- **Preparing mods uses every core and keeps what is done**: 3 min 27 s to 34 s for an unchanged folder;
  packing 170 s to 31 s. 274 of 275 packed jars came out byte for byte the same, the other by a known change.
- **All versions start at once**: from the title into a world went from 2 min 20 s to about 1 min 35 s.

## Speed and memory (27 December 2026)

Measured with all test mods in one game, on a Ryzen 9 5900X.

- **A tick takes about 25 ms in a new world, 29 ms in the busy one** that took 45 ms before (`/tick sprint 400`). Of it about
  4 ms is ours, the rest Horizon's own and the scripts of data packs: Horizon takes about 40 microseconds
  for each command, whatever it does, and Incendium, Enchantencore and Katter's Structures run hundreds a tick.
- **Opening a world takes about 95 s after the title**, about 45 s of it Horizon reading tags and recipes, which it does several
  times over (7,800 tag files, 35,600 recipe files).
- **Horizon keeps a copy of every biome's data for each dimension** (606 biomes, 48 dimensions: about 525 MB).
- Java 8 (1.12.2, 1.7.10) gives memory back only after a full collection, which stops that version's mods for 0.6 s:
  once after entering a world, then at most every 10 minutes.

## Windows into other dimensions (27 December 2026)

With Immersive Portals among the mods, every portal is a window one walks through: vanilla's, its own, and other
mods' (Twilight Forest's pool, Aether, Aurorian, Blue Skies, DivineRPG), without their own waits. Earlier notes said this
needs a second world drawn by the renderer; it does not. `see_through.rs` sends the far side's blocks to a pipeline
that follows each line of sight through them (`portal.wgsl`), `portals.rs` learns where each portal leads.

- **Mods' portals that do not say where they lead become windows after the first trip.** The far land must be made
  first: 1 to 60 seconds, longest right after a world opens.
- **Not drawn in a window**: creatures, blocks with models of their own, clouds, another portal, and what is over
  about 100 blocks away. Irregular shapes are shown as a rectangle; one biome's colours for the whole window.
- Guests on a LAN world do not get windows.
- **Fixed: old mods' return portals were missing.** Their engines read land not made yet as air, and Horizon drops
  writes to a dimension in the moments around waking: reads now say the land is not there, writes are checked and
  done again (`written`, `write_parked` in `lib.rs`).
- **Fixed: a whole version's dimensions were sometimes empty** ("no dimension blue_skies:everbright"). Two threads
  added to one of Minecraft's plain maps while mods loaded, Forge then skipped every mod's setup. Those methods now
  let one in at a time (`oneAtATime` in `Patches.java`). Chunks saved empty before the fix stay empty.

## The launcher's Play button starts plain Horizon (24 December 2026)

- Launcher 0.2.111 starts the plain nightly for an instance set to a Copperbrew build when its only
  native mods are project folders: `resolve_version` counts `.hmod` files alone. Horizon fixed it in
  cd71dd2927 (launcher 0.2.126). **Worked around:** the bridge is in the instance as a `.hmod`, so plain Play
  works (checked again 27 December, with nothing changed and with a jar added).

## Forty more mods (27 December 2026)

- **Fixed for every mod:** a library another mod needs without declaring it is put back when a class of it is missing;
  data files that begin with a BOM; `"uvlock": "true"`; 1.12.2 reading 26.3's single-quoted text; drawings an old mod
  keeps as OpenGL lists; models larger than Horizon's limit; old Forge jars that do not name their Minecraft;
  creatures of no category named "Villager".
- **Open: Architectury in 1.20.1 is one edition for all.** A Forge mod that needs its registers filled at once
  (Vinery, Artifacts) wants Forge's, a Fabric mod that reads them back at once (Earth2Java) wants Fabric's; both
  cannot be there. Fabric's is kept when both are in the folder and the Forge ones are left out.
- **Open: 11 of 33,649 creative items have no picture**: Blood Magic `inversion_pillar_cap` and `spectral` (none in
  Java either), BuildCraft's robot, facade and used-up brush, Immersive Engineering's drill and revolver, Tinkers'
  slime wings, three of Scape and Run's doors.
- **Limit: the first start after the mods changed takes about 100 s more.** Horizon writes a row for each of the
  847,755 block states (1.3 GB in `gameplay-facts.json`); later starts read it back.

## JEI (Fabric, added to the mixed test game 20 December 2026)

- **JEI and mezz_config load, all 47 Fabric entrypoints run.** Three general fixes it needed:
  - the game class loader read multi-release jars' base copies only: log4j's caller lookup is in
    its Java 9 copy, so `LogManager.getLogger()` with no name failed on Java 25. Each entry's
    newest copy for the running Java is now read, as the JDK does;
  - Fabric's client entrypoints ran with no `Minecraft.getInstance()`; Minecraft runs them from its
    own constructor, so the instance is there with no options yet (Fabric API's key mapping
    registry checks this). The client's stand-ins are now made before them, with a user (the
    player once one joins);
  - Copperbrew's Fabric Loader lacked `net.fabricmc.loader.api.EntrypointException`.
- **Open: JEI's item list and recipe screens do not show.** They draw beside Java screens (Fabric's
  screen events), and the inventory, creative and crafting screens are Horizon's own. Mods that add
  to vanilla screens need those screens' events posted from Horizon's.

## Ristretto

- **Rare crash on a cached start in plain mode**: tokio `rwlock.rs:441` "entered unreachable code",
  then a segfault (1 of 6 runs, 17 December 2026). Cause unknown; plain mode stays off by default.
