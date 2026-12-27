"""Checks which jars scripts/test_mods.py lets into the game, with small made-up mods: python scripts/test_mods_check.py"""
import json
import os
import tempfile
import zipfile
from pathlib import Path

import horizon_pack
import old_data
import older_data
import test_mods


def mod(folder, name, age=0, **about):
    jar = Path(folder) / f"{name}.jar"
    with zipfile.ZipFile(jar, "w") as z:
        z.writestr("fabric.mod.json", json.dumps({"schemaVersion": 1, "version": "1.0.0", "id": name, **about}))
    os.utime(jar, (1_700_000_000 - age, 1_700_000_000 - age))
    return jar


shaped = {"type": "minecraft:crafting_shaped", "pattern": ["A "], "key": {"A": ["m:a"]}, "result": {"id": "m:b", "count": 2}}
assert horizon_pack.recipe_trouble(shaped, {"m:a", "m:b"}) == (None, set())
assert horizon_pack.recipe_trouble(shaped, {"m:a"}) == (None, {"m:b"})
for broken in ({"result": {"C": {"id": "m:b"}}}, {"pattern": ["AB"]}, {"key": {"A": {"fabric:type": "fabric:nbt"}}}, {"result": {"id": "m:b", "count": 0}}):
    assert horizon_pack.recipe_trouble({**shaped, **broken}, {"m:a", "m:b"})[0], broken
loot = {"type": "m:x", "pools": [{"rolls": {"min": 1, "max": 2}, "entries": [{"type": "m:drop", "weight": 3}, {"type": "m:loot_table", "value": "a:b"}]}]}
assert horizon_pack.loot_as_known(loot) == {"pools": [{"rolls": {"type": "minecraft:uniform", "min": 1, "max": 2}, "entries": [
    {"type": "minecraft:empty", "weight": 3}, {"type": "minecraft:loot_table", "value": "a:b"}]}]}
assert horizon_pack.asks_unknown([{"condition": "m:on"}]) and not horizon_pack.asks_unknown([{"type": "neoforge:not", "value": {"type": "neoforge:mod_loaded", "modid": "m"}}])

with tempfile.TemporaryDirectory() as folder:
    jars = [
        mod(folder, "good", depends={"minecraft": "26.3"}),
        mod(folder, "old", depends={"minecraft": "1.20.1"}),
        mod(folder, "needs_nothing_here", depends={"minecraft": "26.3", "absent_library": "*"}),
        mod(folder, "needs_that_one", depends={"minecraft": "26.3", "needs_nothing_here": "*"}),
        mod(folder, "good_older", age=100, id="good", depends={"minecraft": "26.3"}),
        mod(folder, "good_wrong_game", id="good", depends={"minecraft": "1.20.1"}),
    ]
    notes = {}
    assert [j.name for j in test_mods.usable(jars, notes)] == ["good.jar"], notes
    assert "absent_library" in notes["needs_nothing_here.jar"] and "needs_nothing_here" in notes["needs_that_one.jar"], notes
    before = test_mods.jar_list(Path(folder))
    assert len(before) == 6 and before == test_mods.jar_list(Path(folder))
    mod(folder, "good", depends={"minecraft": "26.3"}, description="changed")
    assert before != test_mods.jar_list(Path(folder))
    failed = test_mods.NotStarted("[mixin/FATAL] Mixin apply for mod good failed good.mixins.json:A from mod good -> b")
    assert failed.mods == {"good"} == test_mods.mod_ids(jars[0]), failed.mods
    assert test_mods.NotStarted("pre-loading phase: Mod pmweather is incompatible with immersive_portals any").mods == {"pmweather"}
    assert test_mods.NotStarted("[mixin/INFO] Mixin prepare for mod good failed preparing A").mods == set()
    library = Path(folder) / "library.jar"
    with zipfile.ZipFile(library, "w") as z:
        z.writestr("a.txt", "")
    old, new = mod(folder, "lib9", id="lib", version="3.9.0+a1"), mod(folder, "lib10", id="lib", version="3.10.0")
    assert test_mods.newest_only([(old, None), (library, old), (new, old)]) == [(library, old), (new, old)]

# An old engine's biomes take the climates nearest their own, as much land as they had; rivers stay.
def climate(biome, temperature, humidity, land=0.5, erosion=0.0):
    return {"biome": "minecraft:" + biome, "parameters": {"temperature": temperature, "humidity": humidity, "continentalness": [land, land + 0.1],
                                                          "erosion": [erosion, erosion + 0.1], "depth": 0, "weirdness": [0.1, 0.2], "offset": 0}}


