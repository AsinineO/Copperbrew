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
import hashlib
import json
import re
import shutil
import sys
import zipfile
from pathlib import Path


def mod_identity(jar):
    """A mod jar's id and version, from Fabric's fabric.mod.json or NeoForge's neoforge.mods.toml
    (its first mod), and whether it carries assets or data to layer."""
    with zipfile.ZipFile(jar) as z:
        names = z.namelist()
        if "fabric.mod.json" in names:
            meta = json.loads(z.read("fabric.mod.json").decode("utf-8"))
            mod_id, version = meta["id"], str(meta["version"])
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


# The block properties Horizon nightly-2026-12-13 accepts (newer builds add ignited_by_lava,
# replaceable, instrument and skip_same_block_faces). The game refuses a whole mod over one unknown
# key, so the others are left out for this build.
NIGHTLY_2026_12_13 = ["hardness", "explosion_resistance", "light", "dynamic_light", "requires_tool",
                      "friction", "map_color", "sounds", "random_ticks", "render_shape", "push_reaction",
                      "occludes", "destroy_overlay"]


def declaration(entry, properties):
    out = {k: v for k, v in entry.items() if k != "id" and not k.startswith("java_")}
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


def java_features(jar, mod):
    """Points each worldgen feature of the jar that uses a kind of its own anywhere (a tree or a
    decoration Horizon has no code for) at the bridge's feature kind, which runs the feature from
    the jar's own file through the mod's own code. Returns how many."""
    count = 0
    with zipfile.ZipFile(jar) as z:
        for name in z.namelist():
            parts = name.split("/")
            if (len(parts) < 5 or parts[0] != "data" or parts[2:4] != ["worldgen", "feature"]
                    or not name.endswith(".json")):
                continue
            try:
                value = json.loads(z.read(name).decode("utf-8"))
            except ValueError:
                continue
            if any(":" in t and not t.startswith("minecraft:") for t in kinds(value, set())):
                path = "/".join(parts[4:])[:-len(".json")]
                write_json(mod / "data" / parts[1] / "worldgen" / "feature" / f"{path}.json",
                           {"type": "copperbrew_bridge:java", "feature": f"{parts[1]}:{path}"})
                count += 1
    return count


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8", newline="\n")


def toml_string(s):
    return json.dumps(s)


def enable(home, mod_id, on=True):
    """Turns a Horizon mod on or off in the instance's horizon-mods.txt (off keeps its files)."""
    enabled = home / "horizon-mods.txt"
    existing = enabled.read_text(encoding="utf-8").splitlines() if enabled.exists() else []
    kept = [l for l in existing if not l.startswith(f"mod.{mod_id}:")]
    enabled.write_text("\n".join(kept + [f"mod.{mod_id}:{'true' if on else 'false'}"]) + "\n", encoding="utf-8", newline="\n")


BRIDGE_SOURCE = Path(__file__).resolve().parent.parent / "horizon-bridge"


