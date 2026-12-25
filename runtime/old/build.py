"""Builds the engine that runs mods made for an older Minecraft: that Minecraft and its mod loader,
headless, with Copperbrew's game side inside (see README.md).

    python runtime/old/build.py 1.21.1

The first time it downloads the loader's own installer (maven.neoforged.net), which downloads that
Minecraft from Mojang and patches it on this machine, and Minecraft's libraries (Mojang). Writes, in
../cache/old/1.21.1: client/ (what the installer made), launch.jar, game.jar (it goes in the game
folder's mods) and command.json (the start, with {game} for the game folder).
"""
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
OLD = HERE.parent.parent.parent / "cache" / "old"
MAVEN = "https://maven.neoforged.net/releases/net/neoforged/neoforge"
LOADERS = {"1.21.1": "21.1.268"}
# The Java each version's classes are made for.
RELEASE = {"1.21.1": "21"}


def tool(name):
    home = os.environ.get("JAVA_HOME")
    return str(Path(home) / "bin" / name) if home else shutil.which(name) or sys.exit(f"{name} not found: set JAVA_HOME")


def get(url, sha1=None):
    with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "mod-downloader/1.0"}), timeout=100) as answer:
        data = answer.read()
    if sha1 and hashlib.sha1(data).hexdigest() != sha1:
        sys.exit(f"{url}: not the file it should be")
    return data


def install(minecraft, client):
    """NeoForge's installer, run once."""
    loader = LOADERS[minecraft]
    made = client / "versions" / f"neoforge-{loader}" / f"neoforge-{loader}.json"
    if not made.exists():
        client.mkdir(parents=True, exist_ok=True)
        (client / "launcher_profiles.json").write_text('{"profiles": {}}')
        url = f"{MAVEN}/{loader}/neoforge-{loader}-installer.jar"
        installer = client.parent / "installer.jar"
        installer.write_bytes(get(url, get(url + ".sha1").decode().strip()))
        subprocess.run([tool("java"), "-jar", str(installer), "--install-client", str(client)], cwd=client.parent, check=True)
    return json.loads(made.read_text())


def libraries(minecraft, client):
    """Minecraft's own libraries for this computer, downloaded where missing."""
    names = {"win32": "windows", "darwin": "osx"}
    here = names.get(sys.platform, "linux")
    paths = []
    for library in json.loads((client / "versions" / minecraft / f"{minecraft}.json").read_text())["libraries"]:
        allowed = "rules" not in library
        for rule in library.get("rules", []):
            if rule.get("os", {}).get("name", here) == here:
                allowed = rule["action"] == "allow"
        file = library.get("downloads", {}).get("artifact")
        if allowed and file:
            path = client / "libraries" / file["path"]
            if not path.exists():
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(get(file["url"], file["sha1"]))
            paths.append(path)
    return paths


def jar(out, sources, extra, classpath, release, manifest=""):
    with tempfile.TemporaryDirectory() as classes:
        compiled = subprocess.run([tool("javac"), "--release", release, "-Xlint:all,-processing,-classfile,-options", "-proc:none",
                                   "-Xmaxerrs", "2000", "-cp", os.pathsep.join(map(str, classpath)), "-d", classes, *map(str, sources)])
        if compiled.returncode:
            sys.exit("javac failed")
        if extra:
            shutil.copytree(extra, classes, dirs_exist_ok=True, ignore=shutil.ignore_patterns("*.java"))
        written = Path(classes) / "MANIFEST.MF"
        written.write_text("Manifest-Version: 1.0\n" + manifest)
        subprocess.run([tool("jar"), "cfm", str(out), str(written), "-C", classes, "."], check=True)
    print(f"{len(sources)} sources -> {out}")


def rules(file):
    """renames.txt: "pattern => replacement" lines for every file, or for the file named in the last
    [Name.java] line ([*]: every file again); "drop NAME" takes out the first method, field or class
    NAME, "put NAME => code" writes the code in its place."""
    found, where = [], "*"
    for line in file.read_text(encoding="utf-8").splitlines():
        if line.startswith("[") and line.endswith("]"):
            where = line[1:-1]
        elif line and not line.startswith("#"):
            pattern, _, to = line.removesuffix(" =>").partition(" => ")
            kind, _, name = pattern.partition(" ")
            member = name if kind in ("drop", "put") else None
            found.append((where, member, None if member else re.compile(pattern, re.M), to, [0]))
    return found


