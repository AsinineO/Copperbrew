"""Turns a Copperbrew Horizon export into a Horizon content mod folder.

    python scripts/horizon_pack.py EXPORT.json --jar MOD.jar [--jar ...] --instance HOME [--id ID]

EXPORT.json is what the Fabric front end writes with -Dcopperbrew.horizon.export=FILE: the blocks,
items and creative tabs the mods registered, read from the live Java objects and already in
Horizon's declaration format. This writes:

- HOME/horizon-mods/<ID>/horizon-mod.toml, with a [[jar]] table for each mod jar given, so Horizon
  layers the jar's own assets/ and data/ (models, textures, names, recipes, loot, tags) under the
  mod. Nothing is copied out of the jars into the mod folder.
- HOME/horizon-mods/<ID>/data/<namespace>/horizon/{block,item,creative_tab}/<path>.json.
- HOME/jars/<sha512>.jar: each jar, where Horizon looks for jar layers (a copy of the player's own
  file, kept in their game folder).
- the line mod.<ID>:true in HOME/horizon-mods.txt, which turns the mod on.

The mod folder is rewritten on every run. Keys starting with "java_" are Copperbrew's notes for
the behaviour bridge, not Horizon's, and are left out.
"""
import argparse
import base64
import concurrent.futures
import contextlib
import hashlib
import json
import os
import re
import shutil
import struct
import sys
import zipfile
import zlib
from pathlib import Path

import older_data


class opened:
    """A mod jar to read, opened once and kept open: reading its list of files is most of the work, and
    every part of the packing goes through all the jars."""
    kept = {}

    def __init__(self, jar):
        self.jar = self.kept.get(str(jar)) or self.kept.setdefault(str(jar), zipfile.ZipFile(jar))

    def __enter__(self):
        return self.jar

    def __exit__(self, *_):
        pass

    @classmethod
    def forget(cls):
        while cls.kept:
            cls.kept.popitem()[1].close()


def readable(data):
    """Whether a data file is JSON: Minecraft passes over one that is not, Horizon stops at it."""
    try:
        json.loads(data.decode("utf-8-sig"), strict=False)
        return True
    except ValueError:
        return False


def mod_identity(jar):
    """A mod jar's id and version, from Fabric's fabric.mod.json or NeoForge's neoforge.mods.toml
    (its first mod), and whether it carries assets or data to layer."""
    with opened(jar) as z:
        names = z.namelist()
        if "fabric.mod.json" in names:
            meta = json.loads(z.read("fabric.mod.json").decode("utf-8"), strict=False)
            mod_id, version = meta["id"], str(meta["version"])
        elif "META-INF/neoforge.mods.toml" not in names:  # only carries other jars
            mod_id, version = re.sub(r"[^a-z0-9_]+", "_", Path(jar).stem.lower()), "0"
        else:
            toml = z.read("META-INF/neoforge.mods.toml").decode("utf-8")
            mods = toml[toml.index("[[mods]]"):]
            mod_id = re.search(r'^\s*modId\s*=\s*"([^"]+)"', mods, re.M).group(1)
            version = re.search(r'^\s*version\s*=\s*"([^"]+)"', mods, re.M).group(1)
    has_layers = any(n.startswith(("assets/", "data/")) for n in names)
    return mod_id, version, has_layers


def sha512(path):
    h = hashlib.sha512()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


# The block properties Horizon accepts, as of nightly-2026-12-13 (newer builds add ignited_by_lava,
# replaceable, instrument and skip_same_block_faces). The game refuses a whole mod over one unknown
# key, so the others are left out for this build.
NIGHTLY_2026_12_13 = ["hardness", "explosion_resistance", "light", "dynamic_light", "requires_tool",
                      "friction", "map_color", "sounds", "random_ticks", "render_shape", "push_reaction",
                      "occludes", "destroy_overlay"]


def within(value, least, most):
    """The numbers in `value` (one, or a table by state) no smaller and no larger: Horizon refuses all content for one outside."""
    if isinstance(value, dict):
        return {k: within(v, least, most) for k, v in value.items()}
    return max(least, min(most, value)) if isinstance(value, int) else value


def declaration(entry, properties, types=None):
    """An entry of the export as Horizon reads it, with only the component `types` Horizon knows."""
    out = {k: v for k, v in entry.items() if k != "id" and not k.startswith("java_")}
    if "state_light" in out:
        out["state_light"] = within(out["state_light"], 0, 15)
    for where, key, least, most in (("properties", "light", 0, 15), ("properties", "map_color", 0, 63),
                                    ("properties", "max_stack_size", 1, 99), ("components", "minecraft:max_stack_size", 1, 99)):
        if key in (out.get(where) or {}):
            out[where] = {**out[where], key: within(out[where][key], least, most)}
    own = out.get("components")
    if own and types:
        out["components"] = {k: v for k, v in own.items() if k.lstrip("!") in types}
        if "minecraft:unbreakable" in own and "minecraft:unbreakable" not in types:  # no durability, so it never breaks
            for key in ("minecraft:max_damage", "minecraft:damage"):
                out["components"].pop(key, None)
                out["components"]["!" + key] = {}
    if properties is not None and isinstance(out.get("properties"), dict):
        out["properties"] = {k: v for k, v in out["properties"].items() if k in properties}
    return out


def kinds(value, out):
    """Every "type" string anywhere in a JSON value."""
    if isinstance(value, dict):
        for key, inner in value.items():
            if key == "type" and isinstance(inner, str):
                out.add(inner)
            kinds(inner, out)
    elif isinstance(value, list):
        for inner in value:
            kinds(inner, out)
    return out


def java_features(jar, mod, ids=None, asking=()):
    """Points each worldgen feature of the jar that uses a kind of its own anywhere (a tree or a
    decoration Horizon has no code for) at the bridge's feature kind, which runs the feature from
    the jar's own file through the mod's own code. Returns how many; adds to `ids` the vanilla
    features the jar replaced, which are named outside its namespace. So runs one that places a plant
    of `asking`, whose own rule asks which dimension it is in."""
    count = 0
    with opened(jar) as z:
        for name in z.namelist():
            parts = name.split("/")
            if (len(parts) < 5 or parts[0] != "data" or parts[2:4] != ["worldgen", "feature"]
                    or not name.endswith(".json") or parts[1] in ("minecraft", "c")):
                continue
            try:
                value = json.loads(z.read(name).decode("utf-8"))
            except ValueError:
                continue
            # A spring of a mod's fluid: Horizon has the block, but knows vanilla's fluids only.
            spring = value.get("state") if isinstance(value, dict) and value.get("type") == "minecraft:spring_feature" else None
            fluid = spring.get("id") or spring.get("Name") or "" if isinstance(spring, dict) else spring or ""
            if (any(":" in t and not t.startswith("minecraft:") for t in [*kinds(value, set()), fluid])
                    or any(f'"{plant}"' in json.dumps(value) for plant in asking)):
                path = "/".join(parts[4:])[:-len(".json")]
                write_json(mod / "data" / parts[1] / "worldgen" / "feature" / f"{path}.json",
                           {"type": "copperbrew_bridge:java", "feature": f"{parts[1]}:{path}"})
                count += 1
        # A placed feature whose placement uses a modifier of a mod's own: the whole placed
        # feature (placement and feature) runs in Copperbrew, from the chunk's corner.
        for name in z.namelist():
            parts = name.split("/")
            if (len(parts) < 5 or parts[0] != "data" or parts[2:4] != ["worldgen", "placed_feature"]
                    or not name.endswith(".json")):
                continue
            try:
                value = json.loads(z.read(name).decode("utf-8"))
            except ValueError:
                continue
            placement = value.get("placement", []) if isinstance(value, dict) else []
            if any(":" in t and not t.startswith("minecraft:") for t in kinds(placement, set())):
                path = "/".join(parts[4:])[:-len(".json")]
                java = {"feature": {"type": "copperbrew_bridge:java_placed", "feature": f"{parts[1]}:{path}"},
                        "placement": []}
                if parts[1] in ("minecraft", "c"):
                    # A mod's replacement of a vanilla feature: a mod may not write in Minecraft's
                    # namespace, so the Java-run copy is the bridge's, and the mods' biomes name it.
                    write_json(mod / "data" / "copperbrew_bridge" / "worldgen" / "placed_feature" / "java"
                               / parts[1] / f"{path}.json", java)
                    if parts[1] == "minecraft":  # and vanilla's biomes name this one (`vanilla_changes` takes it along)
                        write_json(mod / name, java)
                    PLACED_REDIRECTS[f"{parts[1]}:{path}"] = f"copperbrew_bridge:java/{parts[1]}/{path}"
                    if ids is not None:
                        ids.append(f"{parts[1]}:{path}")
                else:
                    write_json(mod / "data" / parts[1] / "worldgen" / "placed_feature" / f"{path}.json", java)
                count += 1
    return count


def code_features(export, mod):
    """What old mods' code adds to biomes (the export asked it): features the bridge places by that code, and spawns."""
    for one in export.get("code_features", []):
        ns, path = one["id"].split(":", 1)
        write_json(mod / "data" / ns / "worldgen" / "placed_feature" / f"{path}.json",
                   {"feature": {"type": "copperbrew_bridge:java_placed", "feature": one["id"]}, "placement": []})
        write_json(mod / "data" / ns / "neoforge" / "biome_modifier" / f"{path}.json",
                   {"type": "neoforge:add_features", "biomes": one["biomes"], "features": one["id"], "step": one["step"]})
    spawns = {}
    for one in export.get("code_spawns", []):
        spawns.setdefault(json.dumps(one["biomes"]), []).append({k: v for k, v in one.items() if k != "biomes"})
    for n, (biomes, spawners) in enumerate(spawns.items()):
        ns = next(s["type"].split(":")[0] for s in spawners)
        if ns == "minecraft":
            ns = "copperbrew_bridge"
        write_json(mod / "data" / ns / "neoforge" / "biome_modifier" / "code_spawns" / f"{n}.json",
                   {"type": "neoforge:add_spawns", "biomes": json.loads(biomes), "spawners": spawners})
    return len(export.get("code_features", []))


STEPS = ("raw_generation", "lakes", "local_modifications", "underground_structures", "surface_structures", "strongholds",
         "underground_ores", "underground_decoration", "fluid_springs", "vegetal_decoration", "top_layer_modification")


def biome_modifiers(changes):
    """NeoForge's modifiers for what the newer mods' code changes in biomes (the export's `biome_changes`): one for
    each run of the same kind and biomes, as Horizon skips a whole modifier that names anything it does not know."""
    out = []
    last = None
    for one in changes:
        what, kind = one["what"], one["kind"]
        if kind == "spawners":
            what = {k: v for k, v in what.items() if k != "count"}
            if "count" in one["what"]:
                counts = spawn_count(one["what"]["count"])
                if counts is None:
                    continue
                what["minCount"], what["maxCount"] = counts
        told = {"type": f"neoforge:{'add' if one['add'] else 'remove'}_{'spawns' if kind == 'spawners' else kind}",
                "biomes": one["biomes"]}
        if kind == "features":
            told["step" if one["add"] else "steps"] = STEPS[one["step"]]
        name = "entity_types" if kind == "spawners" and not one["add"] else kind
        if name == "entity_types":
            what = what["type"]
        if told != last:
            last = dict(told)
            told[name] = []
            out.append(told)
        if what not in out[-1][name]:
            out[-1][name].append(what)
    return out


# Placed features of Minecraft's namespace a mod replaced with placement of its own, and the
# bridge's Java-run copy that the mods' biomes name instead.
PLACED_REDIRECTS = {}


class JarData:
    """The data files of the mods' jars, read on demand, the later jar's file winning."""
    known = {}

    def __init__(self, jars):
        self.jars = [opened(j).jar for j in jars]
        # Which jar has a file, worked out once: asking hundreds of jars for each file takes longer than reading it.
        self.where = self.known.get(tuple(jars)) or self.known.setdefault(tuple(jars), {name: z for z in self.jars for name in z.NameToInfo})

    def read(self, path):
        z = self.where.get(path)
        return json.loads(z.read(path).decode("utf-8")) if z else None


def namespace(text):
    return text.split(":", 1)[0] if ":" in text else "minecraft"


def uses_mod_code(value, data, seen=None):
    """Whether world generation JSON names a kind of a mod's own anywhere, following references to
    the mods' density functions."""
    seen = set() if seen is None else seen
    if isinstance(value, dict):
        kind = value.get("type")
        if isinstance(kind, str) and namespace(kind) != "minecraft":
            return True
        return any(uses_mod_code(v, data, seen) for k, v in value.items() if k != "type")
    if isinstance(value, list):
        return any(uses_mod_code(v, data, seen) for v in value)
    if isinstance(value, str) and ":" in value and namespace(value) != "minecraft" and value not in seen:
        seen.add(value)
        ns, path = value.split(":", 1)
        referenced = data.read(f"data/{ns}/worldgen/density_function/{path}.json")
        return referenced is not None and uses_mod_code(referenced, data, seen)
    return False


