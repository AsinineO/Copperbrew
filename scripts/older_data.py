"""Data files written for Minecraft 1.21.1 or before, rewritten as 26.1 reads them (old_data.py takes
them on from there to 26.3).

`older(path, value)` answers a data file's path and JSON in 26.1's formats. As in old_data.py, each
rule is a change Minecraft or its loaders made to a format; nothing here knows any mod.
"""
import json
import re

from old_data import each, plain

FOLDERS = {"recipes": "recipe", "loot_tables": "loot_table", "advancements": "advancement", "predicates": "predicate",
           "item_modifiers": "item_modifier", "functions": "function", "structures": "structure"}
TAGS = {"items": "item", "blocks": "block", "entity_types": "entity_type", "fluids": "fluid", "game_events": "game_event", "functions": "function"}
RENAMED = {"minecraft:chain": "minecraft:iron_chain", "minecraft:grass": "minecraft:short_grass", "minecraft:scute": "minecraft:turtle_scute",
           "minecraft:grass_path": "minecraft:dirt_path", "#minecraft:enchantable/sword": "#minecraft:enchantable/melee_weapon"}
# Forge's common tags that got another name, not only another namespace, when the loaders agreed on "c".
COMMON = {"glass": "glass_blocks", "leather": "leathers", "string": "strings", "stone": "stones", "cobblestone": "cobblestones",
          "sand": "sands", "sandstone": "sandstone/blocks", "gravel": "gravels", "obsidian": "obsidians", "netherrack": "netherracks",
          "end_stones": "end_stones", "slimeballs": "slime_balls", "gunpowder": "gunpowders", "heads": "heads", "chests": "chests"}


def common(name):
    """`forge:ingots/iron` as every loader's `c:ingots/iron`."""
    head, slash, rest = name.partition("/")
    return "c:" + COMMON.get(head, head) + slash + rest


def moved(path):
    """Where a data file belongs now."""
    parts = path.split("/")  # data / namespace / folder ...
    if len(parts) < 4 or parts[0] != "data":
        return path
    parts[2] = FOLDERS.get(parts[2], parts[2])
    if parts[2] == "forge" and parts[3] in ("biome_modifier", "structure_modifier"):
        parts[2] = "neoforge"
    if parts[1:3] == ["forge", "loot_modifiers"]:
        parts[1] = "neoforge"
    if parts[2] == "tags":
        parts[3] = TAGS.get(parts[3], parts[3])
        if parts[1] == "forge" and len(parts) > 4:
            parts[1:] = ["c", *parts[2:4], *common("/".join(parts[4:]).removesuffix(".json"))[2:].split("/")]
            parts[-1] += ".json"
    return "/".join(parts)


def older(path, value):
    path = moved(path)
    parts = path.split("/")
    if len(parts) < 4:
        return path, value
    folder = parts[3] if parts[2] == "worldgen" and len(parts) > 4 else parts[2]
    if folder == "advancement" and isinstance(value, dict) and value.get("advancements"):  # Forge's one of several: as for recipes
        first = value["advancements"][0]
        value = {**first["advancement"], "conditions": first.get("conditions", [])}
    value = names(numbers(value))
    if isinstance(value, dict) and "conditions" in value and folder not in ("loot_modifiers", "predicate", "item_modifier"):
        value = dict(value)
        value["neoforge:conditions"] = value.pop("conditions")
    if folder in ("biome_modifier", "structure_modifier", "loot_modifiers") or isinstance(value, dict) and "neoforge:conditions" in value:
        value = forges(value)
    if folder in ("loot_table", "advancement", "predicate", "item_modifier", "loot_modifiers"):
        value = predicates(value)
    if folder in RULES:
        value = RULES[folder](value)
    return path, value


def item_definitions(names):
    """The item definitions a jar's item models go without: a model was drawn by the item's name alone."""
    for name in names:
        found = re.fullmatch(r"assets/([^/]+)/models/item/(.+)\.json", name)
        if found and f"assets/{found[1]}/items/{found[2]}.json" not in names:
            yield f"assets/{found[1]}/items/{found[2]}.json", {"model": {"type": "minecraft:model", "model": f"{found[1]}:item/{found[2]}"}}


