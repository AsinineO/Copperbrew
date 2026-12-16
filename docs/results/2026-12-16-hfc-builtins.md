# hfc's Rust built-ins, and what moves to Ristretto, 16 December 2026

Read from hfc at 6ec2a32 (`crates/hfc-runtime/src/*builtins*.rs`, about 27,000 lines).

## What they are

hfc does not run the real Java class library for common classes. Its heap holds its own Rust
objects for them (`JavaObject` in `value.rs`): `String(String)`, `List(Vec<Value>)`,
`Map(Vec<(Value, Value)>)`, `Set(Vec<Value>)`, `Stream(Vec<Value>)`, `Class(String)`, and others.
Its built-ins are the methods of those objects, written in Rust, chosen by chains of
`class_name == "..."` and `method_name == "..."` checks. They cover 171 classes:

- **59 Java classes**, including `String`, `StringBuilder`, `HashMap`, `LinkedHashMap`,
  `ConcurrentHashMap`, `ArrayList`, `LinkedList`, `HashSet`, `Optional`, `Objects`, `Arrays`,
  `Collections`, `IntStream`, `CompletableFuture`, `Thread`, `ThreadLocal`, `ServiceLoader`,
  `Files`, `DecimalFormat`, and reflection's `Field` and `Array`.
- **75 Minecraft classes**: in `world/level` (10: `Level`, `ServerLevel`, `LevelReader`,
  `BlockGetter`, `WorldBorder` and others), items (`Item`, `ItemStack`, `Items`,
  `ItemEnchantments`, `Rarity`), blocks (`Block`, `BlockState`, `Blocks`, `CropBlock`), entities
  and players (`Player`, `ServerPlayer`, `Inventory`, `EquipmentSlot`, `FoodData`), GUI and
  rendering (`Gui`, `GuiGraphicsExtractor`, `Font`, `AbstractWidget`, `TextureManager`,
  `NativeImage`), text (`Component`, `MutableComponent`, `Language`, `I18n`), registries
  (`BuiltInRegistries`, `Registries`, `ResourceKey`, `Identifier`), and Mojang's `Either`.
- the rest are loader and library classes, and LWJGL's windowing, which it turns into no-ops.

## Why this explains the benchmarks

- Strings are Rust strings, so string work ran at about JVM speed.
- A map is a list of pairs searched from the start on every lookup, so `HashMap.get` gets slower
  the bigger the map: the collections workload took 180 s against the JVM interpreter's 0.6 s.
- Behaviour comes from hfc's rewrite, not from the JDK, so it can differ: record methods, number
  formatting inside string concatenation, and several `Objects` helpers did (`docs/results/2026-12-16-interpreters.md`).

## What moves to Ristretto

Not the Java built-ins. Ristretto runs the real JDK classes with their real object layouts, so a
replacement for `HashMap` or `String` would have to work on the JDK's own fields with the JDK's
exact behaviour. Patches 0001 and 0002 already recover the string-concatenation speed that way,
inside Ristretto. Further Java fast paths should come from profiling real mods, not from hfc's list.

The Minecraft list is what carries over. It is a field-tested map of the Minecraft classes a bridge
needs first for Fabric mods to start and run: levels and block reads, items and stacks, players
and inventories, text, registries, and the GUI and rendering calls. Copperbrew's object-level bridge
(see `2026-12-16-vanilla-calls.md`) should start with the same classes, backed by Horizon's state.