def without_mod_code(value, data):
    """Density JSON with every node of a mod's own (and every mod density function) as 0: what
    Horizon reads it for (the noise settings' heights) when the mod's generator makes the terrain."""
    if isinstance(value, dict):
        kind = value.get("type")
        if isinstance(kind, str) and namespace(kind) != "minecraft":
            return 0.0
        return {k: without_mod_code(v, data) for k, v in value.items()}
    if isinstance(value, list):
        return [without_mod_code(v, data) for v in value]
    if isinstance(value, str) and ":" in value and namespace(value) != "minecraft":
        return 0.0
    return value


def biomes_without_mod_carvers(jars, mod):
    """Copies of the mods' biomes without the carvers of a mod's own kind, which Horizon cannot run
    (in a mod's dimension the mod's generator carves them), and naming the bridge's copies of
    vanilla features a mod replaced (PLACED_REDIRECTS); answers how many biomes changed."""
    data = JarData(jars)
    changed = 0
    for z in data.jars:
        for name in z.namelist():
            parts = name.split("/")
            if len(parts) < 5 or parts[0] != "data" or parts[2:4] != ["worldgen", "biome"] or not name.endswith(".json"):
                continue
            biome = data.read(name)
            if not isinstance(biome, dict) or parts[1] in ("minecraft", "c"):
                continue
            features = biome.get("features")
            if isinstance(features, list) and PLACED_REDIRECTS:
                renamed = [[PLACED_REDIRECTS.get(f, f) if isinstance(f, str) else f for f in step]
                           if isinstance(step, list) else step for step in features]
                if renamed != features:
                    biome = dict(biome)
                    biome["features"] = renamed
                    write_json(mod / name, biome)
                    changed += 1
            carvers = biome.get("carvers")
            if carvers is None or (isinstance(carvers, str) and carvers.startswith("#")):
                continue
            listed = [carvers] if isinstance(carvers, str) else carvers if isinstance(carvers, list) else []

            def runs_here(carver):
                if not isinstance(carver, str):
                    return not uses_mod_code(carver, data)
                if namespace(carver) == "minecraft":
                    return True
                ns, path = carver.split(":", 1)
                found = data.read(f"data/{ns}/worldgen/carver/{path}.json")
                return found is not None and not uses_mod_code(found, data)

            kept = [c for c in listed if runs_here(c)]
            if len(kept) != len(listed):
                biome = dict(biome)
                biome["carvers"] = kept
                write_json(mod / name, biome)
                changed += 1
    return changed


def spawn_count(count):
    """A spawner's `count` (an int or an int provider) as (min, max), or None if not plain."""
    if isinstance(count, int):
        return count, count
    if isinstance(count, dict):
        kind = count.get("type", "").removeprefix("minecraft:")
        if kind == "constant" and isinstance(count.get("value"), int):
            return count["value"], count["value"]
        if kind in ("uniform", "biased_to_bottom", "clamped") and "min_inclusive" in count:
            return count["min_inclusive"], count["max_inclusive"]
    return None


def java_item_models(jars, mod, namespaces):
    """Copies of the mods' item definitions (assets/<ns>/items/) that name anything of a mod's own
    (a model type such as tconstruct:material, a property such as tconstruct:broken, a tint
    source): Horizon cannot run the mod's code for those. The whole model becomes a special model
    of type copperbrew:java, which the bridge draws as the mod's real model resolves in Java (its
    sprites, tints and offsets for the stack), each sprite as a flat item model this writes for
    every item texture of the jar (copperbrew_bridge:copperbrew_sprite/<ns>/<texture path>, in the
    bridge's own namespace). The special model's base
    (its display transforms and particle) is the item's plain model file when the jar has one.
    Returns the number of definitions changed and the sprites given a model."""
    data = JarData(jars)
    changed = 0
    sprites = set()

    def own(node):
        if isinstance(node, list):
            return any(own(n) for n in node)
        if not isinstance(node, dict):
            return False
        for key in ("type", "property", "component"):
            value = node.get(key)
            if isinstance(value, str) and ":" in value and not value.startswith("minecraft:"):
                return True
        return any(own(v) for v in node.values())

    for z in data.jars:
        names = set(z.namelist())
        touched_jar = False
        for name in names:
            parts = name.split("/")
            if len(parts) < 4 or parts[0] != "assets" or parts[2] != "items" or not name.endswith(".json"):
                continue
            ns, path = parts[1], "/".join(parts[3:])[:-len(".json")]
            if ns not in namespaces:
                continue  # Horizon has no item there, and the bridge may only write its own namespaces.
            copy = mod / name
            try:
                definition = json.loads(copy.read_text(encoding="utf-8")) if copy.exists() else data.read(name)
            except ValueError:
                continue
            if not isinstance(definition, dict) or not own(definition.get("model")):
                continue
            base = f"{ns}:item/{path}" if f"assets/{ns}/models/item/{path}.json" in names else "minecraft:item/generated"
            definition["model"] = {"type": "minecraft:special", "base": base,
                                   "model": {"type": "copperbrew:java", "fallback": base}}
            write_json(copy, definition)
            changed += 1
            touched_jar = True
        if not touched_jar:
            continue
        for name in names:
            parts = name.split("/")
            if len(parts) < 5 or parts[0] != "assets" or parts[2] != "textures" or parts[3] != "item" or not name.endswith(".png"):
                continue
            ns, texture = parts[1], "/".join(parts[3:])[:-len(".png")]
            sprite = f"{ns}:{texture}"
            if sprite in sprites:
                continue
            sprites.add(sprite)
            write_json(mod / "assets" / "copperbrew_bridge" / "models" / "copperbrew_sprite" / ns / f"{texture}.json",
                       {"parent": "minecraft:item/generated", "textures": {"layer0": sprite}})
    return changed, sorted(sprites)


def spawners_with_counts(jars, mod):
    """Copies of the mods' NeoForge biome modifiers whose spawners give their group size as `count`
    (an int provider, the newer form) instead of `minCount` and `maxCount`, which Horizon reads."""
    data = JarData(jars)
    changed = 0
    for z in data.jars:
        for name in z.namelist():
            parts = name.split("/")
            if len(parts) < 5 or parts[0] != "data" or parts[2:4] != ["neoforge", "biome_modifier"] or not name.endswith(".json"):
                continue
            copy = mod / name
            modifier = json.loads(copy.read_text(encoding="utf-8")) if copy.exists() else data.read(name)
            spawners = modifier.get("spawners") if isinstance(modifier, dict) else None
            listed = spawners if isinstance(spawners, list) else [spawners] if isinstance(spawners, dict) else []
            touched = False
            for spawner in listed:
                if isinstance(spawner, dict) and "minCount" not in spawner and "count" in spawner:
                    counts = spawn_count(spawner["count"])
                    if counts:
                        del spawner["count"]
                        spawner["minCount"], spawner["maxCount"] = counts
                        touched = True
            if touched:
                write_json(copy, modifier)
                changed += 1
    return changed


def damage_types_with_vanilla_effects(jars, mod):
    """Copies of the mods' damage types whose `effects` is a value their mod added to Minecraft's
    list (NeoForge's enum extensions), which Horizon refuses, with vanilla's default (hurt)."""
    data = JarData(jars)
    changed = 0
    for z in data.jars:
        for name in z.namelist():
            parts = name.split("/")
            if len(parts) < 4 or parts[0] != "data" or parts[2] != "damage_type" or not name.endswith(".json"):
                continue
            damage = data.read(name)
            effects = damage.get("effects") if isinstance(damage, dict) else None
            if isinstance(effects, str) and ":" in effects:
                damage = dict(damage)
                del damage["effects"]
                write_json(mod / name, damage)
                changed += 1
    return changed


def java_dimensions(export, jars, mod):
    """Points each mod dimension whose generation uses code of its mod at Copperbrew's generator
    (the mod's own, run in Copperbrew) and a biome source of its own; the rest Horizon generates.
    Answers what the bridge registers."""
    data = JarData(jars)
    out = []
    for d in export.get("java_dimensions", []):
        ns, path = d["id"].split(":", 1)
        stem = data.read(f"data/{ns}/dimension/{path}.json")
        if not stem or not isinstance(stem.get("generator"), dict):
            continue
        generator = stem["generator"]
        settings = generator.get("settings")
        if isinstance(settings, str) and namespace(settings) != "minecraft":
            sns, spath = settings.split(":", 1)
            settings = data.read(f"data/{sns}/worldgen/noise_settings/{spath}.json")
        if not uses_mod_code(generator, data) and not uses_mod_code(settings, data):
            continue
        if isinstance(settings, dict):
            settings = dict(settings)
            for key in ("noise_router", "aquifers"):
                if key in settings:
                    settings[key] = without_mod_code(settings[key], data)
            for key in ("material_rule", "surface_rule"):
                if key in settings and uses_mod_code(settings[key], data):
                    settings[key] = {"type": "minecraft:sequence", "sequence": []}
        elif settings is None:
            settings = "minecraft:overworld"
        source = f"java/{ns}/{path}"
        # Horizon reads noise settings only from its prepared set (vanilla's): with the terrain the
        # mod's own, it needs them only to run the features, so vanilla's Overworld settings stand
        # in, and the level's real sea level and build range go with the dimension.
        settings_name = settings if isinstance(settings, str) and namespace(settings) == "minecraft" \
            else "minecraft:overworld"
        # The level's shape and rules, from the mod's own dimension type.
        kind = stem.get("type")
        dimension_type = kind if isinstance(kind, dict) else None
        if isinstance(kind, str):
            tns, tpath = kind.split(":", 1) if ":" in kind else ("minecraft", kind)
            dimension_type = data.read(f"data/{tns}/dimension_type/{tpath}.json")
        dimension_type = dimension_type or {}
        attributes = dimension_type.get("attributes", {})
        shape = {k: dimension_type[k] for k in (
            "min_y", "height", "logical_height", "has_skylight", "has_ceiling", "has_fixed_time",
            "has_ender_dragon_fight", "coordinate_scale", "ambient_light", "infiniburn",
            "monster_spawn_block_light_limit") if k in dimension_type}
        light = dimension_type.get("monster_spawn_light_level")
        if isinstance(light, int):
            shape["monster_spawn_light_level"] = [light, light]
        elif isinstance(light, dict) and "min_inclusive" in light:
            shape["monster_spawn_light_level"] = [light["min_inclusive"], light["max_inclusive"]]
        for attribute, key in (("minecraft:gameplay/sky_light_level", "sky_light_level"),
                               ("minecraft:gameplay/can_start_raid", "can_start_raid"),
                               ("minecraft:gameplay/piglins_zombify", "piglins_zombify"),
                               ("minecraft:gameplay/water_evaporates", "water_evaporates"),
                               ("minecraft:gameplay/fast_lava", "fast_lava"),
                               ("minecraft:gameplay/respawn_anchor_works", "respawn_anchor_works"),
                               ("minecraft:visual/cloud_height", "cloud_height")):
            if attribute in attributes:
                shape[key] = attributes[attribute]
        if d.get("cloudless"):
            shape["cloud_height"] = 1e6  # Horizon has no switch: out of sight
        bed = attributes.get("minecraft:gameplay/bed_rule", {})
        for field, key in (("can_sleep", "bed_can_sleep"), ("can_set_spawn", "bed_can_set_spawn")):
            if isinstance(bed.get(field), str):
                shape[key] = bed[field]
        # A dimension whose time stands still under a timeline of its mod's own (not vanilla's
        # day, the Nether's or the End's) is drawn at one fixed time: Horizon's dimensions know
        # only vanilla's cycles. Night when the mod's sky shows stars, else noon.
        timelines = dimension_type.get("timelines")
        vanilla_cycle = isinstance(timelines, str) and timelines in (
            "#minecraft:in_overworld", "#minecraft:in_nether", "#minecraft:in_end")
        if dimension_type.get("has_fixed_time") and timelines and not vanilla_cycle:
            stars = attributes.get("minecraft:visual/star_brightness", 0)
            shape["drawn_time"] = 18000 if isinstance(stars, (int, float)) and stars > 0 else 6000
        if isinstance(settings, dict) and "sea_level" in settings:
            shape["sea_level"] = settings["sea_level"]
        out.append({"id": d["id"], "biome_source": source, "possible_biomes": d.get("possible_biomes", []),
                    "noise_settings": settings_name, "shape": shape})
    return out


def biome_ids(value, data, seen=None):
    """The biomes a structure's `biomes` names: a biome, a list, or a tag (followed through the
    mods' tag files)."""
    seen = set() if seen is None else seen
    if isinstance(value, list):
        return {b for v in value for b in biome_ids(v, data, seen)}
    if not isinstance(value, str):
        return set()
    if not value.startswith("#"):
        return {value if ":" in value else "minecraft:" + value}
    tag = value[1:]
    if tag in seen:
        return set()
    seen.add(tag)
    ns, path = tag.split(":", 1) if ":" in tag else ("minecraft", tag)
    found = data.read(f"data/{ns}/tags/worldgen/biome/{path}.json") or {}
    values = [v if isinstance(v, str) else v.get("id") for v in found.get("values", [])]
    return biome_ids([v for v in values if v], data, seen)


