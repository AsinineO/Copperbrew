"""Data files written for Minecraft 26.1, rewritten in 26.3's formats.

    python scripts/old_data.py OLD-CLIENT.jar NEW-CLIENT.jar     how much of Minecraft's own old data
                                                                 comes out as its new data does

`convert(path, value)` takes a data file's path in its jar and its JSON, and answers both as 26.3
reads them. Nothing here knows any mod: each rule is a change Minecraft made to a format.
"""
import collections
import json
import math
import re
import sys
import zipfile

LOOT = {"loot_table", "item_modifier", "predicate", "enchantment", "villager_trade", "trade_set", "loot_modifiers", "advancement"}
FOLDERS = {"configured_feature": "feature", "configured_carver": "carver"}


def convert(path, value):
    before, found, path = ("/" + path).rpartition("/data/")  # a jar may hold whole data packs
    before = (before + "/data/")[1:]
    parts = ["data", *path.split("/")]  # data / namespace / folder ...
    if not found or len(parts) < 4:
        return before + path, value
    folder = parts[3] if parts[2] == "worldgen" and len(parts) > 4 else parts[2]
    if folder == "tags":
        return before + path, value
    value = states(value)
    if folder in LOOT or parts[2] == "loot_modifiers":
        value = spelled(value)
    if folder in LOOT or parts[2] == "loot_modifiers":
        value = loot(value)
    if folder in RULES:
        value = RULES[folder](value, parts[1])
    if parts[2] == "worldgen" and folder in FOLDERS:
        parts[3] = FOLDERS[folder]
    if parts[2] == "neoforge":  # neoforge / biome_modifier
        value = each(value, spawn)
    return before + "/".join(parts[1:]), value


def plain(name):
    return name.split(":")[-1] if isinstance(name, str) else None


def each(value, change):
    """`value` with `change` made to every object in it, the innermost first."""
    if isinstance(value, dict):
        return change({k: each(v, change) for k, v in value.items()})
    if isinstance(value, list):
        return [each(v, change) for v in value]
    return value


def states(value):
    """A block state is its block's name, or an object of id and properties; one of its own is a provider too."""
    def change(o):
        if "Name" in o and set(o) <= {"Name", "Properties"} and isinstance(o["Name"], str):
            return {"id": o["Name"], "properties": o["Properties"]} if o.get("Properties") else o["Name"]
        if plain(o.get("type")) == "simple_state_provider" and "state" in o:
            return o["state"] if isinstance(o["state"], dict) else {"id": o["state"]}
        return o
    return each(value, change)


# --- loot ---

def one(values):
    return values[0] if len(values) == 1 else values


def every(conditions):
    return conditions[0] if len(conditions) == 1 else {"type" if "type" in conditions[0] else "condition": "minecraft:all_of", "terms": conditions}


NUMBERS = {"rolls", "bonus_rolls", "levels", "count", "damage", "amplifier", "number_of_dyes", "chance", "value", "n", "p"}
CREATURES = {"player", "entity", "source", "villager", "zombie", "parent", "partner", "child", "cause", "lightning", "bystander", "projectile"}


def number(v):
    """A range where a number is asked for is one picked evenly from it; that has to be said now."""
    if isinstance(v, dict) and set(v) == {"min", "max"}:
        return {"type": "minecraft:uniform", "min": number(v["min"]), "max": number(v["max"])}
    return v