def without(text, name, instead=""):
    """The class without its first member of that name (or with instead there), or the text as it was."""
    member = re.search(r"^    (?=[\w@<])[^\n=;({]*?[ >]" + name + r"\s*(?=[(=;{]| extends | implements )", text, re.M)
    if not member:
        return text
    end = member.end()
    if text[end] == "(":
        end = text.index(")", end)
    depth = 0
    while depth or text[end] not in ";}":
        depth += {"{": 1, "}": -1}.get(text[end], 0)
        if depth == 0 and text[end] == "}":
            break
        end += 1
    above = re.search(r"(?:^    (?:/\*\*(?:[^*]|\*(?!/))*\*/|@[^\n]*|//[^\n]*)\n)*\Z", text[:member.start()], re.M)
    return text[:above.start()] + instead + text[end + 1:]


def shared(minecraft, into):
    """The game side of the 26.3 front ends as this version needs it: but for the files it has its
    own of, and with its rules (rules()) applied."""
    src = HERE / minecraft
    own = {p.name for p in (src / "game-src").rglob("*.java")} | set((src / "leave-out.txt").read_text().split())
    apply = rules(src / "renames.txt")
    made = []
    for file in sorted((HERE.parent / "fabric" / "game-src").rglob("*.java")):
        if file.name in own:
            continue
        text = file.read_text(encoding="utf-8")
        for where, member, pattern, to, used in apply:
            if where in ("*", file.name):
                before = text
                text = without(text, member, to and "    " + to.replace("\\n", "\n")) if member else pattern.sub(to, text)
                used[0] += text != before
        made.append(Path(into) / file.name)
        made[-1].write_text(text, encoding="utf-8")
    for where, member, pattern, _, used in apply:
        if not used[0]:
            print(f"renames.txt: nothing in {where} for {member or pattern.pattern}")
    return made


def check():
    """A self-check of without(), at every build."""
    text = "class A {\n    static class D extends E {\n        int d;\n    }\n    /** x */\n    @Override\n    public int a(int b) {\n        if (b) { }\n        return 1;\n    }\n\n    int c = 2;\n}\n"
    assert without(without(text, "D"), "a", "    x") == "class A {\n\n    x\n\n    int c = 2;\n}\n" and "int c" not in without(text, "c")


def main(minecraft):
    check()
    base = OLD / minecraft
    client = base / "client"
    version = install(minecraft, client)
    folder = client / "libraries"
    loader = [folder / library["downloads"]["artifact"]["path"] for library in version["libraries"]]
    names = {p.name for p in loader}
    classpath = loader + [p for p in libraries(minecraft, client) if p.name not in names]
    launch, game = base / "launch.jar", base / "game.jar"
    src = HERE / minecraft
    jar(launch, sorted((src / "src").rglob("*.java")), src / "src", classpath, RELEASE[minecraft])
    patched = [p for kind in ("net/minecraft/client", "net/neoforged/neoforge") for p in (folder / kind).rglob("*.jar") if "slim" not in p.name]
    into = base / "shared-src"
    shutil.rmtree(into, ignore_errors=True)
    into.mkdir()
    jar(game, [*sorted((src / "game-src").rglob("*.java")), *shared(minecraft, into)], None, patched + classpath, RELEASE[minecraft],
        "FMLModType: GAMELIBRARY\nAutomatic-Module-Name: copperbrew.old.game\n")
    fill = {"${library_directory}": folder.as_posix(), "${classpath_separator}": os.pathsep, "${version_name}": minecraft}

    def filled(text):
        for key, value in fill.items():
            text = text.replace(key, value)
        return text
    arguments = [filled(a) for a in version["arguments"]["game"]]
    arguments[arguments.index("--launchTarget") + 1] = "copperbrewclient"
    command = [tool("java"), *map(filled, version["arguments"]["jvm"]), "-cp", os.pathsep.join(map(str, [launch, *classpath])),
               version["mainClass"], *arguments, "--gameDir", "{game}"]
    (base / "command.json").write_text(json.dumps(command, indent=1), encoding="utf-8")


if __name__ == "__main__":
    main(sys.argv[1])