def names(value):
    """Blocks, items, attributes and common tags under the names they have now."""
    if isinstance(value, dict):
        return {(re.sub(r"^minecraft:(?:generic|player|zombie)\.", "minecraft:", k)): names(v) for k, v in value.items()}
    if isinstance(value, list):
        return [names(v) for v in value]
    if isinstance(value, str):
        if value.startswith(("#forge:", "forge:")) and "/" in value + "/" and not re.search(r"(?:_modifier|_condition)", value):
            return ("#" if value[0] == "#" else "") + common(value.lstrip("#")[len("forge:"):]) if value[0] == "#" else value
        return RENAMED.get(value) or re.sub(r"^(minecraft:)?(?:generic|player|zombie)\.(?=[a-z_]+$)", "minecraft:", value)
    return value


def numbers(v):
    """A number drawn by chance keeps its bounds beside its kind, no longer in a "value" inside."""
    return each(v, lambda o: {"type": o["type"], **o["value"]} if set(o) == {"type", "value"} and isinstance(o["value"], dict)
                and plain(o["type"]) in ("uniform", "biased_to_bottom", "clamped", "clamped_normal", "trapezoid", "very_biased_to_bottom") else o)


def forges(v):
    """Forge's own kinds of a thing under the name NeoForge has them by."""
    return each(v, lambda o: {**o, "type": "neo" + o["type"]} if isinstance(o.get("type"), str) and o["type"].startswith("forge:") else o)


def one(v):
    return v[0] if isinstance(v, list) and len(v) == 1 else v


def item_predicate(o):
    """What an item must be, from before items had components."""
    o = dict(o)
    more = {}
    if "tag" in o:
        o["items"] = "#" + (common(o["tag"][len("forge:"):]) if o["tag"].startswith("forge:") else o["tag"])
        del o["tag"]
    if "items" in o:
        o["items"] = one(o["items"])
    for key in ("enchantments", "stored_enchantments"):
        if isinstance(o.get(key), list):
            more["minecraft:" + key] = [{("enchantments" if k == "enchantment" else k): v for k, v in e.items()} for e in o.pop(key)]
    if "durability" in o:
        more["minecraft:damage"] = {"durability": o.pop("durability")}
    if "potion" in o:
        more["minecraft:potion_contents"] = o.pop("potion")
    if "nbt" in o:
        more["minecraft:custom_data"] = o.pop("nbt")
    return {**o, "predicates": {**o.get("predicates", {}), **more}} if more else o


ITEM_KEYS = {"items", "tag", "count", "durability", "enchantments", "stored_enchantments", "potion", "nbt", "predicates", "components"}
ITEM_PLACES = {"item", "items", "predicate", "tool", "weapon", "rod", "head", "chest", "legs", "feet", "mainhand", "offhand"}


