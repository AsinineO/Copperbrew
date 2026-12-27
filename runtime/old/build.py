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
sys.path.append(str(HERE / "legacy"))
import legacy  # noqa: E402

OLD = HERE.parent.parent.parent / "cache" / "old"
# Each version's loader: its installer, the name of what that installs, and its launcher's name for a client.
LOADERS = {"1.21.1": ("https://maven.neoforged.net/releases/net/neoforged/neoforge/21.1.268/neoforge-21.1.268-installer.jar", "neoforge-21.1.268"),
           "1.20.1": ("https://maven.minecraftforge.net/net/minecraftforge/forge/1.20.1-47.4.32/forge-1.20.1-47.4.32-installer.jar", "1.20.1-forge-47.4.32"),
           "1.16.5": ("https://maven.minecraftforge.net/net/minecraftforge/forge/1.16.5-36.2.42/forge-1.16.5-36.2.42-installer.jar", "1.16.5-forge-36.2.42"),
           "1.12.2": ("https://maven.minecraftforge.net/net/minecraftforge/forge/1.12.2-14.23.5.2860/forge-1.12.2-14.23.5.2860-installer.jar", "1.12.2-forge-14.23.5.2860"),
           "1.7.10": ("https://maven.minecraftforge.net/net/minecraftforge/forge/1.7.10-10.13.4.1614-1.7.10/forge-1.7.10-10.13.4.1614-1.7.10-installer.jar", "1.7.10-Forge10.13.4.1614-1.7.10")}
# A version made from another's sources, with rules and files of its own on top.
BASED_ON = {"1.20.1": "1.21.1", "1.16.5": "1.20.1"}
# The Java the classes are written for. All versions run on the newest, but those here on Java 8, which
# their mods were made for: our classes are rewritten for it.
RELEASE = "21"
JAVA_8 = {"1.16.5"}
TOOLS = OLD / "tools"


def tool(name):
    home = os.environ.get("JAVA_HOME")
    return str(Path(home) / "bin" / name) if home else shutil.which(name) or sys.exit(f"{name} not found: set JAVA_HOME")


def get(url, sha1=None):
    with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "mod-downloader/1.0"}), timeout=100) as answer:
        data = answer.read()
    if sha1 and hashlib.sha1(data).hexdigest() != sha1:
        sys.exit(f"{url}: not the file it should be")
    return data


def fetched(url):
    """A tool from its maker's Maven, kept."""
    file = TOOLS / url.rsplit("/", 1)[1]
    if not file.exists():
        TOOLS.mkdir(parents=True, exist_ok=True)
        file.write_bytes(get(url, get(url + ".sha1").decode().strip()))
    return file


CENTRAL = "https://repo1.maven.org/maven2/"
DOWNGRADER = CENTRAL + "xyz/wagyourtail/jvmdowngrader/"


# Fabric's mods in the engines of Forge and NeoForge: Sinytra's Connector and its port of Fabric's API.
MODRINTH = "https://cdn.modrinth.com/data/"
CONNECTOR = {
    "1.20.1": {"u58R1TMW/versions/1MQDrKN7/Connector-1.0.0-beta.49%2B1.20.1.jar": "2b167110353c0622939a674b80ae35b1ed6b5625",
               "Aqlf1Shp/versions/g0MxcWXy/fabric-api-0.92.6%2B1.11.15%2B1.20.1.jar": "a37689ff8da8a32f82304ea4a1011873bb4c7eca"},
    "1.21.1": {"u58R1TMW/versions/IITF0PRC/connector-2.0.0-beta.17%2B1.21.1-full.jar": "15e652d3628b1bcb644b93576fcab154496f770a",
               "Aqlf1Shp/versions/C4eskNuR/forgified-fabric-api-0.116.15%2B2.3.6%2B1.21.1.jar": "1fe1ca9f440cd30c86186e42505694b70ececc11"}}


def fabrics_mixin():
    """Fabric's Mixin of today, which Fabric's mods of today count on, whatever Minecraft they are for."""
    newer = max((OLD.parent / "mixin-libs").glob("sponge-mixin-*.jar"), default=None)
    return newer or sys.exit("Fabric's Mixin is missing: run python scripts/fetch_mixin_libs.py first")


