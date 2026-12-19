"""How far mods built for an older Minecraft are from 26.3: every Minecraft class, field and method
they reference, sorted into "same in 26.3", "moved or renamed" and "gone".

    python scripts/version_gap.py MOD.jar [MOD.jar ...] --mojang client.txt --srg joined.tsrg \
        --target 26.3.jar [--out report.md]

--mojang is Mojang's client mappings for the mods' version and --srg Forge's MCPConfig joined.tsrg
for it (both downloaded on the player's machine, never redistributed): together they turn Forge's
numbered member names (m_12345_, f_12345_) into Mojang's. --target is the 26.3 client jar. The
report holds counts and names only, never code. These counts are the first draft of a version
pack's translation tables (see the plan's "Later: older Minecraft versions").
"""

import argparse
import collections
import re
import struct
import sys
import zipfile

GAME = ("net/minecraft/", "com/mojang/")


def constant_pool(data):
    """The class's own name and its references: (kind, owner, name, descriptor)."""
    if data[:4] != b"\xca\xfe\xba\xbe":
        return None, []
    count = struct.unpack(">H", data[8:10])[0]
    pool = [None] * count
    i, at = 1, 10
    while i < count:
        tag = data[at]
        if tag == 1:
            n = struct.unpack(">H", data[at + 1:at + 3])[0]
            pool[i] = ("utf8", data[at + 3:at + 3 + n].decode("utf-8", "replace"))
            at += 3 + n
        elif tag in (3, 4):
            at += 5
        elif tag in (5, 6):
            at += 9
            i += 1
        elif tag in (7, 8, 16, 19, 20):
            pool[i] = (tag, struct.unpack(">H", data[at + 1:at + 3])[0])
            at += 3
        elif tag in (9, 10, 11, 12, 17, 18):
            pool[i] = (tag, *struct.unpack(">HH", data[at + 1:at + 5]))
            at += 5
        elif tag == 15:
            at += 4
        else:
            raise ValueError(f"constant pool tag {tag}")
        i += 1
    this = struct.unpack(">H", data[at + 2:at + 4])[0]

    def utf(k):
        return pool[k][1] if pool[k] and pool[k][0] == "utf8" else None

    def cls(k):
        return utf(pool[k][1]) if pool[k] and pool[k][0] == 7 else None

    refs = []
    for e in pool:
        if not e or e[0] == "utf8":
            continue
        if e[0] == 7:
            refs.append(("class", utf(e[1]), None, None))
        elif e[0] in (9, 10, 11):
            owner = cls(e[1])
            nat = pool[e[2]]
            refs.append(("field" if e[0] == 9 else "method", owner, utf(nat[1]), utf(nat[2])))
    return cls(this), refs


def mojang_names(path):
    """Mojang's mappings: obf class -> Mojang class; (obf class, obf field) -> Mojang field;
    (obf class, obf method, Mojang descriptor in source form) -> Mojang method."""
    classes, fields, methods = {}, {}, {}
    current = None
    for line in open(path, encoding="utf-8"):
        if line.startswith("#"):
            continue
        if not line.startswith(" "):
            m = re.match(r"(\S+) -> (\S+):", line)
            if m:
                current = m.group(2)
                classes[current] = m.group(1).replace(".", "/")
            continue
        line = line.strip()
        m = re.match(r"(?:\d+:\d+:)?(\S+) (\S+)\((.*)\)(?::\d+:\d+)? -> (\S+)", line)
        if m:
            methods[(current, m.group(4), m.group(3))] = (m.group(2), m.group(1), m.group(3))
            continue
        m = re.match(r"(\S+) (\S+) -> (\S+)", line)
        if m:
            fields[(current, m.group(3))] = m.group(2)
    return classes, fields, methods


SOURCE = {"int": "I", "long": "J", "float": "F", "double": "D", "boolean": "Z", "byte": "B",
          "short": "S", "char": "C", "void": "V"}


def descriptor(source_type):
    dims = source_type.count("[]")
    base = source_type.replace("[]", "")
    return "[" * dims + (SOURCE.get(base) or "L" + base.replace(".", "/") + ";")