layout = [climate("snowy_plains", [-1, -0.45], [-1, -0.35]), climate("desert", [0.55, 1], [-1, -0.35]),
          climate("river", [0.55, 1], [-1, -0.35]), climate("ocean", [0.55, 1], [-1, -0.35], land=-0.4), climate("plains", [-0.15, 0.2], [-0.1, 0.1])]
old = [{"id": "m:dunes", "temperature": 2, "downfall": 0, "height": 0.1, "share": 0.01}, {"id": "m:reef", "temperature": 2, "downfall": 1, "height": -1, "share": 0.01}]
assert [p["biome"] for p in horizon_pack.wild_region(old, layout)] == ["minecraft:snowy_plains", "m:dunes", "minecraft:river", "m:reef", "minecraft:plains"]
beside = {"biome_layouts": {"minecraft:overworld": {"biomes": layout}}, "biome_regions": [{"id": "a:b", "dimension": "minecraft:overworld", "weight": 8, "points": []}]}
replaced = horizon_pack.Made({"data/copperbrew_bridge/datapacks/vanilla_changes/data/minecraft/dimension/overworld.json": b"{}"})
horizon_pack.layouts_beside_regions(beside, replaced)
assert [r["weight"] for r in beside["biome_regions"]] == [160, 200] and not replaced.files

# What mods change of vanilla goes into one data pack, never beside the mods' own files.
with tempfile.TemporaryDirectory() as folder:
    first, second, out = Path(folder) / "a.jar", Path(folder) / "b.jar", horizon_pack.Made({})
    changed = "data/minecraft/worldgen/biome/plains.json"
    for jar, about in ((first, {"from": "a"}), (second, {"from": "b"})):
        with zipfile.ZipFile(jar, "w") as z:
            z.writestr(changed, json.dumps(about))
            z.writestr("data/minecraft/tags/block/logs.json", "{}")
            z.writestr("data/minecraft/recipe/off.json", "{}")
    horizon_pack.write_json(out / "data/minecraft/recipe/off.json", {"neoforge:conditions": [{"type": "neoforge:false"}]})
    horizon_pack.write_json(out / "data/minecraft/tags/block/logs.json", {})
    layouts = {"biome_layouts": {"minecraft:nether": {"biomes": []}}}
    assert horizon_pack.vanilla_changes(layouts, [first, second], out) == 3
    pack = out / "data/copperbrew_bridge/datapacks/vanilla_changes"
    assert json.loads((pack / changed).read_text()) == {"from": "b"}
    assert (pack / "data/minecraft/dimension/the_nether.json").exists() and (pack / "pack.mcmeta").exists()
    terrain = {f"data/m/worldgen/density_function/{name}.json": json.dumps(value).encode() for name, value in {
        "own": {"type": "m:own"}, "on_own": {"type": "minecraft:abs", "input": "m:own"},
        "deeper": {"type": "minecraft:abs", "input": "m:on_own"}, "plain": {"type": "minecraft:abs", "input": 1}}.items()}
    kept, unknown = horizon_pack.without_unknown_kinds(terrain)
    assert len(unknown) == 3 and list(kept) == ["data/m/worldgen/density_function/plain.json"], unknown
    arrows = "data/minecraft/tags/entity_type/arrows.json"
    horizon_pack.opened.forget()
    for jar, entry in ((first, "a:bolt"), (second, "minecraft:arrow")):
        with zipfile.ZipFile(jar, "a") as z:
            z.writestr(arrows, json.dumps({"values": [entry]}))
    horizon_pack.forgiving_tags([first, second], out)
    horizon_pack.opened.forget()
    assert json.loads((out / arrows).read_text())["values"] == [{"id": "a:bolt", "required": False}, "minecraft:arrow"]
    assert [n for n in out.files if n.startswith("data/minecraft/")] == ["data/minecraft/tags/block/logs.json", arrows]
    item = {"id": "a:b", "components": {"minecraft:unbreakable": {}, "minecraft:max_damage": 5, "minecraft:tool": {}}}
    assert list(horizon_pack.declaration(item, None, {"minecraft:tool"})["components"]) == ["minecraft:tool", "!minecraft:max_damage", "!minecraft:damage"]
    assert old_data.noise({"firstOctave": -3, "amplitudes": [-1.0, 2.0]}, None)["amplitude_modifiers"] == [1.0, 2.0]
    files = {"data/a/worldgen/noise_settings/b.json": b'{"default_block": "minecraft:air", "noise": {"height": 128}}',
             "data/a/dimension_type/b.json": b'{"infiniburn": "a:b", "logical_height": 128}'}
    horizon_pack.whole_terrain(files, {"noise_router": {"depth": "x:y"}, "material_rule": "c:d"})
    settings = json.loads(files["data/a/worldgen/noise_settings/b.json"])
    assert (settings["material_rule"], settings["noise_router"], settings["noise"]["height"]) == ("a:b_surface", {"depth": 0.0}, 128)
    _, told = older_data.older("data/a/advancements/b.json", {"criteria": {"c": {"trigger": "minecraft:location", "conditions": {"biome": "a:b"}},
        "d": {"trigger": "minecraft:inventory_changed", "conditions": {"items": [{"item": "a:c"}]}}}})
    assert told["criteria"]["c"]["conditions"]["player"][0]["predicate"] == {"location": {"biomes": "a:b"}}
    assert told["criteria"]["d"]["conditions"]["items"] == [{"items": "a:c"}]
    assert "data/a/worldgen/material_rule/b_surface.json" in files and b'"#a:b"' in files["data/a/dimension_type/b.json"]

