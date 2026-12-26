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

# As `quad` in horizon-bridge/src/baked.rs reads it; drawn twice, or a point, it is left out.
face = ["still", "up", 2, False, *range(20)]
assert horizon_pack.packed_faces([face, face, ["t0", None, 0, True, *[0] * 20]], ["t0", "a", "b", "still"]) == \
    b"".join(horizon_pack.struct.pack("<f", i) for i in range(20)) + bytes([2, 0, 0, 0, 3, 0, 2, 0])

changed = [{"add": True, "kind": "features", "step": 9, "what": f, "biomes": ["m:x"]} for f in ("a:b", "a:c")] + [
    {"add": False, "kind": "spawners", "step": 0, "what": {"type": "a:cow", "weight": 1, "count": 2}, "biomes": "#m:y"}]
assert horizon_pack.biome_modifiers(changed) == [
    {"type": "neoforge:add_features", "biomes": ["m:x"], "step": "vegetal_decoration", "features": ["a:b", "a:c"]},
    {"type": "neoforge:remove_spawns", "biomes": "#m:y", "entity_types": ["a:cow"]}]

print("ok")