def java_structures(jars, mod, dimensions):
    """Hands each structure of a mod's own kind that generates in a mod dimension the bridge builds
    to the bridge: Horizon asks every chunk whether the mod's code starts the structure there (its
    own placement and selection, in Copperbrew) and places the pieces the mod's code made. Answers
    what the bridge registers."""
    data = JarData(jars)
    by_biome = {}
    for d in dimensions:
        for b in d.get("possible_biomes", []):
            by_biome.setdefault(b, d)
    out = []
    handed = set()
    for jar in jars:
        with opened(jar) as z:
            names = sorted(n for n in z.namelist() if "/worldgen/structure/" in n and n.endswith(".json"))
        for name in names:
            parts = name.split("/")
            if len(parts) < 5 or parts[0] != "data":
                continue
            ns, path = parts[1], "/".join(parts[4:])[:-5]
            sid = f"{ns}:{path}"
            structure = data.read(name)
            if sid in handed or not isinstance(structure, dict) or namespace(structure.get("type", "minecraft:x")) == "minecraft":
                continue
            homes = [by_biome[b] for b in sorted(biome_ids(structure.get("biomes"), data)) if b in by_biome]
            if not homes:
                continue
            dimension = homes[0]
            handed.add(sid)
            kind = f"java/{ns}/{path}"
            write_json(mod / name, {
                "type": f"copperbrew_bridge:{kind}",
                # The mod's code checks the biomes itself; any of the dimension's passes Horizon's check.
                "biomes": dimension["possible_biomes"],
                "step": structure.get("step", "surface_structures"),
                # The terrain around it is the mod's own generator's, which sees the structure.
                "terrain_adaptation": "none",
                "spawn_overrides": {},
            })
            out.append({"id": sid, "type": kind, "dim": dimension["id"]})
    # Their sets: every chunk is a candidate, one structure per set, since the mod's code decides.
    for jar in jars:
        with opened(jar) as z:
            names = sorted(n for n in z.namelist() if "/worldgen/structure_set/" in n and n.endswith(".json"))
        for name in names:
            structure_set = data.read(name)
            if not isinstance(structure_set, dict):
                continue
            entries = [e for e in structure_set.get("structures", []) if e.get("structure") in handed]
            if not entries:
                continue
            for i, entry in enumerate(entries):
                target = name if i == 0 else name[:-5] + f"__copperbrew_{i}.json"
                write_json(mod / target, {
                    "placement": {"type": "minecraft:random_spread", "spacing": 1, "separation": 0, "salt": 0},
                    "structures": [{"structure": entry["structure"], "weight": 1}],
                })
    return out


# The vanilla mobs Horizon lets a mod's living type copy, by the creature's category: a monster's
# body counts with the monsters (spawning cap, despawning far from players), an animal's with the
# creatures. The body's own tick is off, so only these show: its box, health and category. Not a villager's: it is
# named for its trade, whatever it is a copy of.
BODY_TEMPLATES = {"monster": "minecraft:zombie", "creature": "minecraft:wolf", "ambient": "minecraft:wolf",
                  "water_creature": "minecraft:wolf", "water_ambient": "minecraft:wolf",
                  "underground_water_creature": "minecraft:wolf", "axolotls": "minecraft:wolf",
                  "misc": "minecraft:wolf"}


def creature_bodies(export, mod):
    """Declares a Horizon body for each of the mods' entities (`creatures` of the export): a copy
    of a vanilla mob with the entity's box and health, silent (the entity's own code, in
    Copperbrew, plays its sounds). What is no creature (a projectile, a machine's moving blocks)
    gets a parrot's, which nothing hunts. Answers how many."""
    n = 0
    for c in export.get("creatures", []):
        ns, path = c["id"].split(":", 1)
        template = BODY_TEMPLATES.get(c.get("category", "misc"), BODY_TEMPLATES["misc"])
        if not c.get("living", True):
            template = "minecraft:parrot"
        body = {"template": template, "width": max(0.1, c["width"]), "height": max(0.1, c["height"]),
                "sounds": {"ambient": "none", "hurt": "none", "death": "none", "step": "none"}}
        health = c.get("attributes", {}).get("minecraft:max_health")
        attributes = {}
        if health:
            attributes["minecraft:max_health"] = health
        if template == "minecraft:zombie":
            # No reinforcements from the body: the creature's own code calls for help, if at all.
            attributes["minecraft:spawn_reinforcements"] = 0.0
        if attributes:
            body["attributes"] = attributes
        seats = [s for s in c.get("seats", []) if all(abs(v) < 64 for v in s)]
        if seats:
            body["passenger_attachments"] = seats
        if not c.get("living", True):
            body["shadow_radius"] = 0
        write_json(mod / "data" / ns / "horizon" / "entity_type" / f"{path}.json", body)
        n += 1
    return n


class Made:
    """A file or folder this script makes in the mod, kept in memory until `gathered`: written one by one and
    read again, a hundred thousand small files take minutes. Used as a Path is."""

    def __init__(self, files, name=""):
        self.files, self.name = files, name

    def __truediv__(self, part):
        return Made(self.files, f"{self.name}/{part}".lstrip("/"))

    def exists(self):
        return self.name in self.files

    def read_bytes(self):
        return self.files[self.name]

    def read_text(self, encoding="utf-8"):
        return self.files[self.name].decode(encoding)

    def write_bytes(self, data):
        self.files[self.name] = data


def write_json(path, value):
    path.write_bytes(json.dumps(value).encode())


def shorter_variants(variants):
    """A blockstate's variants without the properties that change nothing about the model (`waterlogged`): Horizon
    compares each variant with each state as it starts, 15,036 with 15,036 for one block of IC2."""
    rows = [([p.split("=", 1) for p in key.split(",")], json.dumps(model), model) for key, model in variants.items() if key]
    if len(rows) < 2 or len(rows) != len(variants) or any(len(p) != 2 for row in rows for p in row[0]) \
            or len({tuple(p[0] for p in row[0]) for row in rows}) != 1:
        return variants
    for prop in [p[0] for p in rows[0][0]]:
        merged = {}
        for row in rows:
            rest = [p for p in row[0] if p[0] != prop]
            if merged.setdefault(",".join(map("=".join, rest)), (rest, *row[1:]))[1] != row[1]:
                break
        else:
            rows = list(merged.values())
    return {",".join(map("=".join, props)): model for props, _, model in rows}


def toml_string(s):
    return json.dumps(s)


def enable(home, mod_id, on=True):
    """Turns a Horizon mod on or off in the instance's horizon-mods.txt (off keeps its files)."""
    enabled = home / "horizon-mods.txt"
    existing = enabled.read_text(encoding="utf-8").splitlines() if enabled.exists() else []
    kept = [l for l in existing if not l.startswith(f"mod.{mod_id}:")]
    enabled.write_text("\n".join(kept + [f"mod.{mod_id}:{'true' if on else 'false'}"]) + "\n", encoding="utf-8", newline="\n")


BRIDGE_SOURCE = Path(__file__).resolve().parent.parent / "horizon-bridge"


def copy_bridge(home):
    """Copies the native bridge mod's source into the instance, answering its folder."""
    target = home / "horizon-native-mods" / "copperbrew_bridge"
    if target.exists():
        shutil.rmtree(target)
    shutil.copytree(BRIDGE_SOURCE, target, ignore=shutil.ignore_patterns(".horizon", "target"))
    return target


def common_tags(export, mod):
    """The loader's shared c: tags (sticks are #c:rods/wooden), as Java resolved them.

    On Java NeoForge and Fabric API ship these tags; Horizon has no loader, so a recipe naming one
    would be refused. Each is written with every element optional; tag files from several packs add
    up, so a mod's own copy of a c: tag still counts.
    """
    count = 0
    for path, values in export.get("common_tags", {}).items():
        if not values:
            continue
        write_json(mod / "data" / "c" / "tags" / f"{path}.json",
                   {"replace": False, "values": [{"id": v, "required": False} for v in values]})
        count += 1
    return count


# The folders Horizon puts in its atlas of itself; `trims` are mixed from palettes there.
OWN_FOLDERS = {"gui", "item", "block", "font", "environment", "misc", "painting", "entity", "particle", "mob_effect", "map", "trims"}


def gathered(made, mod, out):
    """Puts the files made here into the jar `out`, whose names it answers: the launcher copies loose files one
    by one at every start. What Horizon looks for in the mod itself (its declarations) goes there, but the
    blocks and items, thousands of files, go in one file the bridge declares them from (declared.rs)."""
    names, loose, declared = set(), {}, {"block": {}, "item": {}}
    for name, data in made.files.items():
        if "/blockstates/" in name and "variants" in (states := json.loads(data)):
            made.files[name] = json.dumps({**states, "variants": shorter_variants(states["variants"])}).encode()
    if out:
        out.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=1) as z:
            def put(name, data):  # without the time of now: the same files are the same jar
                z.writestr(zipfile.ZipInfo(name), data, zipfile.ZIP_DEFLATED, compresslevel=1)
            put("META-INF/neoforge.mods.toml", '[[mods]]\nmodId = "copperbrew_made"\nversion = "1"\n')
            for name, data in sorted(made.files.items()):
                side, ns, kind = name.split("/")[:3]
                if found := re.fullmatch(r"data/([^/]+)/horizon/(block|item)/(.+)\.json", name):
                    names.add(name)
                    declared[found[2]][f"{found[1]}:{found[3]}"] = json.loads(data)
                elif side == "assets" or ns != "copperbrew_bridge" and kind != "horizon":
                    names.add(name)
                    put(name, data)
        write_json(out.with_name("declared.json"), declared)
    for name, data in made.files.items():
        if name not in names:
            loose.setdefault((mod / name).parent, []).append((name, data))

    def written(folder):
        folder.mkdir(parents=True, exist_ok=True)
        for name, data in loose[folder]:
            (mod / name).write_bytes(data)
            # A time that goes with the content: Horizon works everything out anew when a file's changes.
            os.utime(mod / name, (when := 1_000_000_000 + zlib.crc32(data) % 500_000_000, when))
    with concurrent.futures.ThreadPoolExecutor() as many:
        list(many.map(written, loose))
    return names


def pictures(jars, loaders, out):
    """A jar that has Horizon take the mods' pictures in any other folder too: their creatures and screens
    draw with them wherever they lie, beside `textures` as well. The mod loaders' own pictures and models
    come with it."""
    folders, alone, files = set(), set(), {}
    for loader in loaders:
        with opened(loader) as z:
            files.update({n: z.read(n) for n in z.namelist() if re.fullmatch(r"assets/(neo)?forge/(textures|models)/.+\.(png|json|mcmeta)", n)})
    for jar in jars:
        with opened(jar) as z:
            for name in z.namelist():
                found = re.fullmatch(r"assets/([a-z0-9_.-]+)/textures/(?:([a-z0-9_.-]+)/[a-z0-9_./-]+|([a-z0-9_.-]+))\.png", name)
                if found and found[2]:
                    folders.add(found[2])
                elif found:
                    alone.add(f"{found[1]}:{found[3]}")
                beside = re.fullmatch(r"assets/([a-z0-9_.-]+)/(?!textures/|optifine/)(([a-z0-9_.-]+)/(?!(?:.*/)?textures/)[a-z0-9_./-]+\.png)", name)
                if beside:
                    folders.add(beside[3])
                    files.setdefault(f"assets/{beside[1]}/textures/{beside[2]}", z.read(name))
    sources = [{"type": "minecraft:directory", "source": f, "prefix": f + "/"} for f in sorted(folders - OWN_FOLDERS)]
    sources += [{"type": "minecraft:single", "resource": one} for one in sorted(alone)]
    out.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(out, "w") as z:
        z.writestr(zipfile.ZipInfo("META-INF/neoforge.mods.toml"), '[[mods]]\nmodId = "copperbrew_pictures"\nversion = "1"\n')
        z.writestr(zipfile.ZipInfo("assets/minecraft/atlases/blocks.json"), json.dumps({"sources": sources}))
        for name, data in sorted(files.items()):
            z.writestr(zipfile.ZipInfo(name), data)
    return out


def worn(export, jars, mod, shapes):
    """The older versions' armour as their mods show it worn: an equipment asset with its pictures, as 26.3's
    own have, or (its shape being the mod's own) none, and its faces in `shapes` for the bridge to draw."""
    files, own, count = [opened(j).jar for j in jars], {}, 0
    for item in export.get("items", []):
        told = item.get("java_worn")
        if not told:
            continue
        ns, path = item["id"].split(":", 1)
        kind = "humanoid_leggings" if told["slot"] == "legs" else "humanoid"
        layers = []
        for layer in told.get("layers", []):
            of, _, picture = layer["texture"].rpartition(":")
            name = f"assets/{of or 'minecraft'}/textures/{picture}.png"
            data = next((z.read(name) for z in reversed(files) if name in z.NameToInfo), None)
            if data is None:
                break
            mine = f"worn/{of or 'minecraft'}/{picture}"
            (mod / "assets" / "copperbrew_bridge" / "textures" / "entity" / "equipment" / kind / f"{mine}.png").write_bytes(data)
            undyed = {"dyeable": {"color_when_undyed": layer["undyed"]}} if "undyed" in layer else {}
            layers.append({"texture": f"copperbrew_bridge:{mine}", **undyed})
        else:
            if "parts" in told:
                own[item["id"]] = told["parts"]
            write_json(mod / "assets" / "copperbrew_bridge" / "equipment" / ns / f"{path}.json", {"layers": {kind: layers}})
            asked = item.setdefault("components", {}).setdefault("minecraft:equippable", {})
            item["components"]["minecraft:equippable"] = {**asked, "slot": told["slot"], "asset_id": f"copperbrew_bridge:{ns}/{path}"}
            count += 1
    shapes.write_text(json.dumps(own), encoding="utf-8")
    return count