assert horizon_pack.own_scores("execute unless score @s a.b matches ..-5 if score @s c matches 3 run x") == \
    "execute unless entity @s[scores={a.b=..-5}] if entity @s[scores={c=3}] run x"
for kept in ("execute if score @s a > @s b run x", "$execute if score @s a matches $(n).. run x"):
    assert horizon_pack.own_scores(kept) == kept

pane = {f"n={n},w={w},x={x}": {"model": n + x} for n in "ab" for w in "tf" for x in "12"}
assert horizon_pack.shorter_variants(pane) == {f"n={n},x={x}": {"model": n + x} for n in "ab" for x in "12"}
assert horizon_pack.shorter_variants({"a=1": 0, "a=2": 0}) == {"": 0}
for kept in ({"": 1}, {"a=1": 1, "b=1": 1}, {"a=1": 1, "a=2": 2}):
    assert horizon_pack.shorter_variants(kept) == kept

made = {}
def keep(kind, ending, text):
    made[kind] = text
    return f"b:{kind}"
resets = "".join(f"  scoreboard players reset @s a.{i}\n\n# said\n" for i in range(8))
assert horizon_pack.fewer_commands(f"say 1\n{resets}say 2", keep) == "say 1\nexecute if predicate b:predicate run function b:function\nsay 2"
assert made["function"] == resets and len(json.loads(made["predicate"])["terms"]) == 8
few = resets[:resets.index("a.7")] + "\n"
assert horizon_pack.fewer_commands(few, keep) == few
line = "execute as @e[tag=a] at @s unless entity @s[scores={x=0..5}] run say"
assert horizon_pack.fewer_commands(line, keep) == "execute run function b:function"
assert made["function"] == ("execute store result score #copperbrew.all x if entity @e[tag=a]\n"
                            "execute store result score #copperbrew.scored x if entity @e[scores={x=0..5},tag=a]\n"
                            f"execute unless score #copperbrew.all x = #copperbrew.scored x {line[8:]}\n")
line = "execute at @a as @e[tag=a,nbt={b:1}] if entity @s[scores={x=1..}] run say"
assert horizon_pack.fewer_commands(line, keep) == line.replace("[tag", "[scores={x=1..},tag")
line = "execute as @e[scores={y=1}] at @s unless entity @s[scores={x=0..5}] run say"
assert horizon_pack.fewer_commands(line, keep) == line

calls = {"data/a/function/id.mcfunction": "scoreboard players set @s x 1", "data/a/function/up.mcfunction": "tp @s ~ ~1 ~"}
for line, wanted in {"execute as @e[tag=a,scores={x=1..}] at @s run say": "execute at @a[tag=copperbrew.first] as @e[distance=0..,tag=a,scores={x=1..}] at @s run say",
                     "execute as @e[tag=a] unless score @s x > y z run function a:id": "execute at @a[tag=copperbrew.first] as @e[distance=0..,tag=a] at @s unless score @s x > y z run function a:id",
                     "execute as @e[tag=a] run function a:up": None, "execute as @e[tag=a,limit=1] at @s run say": None,
                     "execute as @e[distance=..5] at @s run say": None, "$execute as @e at @s run say $(a)": None}.items():
    assert horizon_pack.in_each_dimension(line, calls) == (wanted or line), line

# As `quad` in horizon-bridge/src/baked.rs reads it; drawn twice, or a point, it is left out.
face = ["still", "up", 2, False, *range(20)]
assert horizon_pack.packed_faces([face, face, ["t0", None, 0, True, *[0] * 20]], ["t0", "a", "b", "still"]) == \
    b"".join(horizon_pack.struct.pack("<f", i) for i in range(20)) + bytes([2, 0, 0, 0, 3, 0, 2, 0])

changed = [{"add": True, "kind": "features", "step": 9, "what": f, "biomes": ["m:x"]} for f in ("a:b", "a:c")] + [
    {"add": False, "kind": "spawners", "step": 0, "what": {"type": "a:cow", "weight": 1, "count": 2}, "biomes": "#m:y"}]
