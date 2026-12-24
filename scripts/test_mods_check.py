"""Checks which jars scripts/test_mods.py lets into the game, with small made-up mods: python scripts/test_mods_check.py"""
import json
import os
import tempfile
import zipfile
from pathlib import Path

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
print("ok")
