"""Builds Copperbrew's Fabric front end into a jar with the JDK's javac and jar.

    python runtime/fabric/build.py [OUT.jar]

Default output: ../cache/fabric-frontend/copperbrew-fabric.jar beside the repository. Needs a
Java 25 JDK in JAVA_HOME (or javac on PATH). The front end needs nothing else to build: it reaches
Minecraft by reflection.
"""
import os
import shutil
import subprocess
import sys
import tempfile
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


def main():
    out = Path(sys.argv[1]) if len(sys.argv) > 1 else REPO.parent / "cache" / "fabric-frontend" / "copperbrew-fabric.jar"
    sources = sorted(str(p) for p in (HERE / "src").rglob("*.java"))
    with tempfile.TemporaryDirectory() as classes:
        subprocess.run([tool("javac"), "--release", "25", "-Xlint:all", "-Werror", "-d", classes, *sources], check=True)
        out.parent.mkdir(parents=True, exist_ok=True)
        subprocess.run([tool("jar"), "cf", str(out), "-C", classes, "."], check=True)
    print(f"{len(sources)} sources -> {out}")


if __name__ == "__main__":
    main()
