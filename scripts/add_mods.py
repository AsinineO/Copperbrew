#!/usr/bin/env python3
"""Finds mods and puts them in the mods folder, for the game's mod browser (horizon-bridge/src/browser.rs).

    python scripts/add_mods.py FOLDER browse FROM CATEGORY ORDER VERSION WORDS   twenty of Modrinth's mods, and their pictures
    python scripts/add_mods.py FOLDER get VERSION PROJECT...                     downloads them, and the mods they need
    python scripts/add_mods.py FOLDER curseforge WORDS                           searches CurseForge in the browser
    python scripts/add_mods.py FOLDER folder                                     opens the folder

Prints one JSON object a line, each as soon as it is known. Modrinth's files are kept only if their SHA-512 is the
one Modrinth gives. CurseForge lets programs search it only with a key of its own, so there the player downloads in
their web browser, and the mods that arrive in their Downloads folder meanwhile are copied.
"""
import concurrent.futures
import hashlib
import json
import os
import re
import shutil
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import webbrowser
import zipfile
from pathlib import Path

from test_mods import WORK, by_engine, loader_of, mod_ids, scan

API = "https://api.modrinth.com/v2/"
FILES = "https://cdn.modrinth.com/"
# What runs here, best first: a Minecraft version (or several alike) and the loader its mods are for.
RUNS = [(["26.3"], "fabric"), (["26.3"], "neoforge"), (["26.2", "26.1.2", "26.1.1", "26.1"], "fabric"),
        (["26.2", "26.1.2", "26.1.1", "26.1"], "neoforge"), (["1.21.1"], "neoforge"), (["1.21.1"], "fabric"),
        (["1.20.1"], "forge"), (["1.20.1"], "fabric"), (["1.16.5"], "forge"), (["1.12.2"], "forge"), (["1.7.10"], "forge")]


def ask(url):
    with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "mod-downloader/1.0"}), timeout=60) as r:
        return r.read()


def asked(path, **about):
    return json.loads(ask(API + path + ("?" + urllib.parse.urlencode(
        {k: v if isinstance(v, str) else json.dumps(v) for k, v in about.items()}) if about else "")))


def tell(**what):
    print(json.dumps(what), flush=True)


def runs_for(version):
    return [run for run in RUNS if not version or version in run[0]]


def plain(name):
    return re.sub(r"[^a-z0-9]", "", name.lower())


def there(folder, run=None, new=None):
    """The ids of the mods in the folder, or of those in it that the jar `new`, of this row of RUNS, can use: a
    library for another Minecraft or loader, or too old for it, is of no use to it. Those of a jar seen before are remembered."""
    if run:
        jars = list(folder.glob("*.jar"))
        old = by_engine(jars, {})
        own = old.get(run[0][0]) or [] if run[0][0].startswith("1.") else {*jars} - {j for those in old.values() for j in those}
        own = [jar for jar in own if jar.parent == folder and loader_of(jar) == run[1]]
        old = {need["id"] for told in (scan([*own, new], run[0][0])["checks"] if new else []) if told["file"] == new.name
               for need in told["deps"] if need["required"] and need["status"]["kind"] == "wrong-version"}
        return {mod for jar in own for mod in mod_ids(jar)} - old
    known, now = WORK / "mod-ids.json", {}
    before = json.loads(known.read_text(encoding="utf-8")) if known.exists() else {}
    for jar in folder.glob("*.jar"):
        about = jar.stat()
        stamp = f"{jar} {about.st_size} {about.st_mtime_ns}"
        try:
            now[stamp] = before.get(stamp) or sorted(mod_ids(jar))
        except (OSError, ValueError, KeyError, zipfile.BadZipFile):
            now[stamp] = []
    if now != before:
        known.write_text(json.dumps(now), encoding="utf-8")
    return {mod for ids in now.values() for mod in ids}


def picture(url):
    try:
        return ask(url)
    except (OSError, ValueError):
        return None


def browse(folder, start, category, order, version, words):
    runs = runs_for(version)
    # Those are parts of Minecraft's own renderer and engine, which are not here.
    facets = [["project_type:mod"], ["categories!=optimization"], sorted({"versions:" + v for versions, _ in runs for v in versions}),
              sorted({"categories:" + loader for _, loader in runs})]
    if category != "library":
        facets.append(["categories!=library"])  # they come along with the mods that need them
    if category:
        facets.append(["categories:" + category])
    page = asked("search", query=words, limit="20", offset=str(start), index=order, facets=facets)
    have = {plain(mod) for mod in there(folder)}
    tell(total=page["total_hits"], mods=[{
        "slug": h["slug"], "title": h["title"], "about": h["description"], "by": f"{h['author']}, {short(h['downloads'])} downloads",
        "have": bool({plain(h["slug"]), plain(h["title"])} & have)} for h in page["hits"]])
    with concurrent.futures.ThreadPoolExecutor(8) as many:
        pictures = {many.submit(picture, h["icon_url"]): start + i for i, h in enumerate(page["hits"]) if h.get("icon_url")}
        for done in concurrent.futures.as_completed(pictures):
            if done.result():
                tell(picture=pictures[done], file=done.result().hex())


