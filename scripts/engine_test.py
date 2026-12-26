"""Tries one loader's mods without the game: starts its front end as the bridge does and plays Horizon's
part with a small flat world (stone below y 64), so a fault shows in seconds.

    python scripts/engine_test.py 1.21.1                        every mod block with an entity, every mod entity
    python scripts/engine_test.py 1.21.1 --block create:depot   some blocks (name or name[state])
    python scripts/engine_test.py 1.7.10 --features 20          what its mods' code puts in new chunks
    python scripts/engine_test.py 1.20.1 --mods some/folder    other mods than the game has now
    python scripts/engine_test.py neoforge --entity witchery:imp --ticks 100 --use

LOADER is one of those test_mods.py packed last (fabric, neoforge, 1.21.1...). Prints what failed (each
fault once, with how often and where first) and what was drawn. Needs test_mods.py to have run.
"""
import argparse
import base64
import collections
import json
import re
import shutil
import struct
import subprocess
import tempfile
import time
import uuid
from pathlib import Path

import test_mods

CACHE = Path(__file__).resolve().parents[2] / "cache"
WORK = CACHE / "test-mods"
MARK = "\x01cb "
OWN = False  # an old engine in its folder `try`, with other mods than the game has
PLAYER = str(uuid.UUID(int=7))


def bridge_command(loader):
    pack = (WORK / "pack-arguments.txt").read_text(encoding="utf-8").split("\n")
    at = next((i for i, a in enumerate(pack) if a == "--loader" and pack[i + 1] == loader), None)
    if at is None or OWN:
        return test_mods.engine_command(CACHE / "old" / loader, "try"), json.loads((CACHE / "old" / loader / "export.json").read_text(encoding="utf-8"))
    return json.loads(pack[at + 3]), json.loads(Path([a for a in pack if a.endswith(f"export-{loader}.json")][0]).read_text(encoding="utf-8"))


