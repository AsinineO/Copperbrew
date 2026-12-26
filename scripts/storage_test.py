"""Storage between two versions' mods, without the game: a BuildCraft quarry (1.12.2) fills another
version's chest through a pipe, each version in its own front end.

    python scripts/storage_test.py 1.16.5 ironchest:iron_chest
    python scripts/storage_test.py 1.7.10 divinerpg:bonechest --chute 1.21.1    Create's smart chute, from one to another
"""
import collections
import re
import sys
import tempfile

from engine_test import WORK, Engine

QUARRY, PIPES, CHEST, POWER = (8, 64, 8), [(7, 64, 8), (6, 64, 8)], (5, 64, 8), (9, 64, 8)
UNDER = (5, 62, 8)


class Near(Engine):
    """An engine that sees another one's storages, as the bridge shows them (lib.rs `storage`)."""
    owner = None
    told_storage = 0

    def dug(self):
        return sum(1 for p, s in self.blocks.items() if p[1] < 64 and s.startswith("minecraft:air"))

    def answer(self, m):
        if m["q"] == "storage":
            state = self.state(*m["pos"])
            if tuple(m["pos"]) not in (CHEST, UNDER):
                return {"none": True}
            self.told_storage += 1
            done = self.owner.call("storage", op="storage", dim="minecraft:overworld", pos=m["pos"], state=state,
                                   **{k: m[k] for k in ("side", "moves", "fits") if k in m})
            if "-v" in sys.argv:
                print(m, "->", {k: done.get(k) for k in ("left", "taken", "error")})
            return {k: done[k] for k in ("none", "slots", "limits", "room", "left", "taken") if k in done}
        return super().answer(m)


def held(engine, at=CHEST):
    done = engine.call("look", op="storage", dim="minecraft:overworld", pos=list(at), state=engine.state(*at))
    assert "slots" in done, f"no storage there: {done}"
    return [s for s in done["slots"] if s]


def chute(loader, chest, by):
    owner, near = Engine(loader, WORK / f"storage-owner-{loader}.log"), Near(by, WORK / "storage-near.log")
    near.owner, near.blocks = owner, owner.blocks
    for e in (owner, near):
        e.near = []
        e.call("world", op="world", dir=tempfile.mkdtemp())
    owner.set(CHEST, chest)
    owner.set(UNDER, chest)
    owner.call("put", op="storage", dim="minecraft:overworld", pos=list(CHEST), state=chest, moves=[{"slot": 0, "put": '{id:"minecraft:cobblestone",count:20}'}])
    middle = (5, 63, 8)
    near.set(middle, "create:smart_chute[powered=false]")
    for now in range(400):
        near.tick(now, made=[middle] if now == 0 else ())
    print("asked", near.told_storage, "; above", held(owner), "; below", held(owner, UNDER))
    print("PASS" if not held(owner) and "20" in str(held(owner, UNDER)) else "FAIL", loader, chest, "through", by)
    for e in (owner, near):
        for count, about, lines in list(e.faults.values())[:4]:
            print(count, "x", about, "\n   ", "\n    ".join(lines[:8]))
        e.process.stdin.close()


def main():
    loader, chest = sys.argv[1:3]
    if "--chute" in sys.argv:
        return chute(loader, chest, sys.argv[sys.argv.index("--chute") + 1])
    owner = Engine(loader, WORK / f"storage-owner-{loader}.log")
    near = Near("1.12.2", WORK / "storage-near.log")
    near.owner, near.blocks = owner, owner.blocks
    for e in (owner, near):
        e.near = []
        e.call("world", op="world", dir=tempfile.mkdtemp())
        e.tick(0)
    owner.set(CHEST, chest)
    # the owner's own half: put, read, take
    put = owner.call("put", op="storage", dim="minecraft:overworld", pos=list(CHEST), state=chest, side="east",
                     moves=[{"slot": 0, "put": '{id:"minecraft:cobblestone",count:5}'}])
    print("put:", {k: put.get(k) for k in ("left", "error", "none")}, held(owner))
    took = owner.call("take", op="storage", dim="minecraft:overworld", pos=list(CHEST), state=chest, side="east",
                      moves=[{"slot": 0, "take": 9}])
    assert "5" in str(took.get("taken")) and not held(owner), took
    # a quarry's own pipe into it
    for item, pos in [("buildcraftbuilders:quarry", QUARRY), *[("buildcrafttransport:pipe_gold_item", p) for p in PIPES], ("buildcraftcore:engine.3", POWER)]:
        near.held = item
        below = [pos[0], pos[1] - 1, pos[2]]
        print(item, near.item("use_on", pos=below, state=near.state(*below), face=[0, 1, 0], hit=[pos[0] + 0.5, pos[1], pos[2] + 0.5]), near.state(*pos))
    near.set((10, 64, 8), "minecraft:redstone_block")
    near.call("power", op="neighbor", dim="minecraft:overworld", pos=list(POWER), state=near.state(*POWER), changed="minecraft:redstone_block", moved=False)
    looks = collections.defaultdict(collections.Counter)
    for now in range(1, 3601):
        for one in near.tick(now).get("drawn", []):
            for op in one["ops"] or []:
                looks[tuple(one["pos"])][op.get("item") or op.get("t") + " " + str(op.get("sprite", op.get("name", "")))] += 1
        if now % 1000 == 0:
            dug = near.dug()
            print(now, "ticks: dug", dug, "; asked", near.told_storage, "; chest", held(owner)[:4], "; dropped at", collections.Counter(str(t["at"]) for t in near.told if t.get("kind") == "item").most_common(3))
    dug = near.dug()
    stored, dropped = sum(int(re.search(r'"?count"?:(\d+)', s)[1]) for s in held(owner)), sum(t.get("kind") == "item" for t in near.told)
    print("PASS" if stored > 5 and dug - stored in (0, 1, 2) and not dropped else "FAIL", loader, chest, f"dug {dug}, stored {stored}, dropped {dropped}; the rest is in the pipe")
    for pos in (QUARRY, *PIPES):
        print("drawn at", pos, dict(looks[pos]))
    for e in (owner, near):
        for count, about, lines in list(e.faults.values())[:4]:
            print(count, "x", about, "\n   ", "\n    ".join(lines[:8]))
        e.process.stdin.close()


if __name__ == "__main__":
    main()