def spelled(value):
    """The short ways of writing that the game no longer reads, in full: ranges, lists and bare creatures."""
    def conditions(v):
        return isinstance(v, list) and v and all(isinstance(c, dict) and "condition" in c and "type" not in c for c in v)

    def change(o):
        o = {k: every(v) if k not in ("conditions", "terms") and conditions(v) else v for k, v in o.items()}
        if "function" in o or "condition" in o or "rolls" in o or "type" in o:  # not the ranges a thing must be in
            o = {k: number(v) if k in NUMBERS else v for k, v in o.items()}
        if plain(o.get("function")) == "set_enchantments" and isinstance(o.get("enchantments"), dict):
            o["enchantments"] = {k: number(v) for k, v in o["enchantments"].items()}
        if "attribute" in o and "amount" in o:
            o["amount"] = number(o["amount"])
        if plain(o.get("type")) == "tag" and "name" in o:
            o["items"] = "#" + o.pop("name").lstrip("#")
        if isinstance(o.get("trigger"), str) and isinstance(o.get("conditions"), dict):
            o["conditions"] = {k: {"condition": "minecraft:entity_properties", "entity": "this", "predicate": v}
                               if k in CREATURES and isinstance(v, dict) and "condition" not in v else v
                               for k, v in o["conditions"].items() if not (k in CREATURES and v == [])}
        return o
    if conditions(value):
        value = every(value)
    elif isinstance(value, list) and value and all(isinstance(f, dict) and "function" in f for f in value):
        value = {"type": "minecraft:sequence", "functions": value}
    return each(value, change)


def creature(o):
    """What a creature must be: each thing asked of it has its full name now."""
    if not isinstance(o, dict):
        return o
    out = {}
    for k, v in o.items():
        k = "minecraft:entity_type" if k == "type" else k if ":" in k else "minecraft:" + k
        if k == "minecraft:type_specific" and isinstance(v, dict) and "type" in v:
            kind = "cube_mob" if plain(v["type"]) == "slime" else plain(v["type"])
            k, v = "minecraft:type_specific/" + kind, {a: b for a, b in v.items() if a != "type"}
            if "looking_at" in v:
                v["looking_at"] = creature(v["looking_at"])
        out[k] = creature(v) if k in ("minecraft:vehicle", "minecraft:passenger", "minecraft:targeted_entity") else v
    return out


def loot(value):
    def change(o):
        o = dict(o)
        if "reference" in (plain(o.get("condition")), plain(o.get("function"))) and "name" in o:
            return o["name"]
        if plain(o.get("type")) == "sum" and "summands" in o:
            return {"type": "minecraft:add", "inputs": o["summands"]}
        if plain(o.get("condition")) == "block_state_property":
            o = {"type": "minecraft:match_block", "blocks": o["block"], **({"state": o["properties"]} if o.get("properties") else {})}
        if plain(o.get("condition")) == "value_check" and "range" in o:
            whole = any(f'"minecraft:{kind}"' in json.dumps(o) for kind in ("score", "binomial"))  # only whole numbers have these
            o["condition"], o["test"] = f"minecraft:{'int' if whole else 'float'}_value_check", o.pop("range")
        if plain(o.get("condition")) == "entity_properties" and "predicate" in o:
            o["predicate"] = creature(o["predicate"])
        for k in ("source_entity", "direct_entity"):
            if k in o:
                o[k] = creature(o[k])
        if isinstance(o.get("tags"), list):  # of a kind of damage
            o["tags"] = [{**t, "id": "#" + t["id"].lstrip("#")} if isinstance(t, dict) and "id" in t and "expected" in t else t for t in o["tags"]]
        if plain(o.get("function")) == "exploration_map":
            o["destination"] = "#" + o.get("destination", "minecraft:on_treasure_maps").lstrip("#")
        for old in ("function", "condition"):
            if isinstance(o.get(old), str) and "type" not in o:
                o = {"type": o.pop(old), **o}
        if isinstance(o.get("functions"), list) and plain(o.get("type")) != "sequence":
            functions = o.pop("functions")
            if functions:
                o["modifier"] = one(functions)
        if isinstance(o.get("conditions"), list):
            conditions = o.pop("conditions")
            if conditions:
                o["condition"] = every(conditions)
        if isinstance(o.get("given_item_modifiers"), list):
            o["given_item_modifier"] = one(o.pop("given_item_modifiers"))
        return o
    return each(value, change)