def pictureless(export, jars, mod):
    """The items that would show pink and black: no file says how they look."""
    there = {n for j in jars for n in opened(j).jar.namelist()} | set(mod.files)
    ids = [b["id"] for b in export.get("blocks", []) if b.get("item")] + [i["id"] for i in export.get("items", [])]
    return [i for i in ids if "assets/{}/items/{}.json".format(*i.split(":", 1)) not in there]


def refused(home, jars, mod):
    """Leaves out the mods' data files Horizon refused a world for (the bridge wrote them down, see mods_folder.rs):
    a file that never loads takes the place of each. One that has changed since (a newer mod or packer) is tried again."""
    listed, kept = home / "copperbrew" / "refused.txt", home / "copperbrew" / "refused.json"
    if not listed.exists():
        return 0
    before = json.loads(kept.read_text(encoding="utf-8")) if kept.exists() else {}
    left = {}
    files = [opened(j).jar for j in jars]
    for one in listed.read_text(encoding="utf-8").splitlines():
        found = re.fullmatch(r"([a-z0-9_.-]+):([a-z0-9_./-]+)@minecraft:([a-z0-9_/]+)", one)
        if not found:
            continue
        name = f"data/{found[1]}/{found[3]}/{found[2]}.json"
        data = (mod / name).read_bytes() if (mod / name).exists() else next((z.read(name) for z in reversed(files) if name in z.NameToInfo), None)
        if data is None:
            continue
        mark = hashlib.sha1(data).hexdigest()
        if before.get(one, mark) == mark:
            left[one] = mark
            write_json(mod / name, {"neoforge:conditions": [{"type": "neoforge:false"}]})
    listed.write_text("\n".join(left), encoding="utf-8")
    kept.write_text(json.dumps(left), encoding="utf-8")
    return len(left)


def recipe_trouble(recipe, known):
    """What Horizon would refuse a recipe of Minecraft's kinds for (None: nothing), and the items it names that
    are in none of the lists here. Java leaves out such a recipe; Horizon starts no game with one."""
    strange = set()

    def item(name):
        if not isinstance(name, str) or not name:
            return "no item"
        name = name if ":" in name else "minecraft:" + name
        if name not in known:
            strange.add(name)

    def ingredient(v):
        if isinstance(v, str):
            return None if v.startswith("#") else item(v)
        if isinstance(v, list):
            return next(filter(None, map(ingredient, v)), None) if v and all(isinstance(i, str) for i in v) else "no list of items"
        if not isinstance(v, dict):
            return "no ingredient"
        kind = v.get("neoforge:ingredient_type") or v.get("type")
        if not isinstance(kind, str) or ":" not in kind or kind.startswith("minecraft:"):
            return "an ingredient of no known kind"
        if kind == "neoforge:components" and any(":" in c and not c.lstrip("!").startswith("minecraft:") for c in v.get("components", {})):
            return "a mod's own component"

    kind = recipe.get("type", "").removeprefix("minecraft:")
    if ":" in kind or kind.startswith("crafting_special_") or kind in ("crafting_decorated_pot", "crafting_dye", "crafting_imbue", "brewing"):
        return None, strange
    takes = [recipe[k] for k in ("ingredient", "input", "material", "base", "template", "addition") if k in recipe]
    if kind == "crafting_shapeless":
        takes = recipe.get("ingredients")
        if not isinstance(takes, list) or not 1 <= len(takes) <= 9:
            return "not 1 to 9 ingredients", strange
    elif kind == "crafting_shaped":
        key, pattern = recipe.get("key"), recipe.get("pattern")
        if not isinstance(key, dict) or not isinstance(pattern, list) or set("".join(map(str, pattern))) - {" "} != set(key):
            return "a pattern that does not match its key", strange
        takes = list(key.values())
    result = recipe.get("result")
    made = result if isinstance(result, str) else result.get("id") if isinstance(result, dict) else None
    trouble = next(filter(None, map(ingredient, takes)), None)
    if not trouble and kind not in ("smithing_trim", "crafting_transmute"):
        trouble = item(made) and "no result"
        if isinstance(result, dict) and not (isinstance(result.get("count", 1), int) and 1 <= result.get("count", 1) <= 99):
            trouble = trouble or "a result of not 1 to 99"
    return trouble, strange


def items_known(export, minecraft):
    with zipfile.ZipFile(minecraft) if minecraft else contextlib.nullcontext() as z:
        vanilla = {"minecraft:" + n[len("assets/minecraft/items/"):-len(".json")] for n in (z.namelist() if z else ())
                   if n.startswith("assets/minecraft/items/") and n.endswith(".json")}
    return vanilla | set(export.get("item_ids", []))


def asks_unknown(conditions):
    """Whether a recipe loads on a condition that neither Horizon knows nor the mods' Java answered: that
    is one about another mod's settings, which are not there without it."""
    if isinstance(conditions, list):
        return any(map(asks_unknown, conditions))
    if not isinstance(conditions, dict):
        return False
    kind = conditions.get("type") or conditions.get("condition")
    return isinstance(kind, str) and not kind.startswith(("neoforge:", "fabric:")) or any(map(asks_unknown, conditions.values()))


def sound_recipes(jars, mod, known):
    """Turns off the recipes Horizon would start no game with, and has it ask first whether an item
    exists that is in no list here (a mod's that is not there, or one of a newer Minecraft)."""
    names, count = {}, 0
    for jar in jars:
        with opened(jar) as z:
            names.update((n, z.read(n)) for n in z.namelist() if re.fullmatch(r"data/[^/]+/recipe/.+\.json", n))
    names.update((n, data) for n, data in mod.files.items() if re.fullmatch(r"data/[^/]+/recipe/.+\.json", n))
    for name, data in names.items():
        try:
            recipe = json.loads(data.decode("utf-8-sig"))
            trouble, strange = recipe_trouble(recipe, known)
            if asks_unknown([recipe.get("neoforge:conditions"), recipe.get("fabric:load_conditions")]):
                trouble = "a condition nothing here answers"
        except (ValueError, AttributeError, TypeError):
            continue  # no JSON at all is left out with the jar's copy
        if trouble:
            print(f"{name} left out: {trouble}")
            write_json(mod / name, {"neoforge:conditions": [{"type": "neoforge:false"}]})
        elif strange:
            write_json(mod / name, {**recipe, "neoforge:conditions": [
                *recipe.get("neoforge:conditions", []), *({"type": "neoforge:item_exists", "item": i} for i in sorted(strange))]})
        count += bool(trouble)
    return count


# Minecraft's kinds of loot table entries and the conditions a mod's own of the same name stands beside.
ENTRY_KINDS = {"item", "loot_table", "dynamic", "empty", "tag", "group", "alternatives", "sequence", "slots"}
CONDITION_KINDS = {"killed_by_player", "random_chance", "survives_explosion", "match_tool", "entity_properties", "block_state_property"}


def loot_as_known(value, place=""):
    """A loot table or item modifier without what Horizon opens no world with: a mod's own kind of entry becomes
    Minecraft's of that name, or an empty one as heavy; its own kind of number a plain one."""
    if isinstance(value, list):
        return [loot_as_known(v, place) for v in value]
    if not isinstance(value, dict):
        return value
    kind = value.get("type")
    own, name = isinstance(kind, str) and ":" in kind and not kind.startswith("minecraft:"), str(kind).split(":")[-1]
    if place == "" and own:
        value = {k: v for k, v in value.items() if k != "type"}
    elif place in ("entries", "children") and own:
        value = {**value, "type": f"minecraft:{name}"} if name in ENTRY_KINDS else {
            "type": "minecraft:empty", **{k: v for k, v in value.items() if k in ("weight", "quality")}}
    elif place in ("condition", "term", "terms") and own and name in CONDITION_KINDS:
        value = {**value, "type": f"minecraft:{name}"}
    elif place in ("rolls", "bonus_rolls", "count", "amount", "n", "p", "min", "max", "levels", "base", "duration", "damage", "value"):
        if own:
            return next((v for v in value.values() if isinstance(v, (int, float)) and not isinstance(v, bool)), 1)
        if kind is None and value.keys() == {"min", "max"}:
            value = {"type": "minecraft:uniform", **value}
        elif kind is None and "score" in value:
            value = {"type": "minecraft:score", **value}
    elif name == "set_contents" and "component" not in value:
        value = {**value, "component": "minecraft:container"}
    return {k: loot_as_known(v, k) for k, v in value.items()}


def sound_loot(jars, mod):
    """The mods' loot tables and advancements with only what Horizon knows; what a mod's own trigger
    waits for, its code in Java sees and grants."""
    names, count = {}, 0
    wanted = re.compile(r"data/[^/]+/(loot_table|item_modifier|predicate|advancement)/.+\.json")
    for jar in jars:
        with opened(jar) as z:
            names.update((n, z.read(n)) for n in z.namelist() if wanted.fullmatch(n))
    names.update((n, data) for n, data in mod.files.items() if wanted.fullmatch(n))
    for name, data in names.items():
        try:
            before = json.loads(data.decode("utf-8-sig"))
        except ValueError:
            continue
        if not isinstance(before, dict):
            continue
        if "/advancement/" in name:
            now = {**before, "criteria": {
                k: {"trigger": "minecraft:impossible"} if ":" in (t := str(c.get("trigger"))) and not t.startswith("minecraft:") else c
                for k, c in (before.get("criteria") or {}).items()}}
            if not now["criteria"]:
                now = {"neoforge:conditions": [{"type": "neoforge:false"}]}
        else:
            conditions = {k: v for k, v in before.items() if k.endswith("conditions")}
            now = {**loot_as_known({k: v for k, v in before.items() if k not in conditions}, "" if "/loot_table/" in name else "modifier"), **conditions}
        if now != before:
            write_json(mod / name, now)
            count += 1
    return count


def known_attributes(jars, mod):
    """Leaves out a dimension's or biome's settings that are not Minecraft's (NeoForge's own skies and clouds,
    drawn by the mods' code): Horizon opens no world with one."""
    names, count = {}, 0
    wanted = re.compile(r"(data/copperbrew_bridge/datapacks/[^/]+/)?data/[^/]+/(dimension_type|worldgen/biome|timeline)/.+\.json")
    for jar in jars:
        with opened(jar) as z:
            names.update((n, z.read(n)) for n in z.namelist() if wanted.fullmatch(n))
    names.update((n, data) for n, data in mod.files.items() if wanted.fullmatch(n))
    for name, data in names.items():
        try:
            one = json.loads(data.decode("utf-8-sig"))
            kept = {k: v for place in ("attributes", "tracks") for k, v in one.get(place, {}).items() if k.startswith("minecraft:") or ":" not in k}
        except (ValueError, AttributeError):
            continue
        if len(kept) < sum(len(one.get(place, {})) for place in ("attributes", "tracks")):
            write_json(mod / name, {k: {i: kept[i] for i in v if i in kept} if k in ("attributes", "tracks") else v for k, v in one.items()})
            count += 1
    return count


def forgiving_tags(jars, mod):
    """The mods' tag files with every entry that is not Minecraft's made optional. Horizon drops a whole
    tag for one entry it does not know (a mod's entity in minecraft:arrows), and with it every tag
    naming that one; on Java each entry is there, so optional means the same."""
    tags = {}
    for jar in jars:
        with opened(jar) as z:
            for name in z.namelist():
                if not re.fullmatch(r"data/[^/]+/tags/.+\.json", name) or (mod / name).exists():
                    continue
                try:
                    tag = json.loads(z.read(name).decode("utf-8-sig"))
                    values = [v if isinstance(v, dict) and "required" in v or entry.startswith(("minecraft:", "#minecraft:")) or ":" not in entry
                              else {"id": entry, "required": False}
                              for v in tag.get("values", []) for entry in [v if isinstance(v, str) else v["id"]]]
                except (ValueError, KeyError, AttributeError):
                    continue  # Horizon says what is wrong with it
                # The mods' files of one tag add up, as here one file has to hold them all.
                before = tags.get(name)
                if before and not tag.get("replace"):
                    tag = {**tag, "replace": before.get("replace", False), "remove": before.get("remove", []) + tag.get("remove", [])}
                    values = before["values"] + values
                tags[name] = {**tag, "values": values}
    for name, tag in tags.items():
        write_json(mod / name, tag)
    return len(tags)


KIND_LIST = re.compile(r"\btype\s*=\s*(!?)\s*#([\w.:/-]+)")


OWN_SCORE = re.compile(r"\b(if|unless) score @s ([\w.+-]+) matches ([\d.-]+)(?=\s|$)", re.ASCII)


def own_scores(text):
    """`if score @s x matches 1..` as the selector option saying the same: Horizon reads the first by
    going through the whole scoreboard (60 microseconds an entity, against 2)."""
    return OWN_SCORE.sub(r"\1 entity @s[scores={\2=\3}]", text)


