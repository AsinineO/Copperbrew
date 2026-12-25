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
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
OLD = HERE.parent.parent.parent / "cache" / "old"
# Each version's loader: its installer, the name of what that installs, and its launcher's name for a client.
LOADERS = {"1.21.1": ("https://maven.neoforged.net/releases/net/neoforged/neoforge/21.1.268/neoforge-21.1.268-installer.jar", "neoforge-21.1.268"),
           "1.20.1": ("https://maven.minecraftforge.net/net/minecraftforge/forge/1.20.1-47.4.32/forge-1.20.1-47.4.32-installer.jar", "1.20.1-forge-47.4.32")}
# A version made from another's sources, with rules and files of its own on top.
BASED_ON = {"1.20.1": "1.21.1"}
# The Java the classes are written for (all versions run on the newest).
RELEASE = {"1.21.1": "21", "1.20.1": "21"}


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
    """The loader's own installer, run once."""
    url, name = LOADERS[minecraft]
    made = client / "versions" / name / f"{name}.json"
    if not made.exists():
        client.mkdir(parents=True, exist_ok=True)
        (client / "launcher_profiles.json").write_text('{"profiles": {}}')
        installer = client.parent / "installer.jar"
        installer.write_bytes(get(url, get(url + ".sha1").decode().strip()))
        subprocess.run([tool("java"), "-jar", str(installer), "--installClient", str(client)], cwd=client.parent, check=True)
    return json.loads(made.read_text())


def libraries(minecraft, client):
    """Minecraft's own libraries for this computer, downloaded where missing."""
    names = {"win32": "windows", "darwin": "osx"}
    here = names.get(sys.platform, "linux")
    paths = []
    listing = client / "versions" / minecraft / f"{minecraft}.json"
    if not listing.exists():  # not every installer leaves it
        versions = json.loads(get("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"))["versions"]
        version = next(v for v in versions if v["id"] == minecraft)
        listing.write_bytes(get(version["url"], version["sha1"]))
    for library in json.loads(listing.read_text())["libraries"]:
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


def sources(minecraft, into):
    """The game side of the 26.3 front ends as this version needs it, written to `into`: its rules (rules())
    applied, but for the files it has its own of. A version based on another starts from what that one got."""
    src = HERE / minecraft
    if minecraft in BASED_ON:
        sources(BASED_ON[minecraft], into)
        files = {p.relative_to(into): p.read_text(encoding="utf-8") for p in sorted(into.rglob("*.java"))}
    else:
        base = HERE.parent / "fabric" / "game-src"
        files = {p.relative_to(base): p.read_text(encoding="utf-8") for p in sorted(base.rglob("*.java"))}
        network = Path("dev/copperbrew/fabric/game/NeoBridgeNetworking.java")
        files[network] = (HERE.parent / "neoforge" / "game-src" / network).read_text(encoding="utf-8")
    own = {p.relative_to(src / "game-src"): p.read_text(encoding="utf-8") for p in (src / "game-src").rglob("*.java")}
    out = {p.name for p in own} | set((src / "leave-out.txt").read_text().split())
    files = {p: text for p, text in files.items() if p.name not in out}
    apply = rules(src / "renames.txt")
    for file, text in files.items():
        for where, member, pattern, to, used in apply:
            if where in ("*", file.name):
                before = text
                text = without(text, member, to and "    " + to.replace("\\n", "\n")) if member else pattern.sub(to, text)
                used[0] += text != before
        files[file] = text
    for where, member, pattern, _, used in apply:
        if not used[0]:
            print(f"renames.txt: nothing in {where} for {member or pattern.pattern}")
    shutil.rmtree(into, ignore_errors=True)
    for file, text in (files | own).items():
        (into / file).parent.mkdir(parents=True, exist_ok=True)
        (into / file).write_text(text, encoding="utf-8")