def one_at_a_time(jar):
    """Has Connector convert one class after another: its threads share a remapper that is not made for it, and left
    a few classes, others each time, half in Fabric's names."""
    changes = {"org/sinytra/connector/transformer/jar/JarTransformer.class": (rb"(?<=\xbf)[\x2a\x2b]\xb9..\x01\x00(\xb8..)", b"\x04\0\0\0\0\0\\1"),
               "reloc/net/minecraftforge/fart/internal/AsyncHelper.class": (rb"\x1b(\xb8..\xb5)", b"\x04\\1")}
    with zipfile.ZipFile(jar) as z:
        inside = {i: z.read(i) for i in z.infolist()}
    made = 0
    for i, data in inside.items():
        if i.filename in changes:
            pattern, to = changes[i.filename]
            inside[i], n = re.subn(pattern, to, data, flags=re.S)
            made += n
    if made:
        assert made == 2, f"{jar.name}: {made} places start threads"
        with zipfile.ZipFile(jar, "w", zipfile.ZIP_DEFLATED) as z:
            for i, data in inside.items():
                z.writestr(i, data)


def connector(minecraft):
    """Those jars beside the engine; scripts/test_mods.py puts them with the mods when a Fabric mod is there.
    1.20.1's has a Mixin inside: mods are converted with that one ("connector-first") and run with today's."""
    for url, sha1 in CONNECTOR.get(minecraft, {}).items():
        file = OLD / minecraft / "connector" / url.rsplit("/", 1)[1].replace("%2B", "+")
        if not file.exists():
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes(get(MODRINTH + url, sha1))
        first = file.parent.parent / "connector-first" / file.name
        one_at_a_time(first if first.exists() else file)
        with zipfile.ZipFile(file) as z:
            if "fabric-mixin.jar" not in z.namelist() or first.exists():
                continue
            inside = {i: z.read(i) for i in z.infolist()}
        first.parent.mkdir(exist_ok=True)
        shutil.copy2(file, first)
        with zipfile.ZipFile(file, "w", zipfile.ZIP_DEFLATED) as z:
            for i, data in inside.items():
                z.writestr(i, fabrics_mixin().read_bytes() if i.filename == "fabric-mixin.jar" else data)


def java_8(jar, classpath):
    """The jar's classes rewritten to run on Java 8."""
    made = jar.with_name("new-" + jar.name)
    jar.replace(made)
    subprocess.run([tool("java"), "-jar", str(fetched(DOWNGRADER + "jvmdowngrader/2.0.1/jvmdowngrader-2.0.1-all.jar")), "-c", "52", "-l", "WARN",
                    "downgrade", "-t", str(made), str(jar), "-cp", os.pathsep.join(map(str, classpath))], check=True)


def runtime_8():
    """Java 8 as Mojang gives it to players, for this computer."""
    home = OLD / "java-8"
    here = {"win32": "windows-x64", "darwin": "mac-os"}.get(sys.platform, "linux")
    java = home / ("jre.bundle/Contents/Home/bin/java" if here == "mac-os" else "bin/java.exe" if here == "windows-x64" else "bin/java")
    if not java.exists():
        runtimes = json.loads(get("https://piston-meta.mojang.com/v1/products/java-runtime/2ec0cc96c44e5a76b9c8b7c39df7210883d12871/all.json"))
        manifest = runtimes[here]["jre-legacy"][0]["manifest"]
        files = json.loads(get(manifest["url"], manifest["sha1"]))["files"]
        # The program itself last: with it the runtime is whole.
        for name, file in sorted(files.items(), key=lambda f: (home / f[0]) == java):
            if file["type"] == "file":
                (home / name).parent.mkdir(parents=True, exist_ok=True)
                (home / name).write_bytes(get(file["downloads"]["raw"]["url"], file["downloads"]["raw"]["sha1"]))
                if file.get("executable") and sys.platform != "win32":
                    (home / name).chmod(0o755)
    return java