assert horizon_pack.biome_modifiers(changed) == [
    {"type": "neoforge:add_features", "biomes": ["m:x"], "step": "vegetal_decoration", "features": ["a:b", "a:c"]},
    {"type": "neoforge:remove_spawns", "biomes": "#m:y", "entity_types": ["a:cow"]}]

with tempfile.TemporaryDirectory() as folder:
    (Path(folder) / "config" / "a").mkdir(parents=True)
    for name, data in {"blank.toml": b"\0" * 9, "good.toml": b"x = 1", "a/empty.toml": b""}.items():
        (Path(folder) / "config" / name).write_bytes(data)
    assert test_mods.set_blank_aside(folder) == ["blank.toml"] and test_mods.set_blank_aside(folder) == []

with tempfile.TemporaryDirectory() as folder:
    folder = Path(folder)
    with zipfile.ZipFile(folder / "a.jar", "w") as z:
        z.writestr("data/a/function/b.mcfunction", "say @e[type=#a:cows,tag=x]\nsay @e[type=#a:signs]\nsay @e[type=!#a:signs]")
    (folder / "data/a/tags/entity_type").mkdir(parents=True)
    for name, kinds in {"cows": ["cow"], "signs": ["cow", "minecraft:marker"]}.items():
        horizon_pack.write_json(folder / f"data/a/tags/entity_type/{name}.json", {"values": kinds})
    (folder / "data/a/function").mkdir()
    horizon_pack.kind_lists([folder / "a.jar"], folder, None, folder / "kinds.json")
    horizon_pack.opened.forget()
    cows, signs, no_signs = (folder / "data/a/function/b.mcfunction").read_text().splitlines()
    assert (cows, no_signs) == ("say @e[tag=copperbrew.a.cows,tag=x]", "say @e[tag=!copperbrew.a.signs,type=!minecraft:marker]")
    assert signs.startswith("say @e[tag=!copperbrew.a.signs.not,type=!minecraft:block_display,") and "marker" not in signs
    assert json.loads((folder / "kinds.json").read_text()) == {
        "in": {"minecraft:cow": ["copperbrew.a.cows", "copperbrew.a.signs"]}, "out": {"copperbrew.a.signs.not": ["minecraft:cow", "minecraft:marker"]}}

with tempfile.TemporaryDirectory() as folder:
    folder = Path(folder)
    for text, wanted in {"a = 1\n\tversionCheck = true\n": "a = 1\n\tversionCheck = false\n", "a = 1\n": "versionCheck = false\na = 1\n"}.items():
        (folder / "fml.toml").write_text(text)
        (folder / "forge.cfg").write_text("B:disableVersionCheck=false\nB:Global=true")
        test_mods.no_update_checks(folder)
        assert (folder / "fml.toml").read_text() == wanted
        assert (folder / "forge.cfg").read_text() == "B:disableVersionCheck=true\nB:Global=false"

with tempfile.TemporaryDirectory() as folder:
    made, jar = Path(folder) / "e.json", Path(folder) / "code.jar"
    made.write_text("{}")
    assert test_mods.coded_data(made, jar) == []
    made.write_text(json.dumps({"code_data": {"data/a/worldgen/biome/b.json": {"precipitation": "snow", "surface_builder": "x", "carvers": {}, "effects": {}}}}))
    assert test_mods.coded_data(made, jar) == [jar]
    with zipfile.ZipFile(jar) as z:
        assert json.loads(z.read("data/a/worldgen/biome/b.json"))["has_precipitation"] is True

assert horizon_pack.as_horizon_reads("data/a/recipe/b.json", b"\xef\xbb\xbf{}") == b"{}"
assert horizon_pack.as_horizon_reads("assets/a/blockstates/b.json", b'{"uvlock": "true", "when": {"down": "true"}}') \
    == b'{"uvlock": true, "when": {"down": "true"}}'

with tempfile.TemporaryDirectory() as folder:
    for package, version in {"cpw/mods/fml/common/Mod": "1.7.10", "net/minecraftforge/fml/common/Mod": "1.12.2", "other": None}.items():
        jar = Path(folder) / f"{version}.jar"
        with zipfile.ZipFile(jar, "w") as z:
            z.writestr("mcmod.info", "[]")
            z.writestr("a/B.class", package)
        assert test_mods.version_by_code(jar) == version

log = """Failed to create mod instance. ModID: cataclysm
Caused by: java.lang.ClassNotFoundException: top.api.ICurioItem"""
assert test_mods.NotStarted(log).mods == {"cataclysm"} and test_mods.NotStarted(log).classes == {"top/api/ICurioItem.class"}

print("ok")
