#!/bin/bash
# Rebuilds the Ristretto patch series from clean source: applies each stage script in order,
# formats the files it changed with rustfmt (Ristretto's own files are rustfmt-clean), commits,
# and writes the patches. Usage: make_patches.sh <worktree> <output dir>
set -e
WT=$1; OUT=$2; HERE=$(cd "$(dirname "$0")" && pwd)
# On Windows, python3 may be only the Microsoft Store placeholder: set PYTHON=python there. The
# stages read and write files as UTF-8 (Ristretto's sources are UTF-8; Windows defaults to its own
# code page), and Git stores the files with LF line endings, as Ristretto commits them, whatever
# line endings Python writes on this system.
PYTHON=${PYTHON:-python3}
export PYTHONUTF8=1
add_all() { git -c core.autocrlf=input -c core.safecrlf=false add -A; }
cd "$WT"
# A hard reset: a run that stopped part way leaves its changes staged, and `checkout -- .` would
# keep them.
git reset -q --hard && git clean -fdq
git checkout -q --detach 7f6924fa997db8a92206c48628bdbd6fe5539cee
names=(string-concat-fast-path record-methods-fast-path cache-exit-state skip-vector-type-refresh inline-cache-on-guard-miss ahash-for-jit-method-maps lambda-metafactory-fast-path background-first-tier-compile native-reflection-arguments npe-local-variable-names type-switch-fast-path boot-loader-resources-by-name jit-compile-panic-rejects-method varhandle-null-arguments gc-hook-weak-reads-without-lock)
stages=(stage1_concat stage2_records stage3_exit_state stage4_vector_ids stage5_guarded_miss_ic stage6_jit_map_hasher stage7_lambda stage8_background_compile stage9_native_reflection stage10_npe_local_names stage11_type_switch stage12_boot_resources stage13_jit_compile_panic stage14_varhandle_null_args stage15_gc_hook_weak_reads)
for i in "${!stages[@]}"; do
  "$PYTHON" "$HERE/${stages[$i]}.py" . > /dev/null
  add_all
  files=$(git diff --cached --name-only -- '*.rs')
  RUSTUP_TOOLCHAIN=stable rustfmt --edition 2024 $files
  add_all
  # The commits are scratch, only diffed: any author will do.
  git -c user.name=make_patches -c user.email=make_patches@localhost commit -qm "${stages[$i]}"
  n=$(printf "%04d" $((i + 1)))
  git diff HEAD~1 HEAD > "$OUT/$n-${names[$i]}.patch"
  echo "$n-${names[$i]}.patch: $(git diff --stat HEAD~1 HEAD | tail -1)"
done
