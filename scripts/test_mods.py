"""Builds the Copperbrew test game from the mod jars in one folder.

    python scripts/test_mods.py            build the test game from PROJECT/test-mods
    python scripts/test_mods.py --setup    make PROJECT/test-mods (once), with the mods tested so far

Drop Fabric and NeoForge jars (for Minecraft 26.3) into PROJECT/test-mods, take out the ones you do
not want, close the game, then run "Build test game.bat" in that folder (or this script). It:

1. sorts the jars by loader (fabric.mod.json or META-INF/neoforge.mods.toml); other jars are
   named and left out;
2. Fabric: copies the jars each mod bundles (META-INF/jars) to cache/test-mods/bundled and writes
   the Fabric front end's mod list and the bridge's Java command, cache/test-mods/bridge-fabric.json;
3. NeoForge: makes cache/neoforge/game/mods hold exactly the folder's NeoForge jars (copies; a jar
   taken out is moved to PROJECT/old-builds/test-mods-removed, never deleted);
4. starts each loader once to export what the mods register, packs both exports into one Horizon
   content mod in the copperbrew-test instance, and builds the bridge, which that instance then
   plays. Start it from the Horizon launcher: instance copperbrew-test, Play.

Nothing in the folder is changed. The Fabric patched-class cache notices a changed mod list by
itself, so the first start after a change is slower.
"""
import argparse
import json
import os
import shutil
import subprocess
import sys
import time
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
PROJECT = REPO.parent
DROP = PROJECT / "test-mods"
CACHE = PROJECT / "cache"
WORK = CACHE / "test-mods"
OLD = PROJECT / "old-builds" / "test-mods-removed"
APPDATA = Path(os.environ.get("APPDATA", ""))
INSTANCE = APPDATA / "horizon" / "instances" / "copperbrew-test"
LAUNCHER = Path(r"F:\horizon\Horizon Launcher\horizon-launcher.exe")
NEO_GAME = CACHE / "neoforge" / "game"
NEO_FRONTEND = CACHE / "neoforge-frontend"
FABRIC_TEMPLATE = CACHE / "bridge-command5.json"
NEO_COMMAND = CACHE / "bridge-command-tf.json"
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
]

README = """Copperbrew test mods
====================

Put Fabric or NeoForge mod jars for Minecraft 26.3 in this folder. Take out the ones you do not
want to test (keep a copy elsewhere if you want them later). Then:

1. Close the game if it is open.
2. Double-click "Build test game.bat". It takes about 10 to 20 minutes and says what it did.
3. Double-click "Play test game.bat". Do not use the launcher's own Play button for this: since its
   update of 20 December 2026 it starts plain Horizon, without the mods.

Mods often need other mods (a library, Fabric API, Balm, GlitchCore...): put those here too.
The first start after a change is slower, because the Fabric mods' patches are worked out again.
"""

BAT = """@echo off
cd /d "%~dp0"
python "{script}"{args}
pause
"""


def say(text):
    print(text, flush=True)


def loader_of(jar):
    try:
        with zipfile.ZipFile(jar) as z:
            names = set(z.namelist())
    except (OSError, zipfile.BadZipFile):
        return None
    if "fabric.mod.json" in names:
        return "fabric"
    if "META-INF/neoforge.mods.toml" in names:
        return "neoforge"
    return None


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
            dest = out / info.filename.rsplit("/", 1)[-1]
            if not (dest.exists() and dest.stat().st_size == info.file_size):
                dest.write_bytes(z.read(info))
            unpack_bundled(dest, jar, out, mods)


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


def play():
    """Starts the test instance on its Copperbrew build, named outright: the launcher's Play ignores it."""
    version = pinned_version()
    if not version:
        say('There is no Copperbrew build to play yet. Run "Build test game.bat" first.'); sys.exit(1)
    say(f"Starting {version} (the first start after a build takes a minute or two)")
    sys.exit(subprocess.run([str(LAUNCHER), "play", "--instance", INSTANCE.name, "--version", version]).returncode)


def jar_list(folder):
    """The folder's jars as the bridge compares them at the game's start (horizon-bridge/src/mods_folder.rs)."""
    return {j.name: [j.stat().st_size, int(j.stat().st_mtime)] for j in folder.iterdir() if j.name.lower().endswith(".jar")}


def pinned_version():
    instances = json.loads((APPDATA / "horizon-launcher" / "instances.json").read_text(encoding="utf-8"))
    version = instances["instances"].get(INSTANCE.name, {}).get("version") or ""
    return version if version.startswith("native-") else None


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
            shutil.copytree(package / part, built / part)
    shutil.copy2(package / "horizon-mod.toml", built / "horizon-mod.toml")
    return True


def wait_for_exit(pid):
    for _ in range(60):
        if str(pid) not in subprocess.run(["tasklist", "/FI", f"PID eq {pid}"], capture_output=True, text=True).stdout:
            return
        time.sleep(0.5)