def commands(text):
    """A function's commands, with the conditions and item changes written out in them."""
    out, at = [], 0
    for start in re.finditer(r'[\[{](?=[\s\[{]*"(?:condition|function|conditions)"\s*:)', text):
        if start.start() >= at:
            try:
                value, end = json.JSONDecoder().raw_decode(text, start.start())
            except ValueError:
                continue
            out += [text[at:start.start()], json.dumps(loot(spelled(states(value))), ensure_ascii=False)]
            at = end
    return "".join([*out, text[at:]])


# --- the world ---

def spawn(o):
    """How many come at once: a number, or a range."""
    if "minCount" in o and "maxCount" in o:
        o = dict(o)
        low, high = o.pop("minCount"), o.pop("maxCount")
        o["count"] = low if low == high else {"type": "minecraft:uniform", "min_inclusive": low, "max_inclusive": high}
    return o


def biome(o, _):
    o = dict(each(o, spawn))
    if "creature_spawn_probability" in o:
        o["attributes"] = {**o.get("attributes", {}), "minecraft:gameplay/creature_world_gen_spawn_probability": o.pop("creature_spawn_probability")}
    spawners, costs = o.pop("spawners", {}), o.pop("spawn_costs", {})
    if any(spawners.values()) or costs:
        o["attributes"] = {**o.get("attributes", {}), "minecraft:gameplay/natural_mob_spawns": {
            "argument": {"spawn_costs": costs, "spawns_by_category": {k: v for k, v in spawners.items() if v}}, "modifier": "overlay"}}
    return o


def dimension(o, _):
    def change(o):
        if "explodes" in o and "can_sleep" in o:
            return {"destroy_on_use" if k == "explodes" else k: v for k, v in o.items()}
        return o
    return each(o, change)


PROVIDERS = {"rule_based_state_provider": "rule_based", "weighted_state_provider": "weighted", "randomized_int_state_provider": "randomized_int",
             "noise_provider": "noise", "dual_noise_provider": "dual_noise", "noise_threshold_provider": "noise_threshold",
             "rotated_block_provider": "rotated"}


# Kinds of feature the game no longer has: for each, the ways its own files used one, as
# (its old settings, the feature that does the same now, what its placement says besides).
GONE = {}


def learn(old, new):
    """Find out from Minecraft's own files, old and new, what became of the kinds of feature that are gone."""
    def read(jar, path):
        return json.loads(jar.read("data/minecraft/worldgen/" + path)) if "data/minecraft/worldgen/" + path in names[jar] else None
    names = {jar: set(jar.namelist()) for jar in (old, new)}
    here = "data/minecraft/worldgen/feature/"
    kinds = {json.loads(new.read(n)).get("type") for n in names[new] if n.startswith(here) and n.endswith(".json")}
    GONE.clear()
    learned = {}
    for path in sorted(n for n in names[old] if n.startswith("data/minecraft/worldgen/placed_feature/") and n.endswith(".json")):
        name = path.rpartition("/")[2]
        before, after = read(old, "placed_feature/" + name), read(new, "placed_feature/" + name)
        was = read(old, f"configured_feature/{plain(before['feature'])}.json") if isinstance(before["feature"], str) else before["feature"]
        if not after or not was or was["type"] in kinds:
            continue
        now = read(new, f"feature/{plain(after['feature'])}.json") if isinstance(after["feature"], str) else after["feature"]
        if now and now["type"] != was["type"]:
            already = feature(states(before["placement"]), None)
            learned.setdefault(plain(was["type"]), []).append(
                (feature(states(was["config"]), None), now, [p for p in after["placement"] if p not in already]))
    GONE.update(learned)


def successor(kind, config):
    was, now, placement = max(GONE[kind], key=lambda g: sum(config.get(k) == v for k, v in g[0].items()))
    swaps = [(v, config[k]) for k, v in was.items() if isinstance(v, (dict, list)) and k in config]

    def put(o):
        for a, b in swaps:
            if o == a:
                return b
        return {k: put(v) for k, v in o.items()} if isinstance(o, dict) else [put(v) for v in o] if isinstance(o, list) else o
    now = put(now)
    return {"type": "minecraft:overlay", "features": [{"feature": now, "placement": placement}]} if placement else now


