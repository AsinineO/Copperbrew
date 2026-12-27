"""What build.py needs for the versions whose names come from the community (MCP): Minecraft as its loader
changes it, with those names, to compile against; and those names beside the ones it runs by."""
import csv
import io
import json
import os
import subprocess
import tempfile
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
FORGE = "https://maven.minecraftforge.net/"
# Each version's names: shipped to numbered, numbered to words; and the package its loader's classes are in.
NAMES = {"1.12.2": ("de/oceanlabs/mcp/mcp_config/1.12.2-20201025.185735/mcp_config-1.12.2-20201025.185735.zip", "config/joined.tsrg",
                    "de/oceanlabs/mcp/mcp_stable/39-1.12/mcp_stable-39-1.12.zip", "net.minecraftforge.fml"),
         "1.7.10": ("de/oceanlabs/mcp/mcp/1.7.10/mcp-1.7.10-srg.zip", "joined.srg",
                    "de/oceanlabs/mcp/mcp_stable/12-1.7.10/mcp_stable-12-1.7.10.zip", "cpw.mods.fml")}


def tsrg(text):
    """An .srg listing in the shape of a .tsrg one, which this returns as it is."""
    if not text.startswith(("PK:", "CL:")):
        return text
    classes = {}
    for line in text.splitlines():
        kind, *parts = line.split()
        if kind == "CL:":
            classes.setdefault(parts[0], [parts[1]])
    for line in text.splitlines():
        kind, *parts = line.split()
        if kind in ("FD:", "MD:"):
            owner, name = parts[0].rsplit("/", 1)
            now = parts[1 if kind == "FD:" else 2].rsplit("/", 1)[1]
            classes[owner].append(f"\t{name} {now}" if kind == "FD:" else f"\t{name} {parts[1]} {now}")
    return "\n".join(f"{name} " + "\n".join(lines) for name, lines in classes.items()) + "\n"


def mappings(build, minecraft, base):
    """shipped.tsrg (shipped names to numbered) and names.tsrg (words to numbered)."""
    shipped, names = base / "shipped.tsrg", base / "names.tsrg"
    if names.exists():
        return shipped, names
    import re
    numbered, listing, words, _ = NAMES[minecraft]
    with zipfile.ZipFile(build.fetched(FORGE + numbered)) as z:
        text = tsrg(z.read(listing).decode())
    shipped.write_text(text)
    word = {}
    with zipfile.ZipFile(build.fetched(FORGE + words)) as z:
        for file in ("fields.csv", "methods.csv"):
            for row in csv.reader(io.StringIO(z.read(file).decode())):
                word[row[0]] = row[1]
    classes = {line.split()[0]: line.split()[1] for line in text.splitlines() if line and line[0] != "\t"}
    out = []
    for line in text.splitlines():
        parts = line.split()
        if line[0] != "\t":
            out.append(f"{parts[1]} {parts[1]}")
        elif len(parts) == 2:
            out.append(f"\t{word.get(parts[1], parts[1])} {parts[1]}")
        else:
            kinds = re.sub(r"L([^;]+);", lambda m: f"L{classes.get(m[1], m[1])};", parts[1])
            out.append(f"\t{word.get(parts[2], parts[2])} {kinds} {parts[2]}")
    names.write_text("\n".join(out) + "\n")
    return shipped, names


def minecraft_named(build, minecraft, client, base, universal, classpath, names):
    """The game and its loader in one jar to compile against, in words, everything public."""
    out = base / "named.jar"
    shipped, words = names
    if out.exists():
        return out
    java = str(build.runtime_8())
    with tempfile.TemporaryDirectory() as made:
        made = Path(made)
        release = ["--release", "8", "-nowarn", "-proc:none", "-Xlint:-options"]
        subprocess.run([build.tool("javac"), *release, "-cp", os.pathsep.join(map(str, classpath)), "-d", str(made / "tools"),
                        *map(str, (HERE / "tools").glob("*.java")), str(HERE / "src/dev/copperbrew/old/Opened.java")], check=True)
        beside = os.pathsep.join(map(str, [made / "tools", universal, *classpath]))
        subprocess.run([java, "-cp", beside, "Patch", NAMES[minecraft][3], str(client / "versions" / minecraft / f"{minecraft}.jar"), str(made / "patched.jar")],
                       check=True, cwd=made)
        def there(jar, names, which):
            subprocess.run([java, "-cp", beside, "Listed", str(jar), str(names), str(made / names.name), which], check=True)
            return made / names.name
        # The loader's own classes call the game by its shipped names too.
        whole = made / "whole.jar"
        with zipfile.ZipFile(whole, "w", zipfile.ZIP_DEFLATED) as written:
            have = set()
            for source in (made / "patched.jar", universal):
                with zipfile.ZipFile(source) as z:
                    for name in z.namelist():
                        if name.endswith(".class") and name not in have:
                            have.add(name)
                            written.writestr(name, z.read(name))
        numbered = made / "numbered.jar"
        build.renamed(client, whole, numbered, there(whole, shipped, "first"), False, *classpath)
        build.renamed(client, numbered, made / "words.jar", there(numbered, words, "last"), True, *classpath)
        subprocess.run([java, "-cp", beside, "Open", str(made / "words.jar"), str(out)], check=True)
    return out