def run_export(command, cwd, export, label):
    """Starts one loader's front end once, exporting instead of serving the game."""
    command = [a for a in command if a != "-Dcopperbrew.bridge=true"]
    command.insert(1, f"-Dcopperbrew.horizon.export={export}")
    if export.exists():
        export.unlink()  # our own file from the last run
    say(f"- {label}: starting the mods once to read what they add (a few minutes)")
    log = WORK / f"export-{label.lower()}.log"
    with open(log, "w", encoding="utf-8", errors="replace") as f:
        r = subprocess.run(command, cwd=cwd, stdin=subprocess.DEVNULL, stdout=f, stderr=subprocess.STDOUT,
                           timeout=1800)
    lines = log.read_text(encoding="utf-8", errors="replace").splitlines()
    summary = [l for l in lines if "Horizon export" in l or "entrypoints ran" in l or "mods loaded" in l]
    for l in summary[-3:]:
        say(f"    {l.strip()[:200]}")
    if not export.exists():
        say(f"  {label} export failed (exit {r.returncode}); the end of {log}:")
        for l in lines[-25:]:
            say(f"    {l[:220]}")
        sys.exit(1)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--setup", action="store_true", help="make the folder, with the mods tested so far")
    ap.add_argument("--no-native", action="store_true", help="skip the bridge build (Java side only)")
    ap.add_argument("--play", action="store_true", help="start the test game on its Copperbrew build")
    ap.add_argument("--from-game", type=int, metavar="PID", help="the game found the folder changed: prepare it, "
                    "once that game has closed, and start the game again")
    args = ap.parse_args()
    if args.from_game:
        say("The mods in the folder changed. Getting them ready; the game then starts again by itself.\n")
        wait_for_exit(args.from_game)
        try:
            prepare(args)
        except BaseException as e:  # the window must stay to be read
            if not isinstance(e, SystemExit):
                import traceback
                traceback.print_exc()
            input("\nThe mods could not be made ready. Take out the jar named above and play again. Press Enter to close.")
            raise
        play()
    if args.play:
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
    jars = jar_list(DROP)
    WORK.mkdir(parents=True, exist_ok=True)
    bundled = WORK / "bundled"
    bundled.mkdir(exist_ok=True)

    fabric, neoforge = [], []
    for jar in sorted(DROP.glob("*.jar"), key=lambda p: p.name.lower()):
        kind = loader_of(jar)
        if kind == "fabric":
            fabric.append(jar)
        elif kind == "neoforge":
            neoforge.append(jar)
        else:
            say(f"skipped {jar.name}: not a Fabric or NeoForge (26.x) mod")
    say(f"{len(fabric)} Fabric and {len(neoforge)} NeoForge mods")
    if not fabric and not neoforge:
        sys.exit(1)

    loaders, bridges, exports = [], [], []
    # Fabric: the mod list and the bridge's Java command.
    if fabric:
        mods = []
        for jar in fabric:
            unpack_bundled(jar.resolve(), None, bundled, mods)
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
        run_export(command, INSTANCE / "copperbrew", export, "Fabric")
        loaders.append("fabric"); bridges.append(json.dumps(command)); exports.append(export)

    # NeoForge: the game's mods folder holds exactly the dropped jars (and the front end's own).
    if neoforge:
        mods_dir = NEO_GAME / "mods"
        mods_dir.mkdir(parents=True, exist_ok=True)
        wanted = {j.name for j in neoforge}
        for old in mods_dir.glob("*.jar"):
            if old.name != FRONT_END_GAME_JAR and old.name not in wanted:
                OLD.mkdir(parents=True, exist_ok=True)
                shutil.move(str(old), str(OLD / old.name))
                say(f"  moved {old.name} out of the NeoForge game (to {OLD})")
        for jar in neoforge:
            dest = mods_dir / jar.name
            if not (dest.exists() and dest.stat().st_size == jar.stat().st_size):
                shutil.copy2(jar, dest)
        shutil.copy2(NEO_FRONTEND / "mods" / FRONT_END_GAME_JAR, mods_dir / FRONT_END_GAME_JAR)
        command = json.loads(NEO_COMMAND.read_text(encoding="utf-8"))
        export = WORK / "export-neoforge.json"
        run_export(command, NEO_GAME, export, "NeoForge")
        loaders.append("neoforge"); bridges.append(json.dumps(command)); exports.append(export)

    # One Horizon content mod with both, in the test instance.
    say("- packing the mods' blocks, items and assets into the copperbrew-test instance")
    pack = [sys.executable, str(REPO / "scripts" / "horizon_pack.py"), *map(str, exports)]
    for loader, bridge in zip(loaders, bridges):
        pack += ["--loader", loader, "--bridge", bridge]
    for jar in fabric + neoforge:
        pack += ["--jar", str(jar)]
    pack += ["--id", "copperbrew_mixed", "--disable", "copperbrew_fabric", "--disable", "copperbrew_neoforge",
             "--instance", str(INSTANCE)]
    r = subprocess.run(pack, capture_output=True, text=True)
    for l in (r.stdout + r.stderr).splitlines():
        if "blocks," in l or "rror" in l or "Traceback" in l:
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
                                "--instance", "copperbrew-test", "--trust-native-code"],
                               stdout=f, stderr=subprocess.STDOUT)
        if r.returncode:
            say(f"  the bridge build failed; see {log}"); sys.exit(1)
    (INSTANCE / "copperbrew" / "mods_folder.json").write_text(json.dumps({
        "folder": str(DROP), "jars": jars, "command": [sys.executable, str(Path(__file__).resolve()), "--from-game"]}, indent=2),
        encoding="utf-8")
    say('Done. Double-click "Play test game.bat" to play it (not the launcher\'s Play button).')


if __name__ == "__main__":
    main()
