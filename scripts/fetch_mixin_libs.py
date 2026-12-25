"""Downloads the libraries Copperbrew's Fabric front end runs mods' mixins with: Fabric's Mixin,
MixinExtras and ASM, and Fabric Loader itself for its API, at the versions a Loader release lists, from maven.fabricmc.net, into
../cache/mixin-libs. Each file is checked against the SHA-256 and size Fabric publishes and only
saved if both match.

    python scripts/fetch_mixin_libs.py [LOADER_VERSION]   (default 0.19.5)

These are open source (Mixin and MixinExtras MIT, ASM BSD-3-Clause, Fabric Loader Apache-2.0); they stay in the cache and
are not committed.
"""
import hashlib
import json
import sys
import urllib.request
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
OUT = REPO.parent / "cache" / "mixin-libs"


def main():
    loader = sys.argv[1] if len(sys.argv) > 1 else "0.19.5"
    url = f"https://maven.fabricmc.net/net/fabricmc/fabric-loader/{loader}/fabric-loader-{loader}.json"
    listing = json.load(urllib.request.urlopen(url))
    OUT.mkdir(parents=True, exist_ok=True)
    for libs in listing["libraries"].values():
        for lib in libs:
            group, artifact, version = lib["name"].split(":")
            name = f"{artifact}-{version}.jar"
            dest = OUT / name
            if dest.exists() and hashlib.sha256(dest.read_bytes()).hexdigest() == lib["sha256"]:
                print(f"{name}: already here")
                continue
            data = urllib.request.urlopen(f"{lib['url']}{group.replace('.', '/')}/{artifact}/{version}/{name}").read()
            if hashlib.sha256(data).hexdigest() != lib["sha256"] or len(data) != lib["size"]:
                sys.exit(f"{name}: hash or size does not match what Fabric publishes; not saved")
            dest.write_bytes(data)
            print(f"{name}: {len(data)} bytes, hash matches")
    dest = OUT / f"fabric-loader-{loader}.jar"
    wanted = urllib.request.urlopen(url.replace(".json", ".jar.sha256")).read().decode().strip()
    if not dest.exists() or hashlib.sha256(dest.read_bytes()).hexdigest() != wanted:
        data = urllib.request.urlopen(url.replace(".json", ".jar")).read()
        if hashlib.sha256(data).hexdigest() != wanted:
            sys.exit(f"{dest.name}: hash does not match what Fabric publishes; not saved")
        dest.write_bytes(data)
    print(f"{dest.name}: hash matches")


if __name__ == "__main__":
    main()
