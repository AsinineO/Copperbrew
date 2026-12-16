# How the Ristretto patches are made

Each `stageN_*.py` makes one patch's changes to a Ristretto source tree by exact text replacement,
asserting that the text it replaces is there; `lambda.rs` and `type_switch.rs` are the new files
patches 0007 and 0011 add.
`make_patches.sh` applies the stages in order to a scratch checkout, formats the changed files
with `rustfmt`, commits each stage and writes `0001` to `0011` (`0008` is experimental and is not
listed in `upstream.json`; the others do not depend on it):

```
git -C ../upstream/ristretto worktree add --detach ../ristretto-stages
patches/ristretto/stages/make_patches.sh ../upstream/ristretto-stages patches/ristretto
```

The script resets that checkout to the commit pinned in `upstream.json`, so never point it at a
checkout with work in it. When Ristretto's pinned commit moves, change the commit in the script
and in `upstream.json`; a failed assertion shows which piece of text moved.

Build a second checkout with its own `CARGO_TARGET_DIR`. Cargo names build outputs the same for
the same crates in different checkouts, so a shared target directory can link one checkout's
crates into the other's binary.