def short(count):
    return f"{count / 1e6:.1f}M" if count >= 1e6 else f"{count // 1000}K" if count >= 1000 else str(count)


def version_for(project, among):
    """The newest file of `project` that runs here: the version, and the row of RUNS it is for."""
    versions = asked(f"project/{urllib.parse.quote(project, safe='')}/version")
    for run in among:
        fit = [v for v in versions if run[1] in v["loaders"] and set(run[0]) & set(v["game_versions"])]
        if fit:
            return next((v for v in fit if v["version_type"] == "release"), fit[0]), run
    return None, None


def get(folder, among, projects):
    seen, names, wrong = set(), [], []
    for at, project in enumerate(projects):
        tell(said=f"Downloading {project} ({at + 1} of {len(projects)})...")
        try:
            new, missing = get_one(folder, among, project, seen)
            names += new
            if missing:
                wrong.append(f"{project} needs mods Modrinth has no fitting version of ({', '.join(missing)})")
            tell(have=[project], added=bool(names))
        except (OSError, ValueError, KeyError) as e:
            wrong.append(f"{project}: {e}")
    tell(said=" ".join([f"In the mods folder now: {', '.join(names)}." if names else "Nothing new was downloaded.", *(f"{w}." for w in wrong),
                        *(["Press Play with them: this world opens again with them."] if names else [])]))


def get_one(folder, among, project, seen):
    """Downloads one mod and those it needs, all or none; answers the files' names, and what it needs that is not there."""
    version, run = version_for(project, among)
    if not version:
        raise ValueError("no version of it runs here")
    done, wanted, missing, have = {}, [(version, True)], [], set()
    seen.add(version["project_id"])
    try:
        while wanted:
            version, asked_for = wanted.pop(0)
            file = next((f for f in version["files"] if f["primary"]), version["files"][0])
            name = Path(file["filename"]).name
            if not file["url"].startswith(FILES) or not name.lower().endswith(".jar"):
                raise ValueError(f"{name} is not a mod from Modrinth")
            data = ask(file["url"])
            if hashlib.sha512(data).hexdigest() != file["hashes"]["sha512"]:
                raise ValueError(f"{name} did not arrive whole")
            part = folder / (name + ".part")
            part.write_bytes(data)
            done[part] = folder / name
            ids = mod_ids(part)
            have = there(folder, run, part) if asked_for else have
            if (folder / name).exists() or not asked_for and ids and ids <= have:
                part.unlink()  # there already
                del done[part]
            for need in version["dependencies"]:
                if need["dependency_type"] != "required" or not need["project_id"] or need["project_id"] in seen:
                    continue
                seen.add(need["project_id"])
                other, _ = version_for(need["project_id"], [run])
                if other:
                    wanted.append((other, False))
                else:
                    missing.append(asked("project/" + need["project_id"])["title"])
        for part, jar in done.items():
            part.rename(jar)
        return [jar.name for jar in done.values()], missing
    finally:
        for part in done:
            part.unlink(missing_ok=True)


def downloads():
    """The folder browsers download into, wherever the player moved it."""
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Microsoft\Windows\CurrentVersion\Explorer\User Shell Folders") as key:
            return Path(os.path.expandvars(winreg.QueryValueEx(key, "{374DE290-123F-4565-9164-39C4925E467B}")[0]))
    except (ImportError, OSError):
        return Path.home() / "Downloads"


def take_in(source, folder, before):
    """Copies the mods that came into `source` since `before` (its jars then) to `folder`; answers their names."""
    names = []
    for jar in sorted(set(source.glob("*.jar")) - before):
        try:
            if (folder / jar.name).exists() or not mod_ids(jar):
                continue
            part = folder / (jar.name + ".part")
            shutil.copyfile(jar, part)
            part.rename(folder / jar.name)
            names.append(jar.name)
        except (OSError, ValueError, KeyError, zipfile.BadZipFile):
            pass  # still arriving, or no mod
    return names


def curseforge(folder, words, minutes=20):
    source = downloads()
    before = set(source.glob("*.jar"))
    webbrowser.open("https://www.curseforge.com/minecraft/search?" + urllib.parse.urlencode({"class": "mc-mods", "search": words}))
    tell(said="CurseForge is open in your web browser: the mods you download there come into the game by themselves. "
              "Take files for 26.3, 1.21.1, 1.20.1, 1.16.5, 1.12.2 or 1.7.10.")
    names, until = [], time.time() + minutes * 60
    while time.time() < until:
        time.sleep(1)
        if new := take_in(source, folder, before):
            names += new
            tell(said=f"In the mods folder now: {', '.join(names)}. Press Play with them: this world opens again with them.", added=True)


def main():
    folder, what, args = Path(sys.argv[1]), sys.argv[2], sys.argv[3:]
    try:
        if what == "folder":
            os.startfile(folder)
        elif what == "curseforge":
            curseforge(folder, *args)
        elif what == "get":
            get(folder, runs_for(args[0]), args[1:])
        else:
            browse(folder, int(args[0]), *args[1:])
    except (OSError, ValueError, KeyError) as e:
        tell(said=f"That did not work: {e}")


if __name__ == "__main__":
    main()