def install_bridge(home, export, command):
    """Copies the native bridge mod into the instance with its bridge_config.rs, and turns it on."""
    target = home / "horizon-native-mods" / "copperbrew_bridge"
    if target.exists():
        shutil.rmtree(target)
    shutil.copytree(BRIDGE_SOURCE, target, ignore=shutil.ignore_patterns(".horizon", "target", "bridge_config.rs"))
    work = home / "copperbrew"
    work.mkdir(exist_ok=True)
    block_items = sorted([b["id"] for b in export.get("blocks", []) if b.get("item")]
                         + [i["id"] for i in export.get("items", []) if "block" in i])
    blocks = sorted(b["id"] for b in export.get("blocks", []))
    own_behaviour = sorted(b["id"] for b in export.get("blocks", []) if b.get("java_own_behaviour"))
    # The mods' biome regions (TerraBlender's, collected by the export): large, so in a file the
    # bridge reads at startup rather than in the compiled config.
    regions = export.get("biome_regions", [])
    (work / "biome_regions.json").write_text(json.dumps(regions), encoding="utf-8")
    # Every block's property names, so the bridge can name the states world generation hands it.
    (work / "block_properties.json").write_text(json.dumps(export.get("block_properties", {})), encoding="utf-8")
    # The mods' blocks' tint sources (grass, foliage, a fixed colour...), as the mods registered them.
    (work / "block_tints.json").write_text(json.dumps(export.get("block_tints", {})), encoding="utf-8")
    config = json.dumps({"command": command, "dir": str(work), "placed_by": block_items, "blocks": blocks,
                         "own_behaviour": own_behaviour,
                         "biome_regions": "biome_regions.json", "block_properties": "block_properties.json",
                         "block_tints": "block_tints.json"},
                        indent=2)
    (target / "src" / "bridge_config.rs").write_text(
        "// Written by scripts/horizon_pack.py for this instance.\npub const CONFIG: &str = r####\"" + config
        + "\"####;\n", encoding="utf-8", newline="\n")
    enable(home, "copperbrew_bridge")
    print(f"{target}: native bridge, {len(block_items)} block items run their block's own placement code")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("export")
    ap.add_argument("--jar", action="append", default=[], help="a mod jar whose assets and data to layer")
    ap.add_argument("--instance", required=True, help="the Horizon instance's game folder")
    ap.add_argument("--id", default="copperbrew_fabric")
    ap.add_argument("--disable", action="append", default=[],
                    help="a Horizon mod of the instance to turn off (another Copperbrew set), keeping its files")
    ap.add_argument("--properties", default=",".join(NIGHTLY_2026_12_13),
                    help="block properties the target Horizon build accepts, comma-separated ('all' for every one)")
    ap.add_argument("--bridge", metavar="JAVA_COMMAND_JSON",
                    help="also install the native bridge mod (horizon-bridge/), which starts Copperbrew with this "
                         "command (a JSON list, run in the instance's copperbrew/ folder) and runs the mods' own "
                         "code for their blocks")
    args = ap.parse_args()

    export = json.loads(Path(args.export).read_text(encoding="utf-8"))
    properties = None if args.properties == "all" else set(args.properties.split(","))
    home = Path(args.instance)
    mod = home / "horizon-mods" / args.id
    if mod.exists():
        shutil.rmtree(mod)
    mod.mkdir(parents=True)

    counts = {}
    for kind, folder in (("blocks", "block"), ("items", "item"), ("creative_tabs", "creative_tab")):
        for entry in export.get(kind, []):
            ns, path = entry["id"].split(":", 1)
            write_json(mod / "data" / ns / "horizon" / folder / f"{path}.json", declaration(entry, properties))
            counts[kind] = counts.get(kind, 0) + 1

    jars = []
    store = home / "jars"
    store.mkdir(parents=True, exist_ok=True)
    for jar in args.jar:
        jar_id, version, has_layers = mod_identity(jar)
        if not has_layers:
            continue
        digest = sha512(jar)
        target = store / f"{digest}.jar"
        if not target.exists():
            shutil.copyfile(jar, target)
        jars.append((jar_id, version, digest))
        if args.bridge:
            counts["java_features"] = counts.get("java_features", 0) + java_features(jar, mod)

    # The mods' conditional data files whose conditions Horizon cannot answer (a mod's own
    # condition, a Java mod being loaded), answered by the mods in Java at export: a copy saying only
    # yes or no, which Horizon puts in front of the jar's file.
    answered = export.get("data_conditions", {})
    for jar in args.jar:
        with zipfile.ZipFile(jar) as z:
            for path, holds in answered.items():
                if path in z.namelist():
                    data = json.loads(z.read(path).decode("utf-8"))
                    data["neoforge:conditions"] = [{"type": "neoforge:true" if holds else "neoforge:false"}]
                    write_json(mod / path, data)
                    counts["conditions"] = counts.get("conditions", 0) + 1

    namespaces = [ns for ns in export.get("namespaces", []) if ns != args.id]
    lines = [
        f"id = {toml_string(args.id)}",
        'name = "Mods through Copperbrew"',
        'version = "0.1.0"',
        'description = "Blocks, items and creative tabs of Fabric and NeoForge mods, read from the mods running in Copperbrew."',
        'authors = ["Copperbrew"]',
        'api = "0.2"',
        'side = "both"',
        'capabilities = ["registries"]',
        "namespaces = [" + ", ".join(toml_string(ns) for ns in namespaces) + "]",
    ]
    for jar_id, version, digest in jars:
        lines += ["", "[[jar]]", f"id = {toml_string(jar_id)}", f"version = {toml_string(version)}",
                  f"sha512 = {toml_string(digest)}"]
    (mod / "horizon-mod.toml").write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")

    enable(home, args.id)
    for other in args.disable:
        enable(home, other, on=False)
    if args.bridge:
        install_bridge(home, export, json.loads(args.bridge))

    print(f"{mod}: {counts.get('blocks', 0)} blocks, {counts.get('items', 0)} items, "
          f"{counts.get('creative_tabs', 0)} creative tabs, {len(jars)} jar layers, "
          f"{counts.get('java_features', 0)} features placed by the mods' own code, "
          f"{counts.get('conditions', 0)} conditional data files answered by the mods")
    left = export.get("mod_component_types_left_out", [])
    if left:
        print("component types the mods registered, left out until the behaviour bridge: " + ", ".join(left))
    for w in export.get("warnings", []):
        print("warning: " + w, file=sys.stderr)


if __name__ == "__main__":
    main()
