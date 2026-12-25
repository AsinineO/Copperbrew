"""Builds Copperbrew's NeoForge front end with the JDK's javac and jar.

    python runtime/neoforge/build.py

Needs NeoForge installed with its own installer into ../cache/neoforge/client (it downloads
Minecraft from Mojang and NeoForge's libraries from maven.neoforged.net, and patches Minecraft on
this machine), and ../cache/mc-26.3-classpath.txt (Minecraft's libraries). Writes, in
../cache/neoforge-frontend:

- copperbrew-neoforge.jar: the start (src/), which asks NeoForge's loader, FML, to build its game
  with the player's mods, headless;
- mods/copperbrew-neoforge-game.jar: the game side (game-src/, and the game side shared with the
  Fabric front end), a game library FML loads beside the mods, so it sees NeoForge's Minecraft;
- classpath.txt: what the start runs with.
"""
import json
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
CACHE = REPO.parent / "cache"
NEO = CACHE / "neoforge" / "client"
VERSION = "26.3.0.119"
OUT = CACHE / "neoforge-frontend"
FABRIC_ONLY = {"FabricNetworking.java", "FabricBridgeNetworking.java"}


def tool(name):
    home = os.environ.get("JAVA_HOME")
    if home:
        for candidate in (Path(home) / "bin" / name, Path(home) / "bin" / (name + ".exe")):
            if candidate.exists():
                return str(candidate)
    found = shutil.which(name)
    if not found:
        sys.exit(f"{name} not found: set JAVA_HOME to a Java 25 JDK")
    return found


def maven_path(name):
    parts = name.split(":")
    group, artifact, version = parts[0], parts[1], parts[2]
    classifier = f"-{parts[3]}" if len(parts) > 3 else ""
    return NEO / "libraries" / Path(*group.split(".")) / artifact / version / f"{artifact}-{version}{classifier}.jar"


def classpath():
    """NeoForge's loader and libraries (its version file), then Minecraft's libraries without the
    vanilla game jar: FML finds NeoForge and the patched Minecraft in its library folder."""
    version = json.loads((NEO / "versions" / f"neoforge-{VERSION}" / f"neoforge-{VERSION}.json").read_text())
    entries = [str(maven_path(lib["name"])) for lib in version["libraries"]]
    missing = [e for e in entries if not Path(e).exists()]
    if missing:
        sys.exit(f"NeoForge libraries missing (run its installer): {missing[:3]}")
    listing = (CACHE / "mc-26.3-classpath.txt").read_text(encoding="utf-8").strip().split(os.pathsep)
    names = {Path(e).name for e in entries}
    for e in listing:
        if Path(e).name == "26.3.jar" or Path(e).name in names:
            continue
        entries.append(e)
    return entries


def javac(sources, cp, classes):
    result = subprocess.run([tool("javac"), "--release", "25", "-Xlint:all,-processing,-classfile,-options", "-proc:none",
                             "-cp", os.pathsep.join(cp), "-d", classes, *sources])
    if result.returncode != 0:
        sys.exit("javac failed")


def main():
    cp = classpath()
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "classpath.txt").write_text(os.pathsep.join(cp), encoding="utf-8")
    with tempfile.TemporaryDirectory() as classes:
        sources = sorted(str(p) for p in (HERE / "src").rglob("*.java"))
        javac(sources, cp, classes)
        subprocess.run([tool("jar"), "cf", str(OUT / "copperbrew-neoforge.jar"), "-C", classes, "."], check=True)
    print(f"{len(sources)} sources -> {OUT / 'copperbrew-neoforge.jar'}")
    game_cp = cp + [str(NEO / "libraries" / "net" / "neoforged" / "neoforge" / VERSION / f"neoforge-{VERSION}-universal.jar"),
                    str(NEO / "libraries" / "net" / "neoforged" / "minecraft-client-patched" / VERSION
                        / f"minecraft-client-patched-{VERSION}.jar")]
    with tempfile.TemporaryDirectory() as classes:
        # The game side shared with the Fabric front end (the Horizon export and the bridge), but for
        # the files that speak to Fabric's own API.
        shared = [p for p in (HERE.parent / "fabric" / "game-src").rglob("*.java") if p.name not in FABRIC_ONLY]
        sources = sorted(str(p) for p in [*(HERE / "game-src").rglob("*.java"), *shared,
                                          *(HERE.parent / "translate" / "compat").rglob("*.java")])
        javac(sources, game_cp, classes)
        manifest = Path(classes) / "MANIFEST.MF"
        manifest.write_text("Manifest-Version: 1.0\nFMLModType: GAMELIBRARY\nAutomatic-Module-Name: copperbrew.neoforge.game\n")
        (OUT / "mods").mkdir(exist_ok=True)
        out = OUT / "mods" / "copperbrew-neoforge-game.jar"
        subprocess.run([tool("jar"), "cfm", str(out), str(manifest), "-C", classes, "dev"], check=True)
    print(f"{len(sources)} game-side sources -> {out}")


if __name__ == "__main__":
    main()