def mojang_names(client, base):
    """For a loader whose mods call Minecraft's members by numbers (m_123_): Mojang's names for them, as a mapping
    file from those names to the numbers. Joined from Mojang's own list and the loader's, both by the shipped names."""
    out = base / "names.tsrg"
    if out.exists():
        return out
    numbers, inside = {}, None
    for line in next((client / "libraries" / "de").rglob("*-mappings-merged.txt")).read_text().splitlines()[1:]:
        parts = line.strip().split(" ")
        if not line.startswith("\t"):
            inside = numbers.setdefault(parts[0], {})
        elif not line.startswith("\t\t"):
            inside[tuple(parts[:-1])] = parts[-1]
    kinds = {"int": "I", "long": "J", "float": "F", "double": "D", "boolean": "Z", "byte": "B", "char": "C", "short": "S", "void": "V"}
    text = next((client / "libraries" / "net" / "minecraft" / "client").rglob("*-mappings.txt")).read_text()
    short = {m[1].replace(".", "/"): m[2].replace(".", "/") for m in re.finditer(r"^(\S+) -> (\S+):$", text, re.M)}

    def kind(name, names):
        depth = name.count("[]")
        name = name.replace("[]", "").replace(".", "/")
        return "[" * depth + (kinds.get(name) or f"L{names.get(name, name)};")
    lines = []
    for line in text.splitlines():
        if line.startswith("#"):
            continue
        if not line.startswith(" "):
            name = line.split(" -> ")[0].replace(".", "/")
            inside = numbers.get(short[name], {})
            lines.append(f"{name} {name}")
            continue
        member, now = line.strip().split(" -> ")
        returns, name = re.sub(r"^(\d+:)*", "", member).split(" ")
        if "(" not in name:
            lines.append(f"\t{name} {inside.get((now,), name)}")
            continue
        name, takes = name[:-1].split("(")
        signature = lambda names: "(" + "".join(kind(t, names) for t in takes.split(",") if t) + ")" + kind(returns, names)
        lines.append(f"\t{name} {signature({})} {inside.get((now, signature(short)), name)}")
    out.write_text("\n".join(lines) + "\n")
    return out


def renamed(client, source, out, names, back, *beside):
    """`source` with its Minecraft members renamed by `names` (`back`: from the numbers to Mojang's)."""
    fart = next((client / "libraries" / "net" / "minecraftforge" / "ForgeAutoRenamingTool").rglob("*-all.jar"))
    subprocess.run([tool("java"), "-jar", str(fart), "--input", str(source), "--output", str(out), "--map", str(names),
                    *(["--reverse"] if back else []), *(a for b in beside for a in ("--lib", str(b)))], check=True, stdout=subprocess.DEVNULL)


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
    patched = [p for kind in ("net/minecraft/client", "net/neoforged/neoforge", "net/minecraftforge/forge") for p in (folder / kind).rglob("*.jar") if "slim" not in p.name]
    patched.sort(key=lambda p: ("srg" in p.name, "universal" in p.name))  # what the loader changed first
    numbered = (folder / "net" / "minecraftforge" / "ForgeAutoRenamingTool").exists()
    if numbered:
        names, plain = mojang_names(client, base), []
        for p in patched:
            plain.append(base / "named" / p.name)
            if not plain[-1].exists():
                plain[-1].parent.mkdir(exist_ok=True)
                renamed(client, p, plain[-1], names, True, *(o for o in patched if o != p))
        patched = plain
    into = base / "shared-src"
    sources(minecraft, into)
    if numbered:
        (base / "resources").mkdir(exist_ok=True)
        shutil.copy2(names, base / "resources" / "names.tsrg")  # members asked for by name (Names.java)
    jar(game, sorted(into.rglob("*.java")), base / "resources" if numbered else None, patched + classpath + [*(folder / "net" / "minecraftforge" / "fmlcore").rglob("*.jar")], RELEASE[minecraft],
        "FMLModType: GAMELIBRARY\nAutomatic-Module-Name: copperbrew.old.game\n")
    if numbered:
        written = base / "game-named.jar"
        # The renaming tool reads classes up to Java 17's; ours differ from those in their number alone.
        with zipfile.ZipFile(game) as made, zipfile.ZipFile(written, "w", zipfile.ZIP_DEFLATED) as out:
            for name in made.namelist():
                data = made.read(name)
                out.writestr(name, data[:6] + bytes([0, 61]) + data[8:] if name.endswith(".class") else data)
        renamed(client, written, game, names, False, *patched)
    # 26.3's world upgrader, which turns what this version writes into what Horizon reads (Later.java).
    later = [Path(p) for p in (OLD.parent / "mc-26.3-classpath.txt").read_text(encoding="utf-8").strip().split(os.pathsep)]
    jar(OLD / "later.jar", sorted((HERE / "later").rglob("*.java")), None, later, "25")
    fill = {"${library_directory}": folder.as_posix(), "${classpath_separator}": os.pathsep, "${version_name}": version["id"] if numbered else minecraft}

    def filled(text):
        for key, value in fill.items():
            text = text.replace(key, value)
        return text
    arguments = [filled(a) for a in version["arguments"]["game"]]
    arguments[arguments.index("--launchTarget") + 1] = "copperbrewclient"
    command = [tool("java"), *map(filled, version["arguments"]["jvm"]), "-Dcopperbrew.later=" + os.pathsep.join(map(str, [OLD / "later.jar", *later])),
               "-cp", os.pathsep.join(map(str, [launch, *classpath])),
               version["mainClass"], *arguments, "--gameDir", "{game}"]
    (base / "command.json").write_text(json.dumps(command, indent=1), encoding="utf-8")


if __name__ == "__main__":
    main(sys.argv[1])
