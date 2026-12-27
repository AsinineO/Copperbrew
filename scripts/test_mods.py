"""Builds the Copperbrew test game from the mod jars in one folder.

    python scripts/test_mods.py            build the test game from PROJECT/test-mods
    python scripts/test_mods.py --setup    make PROJECT/test-mods (once), with the mods tested so far

Drop Fabric and NeoForge jars (for Minecraft 26.3) into PROJECT/test-mods, take out the ones you do
not want, and start the game: it runs this script when the folder changed (--from-game). It:

1. sorts the jars by loader (fabric.mod.json or META-INF/neoforge.mods.toml) and leaves out those
   that cannot run here (`copperbrew scan`), saying why in "Mods report.txt"; mods for 26.1 and 26.2
   are rewritten for 26.3 first, as copies in cache/test-mods/translated (scripts/translate.py);
2. Fabric: copies the jars each mod bundles (META-INF/jars) to cache/test-mods/bundled and writes
   the Fabric front end's mod list and the bridge's Java command, cache/test-mods/bridge-fabric.json;
3. NeoForge: makes cache/neoforge/game/mods hold exactly the folder's NeoForge jars (copies; a jar
   taken out is moved to PROJECT/old-builds/test-mods-removed, never deleted);
4. starts each loader once to export what the mods register, packs both exports into one Horizon
   content mod in the copperbrew-test instance, and gives it to the built game; the bridge is only
   built again when its own code changed. A mod that keeps the others from starting is left out.

None of the folder's jars is changed. The Fabric patched-class cache notices a changed mod list by
itself, so the first start after a change is slower.
"""
import argparse
import concurrent.futures
import ctypes
import filecmp
import hashlib
import json
import msvcrt
import os
import re
import shutil
import subprocess
import sys
import threading
import time
import tomllib
import zipfile
from ctypes import wintypes
from pathlib import Path

import legacy_layer
import old_data
import older_data
import translate

REPO = Path(__file__).resolve().parent.parent
PROJECT = REPO.parent
DROP = PROJECT / "test-mods"
CACHE = PROJECT / "cache"
WORK = CACHE / "test-mods"
SCAN = REPO / "target" / "release" / "copperbrew.exe"
OLD = PROJECT / "old-builds" / "test-mods-removed"
APPDATA = Path(os.environ.get("APPDATA", ""))
INSTANCE = APPDATA / "horizon" / "instances" / "copperbrew-test"
LAUNCHER = Path(r"F:\horizon\Horizon Launcher\horizon-launcher.exe")
NEO_GAME = CACHE / "neoforge" / "game"
OLD_ENGINES = CACHE / "old"
LEGACY = ("1.12.2", "1.7.10")  # their files are of another shape: the engine writes them itself
NEO_FRONTEND = CACHE / "neoforge-frontend"
FABRIC_LOADER = CACHE / "fabric-frontend" / "copperbrew-fabric.jar"
FABRIC_TEMPLATE = CACHE / "bridge-command5.json"
NEO_COMMAND = CACHE / "bridge-command-tf.json"
RECORD = INSTANCE / "copperbrew" / "mods_folder.json"  # the folder as last prepared; the game compares it
MC_CLASSPATH = CACHE / "mc-26.3-classpath.txt"
FRONT_END_GAME_JAR = "copperbrew-neoforge-game.jar"

# The mods tested so far, copied into the folder by --setup.
TESTED = [
    "fabric-api-0.169.4+26.3.jar", "balm-fabric-26.3-26.3.0.4.jar", "shogi-fabric-26.3-26.3.0.3.jar",
    "waystones-fabric-26.3-26.3.0.4.jar", "GlitchCore-fabric-26.3-26.3.0.0.5.jar",
    "TerraBlender-fabric-26.3-26.3.0.0.9.jar", "BiomesOPlenty-fabric-26.3-26.3.0.0.7.jar",
    "mezz_config-26.3-fabric-0.7.4.jar", "jei-26.3-fabric-31.24.0.132.jar",
    "twilightforest-26.3.0-4.11.4066-universal.jar",
    "Tinkers-Construct-NeoForge-26.3-Magnetic-Speed-Limit-Shell-Storage.jar",
    "Jade-mc26.3-Fabric-26.3.5.jar", "Terralith_26.3_v2.6.5+26.3.jar", "carryon-fabric-26.3-2.12.4.jar",
    "cloth-config-26.1.170.jar", "lithostitched-2.0.8-fabric-26.3.jar", "rustling_leaves-fabric-26.3-2.9.3.jar",
    "sound-physics-remastered-fabric-1.5.5+26.3.jar", "travelersbackpack-fabric-26.3-11.4.8.jar",
    "visuality-0.8.0+26.4.jar",
]

README = """Copperbrew test mods
====================

Put Fabric or NeoForge mod jars for Minecraft 26.3 in this folder. Take out the ones you do not
want to test (keep a copy elsewhere if you want them later). Then
start the game. It sees that the folder changed, closes, gets the mods ready in a window of its own
(a few minutes) and starts again by itself. "Mods report.txt" here then says which mods are in the
game, and why any was left out.

Start it with the launcher's Play button (instance copperbrew-test) once the launcher is 0.2.126 or
newer; older ones start plain Horizon, so use "Play test game.bat" until then.

Mods often need other mods (a library, Fabric API, Balm, GlitchCore...): put those here too.
"Build test game.bat" does the same work without starting the game.
"""

# The build of Horizon the bridge is made for (horizon-bridge/horizon-mod.toml pins its source).
HORIZON = "nightly-2026-12-20-c666da0"
BAT = """@echo off
cd /d "%~dp0"
python "{script}"{args}
pause
"""


def say(text):
    print(text, flush=True)
    SAID.append(text)


SAID = []  # what was said, for the window