def feature(o, _):
    def flat(o):
        if plain(o.get("type")) in GONE and isinstance(o.get("config"), dict):
            return successor(plain(o["type"]), o["config"])
        if set(o) == {"firstOctave", "amplitudes"}:
            return noise(o, _)
        if plain(o.get("type")) == "random_offset" and "xz_spread" in o:
            return {"type": "minecraft:offset", "x": o["xz_spread"], "y": o["y_spread"], "z": o["xz_spread"]}
        if plain(o.get("type")) in PROVIDERS:
            o = {**o, "type": "minecraft:" + PROVIDERS[plain(o["type"])]}
        if plain(o.get("type")) == "root_system" and "config" in o:
            o["config"] = {"level_test_distance": 0, "max_level_deviation": 0, **o["config"]}
        if isinstance(o.get("config"), dict) and "type" in o:
            return {"type": o["type"], **{k: v for k, v in o["config"].items() if k != "type"}}
        return o
    return each(o, flat)


def trim(o, namespace):
    o = dict(o)
    if "asset_name" in o:
        o["palette_id"] = f"{namespace}:trim/{o.pop('asset_name')}"
    o.pop("override_armor_assets", None)
    return o


PLURAL = {"recipe": "recipes", "recipe_id": "recipes", "block": "blocks", "loot_table": "loot_tables"}


def advancement(o, _):
    if "parent" in o and "background" in o.get("display", {}):  # only a tab's first one has its background
        o = {**o, "display": {k: v for k, v in o["display"].items() if k != "background"}}

    def change(o):
        if isinstance(o.get("trigger"), str) and isinstance(o.get("conditions"), dict):
            conditions = {PLURAL.get(k, k): v for k, v in o["conditions"].items()}
            for k, v in conditions.items():
                if isinstance(v, list) and v and all(isinstance(c, dict) and "type" in c for c in v):
                    conditions[k] = every(v)
                elif k == "victims" and isinstance(v, list):
                    conditions[k] = [every(c) if isinstance(c, list) and c else c for c in v]
            return {**o, "conditions": conditions}
        return o
    return each(o, change)


def carver(o, _):
    o = {**o, **o.get("config", {})}
    height = o.pop("yScale", None)
    for k in ("config", "debug_settings", "lava_level", "replaceable"):
        o.pop(k, None)
    if height is not None and plain(o["type"]) == "canyon":
        o["shape"] = {**o["shape"], "y_scale": height}
    elif height is not None:
        o["room_vertical_radius_multiplier"] = height
        # What the cave carver did by itself before; the nether's made fewer, wider ones.
        nether = plain(o["type"]) == "nether_cave"
        o["type"] = "minecraft:cave"
        o["count"] = {"type": "minecraft:very_biased_to_bottom", "min_inclusive": 0, "max_inclusive": 9 if nether else 14}
        wide = 2.0 if nether else 1.0
        o["thickness"] = {"type": "minecraft:trapezoid", "min": 0.0, "max": 3 * wide, "plateau": wide}
        if nether:
            o["start_vertical_radius_multiplier"] = 5.0
        o["weird_thickness_bias"] = not nether
    return o


def noise(o, _):
    """The same noise: it is as loud as the old way of evening it out made it."""
    if "amplitudes" not in o:
        return o
    a = [abs(v) for v in o["amplitudes"]]  # 26.3 takes none below 0; an octave upside down is as good a noise
    used = [i for i, v in enumerate(a) if v]
    out = {"base_octave": o["firstOctave"], "octave_count": len(a)}
    if used:
        loud = [abs(v) * 0.5 ** i for i, v in enumerate(a)]
        now = sum(loud) / 3 / (0.2702247831245211 * math.sqrt(sum(v * v for v in loud)) * math.sqrt(2))
        out["base_amplitude"] = 1 / 6 / (0.1 * (1 + 1 / (used[-1] - used[0] + 1))) / now
    if any(v != 1 for v in a):
        out["amplitude_modifiers"] = a
    return out


