"""The files of 1.7.10 and 1.12.2 mods as Horizon reads them, in one jar: those their game wrote beside its
export (models' pictures, recipes, tags), and from the mods' jars their pictures, sounds and names."""
import json
import re
import zipfile
from pathlib import Path


def lang(text):
    """The names in one of the old `key=value` language files."""
    lines = (line.partition("=") for line in text.lstrip("\ufeff").splitlines() if not line.startswith("#"))
    return {k.strip(): v.replace("\\n", "\n").replace("%n", "\n") for k, eq, v in lines if eq}


def layer(export_path, version, jars, out, client):
    """Writes `out` for the mods of an export; `client` is the player's own copy of that Minecraft, whose
    pictures the mods' screens and creatures use too."""
    export = json.loads(export_path.read_text(encoding="utf-8"))
    written = Path(f"{export_path}.layer")
    known = export["languages"]
    said, taken = {}, set()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        mod = f"copperbrew_mc{version.replace('.', '')}"
        z.writestr("META-INF/neoforge.mods.toml", f'[[mods]]\nmodId = "{mod}"\nversion = "1"\n')
        for name in dict.fromkeys(export["files"]):  # names that differed in capitals only
            taken.add(name)
            z.writestr(name, (written / name).read_bytes())
        for jar in jars:
            with zipfile.ZipFile(jar) as a:
                for entry in a.namelist():
                    parts = entry.lower().split("/", 3)
                    if len(parts) < 3 or parts[0] != "assets" or parts[1] == "minecraft" or entry.endswith("/"):
                        continue
                    name = "/".join(parts)
                    if parts[2] == "lang" and name.endswith(".lang"):
                        said.setdefault(parts[3][:-5], {}).setdefault(parts[1], {}).update(lang(a.read(entry).decode("utf-8", "replace")))
                    elif (parts[2] in ("textures", "sounds") or name.endswith("/sounds.json")) and name not in taken and re.fullmatch(r"[a-z0-9_./-]+", name):
                        taken.add(name)
                        z.writestr(name, a.read(entry))
        with zipfile.ZipFile(client) as a:
            for entry in a.namelist():
                if entry.startswith("assets/minecraft/textures/") and entry.endswith((".png", ".mcmeta")):
                    z.writestr(f"assets/{export['pictures']}/textures/copperbrew/{version}/minecraft/" + entry.split("/", 3)[3], a.read(entry))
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
    return out


if __name__ == "__main__":
    assert lang("\ufeff#no\ntile.a.name=A = b%n\nx") == {"tile.a.name": "A = b\n"}
