"""Mods made for Minecraft 26.1 or 26.2, rewritten so 26.3 can run them (scripts/test_mods.py asks for it).

    python scripts/translate.py OLD-CLASSES.txt NEW-CLASSES.txt SHIMS.jar GONE.jar IN.jar OUT.jar [IN.jar OUT.jar ...]

The code is done by runtime/translate, the data files by old_data.py. The mod's own jar is only
read. Each classes file is one classpath, jars parted by ';'.
"""
import concurrent.futures
import hashlib
import io
import json
import os
import re
import subprocess
import sys
import urllib.request
import zipfile
from pathlib import Path

import old_data
import older_data

ROOT = Path(__file__).resolve().parents[2]
TRANSLATE = ROOT / "cache/translate"
PACKS = ROOT / "cache/version-packs"
# shortcut: 26.2's mods are compared with 26.1.2 too, give 26.2 its own when a mod of it does not fit
OLD_GAME, OLD_NEOFORGE = "26.1.2", "26.1.2.130"


def get(url):
    return urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "mod-downloader/1.0"}), timeout=100).read()


def download(url, sha1, dest):
    if not dest.exists():
        content = get(url)
        if hashlib.sha1(content).hexdigest() != sha1:
            raise SystemExit(f"{url} arrived damaged; try again")
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(content)
    return dest


def old_game(loader):
    """The old game's own classes, from Mojang and NeoForge, downloaded the first time."""
    folder = PACKS / OLD_GAME
    client = folder / "client.jar"
    listing = folder / f"{OLD_GAME}.json"
    if not listing.exists():
        versions = json.loads(get("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"))["versions"]
        version = next(v for v in versions if v["id"] == OLD_GAME)
        download(version["url"], version["sha1"], listing)
    version = json.loads(listing.read_text(encoding="utf-8"))
    download(version["downloads"]["client"]["url"], version["downloads"]["client"]["sha1"], client)
    # Mojang's own libraries changed with the game.
    artifacts = [l["downloads"]["artifact"] for l in version["libraries"] if re.match(r"com\.mojang:(authlib|brigadier|datafixerupper):[^:]*$", l["name"])]
    game = [client, *(download(a["url"], a["sha1"], folder / "libraries" / Path(a["path"]).name) for a in artifacts)]
    if loader != "neoforge":
        return game
    url = f"https://maven.neoforged.net/releases/net/neoforged/neoforge/{OLD_NEOFORGE}/neoforge-{OLD_NEOFORGE}-universal.jar"
    universal = folder / "neoforge-universal.jar"
    return [*game, universal if universal.exists() else download(url, get(url + ".sha1").decode().strip(), universal)]


def holds(entry, now):
    """Whether a pack's overlay is for the version `now`, (major, minor)."""
    low, high = entry.get("min_format"), entry.get("max_format")
    if low is None or high is None:
        formats = entry.get("formats", 0)
        if isinstance(formats, dict):
            formats = [formats["min_inclusive"], formats["max_inclusive"]]
        low, high = formats if isinstance(formats, list) else (formats, formats)
    ends = lambda v, rest: (tuple(v) + (rest,))[:2] if isinstance(v, list) else (v, rest)
    return ends(low, 0) <= now <= ends(high, float("inf"))


def overlays(jar, version):
    """A pack may keep files for some versions of the game in folders of their own. The files the old game
    would have used, by the name they stand for, and the pack descriptions without those folders."""
    files, names = {}, jar.namelist()
    for meta in (n for n in names if n.rpartition("/")[2] == "pack.mcmeta"):
        try:
            pack = json.loads(jar.read(meta).decode("utf-8-sig"))
            entries = pack.pop("overlays", {}).get("entries", [])
            for entry in entries:
                for kind in ("data", "assets"):
                    if holds(entry, version[kind]):
                        folder = meta[:-len("pack.mcmeta")] + entry["directory"] + "/"
                        files.update({n.replace(folder, meta[:-len("pack.mcmeta")], 1): jar.read(n) for n in names
                                      if n.startswith(folder + kind + "/") and not n.endswith("/")})
        except (ValueError, KeyError, TypeError, AttributeError) as e:
            print(f"  {meta} stays as it is: {e!r}")
            continue
        if entries:
            files[meta] = json.dumps(pack).encode()
    return files


