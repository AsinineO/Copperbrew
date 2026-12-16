#!/usr/bin/env python3
"""Compiles the benchmark workloads into ../cache/bench/bench.jar, and the mod-library workloads
into ../cache/modlibs/modlibs.jar for each library found in ../jars. Then prints the classpath to
give bench/run.py.

    python scripts/build_bench.py [--jars ../jars] [--cache ../cache]

Needs a JDK (javac); uses $JAVA_HOME if set. Works on Windows, Linux and Mac. The mod jars are only
read. A library a mod bundles as a jar inside its own (night-config, javassist) is copied out into
../cache/modlibs/nested so it can go on the classpath; the cache is never committed or shared.
"""

import argparse
import glob
import io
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


def bundled(jars_dir, out_dir, class_entry):
    """A library jar that some mod in jars_dir bundles (in META-INF/jars or META-INF/jarjar) and
    that contains class_entry, copied into out_dir; or None."""
    for outer in sorted(glob.glob(str(jars_dir / "*.jar"))):
        try:
            with zipfile.ZipFile(outer) as z:
                for name in z.namelist():
                    if not (name.startswith(("META-INF/jars/", "META-INF/jarjar/")) and name.endswith(".jar")):
                        continue
                    data = z.read(name)
                    with zipfile.ZipFile(io.BytesIO(data)) as inner:
                        if class_entry not in inner.namelist():
                            continue
                    out_dir.mkdir(parents=True, exist_ok=True)
                    target = out_dir / pathlib.PurePosixPath(name).name
                    if not target.exists() or target.read_bytes() != data:
                        target.write_bytes(data)
                    return target
        except zipfile.BadZipFile:
            continue
    return None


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

    # Each mod-library workload and the jars it needs: a mod jar itself, or a library a mod bundles.
    nested_dir = cache / "modlibs" / "nested"
    jei = find(jars_dir, "*jei*fabric*.jar") or find(jars_dir, "*jei*.jar")
    kff = find(jars_dir, "*kotlinforforge*.jar")
    needs = {
        "JeiLucene.java": ("JEI", [jei]),
        "KotlinJson.java": ("Kotlin for Forge", [kff]),
        "NightConfigToml.java": ("night-config (bundled in GlitchCore, Biomes O' Plenty or TerraBlender)", [
            bundled(jars_dir, nested_dir, "com/electronwill/nightconfig/core/Config.class"),
            bundled(jars_dir, nested_dir, "com/electronwill/nightconfig/toml/TomlParser.class")]),
        "JavassistBytecode.java": ("javassist (bundled in YUNG's API)", [
            bundled(jars_dir, nested_dir, "javassist/ClassPool.class")]),
    }
    sources, libs = [], []
    for source in sorted((bench_dir / "modlibs").rglob("*.java")):
        what, jars = needs.get(source.name, ("", []))
        if all(jars):
            sources.append(source)
            libs += [j for j in jars if j not in libs]
        else:
            print(f"skipped {source.stem}: needs {what}, not found in {jars_dir}")
    if sources:
        (cache / "modlibs").mkdir(parents=True, exist_ok=True)
        modlibs = compile_to_jar(sources, cache / "modlibs" / "modlibs.jar", classpath=[bench_jar] + libs)
        classpath += [modlibs] + libs
        print(f"built {modlibs}: {', '.join(s.stem for s in sources)}")

    print("\nclasspath for bench/run.py --jar:")
    print(os.pathsep.join(str(c) for c in classpath))


if __name__ == "__main__":
    main()