def by_hand(installer, client, made):
    """What an installer that only has a window would do: the loader's jar from inside it, its libraries from where it says."""
    with zipfile.ZipFile(installer) as z:
        profile = json.loads(z.read("install_profile.json"))
        libraries = []
        for library in profile["versionInfo"]["libraries"]:
            if not library.get("clientreq", True):
                continue
            group, name, version = library["name"].split(":")
            path = f"{group.replace('.', '/')}/{name}/{version}/{name}-{version}.jar"
            file = client / "libraries" / path
            if not file.exists():
                file.parent.mkdir(parents=True, exist_ok=True)
                url = library.get("url", "https://libraries.minecraft.net/").replace("http:", "https:") + path
                own = library["name"] == profile["install"]["path"]
                file.write_bytes(z.read(profile["install"]["filePath"]) if own else get(url, library.get("checksums", [None])[0]))  # not every file there has its checksum beside it
            libraries.append({"name": library["name"], "downloads": {"artifact": {"path": path}}})
    made.parent.mkdir(parents=True, exist_ok=True)
    made.write_text(json.dumps({**profile["versionInfo"], "libraries": libraries}))


def install(minecraft, client):
    """The loader's own installer, run once."""
    url, name = LOADERS[minecraft]
    made = client / "versions" / name / f"{name}.json"
    if not made.exists():
        client.mkdir(parents=True, exist_ok=True)
        (client / "launcher_profiles.json").write_text('{"profiles": {}}')
        installer = client.parent / "installer.jar"
        installer.write_bytes(get(url, get(url + ".sha1").decode().strip()))
        if minecraft == "1.7.10":
            by_hand(installer, client, made)
        else:
            subprocess.run([tool("java"), "-jar", str(installer), "--installClient", str(client)], cwd=client.parent, check=True)
    return json.loads(made.read_text())


def listing(minecraft, client):
    """Mojang's description of the version."""
    file = client / "versions" / minecraft / f"{minecraft}.json"
    if not file.exists():  # not every installer leaves it
        versions = json.loads(get("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"))["versions"]
        version = next(v for v in versions if v["id"] == minecraft)
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_bytes(get(version["url"], version["sha1"]))
    return json.loads(file.read_text())


def libraries(minecraft, client):
    """Minecraft's own libraries for this computer, downloaded where missing."""
    names = {"win32": "windows", "darwin": "osx"}
    here = names.get(sys.platform, "linux")
    paths = []
    for library in listing(minecraft, client)["libraries"]:
        allowed = "rules" not in library
        for rule in library.get("rules", []):
            if rule.get("os", {}).get("name", here) == here:
                allowed = rule["action"] == "allow"
        files = library.get("downloads", {})
        natives = files.get("classifiers", {}).get(library.get("natives", {}).get(here))  # in a jar of their own before 1.19
        for file in (files.get("artifact"), natives) if allowed else ():
            if not file:
                continue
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


def mojang_names(minecraft, client, base):
    """For a loader whose mods call Minecraft's members by numbers (m_123_, func_123_a), and its classes by names of
    its own before 1.17: Mojang's names for them, as a mapping file from those names to the loader's. Joined from
    Mojang's own list and the loader's, both by the shipped names."""
    out = base / "names.tsrg"
    if out.exists():
        return out
    numbers, inside = {}, None
    theirs = {}
    folder = client / "libraries" / "de"
    for line in [*folder.rglob("*-mappings-merged.txt"), *folder.rglob("*-mappings.txt")][0].read_text().splitlines():
        parts = line.strip().split(" ")
        if line.startswith("tsrg2"):
            continue
        if not line.startswith("\t"):
            inside = numbers.setdefault(parts[0], {})
            theirs[parts[0]] = parts[1]
        elif not line.startswith("\t\t"):
            inside[tuple(parts[:-1])] = parts[-1]
    kinds = {"int": "I", "long": "J", "float": "F", "double": "D", "boolean": "Z", "byte": "B", "char": "C", "short": "S", "void": "V"}
    ours = next((client / "libraries" / "net" / "minecraft" / "client").rglob("*-mappings.txt"), None)
    if ours is None:
        file = listing(minecraft, client)["downloads"]["client_mappings"]
        ours = base / "client-mappings.txt"
        ours.write_bytes(get(file["url"], file["sha1"]))
    text = ours.read_text()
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
            lines.append(f"{name} {theirs.get(short[name], name)}")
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
    fart = fetched("https://maven.minecraftforge.net/net/minecraftforge/ForgeAutoRenamingTool/0.1.22/ForgeAutoRenamingTool-0.1.22-all.jar")
    subprocess.run([tool("java"), "-jar", str(fart), "--input", str(source), "--output", str(out), "--map", str(names), "--strip-sigs",
                    *(["--reverse"] if back else []), *(a for b in beside for a in ("--lib", str(b)))], check=True, stdout=subprocess.DEVNULL)