def languages(build, minecraft, client, assets):
    """The one of the game's separate files this needs: the list of languages, without which mods that ask
    for the language in use get none."""
    index = build.listing(minecraft, client)["assetIndex"]
    said = json.loads(build.get(index["url"], index["sha1"]))["objects"]["pack.mcmeta"]
    file = assets / "objects" / said["hash"][:2] / said["hash"]
    if not file.exists():
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_bytes(build.get(f"https://resources.download.minecraft.net/{said['hash'][:2]}/{said['hash']}", said["hash"]))
    (assets / "indexes").mkdir(exist_ok=True)
    (assets / "indexes" / f"{minecraft}.json").write_text(json.dumps({"objects": {"pack.mcmeta": said}}), encoding="utf-8")


def main(build, minecraft):
    """The engine of one of these versions, as build.main makes the others'."""
    base = build.OLD / minecraft
    client = base / "client"
    version = build.install(minecraft, client)
    folder = client / "libraries"
    loader = [folder / library["downloads"]["artifact"]["path"] for library in version["libraries"]]
    forge = next(p for p in loader if p.name.startswith("forge-"))
    shipped = client / "versions" / minecraft / f"{minecraft}.jar"
    if not shipped.exists():
        file = build.listing(minecraft, client)["downloads"]["client"]
        shipped.write_bytes(build.get(file["url"], file["sha1"]))
    # Copperbrew's shared code is written with a newer Gson, which still does all the old one did.
    have = {p.name.rsplit("-", 1)[0] for p in loader} | {"gson"}
    beside = [p for p in build.libraries(minecraft, client) if p.name.rsplit("-", 1)[0] not in have]
    classpath = [*loader, *beside, build.fetched(build.CENTRAL + "com/google/code/gson/gson/2.11.0/gson-2.11.0.jar")]
    names = mappings(build, minecraft, base)
    named = minecraft_named(build, minecraft, client, base, forge, [p for p in classpath if p != forge], names)
    src = HERE.parent / minecraft
    launch, game = base / "launch.jar", base / "game.jar"
    build.jar(launch, [*(HERE / "src").rglob("*.java"), *(src / "src").rglob("*.java")], None, classpath, build.RELEASE)
    build.jar(game, [*(HERE / "game-src").rglob("*.java"), *(src / "game-src").rglob("*.java")], None, [named, launch, *(p for p in classpath if p != forge)], build.RELEASE)
    written = base / "game-named.jar"
    build.numbered_as(17, game, written)
    build.renamed(client, written, game, names[1], False, named)
    game.replace(written)
    build.numbered_as(int(build.RELEASE), written, game)
    for made in (launch, game):
        build.java_8(made, [named, *classpath])
    classpath.append(build.fetched(build.DOWNGRADER + "jvmdowngrader-java-api/2.0.1/jvmdowngrader-java-api-2.0.1-downgraded-8.jar"))
    natives = base / "natives"
    natives.mkdir(exist_ok=True)
    for jar in beside:
        if "natives" in jar.name:
            with zipfile.ZipFile(jar) as z:
                for name in z.namelist():
                    if name.endswith((".dll", ".so", ".dylib", ".jnilib")):
                        (natives / name).write_bytes(z.read(name))
    command = [str(build.runtime_8()), "-XX:+IgnoreUnrecognizedVMOptions",
               "-XX:InitiatingHeapOccupancyPercent=45",  # its own default: Java 8 looks later than it says, and then stops the game
               f"-Djava.library.path={natives}", f"-Dcopperbrew.later.java={build.tool('java')}",
               f"-Dcopperbrew.assets={base / 'assets'}", "-Dcopperbrew.later=" + build.later(), "-Dfml.ignoreInvalidMinecraftCertificates=true", "-Dfml.ignorePatchDiscrepancies=true",
               "-cp", os.pathsep.join(map(str, [launch, game, *classpath, shipped])),
               "dev.copperbrew.old.Start", "--tweakClass", "dev.copperbrew.tweak.Tweaker", "--version", minecraft,
               "--accessToken", "0", "--gameDir", "{game}", "--assetsDir", str(base / "assets")]
    languages(build, minecraft, client, base / "assets")
    (base / "command.json").write_text(json.dumps(command, indent=1), encoding="utf-8")