def in_a_window(work):
    """Runs `work` behind a small window of the last thing said, from Play until the game's own window is there. It
    stays, with the reason, if that fails."""
    import tkinter
    from tkinter import ttk
    WORK.mkdir(parents=True, exist_ok=True)
    sys.stdout = sys.stderr = open(WORK / "preparing.log", "w", encoding="utf-8", errors="replace")
    ended = []

    def run():
        try:
            work()
            ended.append(None)
        except SystemExit as e:
            ended.append("\n".join(SAID[-12:]) if e.code else None)
        except BaseException as e:
            import traceback
            traceback.print_exc()
            ended.append("\n".join([*SAID[-8:], f"{type(e).__name__}: {str(e)[-400:]}"]))
        sys.stdout.flush()

    root = tkinter.Tk()
    root.title("Horizon: getting your mods ready")
    root.configure(bg="#1e1e1e", padx=24, pady=20)
    root.resizable(False, False)
    root.protocol("WM_DELETE_WINDOW", lambda: root.destroy() if ended else root.iconify())
    tkinter.Label(root, text="Getting your mods ready", bg="#1e1e1e", fg="white", font=("Segoe UI", 15)).pack(anchor="w")
    step = tkinter.Label(root, bg="#1e1e1e", fg="#bbbbbb", font=("Segoe UI", 10), width=70, wraplength=560, justify="left", anchor="w")
    step.pack(anchor="w", pady=(6, 12))
    bar = ttk.Progressbar(root, mode="indeterminate", length=560)
    bar.pack()
    bar.start(15)

    def look():
        if ended and ended[0] is None:
            root.destroy()
        elif ended:
            bar.stop()
            root.deiconify()
            step.configure(text="The game could not be started with these mods:\n\n" + ended[0])
        else:
            steps = [s.strip(" -\n") for s in SAID if s.startswith("- ") or s.startswith("Starting")]
            step.configure(text=steps[-1][:200] if steps else "Looking at the mods folder...")
            root.after(200, look)

    look()
    threading.Thread(target=run, daemon=True).start()
    root.mainloop()
    os._exit(1 if not ended or ended[0] else 0)


def once(ask):
    """`ask` of a jar, remembered while the jar stays as it is: each is opened many times over."""
    known = {}

    def told(jar):
        try:
            key = (str(jar), os.stat(jar).st_mtime_ns, os.stat(jar).st_size)
        except OSError:
            return ask(jar)
        if key not in known:
            known[key] = ask(jar)
        return known[key]
    return told


@once
def for_forge_too(jar):
    """Whether a Fabric jar is a Forge or NeoForge mod as well."""
    with zipfile.ZipFile(jar) as z:
        return bool({"META-INF/neoforge.mods.toml", "META-INF/mods.toml"} & set(z.namelist()))


@once
def loader_of(jar):
    try:
        with zipfile.ZipFile(jar) as z:
            names = set(z.namelist())
    except (OSError, zipfile.BadZipFile):
        return None
    if "fabric.mod.json" in names:
        return "fabric"
    if "META-INF/neoforge.mods.toml" in names or "META-INF/jarjar/metadata.json" in names:
        return "neoforge"  # or a jar that only holds others
    if "META-INF/mods.toml" in names or "mcmod.info" in names:
        return "forge"
    if scan([jar])["jars"][0]["loader"] == "legacy-forge":  # its code says so
        return "forge"
    return None


class NotStarted(SystemExit):
    """The mods did not start; `mods` are the ids the log blames, if it names any."""

    def __init__(self, log):
        super().__init__(1)
        self.mods = set(re.findall(r"mixin/FATAL\] Mixin \w+ for mod (\S+) failed|Mod ID: '(\S+?)'"
                                   r"|provided by '(\S+?)'|from mod (\S+?) fail"
                                   r"|Mod (?:§.)*([\w-]+)(?:§.)* is incompatible with"
                                   r"|Failed to create mod instance\. ModID: ([\w-]+)"
                                   r"|Caught exception from (?:.+ \((\w+)\)|(\w+))\s", log))
        self.mods = {name for found in self.mods for name in found if name}
        self.files = set(re.findall(r"Error transforming file (.+?\.jar)", log))
        self.classes = {name.replace(".", "/") + ".class" for name in re.findall(r"(?:ClassNotFoundException|NoClassDefFoundError): ([\w.$/]+)", log)}


@once
def mod_ids(jar):
    with zipfile.ZipFile(jar) as z:
        if "fabric.mod.json" in z.namelist():
            return {json.loads(z.read("fabric.mod.json"), strict=False)["id"]}
        for toml in ("META-INF/neoforge.mods.toml", "META-INF/mods.toml"):
            if toml in z.namelist():
                return {m["modId"] for m in tomllib.loads(z.read(toml).decode("utf-8"))["mods"]}
        if "mcmod.info" in z.namelist():
            try:
                told = json.loads(z.read("mcmod.info").decode("utf-8-sig", "replace"), strict=False)
                return {m["modid"] for m in (told["modList"] if isinstance(told, dict) else told)}
            except (ValueError, KeyError, TypeError):  # many are written by hand, and Forge forgives them
                pass
        return set()


def runs_on(version, engine):
    """Whether a mod for Minecraft `version` runs in the engine of a later one: 1.16.3 in 1.16.5's, not 1.19 in 1.20.1's."""
    v, e = ([int(n) for n in re.findall(r"\d+", x)[:3]] for x in (version, engine))
    return v[:2] == e[:2] and v <= e


def by_engine(jars, notes):
    """Of `jars`, those made for a Minecraft that has an engine of its own (runtime/old), by its version: the
    newest whose Minecraft their code and requirements fit, else a later one of the same version line."""
    engines = sorted((p.parent.name for p in OLD_ENGINES.glob("*/command.json")), key=lambda v: [int(n) for n in v.split(".")], reverse=True)
    if not (jars and engines and SCAN.exists()):
        return {}
    checks = scan(jars)["checks"]
    old = {c["file"]: c["era"]["version"] for c in checks if c["era"]["kind"] == "older"}
    unsaid = {c["file"] for c in checks if c["era"]["kind"] == "unknown"}
    by_code = {j.name: v for j in jars if j.name in unsaid and (v := version_by_code(j)) in engines}
    left = [j for j in jars if j.name in old]
    fits = {v: {c["file"] for c in told["checks"] if c["era"]["kind"] in ("native", "unknown")}
            for v, told in zip(engines, at_once(lambda v: scan(left, v), engines))} if left else {}
    found = {}
    for jar in jars:
        if jar.name in by_code:
            found.setdefault(by_code[jar.name], []).append(jar)
    for jar in left:
        # Forge and NeoForge parted ways after 1.20.1. Fabric's run where Connector does.
        kind = loader_of(jar)
        if kind == "fabric" and not for_forge_too(jar):
            own = [v for v in engines if connector(v)]
        else:
            own = [v for v in engines if kind != "forge" or [int(n) for n in v.split(".")] <= [1, 20, 1]]
        engine = next((v for v in own if jar.name in fits[v]), None) or next((v for v in own if runs_on(old[jar.name], v)), None)
        if engine:
            found.setdefault(engine, []).append(jar)
    newest = sorted(found, key=lambda v: [int(n) for n in v.split(".")], reverse=True)
    for version in newest:
        if any(loader_of(j) == "fabric" and not for_forge_too(j) for j in found[version]):
            for jar in [j for j in found[version] if mod_ids(j) == {"fabric-api"}]:
                notes[jar.name] = "Copperbrew brings its own copy for that Minecraft"
                found[version].remove(jar)
            found[version] += connector(version)
    return dict(zip(newest, at_once(lambda version: usable(sorted(found[version], key=lambda j: j.name), notes, version), newest)))