def numbered_as(java, jar, out):
    """The jar with its classes' version numbers those of this Java."""
    with zipfile.ZipFile(jar) as made, zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as written:
        for name in made.namelist():
            data = made.read(name)
            written.writestr(name, data[:6] + bytes([0, java + 44]) + data[8:] if name.endswith(".class") else data)


def check():
    """A self-check of without(), at every build."""
    text = "class A {\n    static class D extends E {\n        int d;\n    }\n    /** x */\n    @Override\n    public int a(int b) {\n        if (b) { }\n        return 1;\n    }\n\n    int c = 2;\n}\n"
    assert without(without(text, "D"), "a", "    x") == "class A {\n\n    x\n\n    int c = 2;\n}\n" and "int c" not in without(text, "c")


def later():
    """26.3's world upgrader, which turns what an old version writes into what Horizon reads (Later.java): the classpath it runs with."""
    beside = [Path(p) for p in (OLD.parent / "mc-26.3-classpath.txt").read_text(encoding="utf-8").strip().split(os.pathsep)]
    out, own = OLD / "later.jar", sorted((HERE / "later").rglob("*.java"))
    if not out.exists() or out.stat().st_mtime < max(p.stat().st_mtime for p in own):  # an engine running now has it open
        jar(out, own, None, beside, "25")
    return os.pathsep.join(map(str, [out, *beside]))


INSIDES = ("java.io java.lang java.lang.invoke java.lang.reflect java.net java.nio java.text java.util java.util.concurrent java.util.jar "
           "jdk.internal.misc sun.nio.ch sun.security.util").split()


def on_new_java(classpath, folder):
    """What a Java 8 version needs to run on the newest Java, which starts it twice as fast in half the memory:
    a library that reads classes of that Java, and one its mixins look for (older Javas said nothing of it missing)."""
    out = []
    for p in classpath:
        if p.parts[-5:-2] == ("ow2", "asm", p.parts[-3]):
            new = folder / "org" / "ow2" / "asm" / p.parts[-3] / "9.11" / f"{p.parts[-3]}-9.11.jar"  # Forge finds its folder from this one's
            if not new.exists():
                new.parent.mkdir(parents=True, exist_ok=True)
                url = CENTRAL + new.relative_to(folder).as_posix()
                new.write_bytes(get(url, get(url + ".sha1").decode().strip()))
            p = new
        out.append(p)
    return [*out, fetched("https://libraries.minecraft.net/net/minecraft/launchwrapper/1.12/launchwrapper-1.12.jar")]


def no_graphics():
    """The OpenGL that draws nothing, for the copies nobody reads pictures from: the option that names it, where it can be made."""
    out, src = OLD / "no-gl" / "libOSMesa.dll", HERE / "no-gl" / "osmesa.rs"
    if os.name != "nt" or not shutil.which("rustc"):
        return []
    if not out.exists() or out.stat().st_mtime < src.stat().st_mtime:
        out.parent.mkdir(exist_ok=True)
        subprocess.run(["rustc", "--edition", "2024", "--crate-type", "cdylib", "-O", "-C", "panic=abort", "-o", str(out), str(src)], check=True)
    return [f"-Dcopperbrew.noGraphics={out}"]