def predicates(v, inside=None):
    """Loot tables, advancements and what else asks about items, blocks and places."""
    if isinstance(v, list):
        return [predicates(i, inside) for i in v]
    if not isinstance(v, dict):
        return v
    if inside in ("block", "fluid"):
        v = dict(v)
        if "tag" in v:
            v[inside + "s"] = "#" + v.pop("tag")
        if isinstance(v.get(inside), str):  # until 1.17
            v[inside + "s"] = v.pop(inside)
        if "blocks" in v:
            v["blocks"] = one(v["blocks"])
        return v
    if inside in ITEM_PLACES and isinstance(v.get("item"), str):  # until 1.17
        v = {**v, "items": v["item"]}
        del v["item"]
    if inside != "conditions" and set(v) <= ITEM_KEYS and any(k in v for k in ("items", "tag", "enchantments", "stored_enchantments", "durability", "potion")):
        return item_predicate(v)
    v = {k: predicates(i, k) for k, i in v.items()}
    if inside in ("location", "predicate", "stepping_on", "located"):
        for k, now in (("biome", "biomes"), ("structure", "structures"), ("feature", "structures")):  # feature: until 1.19
            if isinstance(v.get(k), str):
                v[now] = v.pop(k)
    if "function" in v:
        kind = plain(v["function"])
        if kind == "looting_enchant":
            v = {**v, "function": "minecraft:enchanted_count_increase", "enchantment": "minecraft:looting"}
        elif kind == "set_nbt":
            v["function"] = "minecraft:set_custom_data"
        elif kind == "copy_nbt":
            v["function"] = "minecraft:copy_custom_data"
        elif kind == "enchant_with_levels" and "options" not in v:
            v["options"] = "#minecraft:on_random_loot" if v.pop("treasure", False) else "#minecraft:in_enchanting_table"
        elif kind == "enchant_randomly" and "enchantments" in v:
            v["options"] = v.pop("enchantments")
    if plain(v.get("condition")) == "random_chance_with_looting":
        more = v["looting_multiplier"]
        v = {"condition": "minecraft:random_chance_with_enchanted_bonus", "enchantment": "minecraft:looting", "unenchanted_chance": v["chance"],
             "enchanted_chance": {"type": "minecraft:linear", "base": v["chance"] + more, "per_level_above_first": more}}
    if plain(v.get("condition")) == "alternative":
        v["condition"] = "minecraft:any_of"
    if plain(v.get("type")) == "loot_table" and "name" in v:
        v["value"] = v.pop("name")
    return v


def ingredient(v):
    """What a recipe takes: an item's id, a tag's with #, or a list of those."""
    if isinstance(v, list):
        return [ingredient(i) for i in v] if len(v) != 1 else ingredient(v[0])
    if isinstance(v, dict) and set(v) - {"count"} == {"item"}:  # a count was never looked at
        return v["item"]
    if isinstance(v, dict) and set(v) == {"tag"}:
        return "#" + (common(v["tag"][len("forge:"):]) if v["tag"].startswith("forge:") else v["tag"])
    if isinstance(v, dict) and "type" in v:  # one of NeoForge's own kinds
        return {("neoforge:ingredient_type" if k == "type" else k): ingredient(i) if k in ("base", "subtracted", "children", "ingredients") else i for k, i in v.items()}
    return v


