"""Builds Copperbrew's Fabric front end into a jar with the JDK's javac and jar.

    python runtime/fabric/build.py [OUT.jar]

Default output: ../cache/fabric-frontend/copperbrew-fabric.jar beside the repository. Needs a
Java 25 JDK in JAVA_HOME (or javac on PATH), and Mixin, MixinExtras and ASM in
../cache/mixin-libs (see mixin_libs). The front end reaches Minecraft by reflection.
"""
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent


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


def mixin_libs():
    """Mixin, MixinExtras and ASM, the versions Fabric Loader 0.19.5 uses, in ../cache/mixin-libs.
    They are open source (Mixin and MixinExtras MIT, ASM BSD-3-Clause) and downloaded from
    maven.fabricmc.net; the front end builds against them and runs with them on the VM's classpath."""
    folder = REPO.parent / "cache" / "mixin-libs"
    libs = sorted(str(p) for p in folder.glob("*.jar"))
    if not any("sponge-mixin" in p for p in libs) or not any("mixinextras" in p for p in libs) \
            or not any("fabric-loader-" in p for p in libs):
        sys.exit(f"Mixin, MixinExtras or Fabric Loader not found in {folder}: run scripts/fetch_mixin_libs.py")
    return libs


def main():
    out = Path(sys.argv[1]) if len(sys.argv) > 1 else REPO.parent / "cache" / "fabric-frontend" / "copperbrew-fabric.jar"
    sources = sorted(str(p) for p in (HERE / "src").rglob("*.java"))
    libs = mixin_libs()
    with tempfile.TemporaryDirectory() as classes:
        result = subprocess.run([tool("javac"), "--release", "25", "-Xlint:all,-processing", "-Werror", "-proc:none",
                        "-cp", os.pathsep.join(libs), "-d", classes, *sources])
        if result.returncode != 0:
            sys.exit("javac failed")
        shutil.copytree(HERE / "resources", classes, dirs_exist_ok=True)
        # Fabric Loader's own classes (Apache-2.0), without its services, which would start it, and
        # without FabricLoader itself, which is Copperbrew's.
        with zipfile.ZipFile(next(p for p in libs if "fabric-loader-" in p)) as loader:
            for name in loader.namelist():
                if name.startswith(("net/", "LICENSE")) and not (Path(classes) / name).exists():
                    loader.extract(name, classes)
        out.parent.mkdir(parents=True, exist_ok=True)
        subprocess.run([tool("jar"), "cf", str(out), "-C", classes, "."], check=True)
    print(f"{len(sources)} sources -> {out}")
    build_game_side(out.parent / "copperbrew-fabric-game.jar")


def build_game_side(out):
    """The game-side classes (game-src/): code that calls Minecraft directly, such as the Horizon
    export. They are compiled against the player's own Minecraft jar and libraries, listed in
    ../cache/mc-26.3-classpath.txt (one line, entries separated by the system's path separator),
    and loaded by the game class loader, which reads copperbrew-fabric-game.jar beside the front
    end. The compiled classes hold only names from Minecraft, as any mod's classes do."""
    listing = REPO.parent / "cache" / "mc-26.3-classpath.txt"
    # With the stand-ins that mods translated from an older Minecraft call (runtime/translate).
    sources = sorted(str(p) for folder in (HERE / "game-src", HERE.parent / "translate" / "compat" / "minecraft")
                     for p in folder.rglob("*.java"))
    if not listing.exists():
        print(f"game-side classes not built: {listing} not found")
        return
    with tempfile.TemporaryDirectory() as classes:
        result = subprocess.run([tool("javac"), "--release", "25", "-Xlint:all,-processing,-classfile,-options",
                        "-proc:none", "-cp", os.pathsep.join([listing.read_text(encoding="utf-8").strip(), *mixin_libs()]), "-d", classes, *sources])
        if result.returncode != 0:
            sys.exit("javac failed (game side)")
        subprocess.run([tool("jar"), "cf", str(out), "-C", classes, "."], check=True)
    print(f"{len(sources)} game-side sources -> {out}")


if __name__ == "__main__":
    main()