def main(minecraft):
    check()
    if (HERE / minecraft).is_dir() and minecraft in legacy.NAMES:
        return legacy.main(sys.modules[__name__], minecraft)
    base = OLD / minecraft
    client = base / "client"
    connector(minecraft)
    version = install(minecraft, client)
    folder = client / "libraries"
    loader = [folder / library["downloads"]["artifact"]["path"] for library in version["libraries"]]
    names = {p.name for p in loader}
    if minecraft in JAVA_8:  # what Copperbrew's shared code is written with; both run on Java 8 and still do all they did
        loader = [p for p in loader if not p.name.startswith("gson-")] + [fetched(CENTRAL + "com/google/code/gson/gson/2.11.0/gson-2.11.0.jar"),
                                                                       fetched(CENTRAL + "org/joml/joml/1.10.5/joml-1.10.5.jar")]
    classpath = loader + [p for p in libraries(minecraft, client) if p.name not in names]
    first = classpath
    if minecraft in CONNECTOR:
        classpath = [fabrics_mixin() if p.name.startswith(("sponge-mixin-", "mixin-0")) else p for p in classpath]
    launch, game = base / "launch.jar", base / "game.jar"
    src = HERE / minecraft
    jar(launch, sorted([*(src / "src").rglob("*.java"), *(HERE / "patches").rglob("*.java")]), src / "src", classpath, RELEASE)
    patched = [p for kind in ("net/minecraft/client", "net/neoforged/neoforge", "net/minecraftforge/forge") for p in (folder / kind).rglob("*.jar") if "slim" not in p.name]
    patched.sort(key=lambda p: ("srg" in p.name, "universal" in p.name))  # what the loader changed first
    numbered = (folder / "de").exists() and minecraft != "1.21.1"
    if numbered:
        names, plain = mojang_names(minecraft, client, base), []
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
    jar(game, sorted(into.rglob("*.java")), base / "resources" if numbered else None, patched + classpath + [*(folder / "net" / "minecraftforge" / "fmlcore").rglob("*.jar")], RELEASE,
        "FMLModType: GAMELIBRARY\nAutomatic-Module-Name: copperbrew.old.game\n")
    if numbered:
        written = base / "game-named.jar"
        # The renaming tool reads classes up to Java 17's; ours differ from those in their number alone.
        numbered_as(17, game, written)
        renamed(client, written, game, names, False, *patched)
        game.replace(written)
        numbered_as(int(RELEASE), written, game)
    copied = base / "game" / "mods" / "copperbrew-game.jar"  # made by test_mods.py: engines that load it as a mod
    if copied.exists():
        shutil.copy2(game, copied)
    java, beside = tool("java"), []
    if minecraft in JAVA_8:
        beside = [f"-Dcopperbrew.game={game}", f"-Dcopperbrew.later.java={java}"]
        for made in (launch, game):
            java_8(made, [*patched, *classpath])
        classpath.append(fetched(DOWNGRADER + "jvmdowngrader-java-api/2.0.1/jvmdowngrader-java-api-2.0.1-downgraded-8.jar"))
        classpath = on_new_java(classpath, folder)
        beside += [f"--add-{how}=java.base/{package}=ALL-UNNAMED" for how in ("opens", "exports") for package in INSIDES]
        beside += ["--add-opens=java.desktop/java.awt.font=ALL-UNNAMED", "--enable-native-access=ALL-UNNAMED"]
    fill = {"${library_directory}": folder.as_posix(), "${classpath_separator}": os.pathsep, "${version_name}": version["id"] if numbered else minecraft}

    def filled(text):
        for key, value in fill.items():
            text = text.replace(key, value)
        return text
    arguments = [filled(a) for a in version["arguments"]["game"]]
    arguments[arguments.index("--launchTarget") + 1] = "copperbrewclient"
    command = [java, *map(filled, version["arguments"]["jvm"]), "-Dcopperbrew.later=" + later(), *no_graphics(), *beside,
               "-cp", os.pathsep.join(map(str, [launch, *classpath])),
               version["mainClass"], *arguments, "--gameDir", "{game}"]
    (base / "command.json").write_text(json.dumps(command, indent=1), encoding="utf-8")
    if (base / "connector-first").exists():
        command[command.index("-cp") + 1] = os.pathsep.join(map(str, [launch, *first]))
        (base / "command-first.json").write_text(json.dumps([command[0], "-Dcopperbrew.convert=true", *command[1:]], indent=1), encoding="utf-8")
    settings = base / "game" / "config" / "fml.toml"
    if settings.exists():  # 1.16's mods register themselves in a list that loses some when they start side by side
        settings.write_text(settings.read_text(encoding="utf-8").replace("maxThreads = -1", "maxThreads = 1"), encoding="utf-8")
    else:
        settings.parent.mkdir(parents=True, exist_ok=True)
        settings.write_text("maxThreads = 1\n", encoding="utf-8")


if __name__ == "__main__":
    main(sys.argv[1])
