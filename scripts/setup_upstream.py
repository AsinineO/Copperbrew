#!/usr/bin/env python3
"""Clones Copperbrew's upstream projects at their tested commits and applies Copperbrew's patches.

    python scripts/setup_upstream.py                 # all of them, into ../upstream
    python scripts/setup_upstream.py ristretto hfc   # only these
    python scripts/setup_upstream.py --old-rust      # also apply build fixes for Rust < 1.100.1
    python scripts/setup_upstream.py --no-patches hfc

Safe to run again: existing clones are kept, patches already applied are skipped, and a clone at
another commit is reported, not changed, unless --update is given. Works on Windows, Linux and Mac;
needs only Git and Python 3.8 or later.
"""

import argparse
import hashlib
import json
import pathlib
import subprocess
import sys

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent


def git(*args, cwd=None, check=True):
    result = subprocess.run(["git", *args], cwd=cwd, capture_output=True, text=True)
    if check and result.returncode != 0:
        raise SystemExit(f"git {' '.join(args)} failed in {cwd or '.'}:\n{result.stderr.strip()}")
    return result


def head(path):
    return git("rev-parse", "HEAD", cwd=path).stdout.strip()


def clone(repo, dest):
    print(f"  cloning {repo['url']} ...")
    # A partial clone fetches file contents only for the commit checked out: much smaller. Line
    # endings stay as committed (LF), whatever Git for Windows is set to, so the patches apply.
    git("clone", "-c", "core.autocrlf=false", "-c", "core.eol=lf", "--filter=blob:none",
        "--no-checkout", repo["url"], str(dest))
    git("checkout", "--quiet", repo["commit"], cwd=dest)


MARKER = ".copperbrew-patches"


def applied_record(dest):
    """Patches this script applied to the clone, as {file name: sha256}. Stacked patches cannot be
    checked one by one once later ones are applied, so the script keeps a record instead."""
    marker = dest / MARKER
    if not marker.exists():
        return {}
    return dict(line.split(" ", 1)[::-1] for line in marker.read_text().splitlines() if " " in line)


def apply_patch(dest, patch):
    name = patch.name
    digest = hashlib.sha256(patch.read_bytes()).hexdigest()
    record = applied_record(dest)
    if record.get(name) == digest:
        print(f"  {name}: already applied")
        return True
    if name in record:
        print(f"  {name}: an older version is applied; reset the clone (git checkout -- . in it, then delete {MARKER}) and run again")
        return False
    if git("apply", "--check", str(patch), cwd=dest, check=False).returncode != 0:
        if git("apply", "--reverse", "--check", str(patch), cwd=dest, check=False).returncode == 0:
            print(f"  {name}: already applied (by hand)")
        else:
            print(f"  {name}: does NOT apply cleanly (the clone has other changes, or is at another commit)")
            return False
    else:
        git("apply", str(patch), cwd=dest)
        print(f"  {name}: applied")
    with open(dest / MARKER, "a") as f:
        f.write(f"{digest} {name}\n")
    exclude = dest / ".git" / "info" / "exclude"
    if exclude.parent.exists() and MARKER not in (exclude.read_text() if exclude.exists() else ""):
        with open(exclude, "a") as f:
            f.write(f"\n{MARKER}\n")
    return True


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("names", nargs="*", help="only these projects (default: all)")
    ap.add_argument("--dest", default=str(REPO_ROOT.parent / "upstream"), help="where to put the clones")
    ap.add_argument("--old-rust", action="store_true", help="also apply the patches for Rust older than a project needs")
    ap.add_argument("--no-patches", nargs="*", default=None, metavar="NAME", help="skip patches (for the projects named, or all)")
    ap.add_argument("--update", action="store_true", help="move existing clones to the tested commit")
    args = ap.parse_args()

    manifest = json.loads((REPO_ROOT / "upstream.json").read_text())
    dest_root = pathlib.Path(args.dest).resolve()
    dest_root.mkdir(parents=True, exist_ok=True)
    wanted = {n.lower() for n in args.names}
    problems = 0
    for repo in manifest["repos"]:
        if wanted and repo["name"].lower() not in wanted:
            continue
        dest = dest_root / repo["name"]
        print(f"{repo['name']} ({repo['licence']}) -> {dest}")
        if not dest.exists():
            clone(repo, dest)
        else:
            current = head(dest)
            if current != repo["commit"]:
                if args.update:
                    dirty = git("status", "--porcelain", cwd=dest).stdout.strip()
                    if dirty:
                        print("  has local changes; not moving it. Commit or stash them, then run again.")
                        problems += 1
                        continue
                    git("fetch", "--quiet", "--filter=blob:none", "origin", repo["commit"], cwd=dest)
                    git("checkout", "--quiet", repo["commit"], cwd=dest)
                    print(f"  moved to {repo['commit'][:10]}")
                else:
                    print(f"  is at {current[:10]}, tested with {repo['commit'][:10]}; run with --update to move it")
        skip = args.no_patches is not None and (not args.no_patches or repo["name"] in args.no_patches)
        patches = [] if skip else list(repo.get("patches", []))
        if args.old_rust and not skip:
            patches = list(repo.get("old_rust_patches", [])) + patches
        for p in patches:
            if not apply_patch(dest, REPO_ROOT / p):
                problems += 1
        if repo.get("needs_rust"):
            print(f"  needs Rust {repo['needs_rust']} (rustup installs it automatically from the project's rust-toolchain.toml)")
        if repo.get("note"):
            print(f"  note: {repo['note']}")
    if problems:
        print(f"\n{problems} problem(s); see above.")
        sys.exit(1)
    print("\nDone.")


if __name__ == "__main__":
    main()