RESETS = re.compile(r"(?:^[ \t]*scoreboard players reset @s [\w.+-]+[ \t]*\n(?:[ \t]*(?:#.*)?\n)*){8,}", re.M | re.ASCII)
SCORED = re.compile(r"^(\s*execute )(.*?)(as @e\[((?:[^\[\]{}\n]|\{[^{}\n]*\})*)\](?: at @s)? (if|unless) entity @s\[(scores=\{([\w.+-]+)=[\d.-]+\})\] .*)$", re.M | re.ASCII)


def fewer_commands(text, write):
    """The same with fewer commands run, each of which costs Horizon some 40 microseconds. A long run of
    `scoreboard players reset @s x` (statistics cleared every tick) is gone through only where one of them is set. Of
    `as @e[...] if entity @s[scores=...]` only those are looked at, a score being quick to ask for in `@e[]`; for `unless`
    all are, but only when there are fewer with such a score than in all.
    `write(kind, ending, text)` keeps a file of the bridge's own and gives its id."""
    def once(m):
        terms = [{"type": "minecraft:entity_scores", "entity": "this", "scores": {objective: {}}}
                 for objective in dict.fromkeys(re.findall(r"^\s*scoreboard players reset @s (\S+)", m[0], re.M))]
        some = write("predicate", "json", json.dumps({"type": "minecraft:any_of", "terms": terms}))
        return f"execute if predicate {some} run function {write('function', 'mcfunction', m[0])}\n"

    def sooner(m):
        start, before, line, which, sense, scores, objective = m.groups()
        if "scores=" in which:
            return m[0]
        scored = f"@e[{scores}{',' if which else ''}{which}]"
        if sense == "if":
            return f"{start}{before}{line.replace(f'@e[{which}]', scored, 1)}"
        # The counts are kept in the pack's own objective; where that cannot be, the line runs as it did.
        both = "".join(f"execute store result score #copperbrew.{name} {objective} if entity {who}\n"
                       for name, who in (("all", f"@e[{which}]"), ("scored", scored)))
        both += f"execute unless score #copperbrew.all {objective} = #copperbrew.scored {objective} {line}\n"
        return f"{start}{before}run function {write('function', 'mcfunction', both)}"
    return SCORED.sub(sooner, RESETS.sub(once, text))


EACH_ENTITY = re.compile(r"^(\s*)execute (as @e(\[(?:[^\[\]{}]|\{[^{}]*\})*\])?) (at @s )?(?!\s)", re.M)
NEARBY = re.compile(r"[\[,]\s*(distance|d?[xyz]|limit|sort)\s*=")
PLACED = re.compile(r"[~^]|\b(distance|sort|d[xyz])\s*=|[\[,]\s*[xyz]\s*=|@[pn]\b|\b(summon|positioned|anchored|facing|rotated)\b|function #")
CALLED = re.compile(r"\bfunction ([\w.-]+):([\w./-]+)")


def in_each_dimension(text, functions):
    """`execute as @e[...]` begun once in each dimension with players, from the one the bridge tags there: Horizon
    finds the entities of every dimension, as Java does, but cannot act on one outside the command's own (nor
    move to it, `at @s`). A line whose commands ask where they run, and does not say `at @s`, is left as it is."""
    def placed(body, seen):
        if PLACED.search(body):
            return True
        called = {f"data/{ns}/function/{path}.mcfunction" for ns, path in CALLED.findall(body)} - seen
        seen |= called
        return any(name not in functions or placed(functions[name], seen) for name in called)

    def each(m):
        end = text.find("\n", m.end())
        rest = text[m.end():end if end >= 0 else len(text)]
        if m[3] and NEARBY.search(m[3]) or not m[4] and placed(rest, set()):
            return m[0]
        # `distance`: those of that dimension alone. The others would come up every tick, and nothing done to them.
        who = m[2].replace("@e[", "@e[distance=0..,", 1) if m[3] else m[2] + "[distance=0..]"
        return f"{m[1]}execute at @a[tag=copperbrew.first] {who} at @s "
    return EACH_ENTITY.sub(each, text)


# Entities Horizon tells no mod about when they appear.
UNTOLD = {f"minecraft:{kind}" for kind in ("marker", "interaction", "block_display", "item_display", "text_display")}


def kind_lists(jars, mod, minecraft=None, kinds=None):
    """`type=#list` in the mods' functions as a tag that the bridge gives every entity of the list as it
    appears (`kinds`, read in horizon-bridge/src/kinds.rs), or as a predicate for a list with kinds not known here.
    Horizon finds a list by opening a file under data/minecraft for every entity asked: slow, and a mod's
    list never matches; for a predicate it writes out all of the entity's data first."""
    game = opened(minecraft).jar if minecraft else None
    vanilla = game.NameToInfo if minecraft else {}
    tagged = {}
    others = {}

    def members(tag, seen):
        """The kinds in a list, those of the lists in it too; `None` in it for one not known here."""
        ns, _, path = tag.rpartition(":")
        name = f"data/{ns or 'minecraft'}/tags/entity_type/{path}.json"
        if name in seen:
            return set()
        seen.add(name)
        out = set()
        found = [json.loads(game.read(name))] if name in vanilla else []
        found += [json.loads((mod / name).read_text(encoding="utf-8"))] if (mod / name).exists() else []
        for value in (v for one in found for v in one["values"]):
            value = value if isinstance(value, str) else value["id"]
            out |= members(value[1:], seen) if value.startswith("#") else {value if ":" in value else f"minecraft:{value}"}
        return out if found else {None}

    def asked(m):
        ns, _, path = m[2].rpartition(":")
        ns = ns or "minecraft"
        tag = f"data/{ns}/tags/entity_type/{path}.json"
        if tag not in vanilla and not (mod / tag).exists():
            return m[0]  # no such list: nothing is in it here either
        if (all_of := members(f"{ns}:{path}", set())).isdisjoint({None} | UNTOLD):
            mark = f"copperbrew.{ns}.{path}".replace("/", ".")
            for kind in all_of:
                tagged.setdefault(kind, set()).add(mark)
            return f"tag={m[1]}{mark}"
        if None not in all_of:
            mark = f"copperbrew.{ns}.{path}".replace("/", ".")
            if m[1]:
                for kind in all_of - UNTOLD:
                    tagged.setdefault(kind, set()).add(mark)
                return ",".join([f"tag=!{mark}", *(f"type=!{kind}" for kind in sorted(all_of & UNTOLD))])
            # The others are marked instead, and those nobody marks are named.
            others[f"{mark}.not"] = sorted(all_of)
            return ",".join([f"tag=!{mark}.not", *(f"type=!{kind}" for kind in sorted(UNTOLD - all_of))])
        write_json(mod / "data" / "copperbrew_bridge" / "predicate" / "kind" / ns / f"{path}.json",
                   {"type": "minecraft:entity_properties", "entity": "this", "predicate": {"minecraft:entity_type": f"#{ns}:{path}"}})
        return f"predicate={m[1]}copperbrew_bridge:kind/{ns}/{path}"

    functions = {}
    for jar in jars:
        with opened(jar) as z:
            for name in z.namelist():
                if re.fullmatch(r"data/[^/]+/function/.+\.mcfunction", name):
                    functions.setdefault(name, z.read(name).decode("utf-8", "replace").replace("\r\n", "\n"))
    def write(kind, ending, text):
        name = f"made/{hashlib.sha1(text.encode()).hexdigest()[:16]}"
        path = mod / "data" / "copperbrew_bridge" / kind / f"{name}.{ending}"
        path.write_bytes(text.encode())
        return f"copperbrew_bridge:{name}"

    count = 0
    for name, text in functions.items():
        if (mod / name).exists():
            continue
        changed = fewer_commands(in_each_dimension(own_scores(KIND_LIST.sub(asked, text)), functions), write)
        if changed != text:
            (mod / name).write_bytes(changed.encode())
            count += 1
    if kinds:
        kinds.write_text(json.dumps({"in": {kind: sorted(marks) for kind, marks in sorted(tagged.items())}, "out": others}), encoding="utf-8")
    return count


def loader_models(export, jars, mod):
    """The mod loader's own model files (neoforge:item/default, the parent of many mods' item
    models), which come with the loader on Java. Horizon takes files only in a mod's own
    namespaces, so each is copied under the bridge's (copperbrew_bridge:loader/neoforge/item/default)
    and the mods' models naming one as parent get a copy naming that instead. On Java a model
    loader gives these files their shape; a copy with no shape (no elements) and no parent gets
    vanilla's flat item model as parent, so an item using it is drawn from its layer textures."""
    models = export.get("loader_models", {})
    if not models:
        return 0

    def moved(name):
        ns, path = name.split(":", 1)
        return f"copperbrew_bridge:loader/{ns}/{path}"

    def reparent(model):
        parent = model.get("parent") if isinstance(model, dict) else None
        if isinstance(parent, str) and parent in models:
            return dict(model, parent=moved(parent))
        return None

    count = 0
    for name, model in models.items():
        ns, path = name.split(":", 1)
        model = reparent(model) or model
        if isinstance(model, dict) and "elements" not in model and "parent" not in model and path.startswith("item/"):
            model = dict(model, parent="minecraft:item/handheld" if "tool" in path else "minecraft:item/generated")
        write_json(mod / "assets" / "copperbrew_bridge" / "models" / "loader" / ns / f"{path}.json", model)
        count += 1
    data = JarData(jars)
    for z in data.jars:
        for name in z.namelist():
            parts = name.split("/")
            if len(parts) < 4 or parts[0] != "assets" or parts[2] != "models" or not name.endswith(".json"):
                continue
            copy = mod / name
            try:
                model = json.loads(copy.read_text(encoding="utf-8")) if copy.exists() else data.read(name)
            except ValueError:
                continue
            changed = reparent(model)
            if changed is not None:
                write_json(copy, changed)
                count += 1
    return count


def crafting_recipes(export, jars, mod):
    """The mods' own kinds of crafting table recipe: each file gains its recipe's id, by which the
    bridge's recipe kind (horizon-bridge/src/crafting.rs) asks the mods' code about it."""
    count = 0
    for jar in jars:
        with opened(jar) as z:
            names = set(z.namelist())
            for recipe in export.get("crafting_recipes", {}):
                ns, path = recipe.split(":", 1)
                name = f"data/{ns}/recipe/{path}.json"
                if name in names:
                    written = mod / name  # with its conditions answered, if they were
                    text = written.read_text(encoding="utf-8") if written.exists() else z.read(name).decode("utf-8-sig")
                    write_json(written, {**json.loads(text), "copperbrew:id": recipe})
                    count += 1
    return count


# The files Horizon reads from data packs only, whichever namespace they are in.
PACK_ONLY = re.compile(r"data/[^/]+/(damage_type|worldgen/(density_function|noise|noise_settings|material_rule|material_condition|block_state_provider))/")


def without_unknown_kinds(files):
    """Leaves out the terrain files made with a mod's own kind of formula or surface rule, and those
    built on them: Horizon opens no world while one it does not know is there.
    shortcut: vanilla's file or none stands in, until the bridge answers those kinds with the mods' code."""
    def strings(value, key=None):
        if isinstance(value, dict):
            for k, v in value.items():
                yield from strings(v, k)
        elif isinstance(value, list):
            for v in value:
                yield from strings(v, key)
        elif isinstance(value, str) and ":" in value:
            yield key, value
    inside = {name: set(strings(json.loads(data.decode("utf-8-sig")))) for name, data in files.items()
              if PACK_ONLY.match(name) and "/worldgen/" in name and name.endswith(".json")}
    out, gone = set(), set()
    while True:
        found = {name for name, values in inside.items() if name not in out and any(
            v in gone or k == "type" and not v.startswith("minecraft:") for k, v in values)}
        if not found:
            return {name: data for name, data in files.items() if name not in out}, sorted(out)
        out |= found
        for name in found:
            _, ns, _, _, path = name.split("/", 4)
            if ns != "minecraft":  # vanilla's own stands in for that one
                gone.add(f"{ns}:{path[:-5]}")


def everywhere(exports):
    """A feature by old code is listed for vanilla's biomes only: the plains' one goes for the other mods' overworld biomes too."""
    wild = [{b["id"] for b in e.get("wild_biomes", [])} for e in exports]
    others = {p["biome"] for e in exports for r in e.get("biome_regions", []) if r["dimension"] == "minecraft:overworld"
              for p in r["points"] if not p["biome"].startswith("minecraft:")}
    for e, own in zip(exports, wild):
        for feature in e.get("code_features", []):
            if "minecraft:plains" in feature["biomes"]:
                feature["biomes"] += sorted((others | set().union(*wild)) - own - set(feature["biomes"]))


