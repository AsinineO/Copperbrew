#!/bin/bash
# Rebuilds the Ristretto patch series from clean source: applies each stage script in order,
# formats the files it changed with rustfmt (Ristretto's own files are rustfmt-clean), commits,
# and writes the patches. Usage: make_patches.sh <worktree> <output dir>
set -e
WT=$1; OUT=$2; HERE=$(cd "$(dirname "$0")" && pwd)
cd "$WT"
git checkout -q -- . && git clean -fdq
git checkout -q --detach 7f6924fa997db8a92206c48628bdbd6fe5539cee
names=(string-concat-fast-path record-methods-fast-path cache-exit-state skip-vector-type-refresh inline-cache-on-guard-miss ahash-for-jit-method-maps lambda-metafactory-fast-path background-first-tier-compile native-reflection-arguments npe-local-variable-names type-switch-fast-path boot-loader-resources-by-name)
stages=(stage1_concat stage2_records stage3_exit_state stage4_vector_ids stage5_guarded_miss_ic stage6_jit_map_hasher stage7_lambda stage8_background_compile stage9_native_reflection stage10_npe_local_names stage11_type_switch stage12_boot_resources)
for i in "${!stages[@]}"; do
  python3 "$HERE/${stages[$i]}.py" . > /dev/null
  git add -A
  files=$(git diff --cached --name-only -- '*.rs')
  RUSTUP_TOOLCHAIN=stable rustfmt --edition 2024 $files
  git add -A
  git commit -qm "${stages[$i]}"
  n=$(printf "%04d" $((i + 1)))
  git diff HEAD~1 HEAD > "$OUT/$n-${names[$i]}.patch"
  echo "$n-${names[$i]}.patch: $(git diff --stat HEAD~1 HEAD | tail -1)"
done