def srg_to_mojang(tsrg, mojang):
    """Forge's numbered member names -> Mojang's, through the obfuscated names both map."""
    classes, fields, methods = mojang
    by_obf_method = collections.defaultdict(list)
    for (owner, obf, args), value in methods.items():
        by_obf_method[(owner, obf)].append(value)
    out = {}
    current = None
    for line in open(tsrg, encoding="utf-8"):
        if line.startswith("tsrg2"):
            continue
        if not line.startswith("\t"):
            current = line.split()[0]
            continue
        if line.startswith("\t\t"):
            continue
        parts = line.split()
        if len(parts) >= 3 and parts[1].startswith("("):  # method: obf desc srg id
            obf, srg = parts[0], parts[2]
            candidates = by_obf_method.get((current, obf), [])
            if len(candidates) == 1:
                out[srg] = candidates[0][0]
            elif candidates:
                arity = len(re.findall(r"\[*(?:L[^;]+;|[IJFDZBSC])", parts[1].split(")")[0][1:]))
                same = [c for c in candidates if (len(c[2].split(",")) if c[2] else 0) == arity]
                out[srg] = (same or candidates)[0][0]
        elif len(parts) >= 2:  # field: obf srg id
            name = fields.get((current, parts[0]))
            if name:
                out[parts[1]] = name
    return out


def target_index(jars):
    """26.3's classes (the client jar and its libraries, such as Brigadier and DataFixerUpper):
    name -> (super, interfaces, field names, method name+descriptor, method names)."""
    index = {}
    for jar in jars:
        try:
            z = zipfile.ZipFile(jar)
        except (OSError, zipfile.BadZipFile):
            continue
        with z:
            for n in z.namelist():
                if n.endswith(".class") and n.startswith(GAME) and n[:-6] not in index:
                    index[n[:-6]] = parse_members(z.read(n))
    return index


def parse_members(data):
    count = struct.unpack(">H", data[8:10])[0]
    pool = [None] * count
    i, at = 1, 10
    while i < count:
        tag = data[at]
        if tag == 1:
            n = struct.unpack(">H", data[at + 1:at + 3])[0]
            pool[i] = data[at + 3:at + 3 + n].decode("utf-8", "replace")
            at += 3 + n
        elif tag in (3, 4):
            at += 5
        elif tag in (5, 6):
            at += 9
            i += 1
        elif tag in (7, 8, 16, 19, 20):
            pool[i] = ("ref", struct.unpack(">H", data[at + 1:at + 3])[0])
            at += 3
        elif tag in (9, 10, 11, 12, 17, 18):
            at += 5
        elif tag == 15:
            at += 4
        i += 1
    at += 2
    this, sup, n_if = struct.unpack(">HHH", data[at:at + 6])
    at += 6
    name_of = lambda k: pool[pool[k][1]] if k else None
    interfaces = [name_of(struct.unpack(">H", data[at + 2 * j:at + 2 * j + 2])[0]) for j in range(n_if)]
    at += 2 * n_if

    def members():
        nonlocal at
        n = struct.unpack(">H", data[at:at + 2])[0]
        at += 2
        out = []
        for _ in range(n):
            _, nm, ds, attrs = struct.unpack(">HHHH", data[at:at + 8])
            at += 8
            for _ in range(attrs):
                length = struct.unpack(">I", data[at + 2:at + 6])[0]
                at += 6 + length
            out.append((pool[nm], pool[ds]))
        return out

    fields = members()
    methods = members()
    return (name_of(sup), interfaces, {f for f, _ in fields}, set(methods), {m for m, _ in methods})


def find(index, owner, test, seen=None):
    """Whether `test` holds for `owner` or one of its supertypes in 26.3 (the JDK's count as yes
    only for Object's own methods)."""
    seen = seen or set()
    while owner and owner not in seen:
        seen.add(owner)
        entry = index.get(owner)
        if entry is None:
            return False
        if test(entry):
            return True
        if any(find(index, i, test, seen) for i in entry[1]):
            return True
        owner = entry[0]
    return False