def wild_region(biomes, layout):
    """Vanilla's layout of the overworld with an old engine's biomes in it: each gets the climates nearest its own, up to
    the share of the land its game gives it; rivers, shores, caves and what is left stay vanilla's. TerraBlender's way."""
    def middle(p, what):
        return sum(p["parameters"][what]) / 2 if isinstance(p["parameters"][what], list) else p["parameters"][what]

    def step(value, limits):
        return sum(value > limit for limit in limits)
    cells, size = {}, {}
    for i, p in enumerate(layout):
        name, land = p["biome"].split(":")[1], middle(p, "continentalness")
        if middle(p, "depth") not in (0, 1) and abs(middle(p, "depth")) > 0.1 or any(w in name for w in ("river", "beach", "shore", "mushroom")):
            continue
        warm = step(middle(p, "temperature"), (-0.45, -0.15, 0.2, 0.55))
        if land < -0.19:
            cell = ("sea", warm, land < -0.455)
        else:
            cell = ("land", warm, step(middle(p, "humidity"), (-0.35, -0.1, 0.1, 0.3)),
                    step(-middle(p, "erosion"), (-0.45, 0.375)), middle(p, "weirdness") > 0)
        cells.setdefault(cell, []).append(i)
        volume = 1
        for what in ("temperature", "humidity", "continentalness", "erosion", "weirdness"):
            span = p["parameters"][what]
            volume *= max(0.01, span[1] - span[0]) if isinstance(span, list) else 0.01
        size[cell] = size.get(cell, 0) + volume

    def distance(biome, cell):
        warm = abs(step(biome["temperature"], (0.15, 0.5, 0.9, 1.3)) - cell[1])
        if (biome["height"] < -0.5) != (cell[0] == "sea"):
            return 99
        if cell[0] == "sea":
            return 2 * warm + ((biome["height"] < -1.2) != cell[2])
        return (2 * warm + abs(min(4, round(biome["downfall"] * 4)) - cell[2])
                + 1.5 * abs(step(biome["height"], (0.15, 0.6)) - cell[3]))
    free, land = dict(size), sum(size.values())
    wants = {b["id"]: b["share"] * land for b in biomes}
    chosen = {}

    def take(biome, farthest):
        near = min(free, key=lambda cell: (distance(biome, cell), -free[cell], cell), default=None)
        if near is None or distance(biome, near) > farthest:
            return False
        chosen[near] = biome["id"]
        wants[biome["id"]] -= free.pop(near)
        return True
    for biome in sorted(biomes, key=lambda b: (-b["share"], b["id"])):
        take(biome, 50)
    left = list(biomes)
    while left:
        most = max(left, key=lambda b: (wants[b["id"]], b["id"]))
        if wants[most["id"]] <= 0 or not take(most, 5):
            left.remove(most)
    named = {i: biome for cell, biome in chosen.items() for i in cells[cell]}

    def pair(v):
        return v if isinstance(v, list) else [v, v]
    return [{"biome": named.get(i, p["biome"]), "offset": p["parameters"].get("offset", 0.0),
             **{k: pair(v) for k, v in p["parameters"].items() if k != "offset"}} for i, p in enumerate(layout)]


def wild_biomes(exports, export, jars, mod, minecraft):
    """The biomes old mods add to the overworld: a region of the layout for each engine's, what every biome of 26.3
    has (caves, ores, vanilla's animals and monsters) in their files, and their ground in the surface rules."""
    layout = next((e["vanilla_layout"] for e in exports if e.get("vanilla_layout")), None)  # each newer front end has one
    if not layout or not minecraft or not any(e.get("wild_biomes") for e in exports):
        return 0
    data, vanilla = JarData(jars), JarData([minecraft])
    grounds, count, pack = {}, 0, mod / "data" / "copperbrew_bridge" / "datapacks" / "vanilla_changes"
    for i, e in enumerate(exports):
        kept = []
        for biome in e.get("wild_biomes", []):
            ns, path = biome["id"].split(":", 1)
            name = f"data/{ns}/worldgen/biome/{path}.json"
            own = json.loads((mod / name).read_text()) if (mod / name).exists() else data.read(name)
            if own is None:
                continue
            kept.append(biome)
            like = vanilla.read("data/minecraft/worldgen/biome/{}.json".format(
                "ocean" if biome["height"] < -0.5 else "snowy_plains" if biome["temperature"] < 0.15 else "plains"))
            own["carvers"] = like["carvers"]
            extra = own.get("features", [])
            own["features"] = [[] if step == 9 else features for step, features in enumerate(like["features"])]  # the mod's own plants
            for step, features in enumerate(extra):
                own["features"][step] += [f for f in features if f not in own["features"][step]]
            spawns = "minecraft:gameplay/natural_mob_spawns"
            theirs = own.setdefault("attributes", {}).get(spawns, {}).get("argument", {}).get("spawns_by_category", {})
            own["attributes"][spawns] = like["attributes"][spawns]
            for kind, more in theirs.items():
                own["attributes"][spawns]["argument"]["spawns_by_category"].setdefault(kind, []).extend(more)
            write_json(mod / name, own)
            grounds.setdefault((biome["top"], biome["filler"]), []).append(biome["id"])
        if kept:
            export.setdefault("biome_regions", []).append(
                {"id": f"copperbrew:wild{i}", "dimension": "minecraft:overworld", "weight": 10, "points": wild_region(kept, layout)})
            count += len(kept)
    tag = mod / "data" / "minecraft" / "tags" / "worldgen" / "biome" / "is_overworld.json"
    listed = json.loads(tag.read_text()) if tag.exists() else {"values": []}
    listed["values"] += sorted(b for ids in grounds.values() for b in ids)
    write_json(tag, listed)

    def block(state):
        name, _, rest = state.partition("[")
        if rest:
            return {"type": "minecraft:block", "result_state": {"id": name, "properties": dict(p.split("=") for p in rest[:-1].split(","))}}
        return {"type": "minecraft:block", "result_state": name}

    def when(condition, then):
        return {"type": "minecraft:condition", "if_true": condition, "then_run": then}
    name = "data/minecraft/worldgen/material_rule/overworld/surface.json"
    before = json.loads((pack / name).read_text()) if (pack / name).exists() else vanilla.read(name)
    write_json(pack / name, {"type": "minecraft:sequence", "sequence": [
        when({"type": "minecraft:biome", "biome_is": ids}, {"type": "minecraft:sequence", "sequence": [
            when("minecraft:on_floor", {"type": "minecraft:sequence", "sequence": [when("minecraft:not_underwater", block(top)), block(filler)]}),
            when("minecraft:under_floor", block(filler))]})
        for (top, filler), ids in sorted(grounds.items())] + [before]})
    if not (pack / "pack.mcmeta").exists():
        write_json(pack / "pack.mcmeta", {"pack": {"description": "What the mods change of vanilla", "min_format": 121, "max_format": 121}})
    return count


def layouts_beside_regions(export, mod):
    """Horizon lays regions over vanilla's own layout only: one a mod replaced becomes a region like the others,
    each twenty times as common as vanilla's, which stays (at 10) and so is hardly met."""
    regions = export.get("biome_regions", [])
    for of, source in export.get("biome_layouts", {}).items():
        dimension = {"minecraft:nether": "minecraft:the_nether"}.get(of, of)
        beside = [r for r in regions if r["dimension"] in (of, dimension)]
        file = f"data/copperbrew_bridge/datapacks/vanilla_changes/data/minecraft/dimension/{dimension.split(':')[1]}.json"
        if not beside or file not in mod.files:
            continue
        del mod.files[file]
        regions.append({"id": f"copperbrew:layout_{of.split(':')[1]}", "dimension": beside[0]["dimension"], "weight": 10, "points": [
            {"biome": p["biome"], "offset": p["parameters"].get("offset", 0.0),
             **{k: v if isinstance(v, list) else [v, v] for k, v in p["parameters"].items() if k != "offset"}} for p in source["biomes"]]})
        for r in regions:
            if r["dimension"] == beside[0]["dimension"]:
                r["weight"] = min(1000, r["weight"] * 20)


def whole_terrain(files, overworld):
    """Dimension files as 26.3 has them where the old ones say less or say it elsewhere: the rule for the surface
    in a file of its own, heights, and terrain settings from before noise routers (1.17 and older), which take
    the shape of `overworld` (vanilla's settings), or of nothing where the mod's ground is air."""
    for name in list(files):
        if m := re.match(r"data/([^/]+)/dimension_type/", name):
            kind = json.loads(files[name])
            if "height" not in kind:
                kind.update(min_y=0, height=kind.get("logical_height", 256))
            kind.setdefault("monster_spawn_block_light_limit", 0)
            kind.setdefault("monster_spawn_light_level", {"type": "minecraft:uniform", "min_inclusive": 0, "max_inclusive": 7})
            if not kind.get("infiniburn", "#minecraft:infiniburn_overworld").startswith("#"):
                kind["infiniburn"] = "#" + kind["infiniburn"]
            files[name] = json.dumps(kind).encode()
        elif m := re.match(r"data/([^/]+)/worldgen/noise_settings/(.+)\.json$", name):
            settings = json.loads(files[name])
            rule = settings.get("material_rule", settings.pop("surface_rule", None))
            if "noise_router" not in settings:
                empty = settings.get("default_block") == "minecraft:air"
                router = {k: 0.0 for k in overworld["noise_router"]} if empty else overworld["noise_router"]
                settings = {**overworld, "noise_router": router, "spawn_target": [],
                            "noise": {"min_y": 0, "height": settings.get("noise", {}).get("height", 256)},
                            **{k: settings[k] for k in ("sea_level", "disable_mob_generation", "default_block", "default_fluid") if k in settings}}
                rule = rule or {"type": "minecraft:block", "result_state": settings["default_block"]}
            if isinstance(rule, dict):
                settings["material_rule"] = f"{m[1]}:{m[2]}_surface"
                files[f"data/{m[1]}/worldgen/material_rule/{m[2]}_surface.json"] = json.dumps(rule).encode()
            files[name] = json.dumps(settings).encode()


def vanilla_changes(export, jars, mod, minecraft=None):
    """The mods' own versions of vanilla's data files (biomes, terrain, loot, recipes) and what their terrain
    is made of. Horizon reads those from data packs only, so they become one the bridge supplies, always
    on (`add_pack_finders`). For one its mod switches off, vanilla's own (from the jar `minecraft`) goes in."""
    vanilla = opened(minecraft).jar if minecraft else None
    pack = mod / "data" / "copperbrew_bridge" / "datapacks" / "vanilla_changes"
    files = {}
    for jar in jars:
        with opened(jar) as z:
            for name in z.namelist():
                changes = name.startswith("data/minecraft/") and "/tags/" not in name
                if (changes or PACK_ONLY.match(name)) and name.endswith((".json", ".nbt", ".mcfunction")):
                    copy = mod / name  # answered or rewritten above
                    data = copy.read_bytes() if copy.exists() else z.read(name)
                    if name.endswith(".json"):
                        try:
                            if json.loads(data.decode("utf-8-sig")).get("neoforge:conditions") == [{"type": "neoforge:false"}]:
                                if name in files:
                                    continue  # another mod's stands
                                if vanilla and name in vanilla.NameToInfo:
                                    data = vanilla.read(name)
                        except (ValueError, AttributeError):
                            continue  # broken in the jar: Java leaves it out too
                    files[name] = data
    for name in [n for n in mod.files if n.startswith("data/minecraft/") and not n.startswith("data/minecraft/tags/")]:
        del mod.files[name]  # Horizon refuses the whole mod for one outside a data pack
    # A biome layout the mods' code made, in the dimension's own file.
    for of, source in export.get("biome_layouts", {}).items():
        dimension = {"minecraft:nether": "minecraft:the_nether"}.get(of, of)
        files[f"data/minecraft/dimension/{dimension.split(':')[1]}.json"] = json.dumps({
            "type": dimension, "generator": {"type": "minecraft:noise", "settings": of,
                                             "biome_source": {"type": "minecraft:multi_noise", **source}}}).encode()
    # The dimensions Horizon makes from data alone, with their kinds of dimension.
    data = JarData(jars)
    for d in set(export.get("dimensions", [])) - {d["id"] for d in export.get("bridge_dimensions", [])}:
        ns, path = d.split(":", 1)
        stem = data.read(f"data/{ns}/dimension/{path}.json")
        if not isinstance(stem, dict):
            continue
        files[f"data/{ns}/dimension/{path}.json"] = json.dumps(stem).encode()
        kind = stem.get("type")
        if isinstance(kind, str) and namespace(kind) != "minecraft":
            kns, kpath = kind.split(":", 1)
            if of := data.read(f"data/{kns}/dimension_type/{kpath}.json"):
                files[f"data/{kns}/dimension_type/{kpath}.json"] = json.dumps(of).encode()
    if vanilla:
        whole_terrain(files, json.loads(vanilla.read("data/minecraft/worldgen/noise_settings/overworld.json")))
    files, unknown = without_unknown_kinds(files)
    for name in [n for n in files if re.match(r"data/[^/]+/dimension/", n)]:  # over terrain just left out
        settings = json.loads(files[name]).get("generator", {}).get("settings")
        if isinstance(settings, str) and namespace(settings) != "minecraft":
            if "data/{}/worldgen/noise_settings/{}.json".format(*settings.split(":", 1)) not in files:
                unknown.append(name)
                del files[name]
    if unknown:
        export.setdefault("warnings", []).append(
            f"{len(unknown)} terrain files use a mod's own kinds and are left out: " + ", ".join(unknown[:8]))
    if files:
        write_json(pack / "pack.mcmeta", {"pack": {"description": "What the mods change of vanilla", "min_format": 121, "max_format": 121}})
    for name, data in files.items():
        (pack / name).write_bytes(data)
    return len(files)


