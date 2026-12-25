"""Writes command functions into a world that place every mod block and mob, a page at a time, to look them over in game.

    python scripts/survey.py old2           then in game: /reload, /function survey:b0, survey:b1, ..., survey:m0, ...

Fluids come last: they flow. A page's blocks are 2 apart on a floor at X, Y, Z (16 along x, 12 along z), in the order of survey.json next to
the functions; survey:check says which of the page's blocks are no longer there. Mobs stand 6 apart, 6 by 4.
"""
import json
import os
import re
import sys
from pathlib import Path

CACHE = Path(__file__).resolve().parents[2] / "cache"
SAVES = Path(os.environ["APPDATA"]) / "horizon" / "instances" / "copperbrew-test" / "saves"
X, Y, Z = 0, 200, 0
ACROSS, DOWN = 16, 12


def exports():
    pack = (CACHE / "test-mods" / "pack-arguments.txt").read_text(encoding="utf-8").split("\n")
    for path in pack:
        if re.search(r"export-[^\\/]*\.json$", path):
            yield json.loads(Path(path).read_text(encoding="utf-8"))


def state(block):
    said = ",".join(f"{k}={v}" for k, v in (block.get("default_state") or {}).items())
    return block["id"] + (f"[{said}]" if said else "")


def pages(things, size):
    return [things[i:i + size] for i in range(0, len(things), size)]


def main():
    pack = SAVES / sys.argv[1] / "datapacks" / "survey"
    out = pack / "data" / "survey" / "function"
    out.mkdir(parents=True, exist_ok=True)
    (pack / "pack.mcmeta").write_text(json.dumps({"pack": {"description": "survey", "min_format": 1, "max_format": 999, "pack_format": 100, "supported_formats": [1, 999]}}))
    blocks, mobs, fluids, taken = [], [], [], set()
    for e in exports():
        name = lambda thing: thing["id"].split(":")[0]
        e["blocks"] = [b for b in e["blocks"] if name(b) not in taken]  # a newer version of the mod has the names
        e["creatures"] = [c for c in e.get("creatures", []) if name(c) not in taken]
        taken |= {name(thing) for thing in [*e["blocks"], *e["creatures"]]}
        for b in e["blocks"]:
            flows = b.get("template") in ("minecraft:water", "minecraft:lava") or "fluid" in b.get("java_class", "").lower()
            if not b.get("java_portal"):
                (fluids if flows else blocks).append(state(b))
        mobs += [c["id"] for c in e.get("creatures", []) if c.get("living") and c.get("summonable")]
    blocks, mobs = list(dict.fromkeys(blocks + fluids)), list(dict.fromkeys(mobs))
    x1, z1 = X + ACROSS * 2, Z + DOWN * 2
    clear = [f"kill @e[type=!player,x={X - 20},y={Y - 20},z={Z - 20},dx=90,dy=60,dz=80]"] + [
        f"fill {X - 1} {y} {Z - 1} {x1} {y + 3} {z1} air strict" for y in range(Y + 1, Y + 13, 4)] + [
        f"fill {X - 1} {Y} {Z - 1} {x1} {Y} {z1} smooth_stone strict"]
    (out / "clear.mcfunction").write_text("\n".join(clear))
    for n, page in enumerate(pages(blocks, ACROSS * DOWN)):
        at = [(X + i % ACROSS * 2, Y + 1, Z + i // ACROSS * 2) for i in range(len(page))]
        (out / f"b{n}.mcfunction").write_text("\n".join(clear + [f"setblock {x} {y} {z} {b} strict" for (x, y, z), b in zip(at, page)]))
        (out / f"c{n}.mcfunction").write_text("\n".join(
            f"execute unless block {x} {y} {z} {b.split('[')[0]} run say GONE {b}" for (x, y, z), b in zip(at, page)))
    for n, page in enumerate(pages(mobs, 24)):
        (out / f"m{n}.mcfunction").write_text("\n".join(clear + [
            f"summon {m} {X + 2 + i % 6 * 6} {Y + 1} {Z + 2 + i // 6 * 6} {{NoAI:1b,PersistenceRequired:1b,Silent:1b}}" for i, m in enumerate(page)]))
    (pack / "survey.json").write_text(json.dumps({"blocks": pages(blocks, ACROSS * DOWN), "mobs": pages(mobs, 24)}, indent=0))
    print(len(blocks), "blocks on", len(pages(blocks, ACROSS * DOWN)), "pages;", len(mobs), "mobs on", len(pages(mobs, 24)), "pages")


if __name__ == "__main__":
    main()