OBJECT_METHODS = {"equals", "hashCode", "toString", "getClass", "clone", "values", "valueOf", "ordinal", "name",
                  "compareTo", "<init>", "<clinit>"}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("jars", nargs="+")
    ap.add_argument("--mojang", required=True)
    ap.add_argument("--srg", required=True)
    ap.add_argument("--target", required=True, help="the 26.3 client jar, or a classpath (; or : separated)")
    ap.add_argument("--out")
    args = ap.parse_args()
    mojang = mojang_names(args.mojang)
    names = srg_to_mojang(args.srg, mojang)
    old_classes = set(mojang[0].values())
    sep = ";" if ";" in args.target else (":" if args.target.count(":") > 1 or "/" in args.target and ":" in args.target[2:] else None)
    index = target_index(args.target.split(sep) if sep else [args.target])
    by_simple = collections.defaultdict(list)
    for n in index:
        by_simple[n.rsplit("/", 1)[-1]].append(n)

    refs = collections.Counter()
    own = set()
    for jar in args.jars:
        with zipfile.ZipFile(jar) as z:
            for n in z.namelist():
                if not n.endswith(".class"):
                    continue
                this, found = constant_pool(z.read(n))
                own.add(this)
                for kind, owner, name, desc in found:
                    if owner and owner.startswith("["):
                        owner = owner.lstrip("[")
                        owner = owner[1:-1] if owner.startswith("L") else None
                    if owner and owner.startswith(GAME):
                        name = names.get(name, name) if name else None
                        refs[(kind, owner, name, desc)] += 1

    result = collections.defaultdict(collections.Counter)
    moved = {}
    for (kind, owner, name, desc), uses in refs.items():
        if kind == "class":
            if owner in index:
                verdict = "same"
            elif by_simple.get(owner.rsplit("/", 1)[-1]):
                verdict = "moved"
                moved[owner] = by_simple[owner.rsplit("/", 1)[-1]][0]
            elif owner not in old_classes:
                verdict = "not Minecraft 1.20.1's"
            else:
                verdict = "gone"
        else:
            target_owner = owner if owner in index else moved.get(owner) or (by_simple.get(owner.rsplit("/", 1)[-1]) or [None])[0]
            if target_owner is None:
                verdict = "owner gone"
            elif kind == "field":
                verdict = "same" if find(index, target_owner, lambda e: name in e[2]) else "gone or renamed"
            elif name in OBJECT_METHODS:
                verdict = "same"
            elif find(index, target_owner, lambda e: (name, desc) in e[3]):
                verdict = "same" if target_owner == owner else "moved"
            elif find(index, target_owner, lambda e: name in e[4]):
                verdict = "signature changed"
            else:
                verdict = "gone or renamed"
        result[kind][verdict] += 1
        result[kind + " uses"][verdict] += uses
        result.setdefault("examples", {}).setdefault((kind, verdict), collections.Counter())[f"{owner}.{name}" if name else owner] += uses

    lines = ["# Version gap: " + ", ".join(a.replace("\\", "/").rsplit("/", 1)[-1] for a in args.jars), ""]
    lines.append("Distinct Minecraft references, then the times they are used, by what 26.3 has for them.")
    lines.append("")
    for kind in ("class", "field", "method"):
        total = sum(result[kind].values())
        lines.append(f"## {kind.capitalize()}es ({total} distinct)" if kind == "class" else f"## {kind.capitalize()}s ({total} distinct)")
        lines.append("")
        lines.append("| In 26.3 | Distinct | Uses |")
        lines.append("| --- | --- | --- |")
        for verdict, n in result[kind].most_common():
            lines.append(f"| {verdict} | {n} ({100 * n / max(total, 1):.0f}%) | {result[kind + ' uses'][verdict]} |")
        lines.append("")
        for verdict in result[kind]:
            if verdict == "same":
                continue
            top = result["examples"][(kind, verdict)].most_common(12)
            lines.append(f"Most used, {verdict}: " + ", ".join(f"`{k.replace('/', '.')}` ({v})" for k, v in top))
            lines.append("")
    text = "\n".join(lines)
    if args.out:
        open(args.out, "w", encoding="utf-8").write(text + "\n")
    print(text)


if __name__ == "__main__":
    sys.exit(main())