def version_by_code(jar):
    """The Minecraft of an old Forge mod whose file does not say it: Forge's own classes moved between the two."""
    with zipfile.ZipFile(jar) as z:
        if "mcmod.info" not in z.namelist():
            return None
        for name in z.namelist():
            if name.endswith(".class"):
                code = z.read(name)
                if b"cpw/mods/fml/" in code:
                    return "1.7.10"
                if b"net/minecraftforge/fml/" in code:
                    return "1.12.2"
    return None


def at_once(ask, of):
    """`ask` of each, side by side: the analyser is a program of its own."""
    with concurrent.futures.ThreadPoolExecutor() as many:
        return list(many.map(ask, of))


def connector(version):
    """The jars that let an old engine run Fabric's mods (runtime/old/build.py fetches them)."""
    return sorted((OLD_ENGINES / version / "connector").glob("*.jar"))


def engine_command(engine, game="game", start="command.json"):
    """How the engine in this folder is started as a bridge, playing in its folder `game`."""
    game = engine / game
    command = [a.replace("{game}", str(game)) for a in json.loads((engine / start).read_text(encoding="utf-8"))]
    bridge_jar(engine, command, game)
    command[1:1] = ["-Dcopperbrew.bridge=true", f"-Dcopperbrew.bridge.data={game / 'bridge'}", f"-Dcopperbrew.gameDir={game}"]
    return command


def without_newer(engines, jars, notes):
    """`engines` without the mods that are there for a newer Minecraft too (`jars` are 26.3's), unless another
    mod of their own version needs them; and, of those left, the ones whose newer version the game shows."""
    undeclared = json.loads(UNDECLARED.read_text(encoding="utf-8")) if UNDECLARED.exists() else []
    # Botania's became botania. Each engine keeps its own jars for Fabric's mods.
    ids = lambda jar: set() if jar.parent.name == "connector" else {mod.lower() for mod in mod_ids(jar)}
    there = {mod for jar in jars for mod in ids(jar)}
    left, shown = {}, []
    checks = dict(zip(engines, at_once(lambda version: scan(engines[version], version)["checks"] if engines[version] else [], engines)))
    for version, those in engines.items():
        while True:
            needed = {d["id"].lower() for c in checks[version] if c["file"] in {j.name for j in those}
                      for d in c["deps"] if d["required"]}
            twice = [j for j in those if ids(j) and ids(j) <= there and not ids(j) & needed and j.name not in undeclared]
            if not twice:
                break
            notes.update({j.name: "its version for a newer Minecraft is there too" for j in twice})
            those = [j for j in those if j not in twice]
        left[version] = those
        shown += [j for j in those if not ids(j) or not ids(j) <= there]
        there |= {mod for jar in those for mod in ids(jar)}
    return left, shown


UNDECLARED = WORK / "undeclared.json"  # jars other mods needed without saying so


def put_back(version, failed, those, notes):
    """The jars left out for a newer version of theirs that hold a class this engine's mods did not find."""
    back = []
    for jar in DROP.glob("*.jar") if failed.classes else []:
        if notes.get(jar.name, "").startswith("its version for a newer") and jar not in those:
            with zipfile.ZipFile(jar) as z:
                if failed.classes & set(z.namelist()):
                    back.append(jar)
    back = by_engine(back, {}).get(version, [])
    back = [j for j in back if j.parent == DROP]
    if back:
        say(f"  {version}: its mods need " + ", ".join(j.name for j in back) + " too")
        known = json.loads(UNDECLARED.read_text(encoding="utf-8")) if UNDECLARED.exists() else []
        UNDECLARED.write_text(json.dumps(sorted({*known, *(j.name for j in back)})), encoding="utf-8")
        for jar in back:
            del notes[jar.name]
    return back


@once
def drawing_conflicts(jar):
    """By the ids of a NeoForge jar's mods, those they will not run beside on a player's own side only: that is about
    drawing (the cases seen: flickering, a renderer replaced), which Horizon does here."""
    with zipfile.ZipFile(jar) as z:
        if "META-INF/neoforge.mods.toml" not in z.namelist():
            return {}
        told = tomllib.loads(z.read("META-INF/neoforge.mods.toml").decode("utf-8")).get("dependencies", {})
    found = {mod: sorted({d["modId"] for d in needs if str(d.get("type")).lower() == "incompatible" and str(d.get("side")).upper() == "CLIENT"})
             for mod, needs in told.items() if isinstance(needs, list)}
    return {mod: ids for mod, ids in found.items() if ids}


def allow_together(jars, settings):
    """Tells NeoForge, in its own settings file, to let mods run beside those they only conflict with in drawing."""
    conflicts = {mod: ids for jar in jars for mod, ids in drawing_conflicts(jar).items()}
    was = settings.read_text(encoding="utf-8") if settings.exists() else ""
    rest = re.sub(r"(?ms)^dependencyOverrides[^\n]*\n?|^\[dependencyOverrides\].*", "", was)
    if conflicts or rest != was:
        settings.parent.mkdir(parents=True, exist_ok=True)
        settings.write_text(rest.rstrip() + "\n[dependencyOverrides]\n" + "".join(
            f"{json.dumps(mod)} = {json.dumps(['-' + i for i in ids])}\n" for mod, ids in sorted(conflicts.items())), encoding="utf-8")


def no_update_checks(config):
    """The loaders ask the web about each mod's newest version at every start: hundreds of requests nobody sees the answers of."""
    new = config / "fml.toml"
    if new.exists():
        was = new.read_text(encoding="utf-8")
        now = re.sub(r"(?m)^(\s*(?:versionCheck|splashscreen)\s*=\s*)true", r"\1false", was)  # nor its window of progress
        if "versionCheck" not in now:
            now = "versionCheck = false\n" + now
        if now != was:
            new.write_text(now, encoding="utf-8")
    old = config / "forge.cfg"
    if old.exists():
        was = old.read_text(encoding="utf-8")
        now = was.replace("B:disableVersionCheck=false", "B:disableVersionCheck=true").replace("B:Global=true", "B:Global=false")
        if now != was:
            old.write_text(now, encoding="utf-8")


