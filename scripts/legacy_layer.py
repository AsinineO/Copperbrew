"""The files of 1.7.10 and 1.12.2 mods as Horizon reads them, in one jar: those their game wrote beside its
export (models' pictures, recipes, tags), and from the mods' jars their pictures, sounds and names."""
import concurrent.futures
import json
import re
import zipfile
from pathlib import Path


def lang(text):
    """The names in one of the old `key=value` language files."""
    lines = (line.partition("=") for line in text.lstrip("\ufeff").splitlines() if not line.startswith("#"))
    return {k.strip(): v.replace("\\n", "\n").replace("%n", "\n") for k, eq, v in lines if eq}


def layer(export_path, version, jars, shown, out, client):
    """Writes `out` for the mods of an export; `client` is the player's own copy of that Minecraft, whose
    pictures the mods' screens and creatures use too. Of a mod not `shown` (the game has a newer version) only
    the pictures are taken, for its screens: names and sounds are the newer's. Done again only when something changed."""
    stamp = json.dumps([[str(p), p.stat().st_size, p.stat().st_mtime, p in shown] for p in [Path(__file__), export_path, Path(client), *jars]])
    made = out.with_suffix(".from")
    if out.exists() and made.exists() and made.read_text(encoding="utf-8") == stamp:
        return out
    made.unlink(missing_ok=True)
    export = json.loads(export_path.read_text(encoding="utf-8"))
    written = Path(f"{export_path}.layer")
    known = export["languages"]
    said, taken = {}, set()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=1) as z:
        mod = f"copperbrew_mc{version.replace('.', '')}"
        z.writestr("META-INF/neoforge.mods.toml", f'[[mods]]\nmodId = "{mod}"\nversion = "1"\n')
        names = list(dict.fromkeys(export["files"]))  # names that differed in capitals only
        taken.update(names)
        with concurrent.futures.ThreadPoolExecutor() as many:  # many thousands of small files
            for name, content in zip(names, many.map(lambda name: (written / name).read_bytes(), names)):
                z.writestr(name, content)

        def picture(path, data):
            # Horizon keeps a menu's picture whole, whatever its size, where its folder is `gui` (Pictures.named asks for it there).
            name = f"assets/{export['pictures']}/textures/{'gui/' if '/gui/' in path else ''}copperbrew/{version}/" + re.sub(r"[^a-z0-9_./-]", "_", path)
            if name not in taken:
                taken.add(name)
                z.writestr(name, data)

        for jar in jars:
            with zipfile.ZipFile(jar) as a:
                for entry in a.namelist():
                    parts = entry.lower().split("/", 3)
                    if len(parts) < 3 or parts[0] != "assets" or parts[1] == "minecraft" or entry.endswith("/"):
                        continue
                    name = "/".join(parts)
                    if name.endswith((".png", ".png.mcmeta")):  # wherever it lies, apart from another version's of that mod
                        picture(f"{parts[1]}/{name.split('/', 2)[2].removeprefix('textures/')}", a.read(entry))
                    elif jar not in shown:
                        continue
                    elif parts[2] == "lang" and name.endswith(".lang"):
                        said.setdefault(parts[3][:-5], {}).setdefault(parts[1], {}).update(lang(a.read(entry).decode("utf-8", "replace")))
                    elif (parts[2] in ("textures", "sounds") or name.endswith("/sounds.json")) and name not in taken and re.fullmatch(r"[a-z0-9_./-]+", name):
                        taken.add(name)
                        z.writestr(name, a.read(entry))
        with zipfile.ZipFile(client) as a:
            for entry in a.namelist():
                if entry.startswith("assets/minecraft/textures/") and entry.endswith((".png", ".mcmeta")) and "/font/unicode_page" not in entry:  # 26.3 draws the text
                    picture("minecraft/" + entry.split("/", 3)[3].lower(), a.read(entry))
        said.setdefault("en_us", {})
        for code, by_mod in said.items():
            words = {k: v for texts in by_mod.values() for k, v in texts.items()}
            files = {ns: dict(texts) for ns, texts in by_mod.items()}
            for new, old in known["keys"].items():
                name = known["names"][new] if code == "en_us" else words.get(old)
                if name:
                    files.setdefault(new.split(".")[1], {})[new] = name
            for ns, texts in files.items():
                z.writestr(f"assets/{ns}/lang/{code}.json", json.dumps(texts, ensure_ascii=False))
    made.write_text(stamp, encoding="utf-8")
    return out


if __name__ == "__main__":
    assert lang("\ufeff#no\ntile.a.name=A = b%n\nx") == {"tile.a.name": "A = b\n"}
