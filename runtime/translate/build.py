"""Builds the translator for mods made for Minecraft 26.1 and 26.2, with the JDK's javac and jar.

    python runtime/translate/build.py

After runtime/fabric/build.py and runtime/neoforge/build.py, whose game sides hold the stand-ins
(compat/) compiled. Writes, in ../cache/translate:

- translate.jar: the translator (src/), run by scripts/translate.py with the ASM of libraries.txt;
- neoforge-classpath.txt: Minecraft 26.3 with NeoForge, for the same;
- shims-fabric.jar, shims-neoforge.jar: the stand-ins' classes for it to read, with their classes.txt.
"""
import os
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
CACHE = HERE.parent.parent.parent / "cache"
OUT = CACHE / "translate"
sys.path.insert(0, str(HERE.parent / "neoforge"))
from build import javac, tool  # noqa: E402


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    asm = [e for e in (CACHE / "neoforge-frontend" / "classpath.txt").read_text(encoding="utf-8").split(os.pathsep)
           if Path(e).name.startswith("asm")]
    (OUT / "libraries.txt").write_text(os.pathsep.join(asm), encoding="utf-8")
    # NeoForge's side of 26.3 for the translator to compare with; earlydisplay's shrunken copies hide members.
    neoforge = CACHE / "neoforge" / "client" / "libraries" / "net" / "neoforged"
    game = [*neoforge.glob("minecraft-client-patched/*/*.jar"), *neoforge.glob("neoforge/*/neoforge-*-universal.jar")]
    (OUT / "neoforge-classpath.txt").write_text(os.pathsep.join([*map(str, game), *(
        e for e in (CACHE / "neoforge-frontend" / "classpath.txt").read_text(encoding="utf-8").strip().split(os.pathsep)
        if "earlydisplay" not in e)]), encoding="utf-8")
    with tempfile.TemporaryDirectory() as classes:
        sources = sorted(str(p) for p in (HERE / "src").rglob("*.java"))
        javac(sources, asm, classes)
        subprocess.run([tool("jar"), "cf", str(OUT / "translate.jar"), "-C", classes, "."], check=True)
    for loader, game, folders in (
            ("fabric", CACHE / "fabric-frontend" / "copperbrew-fabric-game.jar", ("minecraft",)),
            ("neoforge", CACHE / "neoforge-frontend" / "mods" / "copperbrew-neoforge-game.jar", ("minecraft", "neoforge"))):
        with zipfile.ZipFile(game) as built, zipfile.ZipFile(OUT / f"shims-{loader}.jar", "w") as out:
            for name in built.namelist():
                if name.startswith("dev/copperbrew/compat/") and name.endswith(".class"):
                    out.writestr(name, built.read(name))
            out.writestr("classes.txt", "".join((HERE / "compat" / f / "classes.txt").read_text(encoding="utf-8") for f in folders))
    print(f"{len(sources)} sources -> {OUT}")


if __name__ == "__main__":
    main()