def place(jars, mods_dir):
    """Makes a loader's mods folder hold copies of exactly these jars (and the front end's own); the others are moved out."""
    mods_dir.mkdir(parents=True, exist_ok=True)
    allow_together(jars, mods_dir.parent / "config" / "fml.toml")
    no_update_checks(mods_dir.parent / "config")
    wanted = {j.name for j in jars}
    # Old mods fetch their libraries into a folder in there: those are asked for anew when the mods change.
    if {j.name for j in mods_dir.glob("*.jar") if not j.name.startswith("copperbrew-")} == wanted and all(
            filecmp.cmp(j, mods_dir / j.name) for j in jars):  # size and time, then what is in it
        return
    for old in [*mods_dir.glob("*.jar"), *mods_dir.glob("*/*.jar")]:
        if old.parent.name == ".connector":
            continue  # Connector's rewritten copies of the Fabric mods, which it checks itself
        if old.parent != mods_dir or old.name not in wanted and not old.name.startswith("copperbrew-"):
            OLD.mkdir(parents=True, exist_ok=True)
            shutil.move(str(old), str(OLD / old.name))
            say(f"  moved {old.name} out of {mods_dir} (to {OLD})")
    for jar in jars:
        dest = mods_dir / jar.name
        if not (dest.exists() and filecmp.cmp(jar, dest)):
            shutil.copy2(jar, dest)


def bridge_jar(engine, command, game):
    """Puts the bridge's own classes in an old engine's mods folder, where its loader takes them from there."""
    if not any(a.startswith("-Dcopperbrew.game=") for a in command):
        (game / "mods").mkdir(parents=True, exist_ok=True)
        shutil.copy2(engine / "game.jar", game / "mods" / "copperbrew-game.jar")


def usable(jars, notes, minecraft="26.3"):
    """The jars of one loader that can run here, as the analyser (`copperbrew scan`) reads them; why the
    others cannot goes in `notes`. Leaving a library out leaves out what needs it, so it asks again."""
    jars = list(jars)
    while jars and SCAN.exists():
        found = scan(jars, minecraft)
        out = {}
        for check in found["checks"]:
            if check["era"]["kind"] in ("older", "newer") and not (minecraft != "26.3" and runs_on(check["era"]["version"], minecraft)):
                out[check["file"]] = f"made for Minecraft {check['era']['version']}, not {minecraft}"
                continue
            needs = [d for d in check["deps"] if d["required"] and d["status"]["kind"] in ("missing", "wrong-version")]
            if needs:
                out[check["file"]] = "needs " + ", ".join(
                    f"{d['id']} {d['requirement']}" + (f" (found {d['status']['version']})" if "version" in d["status"] else "")
                    for d in needs) + ": put that mod in the folder too"
        added = lambda j: (DROP / j.name if (DROP / j.name).exists() else j).stat().st_mtime
        # The same mod twice, once every jar left can run: the one added last is meant, but in a game with mods of
        # both loaders Forge's, which serves both (runtime/old/1.20.1, FabricBuses).
        newest = {}
        for jar in [] if out else sorted(jars, key=lambda j: (loader_of(j) != "fabric" or for_forge_too(j), added(j)), reverse=True):
            for mod in next((j["mods"] for j in found["jars"] if j["file"] == jar.name), []):
                if newest.setdefault(mod["id"], jar.name) != jar.name:
                    out[jar.name] = f"another version of it is there: {newest[mod['id']]}"
        if not out:
            break
        notes.update(out)
        jars = [j for j in jars if j.name not in out]
    return jars


def scan(jars, minecraft="26.3"):
    """What the analyser says of these jars together, remembered while they and it stay as they are."""
    about = [[str(p), p.stat().st_size, p.stat().st_mtime_ns] for p in [SCAN, *map(Path, jars)]]
    kept = WORK / "scans" / (hashlib.sha1(json.dumps([minecraft, about]).encode()).hexdigest() + ".json")
    if kept.exists():
        return json.loads(kept.read_text(encoding="utf-8"))
    r = subprocess.run([str(SCAN), "scan", *map(str, jars), "--target", minecraft, "--json"], capture_output=True)
    if r.returncode:
        say(f"  the jars could not be checked: {r.stderr.decode(errors='replace')[-300:]}")
        return {"checks": [], "jars": []}
    kept.parent.mkdir(parents=True, exist_ok=True)
    kept.write_bytes(r.stdout)
    return json.loads(r.stdout)


def update_older(jars, loader, java, notes):
    """`jars` with those for 26.1 and 26.2 rewritten for 26.3, and the library those need (or None).
    Many say they run on both: the translator looks at what their code calls. Of a mod that is there
    for 26.3 too, that one is used."""
    if not jars or not SCAN.exists():
        return jars, None
    new, was = at_once(lambda v: {c["file"]: c["era"] for c in scan(jars, v)["checks"]}, ("26.3", translate.OLD_GAME))
    version = lambda eras, jar: str(eras.get(jar.name, {}).get("version"))
    native = [j for j in jars if was.get(j.name, {}).get("kind") == "newer" and version(was, j).startswith("26.3")]
    old = [j for j in jars if j not in native and (new.get(j.name, {}).get("kind") != "older" or re.match(r"26\.[12]\b", version(new, j)))]
    there = {mod for j in native for mod in mod_ids(j)}
    twice = [j for j in old if mod_ids(j) & (there | {"fabric-api"})]
    for jar in twice:
        notes[jar.name] = "its version for 26.3 is used" if mod_ids(jar) & there else "put its version for 26.3 in the folder"
    jars = [j for j in jars if j not in twice]
    old = [j for j in old if j not in twice]
    if not old:
        return jars, None
    say(f"- {len(old)} {loader} mods may be for Minecraft 26.1 or 26.2: copies of those that are get rewritten for 26.3")
    work = WORK / "translated"
    if loader == "fabric":
        now = [Path(p) for p in MC_CLASSPATH.read_text(encoding="utf-8").strip().split(os.pathsep)] + [FABRIC_LOADER] + listed(native, work / "new")
    else:
        now = [Path(p) for p in (CACHE / "translate" / "neoforge-classpath.txt").read_text(encoding="utf-8").split(os.pathsep)] + native
    done, gone = translate.translated(old, loader, java, listed(twice, work / "old"), now, work)
    done = dict(zip(old, done))
    return [done.get(j, j) for j in jars], gone


def listed(jars, out):
    """`jars` and the jars bundled in them, copied to `out`."""
    out.mkdir(parents=True, exist_ok=True)
    mods = []
    for jar in jars:
        unpack_bundled(jar.resolve(), None, out, mods)
    return [jar for jar, _ in mods]