def data(jar, version, far=False):
    """The bytes of a jar, with its data files and those of the jars in it in 26.3's formats. `far`: from
    before 26.1, and without the jars in it (`layers` lists those beside it)."""
    out = io.BytesIO()
    with zipfile.ZipFile(io.BytesIO(jar)) as a, zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as b:
        instead = overlays(a, version)
        for name in dict.fromkeys([*a.namelist(), *instead]):
            content = instead[name] if name in instead else a.read(name)
            if far:
                if name.endswith((".jar", ".class", "/")):
                    continue
                if not name.endswith(".json"):
                    name = older_data.moved(name)
            if name.endswith(".jar"):
                content = data(content, version)
            elif far and "/blockstates/" in name:  # as Later.java names what is no yes or no
                content = re.sub(rb'\bwaterlogged(?==(?!true|false)|"\s*:\s*"?(?!true|false))', b"waterlogged_kind", content)
            elif name.endswith(".mcfunction"):
                content = old_data.commands(content.decode("utf-8", "surrogateescape")).encode("utf-8", "surrogateescape")
            elif name.endswith(".json") and "data/" in name:
                try:
                    value = json.loads(content.decode("utf-8-sig"))
                    if far:
                        name, value = older_data.older(name, value)
                    name, value = old_data.convert(name, value)
                    content = json.dumps(value, ensure_ascii=False).encode()
                except (ValueError, KeyError, TypeError, AttributeError) as e:  # the game says what is wrong with it
                    print(f"  {name} stays as it is: {e!r}")
            b.writestr(name, content)
        for name, value in older_data.item_definitions(set(a.namelist())) if far else ():
            b.writestr(name, json.dumps(value))
    return out.getvalue()


def gone_pictures(old_client, new_client):
    """The old Minecraft's models and pictures that 26.3 no longer has under those names (its doors', the
    dirt path's, a blaze's), which old mods still name: a layer made from the player's own copy of it."""
    out = io.BytesIO()
    with zipfile.ZipFile(old_client) as old, zipfile.ZipFile(new_client) as new, zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        there, mod = set(new.namelist()), "copperbrew_mc" + Path(old_client).stem.replace(".", "")
        z.writestr("META-INF/neoforge.mods.toml", f'[[mods]]\nmodId = "{mod}"\nversion = "1"\n')
        for name in old.namelist():
            if name.startswith(("assets/minecraft/models/", "assets/minecraft/textures/")) and not name.startswith("assets/minecraft/textures/font/") \
                    and name not in there and not name.endswith("/"):
                z.writestr(name, old.read(name))
    return out.getvalue()


def layers(jars, old_client, new_client, out):
    """The files of mods for a far older Minecraft (`old_client`, its jar) as Horizon reads them: a copy in `out`,
    without code, of each jar and each jar in it that has any. Each jar's are kept, in a folder of their own, until
    the jar or the rules change; the new ones are made side by side."""
    rules = [Path(__file__), Path(old_data.__file__), Path(older_data.__file__), Path(old_client), Path(new_client)]
    folders = [out / hashlib.sha1(json.dumps([[str(p), p.stat().st_size, p.stat().st_mtime] for p in [*rules, jar]]).encode()).hexdigest()[:16]
               for jar in [Path(old_client), *jars]]
    new = [(jar, folder) for jar, folder in zip([None, *jars], folders) if not (folder / "made.json").exists()]
    if new:
        with zipfile.ZipFile(old_client) as old:
            # One number for both before 1.17, and no such file before 1.14.
            pack = json.loads(old.read("version.json"))["pack_version"] if "version.json" in old.namelist() else 3
        data_format, assets_format = (pack["data"], pack["resource"]) if isinstance(pack, dict) else (pack, pack)
        version = {"data": (data_format, 0), "assets": (assets_format, 0)}
        with concurrent.futures.ProcessPoolExecutor(min(len(new), os.cpu_count() or 1, 16), initializer=learned, initargs=(old_client, new_client)) as many:
            list(many.map(layer, *zip(*new), [old_client] * len(new), [new_client] * len(new), [version] * len(new)))
    files = {}
    for folder in folders:
        for name in json.loads((folder / "made.json").read_text(encoding="utf-8")):
            files.setdefault(name, folder / name)
    return list(files.values())


