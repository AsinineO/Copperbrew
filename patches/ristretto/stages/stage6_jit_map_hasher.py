"""Stage 6 (patch 0006): hash the JIT's method-keyed maps with ahash instead of SipHash.

`fast_cache` (compiled code by method) is read on every call from the register interpreter into
compiled code, twice: once to decide not to inline the callee and once to dispatch to it.
`fast_invocations` counts calls to methods that are not compiled yet. Both are keyed by a method
pointer, which nobody outside the VM chooses, so SipHash's flooding resistance buys nothing; the
rest of the VM already uses ahash for such maps (for example the register-VM method cache)."""
import sys, pathlib
root = pathlib.Path(sys.argv[1])

p = root / "ristretto_vm/src/jit.rs"
s = p.read_text()
a = "    fast_cache: Arc<DashMap<usize, FastCacheEntry>>,\n"
assert s.count(a) == 1
s = s.replace(a, "    fast_cache: Arc<DashMap<usize, FastCacheEntry, ahash::RandomState>>,\n", 1)
b = "    fast_invocations: DashMap<usize, (usize, std::sync::atomic::AtomicU32)>,\n"
assert s.count(b) == 1
s = s.replace(b, "    fast_invocations: DashMap<usize, (usize, std::sync::atomic::AtomicU32), ahash::RandomState>,\n", 1)
c = "                fast_cache: Arc::new(DashMap::new()),\n"
assert s.count(c) == 1
s = s.replace(c, "                fast_cache: Arc::new(DashMap::with_hasher(ahash::RandomState::new())),\n", 1)
d = "                fast_invocations: DashMap::new(),\n"
assert s.count(d) == 1
s = s.replace(d, "                fast_invocations: DashMap::with_hasher(ahash::RandomState::new()),\n", 1)
# The eviction helper walks both `fast_cache` and `osr_cache`; let it take any hasher.
e = """fn evict_cache_for_unloaded<K: Clone + Eq + std::hash::Hash>(
    cache: &DashMap<K, FastCacheEntry>,"""
assert s.count(e) == 1
s = s.replace(e, """fn evict_cache_for_unloaded<K: Clone + Eq + std::hash::Hash, S: std::hash::BuildHasher + Clone>(
    cache: &DashMap<K, FastCacheEntry, S>,""", 1)
p.write_text(s)
print("stage 6 applied")
