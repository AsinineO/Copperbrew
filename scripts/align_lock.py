"""Pins a native mod's Cargo.lock to the crate versions of the Horizon build it compiles against.

    python scripts/align_lock.py MOD/Cargo.lock HORIZON/Cargo.lock

Horizon's launcher compiles native mods against a prebuilt game and refuses a lock in which a crate
the game also uses has another version ("game or pinned package ... changed its dependency graph").
`horizon-launcher native-lock` resolves the newest versions, so this sets each crate both locks
share to the game's version and checksum.
"""
import re
import sys


def packages(text):
    return {m.group(1): (m.group(2), m.group(3)) for m in re.finditer(
        r'name = "([^"]+)"\nversion = "([^"]+)"\nsource = "registry[^"]*"\nchecksum = "([0-9a-f]+)"', text)}


def main():
    mod_lock, game_lock = sys.argv[1], sys.argv[2]
    game = packages(open(game_lock, encoding="utf-8").read())
    text = open(mod_lock, encoding="utf-8").read()
    for name, (version, checksum) in packages(text).items():
        if name in game and game[name][0] != version:
            to, to_sum = game[name]
            text = re.sub(rf'name = "{re.escape(name)}"\nversion = "{re.escape(version)}"\n(source = "[^"]*")\nchecksum = "{checksum}"',
                          lambda m: f'name = "{name}"\nversion = "{to}"\n{m.group(1)}\nchecksum = "{to_sum}"', text)
            text = text.replace(f' "{name} {version}"', f' "{name} {to}"')
            print(f"{name}: {version} -> {to}")
    open(mod_lock, "w", encoding="utf-8", newline="\n").write(text)


if __name__ == "__main__":
    main()