def learned(old_client, new_client):
    """What `old_data` has to know of the two games, in each process of its own."""
    with zipfile.ZipFile(old_client) as old, zipfile.ZipFile(new_client) as new:
        old_data.learn(old, new)


def layer(jar, folder, old_client, new_client, version):
    """One jar's part of `layers`, or for no jar the old game's own."""
    files = {}

    def add(name, content):
        with zipfile.ZipFile(io.BytesIO(content)) as z:
            for inner in z.namelist():
                if inner.endswith(".jar") and inner.startswith(("META-INF/jarjar/", "META-INF/jars/")):
                    add(inner.rpartition("/")[2], z.read(inner))
            if name not in files and any(n.startswith(("data/", "assets/")) and not n.endswith("/") for n in z.namelist()):
                files[name] = data(content, version, far=True)
    if jar:
        add(jar.name, jar.read_bytes())
    else:
        files[f"minecraft-{Path(old_client).stem}.jar"] = gone_pictures(old_client, new_client)
    folder.mkdir(parents=True, exist_ok=True)
    for name, content in files.items():
        (folder / name).write_bytes(content)
    (folder / "made.json").write_text(json.dumps(list(files)), encoding="utf-8")  # last: with it, all are there


def translate(java, old, new, shims, gone, jars):
    """Rewrite each (in, out) of `jars`, mods for one old version, together."""
    libraries = (TRANSLATE / "libraries.txt").read_text().strip()
    subprocess.run([str(java), "-cp", os.pathsep.join([str(TRANSLATE / "translate.jar"), libraries]), "dev.copperbrew.translate.Translator",
                    str(old), str(new), str(shims), str(gone), *(str(p) for pair in jars for p in pair)], check=True)
    # Minecraft's own jar comes first in each list.
    clients = [Path(listed).read_text(encoding="utf-8").strip().split(";")[0] for listed in (old, new)]
    with zipfile.ZipFile(clients[0]) as z:
        pack = json.loads(z.read("version.json"))["pack_version"]
    version = {"data": (pack["data_major"], pack["data_minor"]), "assets": (pack["resource_major"], pack["resource_minor"])}
    with concurrent.futures.ProcessPoolExecutor(min(len(jars), os.cpu_count() or 1, 16), initializer=learned, initargs=clients) as many:
        list(many.map(converted, [out for _, out in jars], [version] * len(jars)))


def converted(jar, version):
    Path(jar).write_bytes(data(Path(jar).read_bytes(), version))


def translated(jars, loader, java, old, new, out):
    """`jars`, mods of one loader for the old game, rewritten into the folder `out` under their own names, and
    the library of old classes they share. `old` and `new` list the libraries of each game besides Minecraft.
    Done again only when a jar or the translator changed."""
    out.mkdir(parents=True, exist_ok=True)
    gone = out / f"copperbrew-old-classes-{loader}.jar"
    made = [TRANSLATE / "translate.jar", TRANSLATE / f"shims-{loader}.jar", Path(__file__), Path(old_data.__file__), *old]
    stamp = json.dumps([[str(p), p.stat().st_size, p.stat().st_mtime] for p in [*made, *jars]])
    record = out / f"{loader}.json"
    pairs = [(jar, out / jar.name) for jar in jars]
    if not (record.exists() and record.read_text(encoding="utf-8") == stamp and all(p.exists() for p in (gone, *(b for _, b in pairs)))):
        lists = [out / f"{loader}-{side}.txt" for side in ("old", "new")]
        for listed, content in zip(lists, (old_game(loader) + old, new)):
            listed.write_text(os.pathsep.join(map(str, content)), encoding="utf-8")
        translate(java, *lists, TRANSLATE / f"shims-{loader}.jar", gone, pairs)
        record.write_text(stamp, encoding="utf-8")
    return [b for _, b in pairs], gone


if __name__ == "__main__":
    assert holds({"min_format": [101, 1], "max_format": 101}, (101, 1)) and holds({"formats": [71, 101]}, (101, 1))
    assert not holds({"min_format": 107, "max_format": 150}, (101, 1)) and not holds({"formats": 48}, (101, 1))
    a = sys.argv[1:]
    translate("java", *a[:4], list(zip(a[4::2], a[5::2])))