def unpack_bundled(jar, parent, out, mods):
    """Lists `jar`, then depth first the jars bundled in it, copied to `out` (once per size), as the
    Fabric front end's mod list wants them: (path, jar it came in)."""
    if any(j == jar for j, _ in mods):
        return
    mods.append((jar, parent))
    try:
        z = zipfile.ZipFile(jar)
    except (OSError, zipfile.BadZipFile):
        say(f"  cannot read {jar.name}")
        return
    with z:
        for info in z.infolist():
            if not (info.filename.startswith("META-INF/jars/") and info.filename.endswith(".jar")):
                continue
            # In a folder named after what is in it: two mods may bundle different jars of one name.
            dest = out / f"{info.CRC:08x}" / info.filename.rsplit("/", 1)[-1]
            if not (dest.exists() and dest.stat().st_size == info.file_size):
                dest.parent.mkdir(exist_ok=True)
                dest.write_bytes(z.read(info))
            unpack_bundled(dest, jar, out, mods)


def newest_only(mods):
    """The list without the older copies of a mod or library that several jars bundle, as Fabric Loader picks."""
    best, plain = {}, set()
    for jar, _ in mods:
        with zipfile.ZipFile(jar) as z:
            if "fabric.mod.json" not in z.namelist():
                plain.add(jar)
                continue
            info = json.loads(z.read("fabric.mod.json"), strict=False)
        # shortcut: a pre-release counts as its release, compare them when two mods bundle both
        version = [int(n) for n in re.findall(r"\d+", re.split(r"[-+]", str(info.get("version", "")))[0])]
        if info["id"] not in best or version > best[info["id"]][0]:
            best[info["id"]] = (version, jar)
    kept = plain | {jar for _, jar in best.values()}
    return [(jar, parent) for jar, parent in mods if jar in kept]


def setup():
    DROP.mkdir(exist_ok=True)
    copied = 0
    if not any(DROP.glob("*.jar")):
        for name in TESTED:
            src = PROJECT / "jars" / name
            if src.exists():
                shutil.copy2(src, DROP / name)
                copied += 1
    (DROP / "README.txt").write_text(README, encoding="utf-8")
    (DROP / "Build test game.bat").write_text(BAT.format(script=Path(__file__).resolve(), args=""), encoding="utf-8")
    (DROP / "Play test game.bat").write_text(BAT.format(script=Path(__file__).resolve(), args=" --play"), encoding="utf-8")
    say(f"{DROP}: ready ({copied} jars copied from jars/)")


def game_running():
    out = subprocess.run(["tasklist"], capture_output=True, text=True).stdout.lower()
    return "horizon-client" in out


def windows(process=None):
    """The visible windows, of one process if given: each and its process's number."""
    user, found = ctypes.windll.user32, []

    @ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
    def look(window, _):
        pid = wintypes.DWORD()
        user.GetWindowThreadProcessId(wintypes.HWND(window), ctypes.byref(pid))
        if process in (None, pid.value) and user.IsWindowVisible(wintypes.HWND(window)):
            found.append((window, pid.value))
        return True

    user.EnumWindows(look, 0)
    return found


def game_window():
    """Whether the game's own window is on the screen."""
    listed = subprocess.run(["tasklist", "/FI", "IMAGENAME eq horizon-client.exe", "/FO", "CSV", "/NH"], capture_output=True, text=True).stdout
    games = {int(pid) for pid in re.findall(r'"horizon-client.exe","(\d+)"', listed)}
    return any(pid in games for _, pid in windows())


def play(world=None, until_seen=False):
    """Starts the test instance on its Copperbrew build, named outright; waits for its end, or `until_seen`."""
    version = pinned_version()
    if not version:
        say('There is no Copperbrew build to play yet. Run "Build test game.bat" first.'); sys.exit(1)
    say("Starting the game (the first start with other mods takes a few minutes)")
    game = subprocess.Popen([str(LAUNCHER), "play", "--instance", INSTANCE.name, "--version", version,
                             *(["--world", world] if world else [])], stdout=sys.stdout, stderr=sys.stderr)
    while until_seen and game.poll() is None:
        if game_window():
            return
        time.sleep(0.5)
    if code := game.wait():
        say(f"The game closed while it was starting (exit {code}).")
    sys.exit(code)


def jar_list(folder):
    """The folder's jars as the bridge compares them at the game's start (horizon-bridge/src/mods_folder.rs)."""
    return {j.name: [j.stat().st_size, int(j.stat().st_mtime)] for j in folder.iterdir() if j.name.lower().endswith(".jar")}


def pinned_version():
    instances = json.loads((APPDATA / "horizon-launcher" / "instances.json").read_text(encoding="utf-8"))
    version = instances["instances"].get(INSTANCE.name, {}).get("version") or ""
    return version if version.startswith("native-") else None


def tell_launcher():
    """Packs the bridge as it was just built into the instance as a .hmod, the form the launcher's own Play counts:
    with none there it starts plain Horizon. Only straight after a build: the launcher compares it with the build."""
    built = APPDATA / "horizon-launcher" / "versions" / pinned_version() / "horizon-native-mods" / "copperbrew_bridge"
    hmod, fresh = INSTANCE / "horizon-native-mods" / "copperbrew_bridge.hmod", WORK / "copperbrew_bridge.hmod"
    with zipfile.ZipFile(fresh, "w", zipfile.ZIP_DEFLATED) as z:
        for f in sorted(built.rglob("*")):
            if f.is_file():
                z.writestr(f.relative_to(built).as_posix(), f.read_bytes())  # no file times: the zip format has none before 1980
    shutil.copyfile(fresh, hmod)


def coded_data(export, jar):
    """The data files an engine wrote for what its mods add in code alone, as a jar like the mods' own: [it], or [] for none."""
    files = json.loads(export.read_text(encoding="utf-8")).get("code_data")
    if not files:
        return []
    with zipfile.ZipFile(jar, "w", zipfile.ZIP_DEFLATED) as z:
        for name, value in files.items():
            name, value = old_data.convert(*older_data.older(name, value))
            z.writestr(zipfile.ZipInfo(name), json.dumps(value))
    return [jar]


def refresh_build():
    """Gives the built game the mods' new content, answering whether that is enough: the game reads
    it from files beside it at each start, so only a change to the bridge's own code needs a build."""
    version = pinned_version()
    package = INSTANCE / "horizon-native-mods" / "copperbrew_bridge"
    built = APPDATA / "horizon-launcher" / "versions" / (version or "none") / "horizon-native-mods" / "copperbrew_bridge"
    code = lambda p: {f.relative_to(p).as_posix(): f.read_bytes() for f in [*(p / "src").rglob("*.rs"), p / "Cargo.toml"] if f.exists()}
    if not built.is_dir() or code(package) != code(built):
        return False
    for part in ("assets", "data"):
        shutil.rmtree(built / part, ignore_errors=True)
        if (package / part).is_dir():
            shutil.copytree(package / part, built / part, copy_function=os.link)  # thousands of small files: linked, not copied
    shutil.copy2(package / "horizon-mod.toml", built / "horizon-mod.toml")
    return True