SIDES = (None, "down", "up", "north", "south", "west", "east")
FACE = struct.Struct("<20fiHBB")


def packed_faces(quads, textures):
    """A baked model's faces as `quad` in horizon-bridge/src/baked.rs reads them, 88 bytes each: corners and
    texture coordinates, tint, texture number, side, shaded. Those drawn twice, or too small to see, are left out."""
    out, pack = {}, FACE.pack
    for texture, side, tint, shaded, *at in quads:
        x, y, z = at[0:12:3], at[1:12:3], at[2:12:3]
        if max(x) - min(x) >= 0.004 or max(y) - min(y) >= 0.004 or max(z) - min(z) >= 0.004:
            out[pack(*at, tint, textures.index(texture), SIDES.index(side), bool(shaded))] = None
    return b"".join(out)


def baked_models(exports, mod, faces):
    """The models whose shape a mod's own code makes, as Java baked them: each a model file of the
    bridge's loader (horizon-bridge/src/baked.rs) saying where in the file `faces` its own are, the block
    state files and item definitions that lead to it rewritten to name it."""
    count, every = 0, bytearray()
    pictures, place = {}, mod / "assets" / "copperbrew_bridge" / "optifine" / "ctm" / "joined"
    for i, baked in enumerate(export.get("baked_models", {}) for export in exports):
        def name(number):
            return f"copperbrew_bridge:baked/{i}/{number}"

        for number, model in enumerate(baked.get("models", [])):
            textures = [t for t in model["textures"] if t != "particle"]
            own = packed_faces(model.pop("quads"), textures)
            model["textures"] = {f"t{textures.index(t)}" if t in textures else t: sprite for t, sprite in model["textures"].items()}
            write_json(mod / "assets" / "copperbrew_bridge" / "models" / "baked" / str(i) / f"{number}.json",
                       {"loader": "copperbrew_bridge:baked", "faces": f"{len(every)} {len(own)} {zlib.crc32(own)}", **model})
            every += own
        for block, states in baked.get("blocks", {}).items():
            ns, path = block.split(":", 1)
            write_json(mod / "assets" / ns / "blockstates" / f"{path}.json",
                       {"variants": {state: {"model": name(number)} for state, number in states.items()}})
            count += 1
        for item, drawn in baked.get("items", {}).items():
            ns, path = item.split(":", 1)
            file = mod / "assets" / ns / "items" / f"{path}.json"  # java_item_models wrote it: it names mod code
            definition = json.loads(file.read_text(encoding="utf-8")) if file.exists() else {}
            if drawn.get("flat") and definition.get("model", {}).get("model", {}).get("type") == "copperbrew:java":
                # Drawn live from its sprites; so where those are not enough (a bucket's fluid, cut out by a mask).
                definition["model"]["model"].update(fallback=name(drawn["model"]), tints=drawn["tints"])
                write_json(file, definition)
                count += 1
                continue
            definition["model"] = {"type": "minecraft:model", "model": name(drawn["model"]),
                                   "tints": [{"type": "minecraft:constant", "value": tint} for tint in drawn["tints"]]}
            write_json(file, definition)
            count += 1
        # The whole faces that look different beside their own kind: Horizon draws OptiFine's connected textures.
        for look, joined in baked.get("joined", {}).items():
            numbers = [pictures.setdefault(tile, len(pictures)) for tile in joined["tiles"]]
            whole = "".join(f"ctm.{case}={at}\n" for case, at in joined["whole"].items())
            (mod / "assets" / "copperbrew_bridge" / "textures" / "block" / "joined" / f"{look}.png").write_bytes(base64.b64decode(joined["tiles"][0]))
            (place / f"{look}.properties").write_bytes(f"matchTiles=copperbrew_bridge:block/joined/{look}\nmethod=ctm_compact\ntiles={' '.join(map(str, numbers))}\nconnect={joined['connect']}\n{whole}".encode())
    for tile, n in pictures.items():
        (place / f"{n}.png").write_bytes(base64.b64decode(tile))
    faces.write_bytes(every)
    return count


def install_bridge(home, target, export, groups):  # noqa: C901
    """Writes the bridge's settings (copperbrew/bridge_config.json) for this instance, and turns it on."""
    work = home / "copperbrew"
    work.mkdir(exist_ok=True)
    block_items = sorted([b["id"] for b in export.get("blocks", []) if b.get("item")]
                         + [i["id"] for i in export.get("items", []) if "block" in i])
    items = {*block_items, *(i["id"] for i in export.get("items", []))}
    blocks = sorted(b["id"] for b in export.get("blocks", []))
    own_behaviour = sorted(b["id"] for b in export.get("blocks", []) if b.get("java_own_behaviour"))
    # Blocks whose code does nothing when a neighbour changes, or when their looks are worked out: Java is not asked.
    deaf = {of: sorted(b["id"] for b in export.get("blocks", []) if b.get("java_" + of) is False) for of in ("neighbour", "shape")}
    portal_blocks = sorted(b["id"] for b in export.get("blocks", []) if b.get("java_portal"))
    block_entity_blocks = sorted(b["id"] for b in export.get("blocks", []) if b.get("java_block_entity"))
    # The mods' biome regions (TerraBlender's, collected by the export): large, so in a file the
    # bridge reads at startup rather than in the compiled config.
    regions = export.get("biome_regions", [])
    (work / "biome_regions.json").write_text(json.dumps(regions), encoding="utf-8")
    # Every block's property names, so the bridge can name the states world generation hands it.
    (work / "block_properties.json").write_text(json.dumps(export.get("block_properties", {})), encoding="utf-8")
    # The mods' blocks' tint sources (grass, foliage, a fixed colour...), as the mods registered them.
    (work / "block_tints.json").write_text(json.dumps(export.get("block_tints", {})), encoding="utf-8")
    # What each of the mods' plants may stand on, for world generation.
    (work / "plant_grounds.json").write_text(json.dumps(export.get("plant_grounds", {})), encoding="utf-8")
    # The mods' creatures' models (their own renderers' baked parts), drawn by the bridge.
    (work / "creature_models.json").write_text(json.dumps(export.get("creature_models", {})), encoding="utf-8")
    # The mods' own ingredient kinds, with the items each matches (Horizon asks the bridge).
    (work / "custom_ingredients.json").write_text(json.dumps(export.get("custom_ingredients", [])), encoding="utf-8")
    # Every item's id: the bridge names the items of a crafting grid by them.
    (work / "item_ids.json").write_text(json.dumps(sorted(set(export.get("item_ids", [])))), encoding="utf-8")
    # The item textures given a flat model, which the bridge draws the mods' item models with.
    (work / "item_sprites.json").write_text(json.dumps(export.get("item_sprites", [])), encoding="utf-8")
    config = json.dumps({"command": groups[0]["command"], "dir": str(work), "placed_by": block_items, "blocks": blocks,
                         # Several loaders: one Java process group each, and what each one's mods own.
                         "groups": groups if len(groups) > 1 else [],
                         "own_behaviour": own_behaviour,
                         "deaf": deaf,
                         "fluids": [{"fluid": b["id"], "still": b["fluid"]["still"], "flowing": b["fluid"]["flowing"]}
                                    for b in export.get("blocks", []) if b.get("fluid")],
                         "portal_blocks": portal_blocks,
                         "block_entity_blocks": block_entity_blocks,
                         "java_dimensions": export.get("bridge_dimensions", []),
                         "dimensions": export.get("dimensions", []),
                         "java_structures": export.get("bridge_structures", []),
                         "creatures": sorted(c["id"] for c in export.get("creatures", [])),
                         "item_actions": {k: v for k, v in export.get("item_actions", {}).items() if k in items},
                         "keys": export.get("keys", []),
                         "crafting_kinds": sorted(set(export.get("crafting_recipes", {}).values())),
                         "biome_regions": "biome_regions.json", "block_properties": "block_properties.json",
                         "block_tints": "block_tints.json", "plant_grounds": "plant_grounds.json",
                         "creature_models": "creature_models.json",
                         "custom_ingredients": "custom_ingredients.json",
                         "item_ids": "item_ids.json",
                         "item_sprites": "item_sprites.json"},
                        indent=2)
    (work / "bridge_config.json").write_text(config, encoding="utf-8")
    enable(home, "copperbrew_bridge")
    print(f"{target}: native bridge, {len(block_items)} block items run their block's own placement code")


def without_twice(exports):
    """The exports without what a later one has of a mod an earlier one has too (the mod for a newer Minecraft,
    kept in the older one for the mods that need it there): one game has each id once."""
    had = {"minecraft", "c"}
    for export in exports:
        twice = had & set(export.get("namespaces", [])) - {"minecraft", "c"}
        ours = lambda name: not (isinstance(name, str) and ":" in name and name.split(":")[0].lstrip("#") in twice)

        def left(value):
            if isinstance(value, dict):
                return {k: [x for x in v if ours(x)] if isinstance(v, list) else v for k, v in value.items() if ours(k)}
            if isinstance(value, list):
                return [v for v in value if ours(v.get("id") if isinstance(v, dict) else v)]
            return value
        if twice:
            for key in export:
                export[key] = left(export[key])
            for kind in ("blocks", "items"):
                if kind in export.get("baked_models", {}):
                    export["baked_models"][kind] = left(export["baked_models"][kind])
            export["namespaces"] = [ns for ns in export["namespaces"] if ns not in twice]
        had |= set(export.get("namespaces", []))
    return exports


def merge_exports(exports):
    """One export from several (one per loader: Fabric's mods and NeoForge's run in two
    processes): their lists side by side, their tables together, the first export's value for
    anything else."""
    if len(exports) == 1:
        return exports[0]
    merged = {}
    for export in exports:
        for key, value in export.items():
            if key == "baked_models":
                continue  # the largest by far, and `baked_models` reads each export's own
            if key not in merged:
                merged[key] = json.loads(json.dumps(value))
            elif isinstance(value, list) and isinstance(merged[key], list):
                if key == "namespaces":
                    merged[key] += [v for v in value if v not in merged[key]]
                else:
                    merged[key] += value
            elif isinstance(value, dict) and isinstance(merged[key], dict):
                for k, v in value.items():
                    if key != "block_properties" and isinstance(v, list) and isinstance(merged[key].get(k), list):
                        there = set(map(repr, merged[key][k]))
                        merged[key][k] += [x for x in v if repr(x) not in there]
                    else:
                        merged[key].setdefault(k, v)
    return merged


def unreadable(jar):
    """The data files of a jar that are no JSON."""
    with opened(jar) as z:
        return [n for n in z.namelist() if n.startswith("data/") and n.endswith(".json") and not readable(z.read(n))]


def as_horizon_reads(name, data):
    """A file as Horizon reads it, where the older Minecraft a mod is for was less strict: a mark some editors
    begin a text with (BOM), and "true" for true in models and blockstates."""
    data = data.removeprefix(b"\xef\xbb\xbf")
    if re.fullmatch(r"assets/[^/]+/(blockstates|models)/.*\.json", name):
        data = re.sub(rb'("(?:uvlock|shade|ambientocclusion)"\s*:\s*)"(true|false)"', rb"\1\2", data)
    return data


def copied(jar, replaced, store):
    """Puts Horizon's copy of a jar in `store`, without code and the files `replaced`; answers its name there."""
    staging = store / f"staging-{os.getpid()}.jar"
    with opened(jar) as z, zipfile.ZipFile(staging, "w", zipfile.ZIP_DEFLATED, compresslevel=1) as out:
        for info in z.infolist():
            if info.filename not in replaced and not info.filename.endswith((".class", ".jar")):
                out.writestr(info, as_horizon_reads(info.filename, z.read(info.filename)))
    digest = sha512(staging)
    target = store / f"{digest}.jar"
    if target.exists():
        staging.unlink()  # that one keeps its time, by which Horizon knows it
    else:
        staging.replace(target)
    return digest