RARITY = {"type_1": ([-0.5, 0.0, 0.5], [0.75, 1.0, 1.5, 2.0]), "type_2": ([-0.75, -0.5, 0.5, 0.75], [0.5, 0.75, 1.0, 2.0, 3.0])}


def density(value, cell=(4, 8)):
    def change(o):
        kind = plain(o.get("type"))
        o = dict(o)
        if "argument1" in o and "argument2" in o:
            o["left"], o["right"] = o.pop("argument1"), o.pop("argument2")
        elif "argument" in o and kind in ("shift", "shift_a", "shift_b"):
            o["noise"] = o.pop("argument")
        elif "argument" in o and kind:
            o["input"] = o.pop("argument")
        if kind in ("flat_cache", "cache_2d", "cache_once"):
            return o["input"] if isinstance(o["input"], dict) and plain(o["input"].get("type")) == "cache" else {"type": "minecraft:cache", "input": o["input"]}
        if kind == "cache_all_in_cell":
            return o["input"]
        if kind == "end_islands":
            return "minecraft:end/islands"
        if kind == "invert":
            return {"type": "minecraft:div", "left": 1.0, "right": o["input"]}
        if kind == "interpolated":
            return {**o, "cell_size_xz": cell[0], "cell_size_y": cell[1]}
        if kind == "shifted_noise":
            return {"type": "minecraft:noise", **{k: v for k, v in o.items() if k != "type" and not (k.startswith("shift_") and v == 0)}}
        if kind == "y_clamped_gradient":
            return {"type": "minecraft:gradient", "axis": "y", "from_coordinate": o["from_y"], "to_coordinate": o["to_y"],
                    "from_value": o["from_value"], "to_value": o["to_value"]}
        if kind == "weird_scaled_sampler":
            thresholds, sizes = RARITY[plain(o["rarity_value_mapper"])]
            return {"type": "minecraft:abs", "input": {"type": "minecraft:interval_select", "input": o["input"], "thresholds": thresholds, "functions": [
                {"type": "minecraft:mul", "right": n, "left": {"type": "minecraft:noise", "noise": o["noise"], "xz_scale": 1 / n, "y_scale": 1 / n}} for n in sizes]}}
        return o
    return each(value, change)


def noise_settings(o, _):
    if "surface_rule" not in o:
        return o
    o = dict(o)
    shape, router, rule = dict(o["noise"]), dict(o["noise_router"]), o.pop("surface_rule")
    cell = 4 * shape.pop("size_horizontal"), 4 * shape.pop("size_vertical")
    router = {k: density(v, cell) for k, v in router.items()}
    surface = router.pop("preliminary_surface_level")
    router["chunk_surface_level"] = surface
    fluids = {k: router.pop(k) for k in ("barrier", "fluid_level_floodedness", "fluid_level_spread", "lava")}
    for k in ("vein_gap", "vein_ridged", "vein_toggle"):
        router.pop(k)
    router["final_density"] = {"type": "minecraft:add", "left": router["final_density"], "right": {"type": "minecraft:beardifier"}}
    if o.pop("aquifers_enabled"):
        sub = lambda a, b: {"type": "minecraft:sub", "left": a, "right": b}
        o["aquifers"] = {**fluids, "surface_level": surface, "exclusion": {
            "type": "minecraft:min", "left": sub(-0.225, router["erosion"]),
            "right": {"type": "minecraft:max", "left": sub(router["depth"], 0.9), "right": 0.0}}}
    if o.pop("ore_veins_enabled"):
        # shortcut: the game's own ore veins, not the file's three vein functions; when a world's veins matter
        rule = {"type": "minecraft:sequence", "sequence": ["minecraft:overworld/copper_ore_vein", "minecraft:overworld/iron_ore_vein", rule]}
    points = []
    for point in o.pop("spawn_target", []):
        names = {"continentalness": "continents", "erosion": "erosion", "weirdness": "ridges", "temperature": "temperature", "humidity": "vegetation"}
        points.append({router[new]: point[old] for old, new in names.items() if old in point and isinstance(router[new], str)})
    return {**o, "material_rule": rule, "noise": shape, "noise_router": router, "spawn_target": [p for p in points if p]}