def wait_for_exit(pid):
    for _ in range(60):
        if str(pid) not in subprocess.run(["tasklist", "/FI", f"PID eq {pid}"], capture_output=True, text=True).stdout:
            return
        time.sleep(0.5)


def made_from(command, cwd):
    """What an export depends on: the command, and every file it names or that is in the game's mods folder."""
    files = {f for a in command for part in a.split("=", 1)[-1].split(os.pathsep) if (f := Path(part)).is_absolute() and f.exists()}
    files |= {f for f in (cwd / "mods").glob("*.jar")}
    about = sorted((str(f), f.stat().st_size, int(f.stat().st_mtime)) for f in files if f.is_file() and f.suffix != ".txt")
    lists = [f.read_text(encoding="utf-8", errors="replace") for f in sorted(files) if f.suffix == ".txt"]
    return hashlib.sha256(json.dumps([command, about, lists]).encode()).hexdigest()


def set_blank_aside(cwd):
    """A computer that crashes can leave the settings it was writing full of zero bytes, and no mod starts with
    those: they are set aside, and the mods write new ones."""
    aside = []
    for f in [f for folder in ("config", "defaultconfigs") for f in (Path(cwd) / folder).rglob("*")]:
        if f.is_file() and f.suffix != ".damaged" and (data := f.read_bytes()) and not data.strip(b"\0"):
            f.replace(f.with_name(f.name + ".damaged"))
            say(f"  {f} was blank (a crash?): set aside")
            aside.append(f.name)
    return aside


def run_export(command, cwd, export, label):
    """Starts one loader's front end once, exporting instead of serving the game; not if nothing changed since it last did.
    shortcut: a mod's own settings that change what it registers do not count, until someone changes one of those."""
    set_blank_aside(cwd)
    now, stamp = made_from(command, cwd), export.with_suffix(".from")
    if export.exists() and stamp.exists() and stamp.read_text(encoding="utf-8") == now:
        say(f"- {label}: the same mods as last time")
        return
    command_as_given, command = command, [a for a in command if a != "-Dcopperbrew.bridge=true"]
    command.insert(1, f"-Dcopperbrew.horizon.export={export}")
    if export.exists():
        export.unlink()  # our own file from the last run
    say(f"- {label}: starting the mods once to read what they add (a few minutes)")
    log = WORK / f"export-{label.lower()}.log"
    with open(log, "w", encoding="utf-8", errors="replace") as f:
        r = subprocess.Popen(command, cwd=cwd, stdin=subprocess.DEVNULL, stdout=f, stderr=subprocess.STDOUT)
        end = time.time() + 1800
        while r.poll() is None:
            if time.time() > end:
                r.kill()
                raise subprocess.TimeoutExpired(command[0], 1800)
            for window, _ in windows(r.pid):  # the hidden games' own, as the bridge does (`hide_windows`)
                ctypes.windll.user32.ShowWindowAsync(wintypes.HWND(window), 0)
            time.sleep(0.1)
    lines = log.read_text(encoding="utf-8", errors="replace").splitlines()
    for l in lines:
        if l.startswith("skipped patch "):
            say(f"    {l[:200]}")
    summary = [l for l in lines if "Horizon export" in l or "entrypoints ran" in l or "mods loaded" in l]
    for l in summary[-3:]:
        say(f"    {l.strip()[:200]}")
    if export.exists() and any("Cowardly refusing to send event" in l for l in lines):
        export.unlink()  # Forge and NeoForge go on without any mod when one of them cannot be there
    if not export.exists():
        say(f"  {label} export failed (exit {r.returncode}); from {log}:")
        at = next((i for i, l in enumerate(lines) if l.startswith("FAILED ")), len(lines) - 20)
        for l in [*lines[max(at - 10, 0):at + 15], *(l for l in lines[at + 15:] if "Caused by: " in l)]:
            say(f"    {l[:220]}")
        # The console may lack what the game's own log says of a mod that failed.
        own = [f for f in (Path(cwd) / "logs" / "latest.log", Path(cwd) / "logs" / "fml-client-latest.log") if f.exists()]
        raise NotStarted("\n".join([*lines, *(f.read_text(encoding="utf-8", errors="replace") for f in own)]))
    if (OLD_ENGINES / label).is_dir():
        export.write_text(json.dumps(older_data.exported(json.loads(export.read_text(encoding="utf-8")))), encoding="utf-8")
    stamp.write_text(made_from(command_as_given, cwd), encoding="utf-8")