def exported(export):
    """An old engine's export with the mods' ingredients as the recipes' files, converted, name them."""
    for one in export.get("custom_ingredients", []):
        one["json"] = names(ingredient(one["json"]))
        rest = {k: v for k, v in one["json"].items() if k != "neoforge:ingredient_type"}
        one["key"] = one["kind"] + "|" + json.dumps(rest, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    for kind in ("blocks", "items"):  # the vanilla blocks they look, sound and behave like
        export[kind] = names(export.get(kind, []))
    return export


def recipe(o):
    if not isinstance(o, dict):
        return o
    kind = plain(o.get("type"))
    if o.get("type") == "forge:conditional" and len(o.get("recipes", [])) == 1:  # shortcut: of several, none is taken, until a mod needs it
        return {**recipe(o["recipes"][0]["recipe"]), "neoforge:conditions": forges(o["recipes"][0]["conditions"])}
    if (o.get("type") or "").split(":")[0] not in ("minecraft", kind):
        return o  # a mod's own kind: its own code reads that
    if kind == "smithing":  # before 1.20: without a template
        o = {**o, "type": "minecraft:smithing_transform"}
    o = {k: ingredient(v) if k in ("ingredient", "base", "addition", "template", "input", "material") else v for k, v in o.items()}
    if isinstance(o.get("ingredients"), list):
        o["ingredients"] = [ingredient(i) for i in o["ingredients"]]
    if isinstance(o.get("key"), dict):
        o["key"] = {k: ingredient(v) for k, v in o["key"].items()}
    result = o.get("result")
    if isinstance(result, str) and kind in ("smelting", "blasting", "smoking", "campfire_cooking", "stonecutting"):
        o["result"] = {"id": result, **({"count": o.pop("count")} if "count" in o else {})}
    elif isinstance(result, dict) and "item" in result:  # shortcut: an item's old NBT is left out, translate it when a plain recipe makes one
        o["result"] = {"id": result["item"], **({"count": result["count"]} if "count" in result else {})}
    return o


def used_on(o):
    """What was used or placed and where, until 1.20 the conditions' own parts, as the one list of conditions since."""
    if isinstance(o, list):
        return [used_on(i) for i in o]
    if not isinstance(o, dict):
        return o
    asked = o.get("conditions")
    if plain(o.get("trigger")) in ("item_used_on_block", "placed_block") and isinstance(asked, dict) and not isinstance(asked.get("location", 0), list):
        asked = dict(asked)
        every = []
        if "location" in asked:
            every.append({"condition": "minecraft:location_check", "predicate": asked.pop("location")})
        if "item" in asked:
            every.append({"condition": "minecraft:match_tool", "predicate": asked.pop("item")})
        if "block" in asked:
            every.append({"condition": "minecraft:block_state_property", "block": asked.pop("block"), **({"properties": asked.pop("state")} if "state" in asked else {})})
        return {**o, "conditions": {**asked, "location": every}}
    return {k: used_on(v) for k, v in o.items()}


def entered(o):
    """A `location` trigger's place, once beside the trigger, as what the player must be in (since 1.20)."""
    if isinstance(o, dict) and plain(o.get("trigger")) == "location":
        asked = o.get("conditions") or {}
        place = asked.get("location", {k: v for k, v in asked.items() if k != "player"})
        if isinstance(place, dict) and place and "player" not in asked:
            who = {"condition": "minecraft:entity_properties", "entity": "this", "predicate": {"location": predicates(place, "location")}}
            return {**o, "conditions": {"player": [who]}}
    return {k: entered(v) for k, v in o.items()} if isinstance(o, dict) else o


def advancement(o):
    o = entered(used_on(o))
    icon = o.get("display", {}).get("icon") if isinstance(o, dict) else None
    if isinstance(icon, dict) and "item" in icon:
        o = {**o, "display": {**o["display"], "icon": {"id": icon["item"]}}}
    if icon and "background" in o["display"]:
        o["display"]["background"] = re.sub(r"textures/(.*)\.png$", r"\1", o["display"]["background"])
    return o


def colour(n):
    return n if isinstance(n, str) else f"#{n & 0xFFFFFF:06x}"


MOOD = {"block_search_extent": 8, "offset": 2.0, "sound": "minecraft:ambient.cave", "tick_delay": 6000}


def music(m):
    return {"default": {k: v for k, v in m.items() if not (k == "replace_current_music" and not v)}}


def biome(o):
    o = dict(o)
    if "precipitation" in o:  # until 1.19.4
        o["has_precipitation"] = o.pop("precipitation") != "none"
    if "surface_builder" in o:  # until 1.18: its features are named and placed by rules of their own
        o = {k: v for k, v in o.items() if k not in ("scale", "depth", "surface_builder", "starts", "player_spawn_friendly", "category")}
        o["features"] = []  # shortcut: such a biome has none, until a mod's terrain of 1.16 or 1.17 is made in one
    if isinstance(o.get("carvers"), dict):
        found = [o["carvers"][k] for k in ("air", "liquid") if o["carvers"].get(k)]
        o["carvers"] = found[0] if len(found) == 1 else [c for f in found for c in ([f] if isinstance(f, str) else f)]
    effects, now = dict(o.get("effects", {})), {}
    sounds = {new: effects.pop(old) for new, old in (("additions", "additions_sound"), ("loop", "ambient_sound"), ("mood", "mood_sound")) if old in effects}
    if sounds and sounds != {"mood": MOOD}:
        now["minecraft:audio/ambient_sounds"] = sounds
    if "music" in effects:
        now["minecraft:audio/background_music"] = music(effects.pop("music"))
    usual = {"fog_color": 12638463, "water_fog_color": 329011}
    for k in ("fog_color", "sky_color", "water_fog_color"):
        c = effects.pop(k, None)
        if c is not None and c != usual.get(k):
            now["minecraft:visual/" + k] = colour(c)
    if "particle" in effects:
        p = effects.pop("particle")
        now["minecraft:visual/ambient_particles"] = [{"particle": p["options"], "probability": p["probability"]}]
    o["effects"] = {k: colour(v) if k.endswith("_color") else v for k, v in effects.items()}
    if now:
        o["attributes"] = {**now, **o.get("attributes", {})}
    return o


def dimension_type(o):
    if "ultrawarm" not in o:
        return o
    o = dict(o)
    look, bed, fixed = plain(o.pop("effects", "overworld")), o.pop("bed_works"), o.pop("fixed_time", None)
    hot, natural, safe, raids = o.pop("ultrawarm"), o.pop("natural"), o.pop("piglin_safe"), o.pop("has_raids")
    a = {"minecraft:gameplay/bed_rule": {"can_set_spawn": "always", "can_sleep": "when_dark", "error_message": {"translate": "block.minecraft.bed.no_sleep"}}
         if bed else {"can_set_spawn": "never", "can_sleep": "never", "explodes": True},
         "minecraft:gameplay/respawn_anchor_works": o.pop("respawn_anchor_works")}
    if natural:
        a["minecraft:gameplay/nether_portal_spawns_piglin"] = True
    if not raids:
        a["minecraft:gameplay/can_start_raid"] = False
    if safe:
        a["minecraft:gameplay/piglins_zombify"] = False
    if hot:
        a |= {f"minecraft:gameplay/{k}": True for k in ("fast_lava", "snow_golem_melts", "water_evaporates")}
        a["minecraft:visual/default_dripstone_particle"] = {"type": "minecraft:dripping_dripstone_lava"}
    if look == "the_nether":
        a |= {"minecraft:gameplay/sky_light_level": 4.0, "minecraft:visual/ambient_light_color": "#302821", "minecraft:visual/fog_end_distance": 96.0,
              "minecraft:visual/fog_start_distance": 10.0, "minecraft:visual/sky_light_color": "#7a7aff", "minecraft:visual/sky_light_factor": 0.0}
        o |= {"cardinal_light": "nether", "skybox": "none", "timelines": "#minecraft:in_nether"}
    else:
        a["minecraft:audio/ambient_sounds"] = {"mood": MOOD}
        if look == "the_end":
            a |= {"minecraft:visual/ambient_light_color": "#3f473f", "minecraft:visual/fog_color": "#181318", "minecraft:visual/sky_color": "#000000",
                  "minecraft:visual/sky_light_color": "#ac60cd", "minecraft:visual/sky_light_factor": 0.0}
            o |= {"skybox": "end", "timelines": "#minecraft:in_end", "default_clock": "minecraft:the_end"}
        else:
            a |= {"minecraft:visual/ambient_light_color": "#0a0a0a", "minecraft:visual/cloud_color": "#ccffffff", "minecraft:visual/cloud_height": 192.33,
                  "minecraft:visual/fog_color": "#c0d8ff", "minecraft:visual/sky_color": "#78a7ff"}
            o |= {"timelines": "#minecraft:in_overworld", "default_clock": "minecraft:overworld"} if fixed is None else {}
    if fixed is not None:
        o["has_fixed_time"] = True
    if not o.get("infiniburn", "#").startswith("#"):  # until 1.18.1
        o["infiniburn"] = "#" + o["infiniburn"]
    return {"min_y": 0, "height": 256, **o, "attributes": a, "has_ender_dragon_fight": False}  # both unsaid until 1.17


def feature(o):
    def change(o):
        if plain(o.get("type")) == "tree" and isinstance(o.get("config"), dict) and "dirt_provider" in o["config"]:
            config = dict(o["config"])
            dirt, always = config.pop("dirt_provider"), config.pop("force_dirt", False)
            config["below_trunk_provider"] = dirt if always else {"type": "minecraft:rule_based_state_provider", "rules": [{
                "if_true": {"type": "minecraft:not", "predicate": {"type": "minecraft:matching_block_tag", "tag": "minecraft:cannot_replace_below_tree_trunk"}},
                "then": dirt}]}
            return {**o, "config": config}
        return o
    return each(o, change)


def noise_settings(o):
    router = o.get("noise_router")
    if not isinstance(router, dict) or "initial_density_without_jaggedness" not in router:
        return o
    router = dict(router)
    # shortcut: where the ground will be is asked of the old rough density, by steps as before; 26.1's own worlds have a finer way
    rough = router.pop("initial_density_without_jaggedness")
    low, high = o["noise"]["min_y"], o["noise"]["min_y"] + o["noise"]["height"]
    router["preliminary_surface_level"] = 0.0 if not o.get("aquifers_enabled") else {
        "type": "minecraft:find_top_surface", "cell_height": 4 * o["noise"]["size_vertical"], "lower_bound": low, "upper_bound": float(high),
        "density": {"type": "minecraft:add", "argument1": rough, "argument2": -0.390625}}
    return {**o, "noise_router": router}


def wolf(o):
    looks = {k: o.get(k + "_texture") for k in ("angry", "tame", "wild")}
    if None in looks.values():
        return o
    return {"assets": looks, "baby_assets": looks, "spawn_conditions": [{"condition": {"type": "minecraft:biome", "biomes": o["biomes"]}, "priority": 1}]}


def without(*keys):
    return lambda o: {k: v for k, v in o.items() if k not in keys}


RULES = {"recipe": recipe, "advancement": advancement, "biome": biome, "dimension_type": dimension_type, "configured_feature": feature,
         "placed_feature": feature, "noise_settings": noise_settings, "wolf_variant": wolf,
         "trim_material": without("ingredient", "item_model_index"), "trim_pattern": without("template_item")}

if __name__ == "__main__":
    assert older("data/forge/tags/items/glass/colorless.json", {"values": ["#forge:sand"]}) == \
        ("data/c/tags/item/glass_blocks/colorless.json", {"values": ["#c:sands"]})
    assert recipe({"type": "minecraft:crafting_shapeless", "ingredients": [{"tag": "forge:ingots/iron"}, [{"item": "a:b"}, {"item": "a:c"}]],
                   "result": {"item": "a:d", "count": 2}}) == \
        {"type": "minecraft:crafting_shapeless", "ingredients": ["#c:ingots/iron", ["a:b", "a:c"]], "result": {"id": "a:d", "count": 2}}
    assert older("data/a/loot_tables/blocks/b.json", {"pools": [{"rolls": 1, "conditions": [{"condition": "minecraft:match_tool", "predicate": {
        "enchantments": [{"enchantment": "minecraft:silk_touch", "levels": {"min": 1}}]}}]}]}) == ("data/a/loot_table/blocks/b.json", {"pools": [
            {"rolls": 1, "conditions": [{"condition": "minecraft:match_tool", "predicate": {"predicates": {"minecraft:enchantments": [
                {"enchantments": "minecraft:silk_touch", "levels": {"min": 1}}]}}}]}]})
    assert numbers({"a": {"type": "minecraft:uniform", "value": {"min_inclusive": 1}}}) == {"a": {"type": "minecraft:uniform", "min_inclusive": 1}}
    assert dict(item_definitions(["assets/a/models/item/b.json"])) == {"assets/a/items/b.json": {"model": {"type": "minecraft:model", "model": "a:item/b"}}}
    assert biome({"precipitation": "none", "surface_builder": "a:b", "depth": 0.1, "features": [["a:c"]], "carvers": {}}) == \
        {"has_precipitation": False, "features": [], "carvers": [], "effects": {}}
    print("ok")
