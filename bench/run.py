#!/usr/bin/env python3
"""Runs the benchmark workloads on several Java engines and compares them with the real JVM.

Each workload runs as its own process on each engine, so peak memory is per workload. The real
JVM's output is the oracle: an engine whose output differs is wrong, however fast it is.

    python3 bench/run.py --jar cache/bench/bench.jar --engines jvm,jvm-int,ristretto,ristretto-int,hfc \
        --ristretto PATH/TO/ristretto/java --hfc PATH/TO/hfc-bench --jdk /usr/lib/jvm/java-21-openjdk-amd64 \
        --out cache/bench/results.json Sieve Mandel Alloc ...

`--java-arg` passes an option such as `-Djdk.reflect.useNativeAccessorOnly=true` to every engine
except hfc.

Engines:
  jvm            the JDK's java, JIT on (the reference for output, and the speed ceiling)
  jvm-int        the JDK's java -Xint (a mature interpreter, for interpreter-to-interpreter speed)
  ristretto      Ristretto's java (interpreter plus Cranelift JIT)
  ristretto-int  Ristretto's java -Xint
  hfc            hfc's interpreter through the hfc-bench runner
"""

import argparse
import json
import os
import re
import subprocess
import sys
import time

CLEAN_ENV = {k: v for k, v in os.environ.items() if k not in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS")}


def command(engine, args, workload):
    cp = args.jar
    main = ["cb.bench.Main", workload]
    java = os.path.join(args.jdk, "bin", "java.exe" if os.name == "nt" else "java")
    extra = list(args.java_arg or [])
    if engine == "jvm":
        return [java] + extra + ["-cp", cp] + main, CLEAN_ENV
    if engine == "jvm-int":
        return [java, "-Xint"] + extra + ["-cp", cp] + main, CLEAN_ENV
    if engine in ("ristretto", "ristretto-int"):
        env = dict(CLEAN_ENV, JAVA_VERSION=args.java_version)
        env[f"RISTRETTO_JDK_{args.java_version}_HOME"] = args.jdk
        flags = ["-Xint"] if engine == "ristretto-int" else []
        return [args.ristretto] + flags + extra + ["--classpath", cp] + main, env
    if engine == "hfc":
        image = os.path.join(args.jdk, "lib", "modules")
        jars = []
        for j in cp.split(os.pathsep):
            jars += ["--jar", j]
        return [args.hfc, "--image", image] + jars + [workload], CLEAN_ENV
    raise SystemExit(f"unknown engine {engine}")


def parse(text):
    """Sections `=== Name`, their lines, and the workload's own `time_ms`."""
    out, name = {}, None
    for line in text.splitlines():
        if line.startswith("=== "):
            name = line[4:].strip()
            out[name] = {"lines": [], "time_ms": None}
        elif name is not None:
            m = re.match(r"time_ms=(\d+)$", line)
            if m:
                out[name]["time_ms"] = int(m.group(1))
            else:
                out[name]["lines"].append(line)
    return out


def _wait_with_peak(p, timeout):
    """Waits for the process and returns (exit status, peak memory in KB or None)."""
    deadline = time.monotonic() + timeout
    if hasattr(os, "wait4"):  # Linux and Mac: the kernel reports the child's own peak.
        while True:
            pid, st, ru = os.wait4(p.pid, os.WNOHANG)
            if pid:
                p.returncode = os.waitstatus_to_exitcode(st)
                rss = ru.ru_maxrss
                # Linux reports kilobytes, macOS bytes.
                return p.returncode, (rss // 1024 if sys.platform == "darwin" else rss)
            if time.monotonic() > deadline:
                p.kill()
                _, st, ru = os.wait4(p.pid, 0)
                p.returncode = -9
                return "timeout", ru.ru_maxrss
            time.sleep(0.02)
    # Windows: psutil, if installed, reports the peak working set; otherwise no memory figure.
    try:
        import psutil
        proc = psutil.Process(p.pid)
    except Exception:
        proc = None
    peak = None
    while p.poll() is None:
        if proc is not None:
            try:
                info = proc.memory_info()
                peak = max(peak or 0, getattr(info, "peak_wset", info.rss) // 1024)
            except Exception:
                pass
        if time.monotonic() > deadline:
            p.kill()
            p.wait()
            return "timeout", peak
        time.sleep(0.02)
    return p.returncode, peak


def run_measured(engine, args, workload):
    """Runs one engine on one workload, with its own time and peak memory."""
    import tempfile
    cmd, env = command(engine, args, workload)
    with tempfile.TemporaryFile("w+") as out, tempfile.TemporaryFile("w+") as err:
        start = time.monotonic()
        p = subprocess.Popen(cmd, env=env, stdout=out, stderr=err, text=True)
        status, rss = _wait_with_peak(p, args.timeout)
        wall = time.monotonic() - start
        out.seek(0)
        err.seek(0)
        stdout, stderr = out.read(), err.read()
    sec = parse(stdout).get(workload, {"lines": [], "time_ms": None})
    return {
        "engine": engine,
        "workload": workload,
        "status": status,
        "wall_s": round(wall, 3),
        "inner_ms": sec["time_ms"],
        "peak_rss_mb": round(rss / 1024, 1) if rss else None,
        "lines": sec["lines"],
        "stderr_tail": stderr.strip().splitlines()[-5:],
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jar", required=True, help="classpath: jars joined with the path separator")
    ap.add_argument("--jdk", default=os.environ.get("JAVA_HOME", "/usr/lib/jvm/java-21-openjdk-amd64"), help="JDK home (default: $JAVA_HOME)")
    ap.add_argument("--java-version", default="21")
    ap.add_argument("--ristretto")
    ap.add_argument("--hfc")
    ap.add_argument("--engines", default="jvm,jvm-int")
    ap.add_argument("--java-arg", action="append", metavar="ARG",
                    help="extra option for every engine but hfc, e.g. -Djdk.reflect.useNativeAccessorOnly=true (repeatable)")
    ap.add_argument("--timeout", type=int, default=600)
    ap.add_argument("--out")
    ap.add_argument("workloads", nargs="+")
    args = ap.parse_args()
    engines = args.engines.split(",")
    results = []
    for w in args.workloads:
        reference = None
        for e in engines:
            r = run_measured(e, args, w)
            if e == "jvm":
                reference = r["lines"]
            r["matches_jvm"] = None if reference is None or e == "jvm" else (r["lines"] == reference)
            results.append(r)
            ok = "" if r["matches_jvm"] in (None, True) else "  DIFFERS"
            print(f"{w:<10} {e:<14} status={r['status']!s:<8} wall={r['wall_s']:>8}s inner={r['inner_ms']!s:>7}ms rss={r['peak_rss_mb']!s:>7}MB{ok}", flush=True)
            if r["matches_jvm"] is False:
                for a, b in zip(reference + [""] * 50, r["lines"] + [""] * 50):
                    if a != b:
                        print(f"    jvm: {a!r}\n    {e}: {b!r}")
                        break
                if r["stderr_tail"]:
                    print("    " + "\n    ".join(r["stderr_tail"]))
    if args.out:
        with open(args.out, "w") as f:
            json.dump(results, f, indent=1)


if __name__ == "__main__":
    main()