def with_mods(loader, folder):
    """Sets up an old version's engine with the mods in `folder`, in a game folder of its own (`try`)."""
    engine, notes = CACHE / "old" / loader, {}
    game = engine / "try"
    for name in ("options.txt", "config/fml.toml"):
        if (engine / "game" / name).exists():
            (game / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(engine / "game" / name, game / name)
    test_mods.place(test_mods.usable(sorted(folder.glob("*.jar")), notes, loader), game / "mods")
    print("\n".join(f"left out {name}: {why}" for name, why in notes.items()))
    test_mods.convert(engine, "try")
    test_mods.run_export(test_mods.engine_command(engine, "try"), game, engine / "export.json", f"{loader}-try")


class Engine:
    def __init__(self, loader, log):
        command, self.export = bridge_command(loader)
        old = CACHE / "old" / loader
        folder = old / ("try" if OWN else "game") if old.exists() else CACHE / "neoforge" / "game" if loader == "neoforge" else CACHE / "engine-test"
        folder.mkdir(parents=True, exist_ok=True)
        if old.exists():
            test_mods.bridge_jar(old, command, folder)
        self.log = open(log, "w", encoding="utf-8", errors="replace")
        self.process = subprocess.Popen(command, cwd=folder, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=self.log,
                                        encoding="utf-8", errors="replace")
        self.blocks, self.asked, self.faults, self.about = {}, collections.Counter(), {}, "start"
        self.changed, self.told, self.spawned, self.worn = set(), [], [], {}
        self.read()  # ready

    def state(self, x, y, z):
        return self.blocks.get((x, y, z), "minecraft:stone" if y < 64 else "minecraft:air")

    def set(self, pos, state):
        self.blocks[tuple(pos)] = state
        self.changed.add(tuple(p >> 4 for p in pos))

    def answer(self, m):
        kind = m["q"]
        self.asked[kind] += 1
        # Horizon shows a feature the chunks around its own only.
        far = self.decorating and kind in ("get", "section") and any(
            abs((at >> 4 if kind == "get" else at) - own) > 1 for at, own in zip((m["pos"] if kind == "get" else m["at"])[::2], self.decorating))
        if far:
            return {"state": None} if kind == "get" else {"palette": [None], "data": ""}
        if kind == "get":
            return {"state": self.state(*m["pos"])}
        if kind == "set":
            self.set(m["pos"], m["state"])
            return {"ok": True}
        if kind == "section":
            sx, sy, sz = (16 * v for v in m["at"])
            palette, data = [], []
            for i in range(4096):
                s = self.state(sx + (i & 15), sy + (i >> 8), sz + (i >> 4 & 15))
                if s not in palette:
                    palette.append(s)
                data.append(palette.index(s))
            return {"palette": palette, "data": "".join(chr(0x100 + i) for i in data) if len(palette) > 1 else ""}
        return {"height": {"y": 64}, "light": {"block": 0, "sky": 15}, "structures": {"ids": []}}.get(kind, {"ok": True})

    def read(self):
        while True:
            line = self.process.stdout.readline()
            if not line:
                raise SystemExit(f"the front end ended; see {self.log.name}")
            if not line.startswith(MARK):
                self.log.write(line)
                continue
            m = json.loads(line[len(MARK):])
            if "q" in m:
                self.send(self.answer(m))
                continue
            return m

    def send(self, m):
        self.process.stdin.write(json.dumps(m) + "\n")
        self.process.stdin.flush()

    def call(self, about="", **request):
        self.about = about or self.about
        self.decorating = [v >> 4 for v in request["at"][::2]] if request["op"] == "feature" else None
        began = time.time()
        self.send(request)
        done = self.read()
        done["ms"] = round((time.time() - began) * 1000)
        for text in ([f"{done['error']}\n{done.get('trace', '')}"] if "error" in done else []) + done.get("problems", []):
            self.fault(text)
        for w in done.get("worn", []):
            self.worn[w["id"]] = sorted({o.get("sprite", o.get("item")) for o in w.get("ops") or []})
        self.told += done.get("to_players", done.get("players", []))
        return done

    def fault(self, text):
        lines = [l for l in text.strip().split("\n") if l.strip()]
        key = re.sub(r"0x[0-9a-f]+|@[0-9a-f]{4,}|\d{3,}", "#", lines[0]) + (lines[1] if len(lines) > 1 else "")
        fault = self.faults.setdefault(key, [0, self.about, lines])
        fault[0] += 1

    def tick(self, now, creatures=(), made=(), gone=()):
        changed, self.changed = [list(c) for c in self.changed], set()
        return self.call(op="creatures", dim="minecraft:overworld", players=[self.player()], game_time=now, day_time=now, clock_time=now,
                         weather=[0.0, 0.0], creatures=list(creatures), hurts=[], gone=list(gone), changed=changed, block_ticks=[], rides=[], unloaded=[], world_seed=1,
                         entities=self.near, server_start=True, server_end=True, made_block_entities=[list(p) for p in made])

    decorating = None  # the chunk a feature is being placed in

    near = [{"id": 901, "type": "minecraft:zombie", "head": 20.0, "body": 0.0,
             "nbt": {"C": {"Pos": [{"D": 4.5}, {"D": 64.0}, {"D": -6.5}], "Rotation": [{"F": 0.0}, {"F": 0.0}], "Health": {"F": 20.0}}}}]

    held = None  # an item's id, in the player's hand

    def item(self, action, **more):
        done = self.call(f"{action} {self.held}", op="item", action=action, item=self.held, dim="minecraft:overworld", player=self.player(),
                         motion=[0.0, 0.0, 0.0], entities=[], **more)
        return done.get("using") and "held in use" or done.get("result", "error")

    def player(self):
        hand = [[0, json.dumps({"id": self.held, "count": 1})]] if self.held else []
        return {"uuid": PLAYER, "id": 900, "body": 0.0, "name": "Tester", "pos": [0.5, 64.0, -6.5], "sneaking": False, "creative": True, "selected": 0,
                "look": [0.0, 0.0], "health": 20.0, "max_health": 20.0, "food": [20, 5.0], "effects": [],
                "xp": {"level": 0, "progress": 0.0, "total": 0}, "inventory": hand, "inventory_hash": "0"}


def dimensions(e, chunks):
    """Has the engine make chunks of each mod dimension: their biomes, their terrain, and what goes on it."""
    for d in e.export["java_dimensions"]:
        about, dim, side = d["id"], d["id"], int(chunks ** .5)
        kinds, blocks, placed, spent = set(), collections.Counter(), 0, 0
        for n in range(side * side):
            x, z = n % side, n // side
            if n % 16 == 0:
                area = e.call(about, op="biomes", dim=dim, seed=1, qx=x * 4, qz=z * 4, size=16)
                kinds |= set(memoryview(base64.b64decode(area.get("data", ""))).cast("H"))
            made = e.call(about, op="chunk", dim=dim, seed=1, x=x, z=z)
            spent += made["ms"]
            for s in made.get("sections", []):
                for k, many in collections.Counter(memoryview(base64.b64decode(s["data"])).cast("H")).items():
                    blocks[s["palette"][k].split("[")[0]] += many
        ns = dim.split(":")[0]
        if any(f["id"] == f"{ns}:code/dimension" for f in e.export.get("code_features", [])):
            for n in range(side * side):
                made = e.call(about, op="feature", feature=f"{ns}:code/dimension", dim=dim, seed=n, world_seed=1, at=[n % side * 16, 64, n // side * 16], placed=True)
                placed += len(made.get("writes") or [])
        blocks.pop("minecraft:air", None)
        print(f"{dim}: {side * side} chunks, {spent / max(1, side * side):.0f} ms each; biomes {[d['possible_biomes'][k] for k in sorted(kinds)][:6]}; "
              f"blocks {dict(blocks.most_common(6))}; {placed} placed on them")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("loader")
    ap.add_argument("--block", action="append", default=[])
    ap.add_argument("--entity", action="append", default=[])
    ap.add_argument("--ticks", type=int, default=20)
    ap.add_argument("--use", action="store_true", help="right-click each block with an empty hand")
    ap.add_argument("--faults", type=int, default=25, help="how many faults to print")
    ap.add_argument("--lines", type=int, default=7, help="lines of each fault")
    ap.add_argument("--dimensions", type=int, default=0, help="make this many chunks of each of its mods' dimensions")
    ap.add_argument("--item", action="append", help="use only this item (may be given more than once)")
    ap.add_argument("--items", action="store_true", help="use each item that has code of its own: on a block, in the air, held, let go, on a pig")
    ap.add_argument("--features", type=int, default=0, metavar="N", help="place what the mods' code generates, in N chunks")
    ap.add_argument("--mods", type=Path, metavar="FOLDER", help="an old version's engine with the mods in FOLDER in place of the game's")
    ap.add_argument("--own", action="store_true", help="as the last --mods left it")
    args = ap.parse_args()
    global OWN
    OWN = args.own or args.mods is not None
    if args.mods:
        with_mods(args.loader, args.mods)
    began = time.time()
    e = Engine(args.loader, WORK / f"engine-test-{args.loader}.log")
    print(f"ready after {time.time() - began:.0f} s")
    if not args.block and not args.entity and not args.items and not args.features and not args.dimensions:
        args.block = [b["id"] for b in e.export["blocks"] if b.get("java_block_entity") and "debug" not in b["id"]]  # AE2's item generator lists 20 million stacks
        args.entity = [c["id"] for c in e.export.get("creatures", [])]
    e.call("world", op="world", dir=tempfile.mkdtemp(prefix="engine-test-"))
    clock = 0
    e.tick(clock)
    drawn, opened, moved = {}, collections.Counter(), collections.Counter()
    # Blocks in groups, three apart, then entities; the last group is taken away before the next comes.
    for start in range(0, len(args.block), 16):
        group = {(3 * (i % 4) - 5, 64, 3 * (i // 4)): name for i, name in enumerate(args.block[start:start + 16])}
        for pos, name in group.items():
            e.set(pos, name)
        e.about = ", ".join(group.values())
        for t in range(args.ticks):
            clock += 1
            done = e.tick(clock, made=group if t == 0 else ())
            for d in done.get("drawn", []):
                name = group.get(tuple(d["pos"]))
                if name and d.get("ops"):
                    drawn[name] = sum(len(o.get("v", [0] * 16)) // 16 for o in d["ops"])
                    moved[name] += t > 1
        for pos, name in group.items() if args.use else ():
            done = e.call(name, op="use", dim="minecraft:overworld", pos=list(pos), state=e.state(*pos), player=e.player(), side="server")
            opened[done.get("result", "error")] += 1
        for pos in group:
            e.set(pos, "minecraft:air")
    if args.dimensions:
        dimensions(e, args.dimensions)
    for n, kind in enumerate(args.entity):
        body = {"id": 1000 + n, "uuid": str(uuid.UUID(int=1000 + n)), "type": kind, "pos": [2.5, 64.0, 2.5], "rot": [0.0, 0.0], "fresh": True}
        e.about = kind
        for t in range(args.ticks):
            clock += 1
            done = e.tick(clock, creatures=[body])
            body["fresh"] = False
            c = next(iter(done.get("creatures", [])), None)
            if c is None:
                break
            body["pos"] = c["pos"]
            drawn[kind] = sum(len(o.get("v", [0] * 16)) // 16 for o in c["draw"]) if c.get("draw") else drawn.get(kind) or len(c.get("pose", []))
            if c.get("dead") or c.get("gone"):
                break
        e.tick(clock, gone=[body["uuid"]])
    acted, unplaced = {}, []
    for name, told in e.export.get("item_actions", {}).items() if args.items or args.item else ():
        if args.item and name not in args.item or "debug" in name:  # developers' tools: IC2's closes the output the bridge answers on
            continue
        e.held, does = name, told["actions"]
        on = {"pos": [0, 63, 0], "hit": [0.5, 64.0, 0.5], "face": [0, 1, 0]}
        for action in ("use_first", "use_on", "use", "mine"):
            if action in does:
                acted.setdefault(action, collections.Counter())[result := e.item(action, **on)] += 1
                if action == "use_on" and result == "fail":
                    unplaced.append(name)
                if result == "held in use":
                    for left in range(20, 16, -1):
                        e.item("tick", left=left)
                    e.item("release", left=16)
                    if "finish" in does:
                        e.item("use", **on)
                        e.item("finish")
        for kind in {"entity", "hurt"} & {*does}:
            e.call(f"{kind} {name}", op="click", kind="item_" + kind, item=name, dim="minecraft:overworld", player=e.player(),
                   entity={"id": 900, "type": "minecraft:pig", "nbt": {"C": {"Pos": [{"D": 2.5}, {"D": 64.0}, {"D": 2.5}]}}})
        if "carry" in does:
            clock += 1
            e.tick(clock)
        left_there = [p for p, state in e.blocks.items() if state != "minecraft:air"]
        for pos in left_there:
            e.set(pos, "minecraft:stone" if pos[1] < 64 else "minecraft:air")
        if left_there:
            e.blocks.clear()
        born = [m for m in e.told if m.get("kind") == "entity"]  # a spawn egg's creature would stand where the next block goes
        if born:
            e.told = [m for m in e.told if m not in born]
            clock += 1
            e.tick(clock, gone=[str(uuid.UUID(bytes=struct.pack(">4i", *map(int, i)))) for m in born
                                if (i := re.findall(r"-?\d+", (re.search(r"UUID:\s*\[I;([^\]]*)", m["nbt"]) or [0, ""])[1]))])
            clock += 1
            e.tick(clock)
    grown, slowest = collections.Counter(), (0, "")
    for f in e.export.get("code_features", []) if args.features else ():
        for n in range(args.features):
            done = e.call(f["id"], op="feature", feature=f["id"], at=[16 * n, 64, 160], seed=n, placed=True, dim=f.get("dim", "minecraft:overworld"), world_seed=1)
            grown.update({w[3].split("[")[0]: 1 for w in done.get("writes", [])})
            slowest = max(slowest, (done["ms"], f["id"]))
    if grown:
        print(f"generated (slowest {slowest}):", dict(grown.most_common(40)))
    if acted:
        print("items:", {action: dict(results) for action, results in acted.items()})
        print("failed to place:", ", ".join(unplaced)[:1500])
    blank = [k for k in [*args.block, *args.entity] if not drawn.get(k)]
    print(f"{len(args.block)} blocks and {len(args.entity)} entities, {clock} ticks in {time.time() - began:.0f} s; "
          f"{len(e.faults)} kinds of fault; drawn by their own code: {len(drawn)}; asked {dict(e.asked)}"
          + (f"; used: {dict(opened)}" if opened else ""))
    print("kept moving:", ", ".join(k for k, n in moved.items() if n > args.ticks / 3)[:1000])
    if len(drawn) <= 12:
        print("faces drawn:", drawn)
    print("not drawn:", ", ".join(blank)[:1500])
    print("drawn on others:", e.worn)
    for key, (n, about, lines) in sorted(e.faults.items(), key=lambda f: -f[1][0])[:args.faults]:
        print(f"\n{n} x ({about[:120]})\n  " + "\n  ".join(l.strip()[:230] for l in lines[:args.lines]))
    # What the loader's event bus or the bridge only logged.
    logged = collections.Counter(re.sub(r"^.*?(?=Exception caught|Copperbrew:)", "", l.strip())[:230] for l in
                                 Path(e.log.name).read_text(encoding="utf-8", errors="replace").splitlines() if "Exception caught during firing" in l or "Copperbrew: " in l)
    print("\nlogged:", *(f"{n} x {l}" for l, n in logged.most_common(args.faults)), sep="\n  ")
    e.process.stdin.close()
    try:
        e.process.wait(20)
    except subprocess.TimeoutExpired:
        e.process.kill()


if __name__ == "__main__":
    main()