def main():
    # Windows takes no command line past 32,767 letters, which some twenty mods reach: @FILE holds one argument a line.
    ap = argparse.ArgumentParser(fromfile_prefix_chars="@")
    ap.add_argument("export", nargs="+",
                    help="the export of each Java process: one, or one per loader (with --loader and --bridge each)")
    ap.add_argument("--jar", action="append", default=[], help="a mod jar whose assets and data to layer")
    ap.add_argument("--loader-jar", action="append", default=[], help="a mod loader's own jar, whose pictures and models the mods use")
    ap.add_argument("--minecraft", help="Minecraft 26.3's own jar, for the vanilla files the mods switch off")
    ap.add_argument("--instance", required=True, help="the Horizon instance's game folder")
    ap.add_argument("--id", default="copperbrew_fabric")
    ap.add_argument("--disable", action="append", default=[],
                    help="a Horizon mod of the instance to turn off (another Copperbrew set), keeping its files")
    ap.add_argument("--properties", default=",".join(NIGHTLY_2026_12_13),
                    help="block properties the target Horizon build accepts, comma-separated ('all' for every one)")
    ap.add_argument("--bridge", metavar="JAVA_COMMAND_JSON", action="append", default=[],
                    help="also install the native bridge mod (horizon-bridge/), which starts Copperbrew with this "
                         "command (a JSON list, run in the instance's copperbrew/ folder) and runs the mods' own "
                         "code for their blocks; one per export")
    ap.add_argument("--loader", action="append", default=[],
                    help="the loader of each export (fabric, neoforge), when there are several")
    args = ap.parse_args()

    exports = without_twice([json.loads(Path(e).read_text(encoding="utf-8")) for e in args.export])
    if len(exports) > 1 and (len(args.bridge) != len(exports) or len(args.loader) != len(exports)):
        ap.error("several exports need one --bridge and one --loader each, in the same order")
    types = set(exports[0].get("vanilla_component_types", []))
    everywhere(exports)
    vanilla = {name for name in exports[0].get("block_properties", {}) if namespace(name) == "minecraft"}
    export = merge_exports(exports)
    # Only blocks 26.3 has: Horizon stops at an id it does not know, and older versions had others.
    there = vanilla | {b["id"] for b in export.get("blocks", [])}
    export["plant_grounds"] = {plant: [b for b in on if b in there] for plant, on in export.get("plant_grounds", {}).items() if plant in there}
    # Each process's group: the loader, its command, the namespaces its mods own, and the vanilla
    # ids its mods replaced (filled as the jars are read).
    groups = [{"name": (args.loader[i] if i < len(args.loader) else "java"),
               "command": json.loads(args.bridge[i]) if i < len(args.bridge) else [],
               "namespaces": sorted((set(e.get("namespaces", [])) | {f["id"].split(":")[0] for f in e.get("code_features", [])}) - {"minecraft", "c"}),
               "ids": []} for i, e in enumerate(exports)]

    def group_of(jar):
        jar_id = mod_identity(jar)[0]
        return next((g for g in groups if jar_id in g["namespaces"]), groups[0])
    properties = None if args.properties == "all" else set(args.properties.split(","))
    home = Path(args.instance)
    (home / "copperbrew").mkdir(parents=True, exist_ok=True)
    content = home / "horizon-mods" / args.id
    if content.exists():
        shutil.rmtree(content)
    if args.bridge:
        # One Horizon mod: the bridge carries the content too, as Horizon lets one mod only own a
        # namespace, and the bridge's code (dimensions, load conditions) must be in the mods' ones.
        place = copy_bridge(home)
    else:
        place = content
        place.mkdir(parents=True)
    mod = Made({f.relative_to(place).as_posix(): f.read_bytes() for side in ("assets", "data") for f in (place / side).rglob("*") if f.is_file()})

    counts = {}
    if args.bridge:
        counts["worn"] = worn(export, args.jar, mod, home / "copperbrew" / "worn_shapes.json")
    for kind, folder in (("blocks", "block"), ("items", "item"), ("creative_tabs", "creative_tab")):
        for entry in export.get(kind, []):
            ns, path = entry["id"].split(":", 1)
            fluid = entry.get("fluid")
            if fluid:  # Horizon makes its block
                write_json(mod / "data" / ns / "horizon" / "fluid" / f"{path}.json",
                           {"sprite": fluid["still"], "tint": fluid["tint"], "world": fluid["world"]})
                if entry.get("item"):  # the block's own item, which its declaration made
                    write_json(mod / "data" / ns / "horizon" / "item" / f"{path}.json", declaration(
                        {"template": "minecraft:stick", "block": entry["id"], "components": entry.get("components", {})}, properties, types))
                counts["fluids"] = counts.get("fluids", 0) + 1
                continue
            write_json(mod / "data" / ns / "horizon" / folder / f"{path}.json", declaration(entry, properties, types))
            counts[kind] = counts.get(kind, 0) + 1

    if args.bridge:
        counts["creatures"] = creature_bodies(export, mod)

    counts["common_tags"] = common_tags(export, mod)

    if args.bridge:
        counts["java_features"] = code_features(export, mod)
        for n, modifier in enumerate(biome_modifiers(export.get("biome_changes", []))):
            write_json(mod / "data" / "copperbrew_bridge" / "neoforge" / "biome_modifier" / "code_changes" / f"{n:04}.json", modifier)
        for jar in args.jar:
            counts["java_features"] = counts.get("java_features", 0) + java_features(jar, mod, group_of(jar)["ids"], export.get("plants_asking", []))

    # The mods' conditional data files whose conditions Horizon cannot answer (a mod's own
    # condition, a Java mod being loaded), answered by the mods in Java at export: a copy saying only
    # yes or no, which Horizon puts in front of the jar's file.
    answered = {older_data.moved(path): holds for path, holds in export.get("data_conditions", {}).items()}
    for jar in args.jar:
        with opened(jar) as z:
            for path, holds in answered.items():
                if path in z.NameToInfo:
                    data = json.loads(z.read(path).decode("utf-8"))
                    data.pop("fabric:load_conditions", None)
                    data["neoforge:conditions"] = [{"type": "neoforge:true" if holds else "neoforge:false"}]
                    write_json(mod / path, data)
                    counts["conditions"] = counts.get("conditions", 0) + 1

    if args.bridge:
        counts["crafting_recipes"] = crafting_recipes(export, args.jar, mod)
    counts["biomes"] = biomes_without_mod_carvers(args.jar, mod)
    counts["damage_types"] = damage_types_with_vanilla_effects(args.jar, mod)
    counts["spawners"] = spawners_with_counts(args.jar, mod)
    counts["java_item_models"], export["item_sprites"] = java_item_models(args.jar, mod, set(export.get("namespaces", [])))
    counts["loader_models"] = loader_models(export, args.jar, mod)
    if args.bridge:
        counts["baked_models"] = baked_models(exports, mod, home / "copperbrew" / "baked_faces.bin")
    if args.bridge:
        export["bridge_dimensions"] = java_dimensions(export, args.jar, mod)
        # Every one, also those Horizon makes from data alone: the mods' code ticks there too.
        export["dimensions"] = sorted({d["id"] for d in export.get("java_dimensions", [])})
        counts["dimensions"] = len(export["bridge_dimensions"])
        export["bridge_structures"] = java_structures(args.jar, mod, export["bridge_dimensions"])
        counts["structures"] = len(export["bridge_structures"])

    forgiving_tags(args.jar, mod)
    counts["recipes left out"] = sound_recipes(args.jar, mod, items_known(export, args.minecraft))
    counts["loot and advancements changed"] = sound_loot(args.jar, mod)
    counts["refused files left out"] = refused(home, args.jar, mod)
    counts["kind_lists"] = kind_lists(args.jar, mod, args.minecraft, home / "copperbrew" / "kinds.json")
    if args.bridge:
        counts["vanilla_changes"] = vanilla_changes(export, args.jar, mod, args.minecraft)
        counts["wild_biomes"] = wild_biomes(exports, export, args.jar, mod, args.minecraft)
        layouts_beside_regions(export, mod)

    counts["dimensions and biomes changed"] = known_attributes(args.jar, mod)
    without = pictureless(export, args.jar, mod)
    if without:
        print(f"{len(without)} items have no picture: {', '.join(without[:12])}")

    # With those of mods that add no block or item (world generation only) but had a file rewritten:
    # Horizon refuses all of a mod's content for one file outside its namespaces.
    written = {name.split("/")[1] for name in mod.files}
    made = gathered(mod, place, home / "copperbrew" / "made.jar" if args.bridge else None)

    # Horizon's copy of each jar. Horizon reads some files from every layer (biome and structure
    # modifiers add up rather than replace), so a file this script rewrote above is left out of the
    # jar's copy: only the rewritten one is read. The code is left out too, which only Java runs, and a
    # copy made before is used again. The player's jar itself is never changed.
    jars = []
    copies = home / "copperbrew" / "copies.json"
    known = json.loads(copies.read_text(encoding="utf-8")) if copies.exists() else {}
    kept = {}
    store = home / "jars"
    of_mods = [pictures(args.jar, args.loader_jar, home / "copperbrew" / "pictures.jar")]
    packed = "data/copperbrew_bridge/datapacks/vanilla_changes/"
    store.mkdir(parents=True, exist_ok=True)
    ours = [home / "copperbrew" / "made.jar"] if args.bridge else []
    of_mods = [(jar, *mod_identity(jar)) for jar in [*args.jar, *of_mods, *ours]]
    of_mods = [(jar, jar_id, version, "{} {} {}".format(jar, (about := Path(jar).stat()).st_size, about.st_mtime_ns))
               for jar, jar_id, version, has_layers in of_mods if has_layers]
    # A process for each processor, and only for the jars that are new or changed since last time.
    new = [one for one in of_mods if one[3] not in known]
    many = concurrent.futures.ProcessPoolExecutor(min(len(new) + 1, os.cpu_count() or 1, 16))
    bad = {**{one[3]: known[one[3]] for one in of_mods if one[3] in known}, **dict(zip([one[3] for one in new], many.map(unreadable, [one[0] for one in new])))}
    for jar, jar_id, version, about in of_mods:
        with opened(jar) as z:
            replaced = {n for n in z.namelist() if n.startswith(("data/", "assets/")) and
                        (jar not in ours and n in made or n in mod.files and n not in made or packed + n in mod.files)}
            replaced |= set(bad[about])
            # The mods' title screens, never shown here: huge pictures the game would hold in memory all along.
            replaced |= {n for n in z.namelist() if re.fullmatch(r"assets/[^/]+/textures/(.*/)?panorama[^/]*(/.*)?\.png", n)}
        stamp = f"{about} {hashlib.sha1('|'.join(['as read 2', *sorted(replaced)]).encode()).hexdigest()}"
        digest = known.get(stamp)
        if not digest or not (store / f"{digest}.jar").exists():
            digest = many.submit(copied, jar, replaced, store)
        counts["replaced"] = counts.get("replaced", 0) + len(replaced)
        jars.append((jar_id, version, digest))
        kept[about], kept[stamp] = bad[about], len(jars) - 1
    jars = [(jar_id, version, digest if isinstance(digest, str) else digest.result()) for jar_id, version, digest in jars]
    many.shutdown()
    kept = {one: jars[told][2] if isinstance(told, int) else told for one, told in kept.items()}
    write_json(copies, kept)
    # The copies made here for earlier packings, which the launcher would otherwise copy at every start.
    aside = Path(__file__).resolve().parents[2] / "old-builds" / "packed-jars"
    for old in store.glob("*.jar"):
        if re.fullmatch(r"[0-9a-f]{128}", old.stem) and old.stem not in {digest for _, _, digest in jars}:
            aside.mkdir(parents=True, exist_ok=True)
            shutil.move(str(old), str(aside / old.name))

    namespaces = sorted((written | set(export.get("namespaces", []))) - {args.id, "copperbrew_bridge", "minecraft", "c"})
    jar_lines = []
    for jar_id, version, digest in jars:
        jar_lines += ["", "[[jar]]", f"id = {toml_string(jar_id)}", f"version = {toml_string(version)}",
                      f"sha512 = {toml_string(digest)}"]
    namespace_line = "namespaces = [" + ", ".join(toml_string(ns) for ns in namespaces) + "]"
    if args.bridge:
        manifest = (place / "horizon-mod.toml").read_text(encoding="utf-8").splitlines()
        at = next(i for i, line in enumerate(manifest) if line.startswith("["))
        manifest = manifest[:at] + [namespace_line, ""] + manifest[at:] + jar_lines
        (place / "horizon-mod.toml").write_text("\n".join(manifest) + "\n", encoding="utf-8", newline="\n")
        enable(home, args.id, on=False)
        for other in args.disable:
            enable(home, other, on=False)
        install_bridge(home, place, export, groups)
    lines = [
        f"id = {toml_string(args.id)}",
        'name = "Mods through Copperbrew"',
        'version = "0.1.0"',
        'description = "Blocks, items and creative tabs of Fabric and NeoForge mods, read from the mods running in Copperbrew."',
        'authors = ["Copperbrew"]',
        'api = "0.2"',
        'side = "both"',
        'capabilities = ["registries"]',
        namespace_line,
    ] + jar_lines
    if not args.bridge:
        (place / "horizon-mod.toml").write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")
        enable(home, args.id)
        for other in args.disable:
            enable(home, other, on=False)

    print(f"{place}: {counts.get('blocks', 0)} blocks, {counts.get('items', 0)} items, "
          f"{counts.get('creative_tabs', 0)} creative tabs, {len(jars)} jar layers, "
          f"{counts.get('java_features', 0)} features placed by the mods' own code, "
          f"{counts.get('conditions', 0)} conditional data files answered by the mods, "
          f"{counts.get('vanilla_changes', 0)} of vanilla's files changed by the mods, "
          f"{counts.get('wild_biomes', 0)} overworld biomes of old mods, "
          f"{counts.get('dimensions', 0)} dimensions generated by the mods' own code, "
          f"{counts.get('biomes', 0)} biomes without carvers of the mods' own kinds")
    left = export.get("mod_component_types_left_out", [])
    if left:
        print("component types the mods registered, left out until the behaviour bridge: " + ", ".join(left))
    for w in export.get("warnings", []):
        print("warning: " + w, file=sys.stderr)


if __name__ == "__main__":
    main()