RULES = {"biome": biome, "dimension_type": dimension, "configured_carver": carver, "noise": noise, "density_function": lambda o, _: density(o), "noise_settings": noise_settings,
         "structure": lambda o, _: each(o, spawn), "configured_feature": feature, "placed_feature": feature,
         "trim_material": trim, "advancement": advancement}


# --- the check ---

USUAL = {"noise_offset", "octave_count", "min_chance", "min_dist", "axis", "category", "debug_functions", "base_crack_size", "crack_point_offset", "planted", "spread_height", "spread_width",
         "crystal_invulnerable", "weird_thickness_bias"}  # left out when they are the usual value

def normal(value):
    """What both ways of writing the same thing come to."""
    if isinstance(value, dict):
        out = {k: normal(v) for k, v in value.items()}
        if "left" in out and "right" in out and plain(out.get("type")) in ("add", "mul", "min", "max"):
            out["left"], out["right"] = sorted((out["left"], out["right"]), key=json.dumps)
        if set(out) == {"id", "properties"} or set(out) == {"id"}:
            return out["id"]  # properties left out are the usual ones
        return {k: v for k, v in out.items() if not (k == "add" and v is False or k == "bonus_rolls" and v == 0 or k in USUAL)}
    if isinstance(value, float):
        return float(f"{value:.6g}")
    return [normal(v) for v in value] if isinstance(value, list) else value


def first_difference(a, b, at=""):
    if isinstance(a, dict) and isinstance(b, dict):
        for k in sorted({*a, *b}):
            if a.get(k) != b.get(k):
                if k in a and k in b:
                    return first_difference(a[k], b[k], f"{at}.{k}")
                return f"{at}.{k}: " + (f"has {json.dumps(a[k])[:120]}" if k in a else f"lacks {json.dumps(b[k])[:120]}")
    if isinstance(a, list) and isinstance(b, list) and len(a) == len(b):
        for x, y in zip(a, b):
            if x != y:
                return first_difference(x, y, at + "[]")
    return f"{at}: {json.dumps(a)[:150]} should be {json.dumps(b)[:150]}"


def main():
    assert convert("resourcepacks/x/data/a/worldgen/configured_feature/b.json", {}) == ("resourcepacks/x/data/a/worldgen/feature/b.json", {})
    assert commands('if predicate {"condition":"random_chance","chance":0.2} run say {"text":"a"}') == \
        'if predicate {"type": "random_chance", "chance": 0.2} run say {"text":"a"}'
    old, new = zipfile.ZipFile(sys.argv[1]), zipfile.ZipFile(sys.argv[2])
    learn(old, new)
    print("gone kinds of feature with a successor:", ", ".join(sorted(GONE)))
    names, right, total, why = set(new.namelist()), collections.Counter(), collections.Counter(), {}
    for name in old.namelist():
        if not (name.startswith("data/minecraft/") and name.endswith(".json")) or "/datapacks/" in name:
            continue
        path, value = convert(name, json.loads(old.read(name)))
        if path not in names:
            continue
        parts = path.split("/")
        folder = "/".join(parts[2:4]) if parts[2] == "worldgen" else parts[2]
        total[folder] += 1
        want = normal(json.loads(new.read(path)))
        if normal(value) == want:
            right[folder] += 1
        else:
            why.setdefault(folder, []).append((path, first_difference(normal(value), want)))
    for folder in sorted(total):
        if right[folder] < total[folder]:
            print(f"{folder}: {right[folder]} of {total[folder]}")
            kinds = collections.OrderedDict()
            for path, d in why[folder]:
                kinds.setdefault(d.split(":")[0], (path, d))
            for path, d in list(kinds.values())[:int(sys.argv[3]) if len(sys.argv) > 3 else 5]:
                print("   ", path.split("/", 3)[-1], d)
    print(f"{sum(right.values())} of {sum(total.values())} files come out the same")


if __name__ == "__main__":
    main()
