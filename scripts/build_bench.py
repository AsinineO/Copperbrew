#!/usr/bin/env python3
"""Compiles the benchmark workloads into ../cache/bench/bench.jar, and the mod-library workloads
into ../cache/modlibs/modlibs.jar when JEI and Kotlin for Forge are in ../jars. Then prints the
classpath to give bench/run.py.

    python scripts/build_bench.py [--jars ../jars] [--cache ../cache]

Needs a JDK (javac); uses $JAVA_HOME if set. Works on Windows, Linux and Mac. The mod jars are only
read and put on the classpath; nothing is copied out of them.
"""

import argparse
import glob
import os
import pathlib
import shutil
import subprocess
import sys
import zipfile

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent


def javac():
    home = os.environ.get("JAVA_HOME")
    for candidate in ([pathlib.Path(home) / "bin" / "javac"] if home else []) + [shutil.which("javac")]:
        if candidate and (pathlib.Path(str(candidate)).exists() or pathlib.Path(str(candidate) + ".exe").exists()):
            return [str(candidate)]
    java = shutil.which("java")
    if java:
        return [java, "-m", "jdk.compiler/com.sun.tools.javac.Main"]
    raise SystemExit("No JDK found: install a Java 21 or 25 JDK, or set JAVA_HOME.")


def compile_to_jar(sources, out_jar, classpath=None, extra_dir=None):
    classes = out_jar.parent / (out_jar.stem + "-classes")
    shutil.rmtree(classes, ignore_errors=True)
    classes.mkdir(parents=True)
    cmd = javac() + ["--release", "21", "-d", str(classes)]
    if classpath:
        cmd += ["-cp", os.pathsep.join(str(c) for c in classpath)]
    env = {k: v for k, v in os.environ.items() if k not in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS")}
    result = subprocess.run(cmd + [str(s) for s in sources], env=env, capture_output=True, text=True)
    if result.returncode != 0:
        raise SystemExit(f"javac failed:\n{result.stderr}")
    if extra_dir:
        shutil.copytree(extra_dir, classes / extra_dir.name, dirs_exist_ok=True)
    with zipfile.ZipFile(out_jar, "w", zipfile.ZIP_DEFLATED) as z:
        for f in sorted(classes.rglob("*")):
            if f.is_file():
                z.write(f, f.relative_to(classes).as_posix())
    return out_jar


def find(jars_dir, pattern):
    hits = sorted(glob.glob(str(jars_dir / pattern)))
    return pathlib.Path(hits[-1]) if hits else None


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--jars", default=str(REPO_ROOT.parent / "jars"))
    ap.add_argument("--cache", default=str(REPO_ROOT.parent / "cache"))
    args = ap.parse_args()
    jars_dir, cache = pathlib.Path(args.jars), pathlib.Path(args.cache)
    bench_dir = REPO_ROOT / "bench"

    (cache / "bench").mkdir(parents=True, exist_ok=True)
    bench_jar = compile_to_jar(
        sorted((bench_dir / "java").rglob("*.java")), cache / "bench" / "bench.jar",
        extra_dir=bench_dir / "java" / "META-INF")
    classpath = [bench_jar]
    print(f"built {bench_jar}")

    jei = find(jars_dir, "*jei*fabric*.jar") or find(jars_dir, "*jei*.jar")
    kff = find(jars_dir, "*kotlinforforge*.jar")
    if jei and kff:
        (cache / "modlibs").mkdir(parents=True, exist_ok=True)
        modlibs = compile_to_jar(
            sorted((bench_dir / "modlibs").rglob("*.java")), cache / "modlibs" / "modlibs.jar",
            classpath=[bench_jar, jei, kff])
        classpath += [modlibs, jei, kff]
        print(f"built {modlibs} (using {jei.name} and {kff.name} from {jars_dir})")
    else:
        print(f"skipped the mod-library workloads: JEI and Kotlin for Forge jars not found in {jars_dir}")

    print("\nclasspath for bench/run.py --jar:")
    print(os.pathsep.join(str(c) for c in classpath))


if __name__ == "__main__":
    main()