def those_that_start(new, good, starts):
    """Of `new` (libraries first), the jars `starts(good + some of new)` can live with, found by halves."""
    if starts([*good, *new]):
        return new
    if len(new) == 1:
        return []
    first = those_that_start(new[:len(new) // 2], good, starts)
    return first + those_that_start(new[len(new) // 2:], [*good, *first], starts)


def convert(engine, game="game"):
    """Has Connector convert the Fabric mods placed in an engine's folder `game`, where that takes a start of its own
    (runtime/old/build.py, connector): only when they are others than last time."""
    mods, done = engine / game / "mods", engine / game / "converted.json"
    firsts = [f for f in engine.glob("connector-first/*.jar") if (mods / f.name).exists()]
    now = {n: about for n, about in jar_list(mods).items() if not n.startswith("copperbrew-")}
    if not firsts or done.exists() and json.loads(done.read_text(encoding="utf-8")) == now:
        return
    say(f"- {engine.name}: converting its Fabric mods")
    for first in firsts:
        shutil.copy2(first, mods / first.name)
    with open(WORK / f"convert-{engine.name}.log", "w", encoding="utf-8", errors="replace") as log:
        r = subprocess.run(engine_command(engine, game, "command-first.json"), cwd=engine / game, stdin=subprocess.DEVNULL, stdout=log, stderr=log, timeout=1800)
    for first in firsts:
        shutil.copy2(engine / "connector" / first.name, mods / first.name)
    if r.returncode == 0:
        done.write_text(json.dumps(now), encoding="utf-8")


def start_engine(version, those, export, notes):
    """Exports an old engine's mods; if it does not start with them, without the ones it cannot start with.
    Answers the mods it has, so one bad jar costs neither the other mods nor the other engines."""
    engine = OLD_ENGINES / version
    ran = []  # what the last export that worked had

    def starts(jars):
        jars = usable(jars, {}, version)
        if ran and export.exists() and {j.name for j in ran[-1]} == {j.name for j in jars}:
            return True
        place(jars, engine / "game" / "mods")
        command = engine_command(engine)
        convert(engine)
        try:
            run_export(command, engine / "game", export, version)
        except NotStarted as e:
            failed.append(e)
            return False
        ran.append(jars)
        return True

    failed = []
    if starts(those):
        return those
    if back := put_back(version, failed[0], those, notes):
        those = [*those, *back]
        failed.clear()
        if starts(those):
            return those
    if not (failed[0].mods or failed[0].files) and starts(those):  # some starts fail by chance
        return those
    before = jars_last_time() or {}
    now = jar_list(DROP)
    ours = [j for j in those if j.parent.name == "connector"]
    named = {j.name for j in those if j.name in failed[0].files or mod_ids(j) & failed[0].mods}
    needs = {c["file"]: {d["id"] for d in c["deps"] if d["required"]} for c in scan(those, version)["checks"]}
    left, order = [j for j in those if j not in ours], []
    while left:
        ready = [j for j in left if not any(needs.get(j.name, set()) & mod_ids(k) for k in left if k is not j)] or left
        order += ready
        left = [j for j in left if j not in ready]
    # First without those the loader's own message names, else without those added since last time.
    known = [j for j in order if j.name not in named] if named else [j for j in order if before.get(j.name) == now.get(j.name)]
    new = [j for j in order if j not in known]
    if not new or known and not starts([*ours, *known]):
        known, new = [], order
    say(f"  {version}: looking for the mod it does not start with, among {len(new)}")
    kept = [*known, *those_that_start(new, [*ours, *known], starts)]
    lost = {}
    kept = usable([*ours, *kept], lost, version)
    notes.update(lost)
    notes.update({j.name: "it does not start here with the other mods of its Minecraft" for j in order if j not in kept and j.name not in lost})
    if not starts(kept) or {j.name for j in ran[-1]} != {j.name for j in kept}:
        raise NotStarted(f"{version} does not start")
    place(kept, engine / "game" / "mods")
    return kept


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--setup", action="store_true", help="make the folder, with the mods tested so far")
    ap.add_argument("--no-native", action="store_true", help="skip the bridge build (Java side only)")
    ap.add_argument("--play", action="store_true", help="start the test game on its Copperbrew build")
    ap.add_argument("--from-game", type=int, metavar="PID", help="the game found the folder changed: prepare it, "
                    "once that game has closed, and start the game again")
    ap.add_argument("--world", help="with --from-game: the world to open again")
    args = ap.parse_args()
    # The launcher told the game that starts this script where its instance is; the launcher itself must not hear it.
    for name in [name for name in os.environ if name.startswith("HORIZON_")]:
        del os.environ[name]
    if args.from_game:
        def work():
            wait_for_exit(args.from_game)
            prepare(args)
            play(args.world, until_seen=True)
        in_a_window(work)
    if args.play:
        # Done here rather than by the game, a changed folder costs one start of the game less.
        if jars_last_time() not in (None, jar_list(DROP)) and not game_running():
            prepare(args)
        play()
    if args.setup or not DROP.exists():
        setup()
        if args.setup:
            return
    if game_running():
        say("The game is open: close it, then run this again.")
        sys.exit(1)
    prepare(args)


def prepare(args):
    """`prepare_folder`, once at a time: a second start of the game while it runs leaves it to the first."""
    WORK.mkdir(parents=True, exist_ok=True)
    with open(WORK / "preparing.lock", "w") as alone:
        try:
            msvcrt.locking(alone.fileno(), msvcrt.LK_NBLCK, 1)
        except OSError:
            say("The mods are already being made ready in another window; the game starts from there.")
            time.sleep(5)
            sys.exit(0)
        prepare_folder(args)


def jars_last_time():
    try:
        return json.loads(RECORD.read_text(encoding="utf-8"))["jars"]
    except (OSError, ValueError, KeyError):
        return None


def prepare_folder(args):
    """Prepares the folder's mods; if they do not start with the jars added since last time, without those."""
    jars = jar_list(DROP)
    before = jars_last_time() or jars
    notes = {}
    while True:
        try:
            played = prepare_jars(args, notes)
            break
        except NotStarted as e:
            there = [name for name in jars if name not in notes]
            blamed = [name for name in there if name in e.files or mod_ids(DROP / name) & e.mods]
            blamed = blamed or [name for name in there if jars[name] != before.get(name)]
            if not blamed:
                raise
            say("\nTrying again without " + ", ".join(blamed) + "\n")
            notes.update({name: "it does not work with this Minecraft or with the other mods here" for name in blamed})
    RECORD.write_text(json.dumps({
        "folder": str(DROP), "jars": jars, "command": [sys.executable, str(Path(__file__).resolve()), "--from-game"]}, indent=2),
        encoding="utf-8")
    report = f"In the game ({len(played)}):\n" + "".join(f"  {name}\n" for name in played)
    if notes:
        report += f"\nLeft out ({len(notes)}):\n" + "".join(f"  {name}: {why}\n" for name, why in sorted(notes.items()))
    (DROP / "Mods report.txt").write_text(report, encoding="utf-8")
    say("\n" + report)
    say("Done.")


def prepare_jars(args, notes):
    """The work itself, leaving out the jars `notes` already names; answers the names of those in the game."""
    WORK.mkdir(parents=True, exist_ok=True)
    bundled = WORK / "bundled"
    bundled.mkdir(exist_ok=True)

    fabric, neoforge, forge = [], [], []
    for jar in sorted(DROP.glob("*.jar"), key=lambda p: p.name.lower()):
        if jar.name in notes:
            continue
        kind = loader_of(jar)
        if kind == "fabric":
            fabric.append(jar)
        elif kind == "neoforge":
            neoforge.append(jar)
        elif kind == "forge":
            forge.append(jar)
        else:
            notes[jar.name] = "not a Fabric, NeoForge or Forge mod"
    engines = by_engine([*neoforge, *forge, *fabric], notes)
    taken = {j.name for those in engines.values() for j in those}
    for jar in forge:
        if not any(jar in those for those in engines.values()):
            notes.setdefault(jar.name, "Forge mods of its Minecraft version do not run here yet")
    neoforge, fabric = ([j for j in those if j.name not in taken and j.name not in notes] for those in (neoforge, fabric))
    java = json.loads(FABRIC_TEMPLATE.read_text(encoding="utf-8"))[0]
    fabric, fabric_old = update_older(fabric, "fabric", java, notes)
    neoforge, neoforge_old = update_older(neoforge, "neoforge", java, notes)
    fabric, neoforge = usable(fabric, notes), usable(neoforge, notes)
    engines, shown = without_newer(engines, [*fabric, *neoforge], notes)
    say(f"{len(fabric)} Fabric and {len(neoforge)} NeoForge mods" + "".join(f", {len(those)} for {v}" for v, those in engines.items()))
    if not fabric and not neoforge and not any(engines.values()):
        sys.exit(1)

    loaders, bridges, exports, starts = [], [], [], []
    # Fabric: the mod list and the bridge's Java command.
    if fabric:
        mods = []
        for jar in [*fabric, *filter(None, [fabric_old])]:
            unpack_bundled(jar.resolve(), None, bundled, mods)
        mods = newest_only(mods)
        mod_list = WORK / "mods.txt"
        mod_list.write_text("".join(f"{j}\t{p}\n" if p else f"{j}\n" for j, p in mods), encoding="utf-8")
        game_cp = MC_CLASSPATH.read_text(encoding="utf-8").strip().split(os.pathsep)
        game_cp += [str(j) for j, _ in mods]
        command = []
        for a in json.loads(FABRIC_TEMPLATE.read_text(encoding="utf-8")):
            if a.startswith("-Dcopperbrew.fabric.classpath="):
                a = "-Dcopperbrew.fabric.classpath=" + os.pathsep.join(game_cp)
            elif a.startswith("-Dcopperbrew.fabric.mods="):
                a = f"-Dcopperbrew.fabric.mods={mod_list}"
            command.append(a)
        fabric_command = WORK / "bridge-fabric.json"
        fabric_command.write_text(json.dumps(command), encoding="utf-8")
        export = WORK / "export-fabric.json"
        starts.append((command, INSTANCE / "copperbrew", export, "Fabric"))
        loaders.append("fabric"); bridges.append(json.dumps(command)); exports.append(export)

    # NeoForge: the game's mods folder holds exactly the dropped jars (and the front end's own).
    if neoforge:
        mods_dir = NEO_GAME / "mods"
        place([*neoforge, *filter(None, [neoforge_old])], mods_dir)
        shutil.copy2(NEO_FRONTEND / "mods" / FRONT_END_GAME_JAR, mods_dir / FRONT_END_GAME_JAR)
        # A folder of its own while no world is open: Minecraft locks what it keeps there.
        command = [f"-Dcopperbrew.bridge.data={NEO_GAME / 'bridge'}" if a == "-Dcopperbrew.bridge.data=." else a
                   for a in json.loads(NEO_COMMAND.read_text(encoding="utf-8"))]
        export = WORK / "export-neoforge.json"
        starts.append((command, NEO_GAME, export, "NeoForge"))
        loaders.append("neoforge"); bridges.append(json.dumps(command)); exports.append(export)

    # Mods for a Minecraft of long ago run in that Minecraft, unseen beside the others.
    assets, layered = [*fabric, *neoforge], {}
    for version, those in engines.items():
        if not those:
            continue
        export = WORK / f"export-{version}.json"
        loaders.append(version); bridges.append(json.dumps(engine_command(OLD_ENGINES / version))); exports.append(export)

    with concurrent.futures.ThreadPoolExecutor() as both:
        runs = [both.submit(run_export, *start) for start in starts]
        old = {version: both.submit(start_engine, version, those, WORK / f"export-{version}.json", notes)
               for version, those in engines.items() if those}
        for run in runs:
            run.result()
        engines.update({version: run.result() for version, run in old.items()})

    for version, those in engines.items():
        if not those:
            continue
        engine = OLD_ENGINES / version
        if version in LEGACY:
            layered[version] = those
            continue
        assets += translate.layers([j for j in those if j in shown], engine / "client" / "versions" / version / f"{version}.jar",
                                   MC_CLASSPATH.read_text(encoding="utf-8").split(os.pathsep)[0], WORK / "layers" / version)

        assets += coded_data(WORK / f"export-{version}.json", WORK / "layers" / version / "code.jar")

    def legacy(version):
        (WORK / "layers" / version).mkdir(parents=True, exist_ok=True)
        return legacy_layer.layer(WORK / f"export-{version}.json", version, layered[version], shown, WORK / "layers" / version / f"mods-{version}.jar",
                                  OLD_ENGINES / version / "client" / "versions" / version / f"{version}.jar")
    assets += at_once(legacy, layered)

    # One Horizon content mod with both, in the test instance.
    say("- packing the mods' blocks, items and assets into the copperbrew-test instance")
    pack = [*map(str, exports)]
    for loader, bridge in zip(loaders, bridges):
        pack += ["--loader", loader, "--bridge", bridge]
    for jar in assets:
        pack += ["--jar", str(jar)]
    # Newest last: its files are the ones kept.
    for jar in [*OLD_ENGINES.glob("1.[12][0-9].*/client/libraries/net/*forge*/*/*/*-universal.jar"),
                *NEO_GAME.parent.glob("client/libraries/net/neoforged/neoforge/*/*-universal.jar")]:
        pack += ["--loader-jar", str(jar)]
    pack += ["--id", "copperbrew_mixed", "--disable", "copperbrew_fabric", "--disable", "copperbrew_neoforge",
             "--instance", str(INSTANCE), "--minecraft", MC_CLASSPATH.read_text(encoding="utf-8").split(os.pathsep)[0]]
    listed = WORK / "pack-arguments.txt"
    listed.write_text("\n".join(pack), encoding="utf-8")
    r = subprocess.run([sys.executable, str(REPO / "scripts" / "horizon_pack.py"), f"@{listed}"], capture_output=True, text=True)
    for l in (r.stdout + r.stderr).splitlines():
        if "blocks," in l or "no picture" in l or "rror" in l or "Traceback" in l:
            say(f"    {l[:400]}")
    if r.returncode:
        say("  packing failed:"); say((r.stdout + r.stderr)[-3000:]); sys.exit(1)

    if refresh_build():
        say("- the built game has the new mods (nothing to compile)")
    elif not args.no_native:
        say("- building the bridge for copperbrew-test (a few minutes)")
        log = WORK / "native-build.log"
        with open(log, "w", encoding="utf-8", errors="replace") as f:
            r = subprocess.run([str(LAUNCHER), "native-build",
                                str(INSTANCE / "horizon-native-mods" / "copperbrew_bridge"),
                                "--instance", "copperbrew-test", "--version", HORIZON, "--trust-native-code"],
                               stdout=f, stderr=subprocess.STDOUT)
        if r.returncode:
            say(f"  the bridge build failed; see {log}"); sys.exit(1)
        tell_launcher()
    return [j.name for j in [*fabric, *neoforge, *(j for those in engines.values() for j in those if j.parent.name != "connector")]]


if __name__ == "__main__":
    main()
