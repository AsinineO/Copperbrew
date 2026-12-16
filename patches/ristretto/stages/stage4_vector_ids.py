"""Stage 4 (patch 0004): skip the Vector API type-id refresh unless a class was linked or
initialized since the last one. It ran on every entry into fast-JIT code and walked the class
loader chain each time, even in programs that never touch the Vector API."""
import sys, pathlib
root = pathlib.Path(sys.argv[1])

CFG = '''#[cfg(all(
        not(target_family = "wasm"),
        target_endian = "little",
        target_pointer_width = "64",
        not(any(
            target_arch = "mips",
            target_arch = "mips64",
            target_os = "dragonfly",
            target_os = "solaris"
        ))
    ))]'''

# 1. The VM remembers the class-state generation of the last refresh.
p = root / "ristretto_vm/src/vm.rs"
s = p.read_text()
a = '''    vector_type_ids: Box<ristretto_jit::fast::FastVectorTypeIds>,
    /// The monitor registry for object monitors.'''
assert a in s
s = s.replace(a, '''    vector_type_ids: Box<ristretto_jit::fast::FastVectorTypeIds>,
    /// Class-state generation (classes linked plus classes initialized) seen by the last
    /// `vector_type_ids` refresh; `u64::MAX` before the first one.
    ''' + CFG + '''
    vector_type_ids_generation: std::sync::atomic::AtomicU64,
    /// The monitor registry for object monitors.''', 1)
b = '''    pub(crate) fn vector_type_ids(&self) -> &ristretto_jit::fast::FastVectorTypeIds {
        &self.vector_type_ids
    }'''
assert b in s
s = s.replace(b, b + '''

    /// Class-state generation seen by the last `vector_type_ids` refresh.
    ''' + CFG + '''
    #[inline]
    pub(crate) fn vector_type_ids_generation(&self) -> &std::sync::atomic::AtomicU64 {
        &self.vector_type_ids_generation
    }''', 1)
p.write_text(s)

p = root / "ristretto_vm/src/vm/bootstrap.rs"
s = p.read_text()
c = '''                    vector_type_ids: Box::default(),'''
assert c in s
cfg_bootstrap = CFG.replace("\n    ", "\n                    ")
s = s.replace(c, c + '''
                    ''' + cfg_bootstrap + '''
                    vector_type_ids_generation: std::sync::atomic::AtomicU64::new(u64::MAX),''', 1)
p.write_text(s)

# 2. The refresh returns at once when the generation has not moved.
p = root / "ristretto_vm/src/fast_jit.rs"
s = p.read_text()
d = '''async fn refresh_vector_type_ids(vm: &VM, gc: &GarbageCollector) {
    let tids = vm.vector_type_ids();'''
assert d in s
s = s.replace(d, '''async fn refresh_vector_type_ids_now(vm: &VM, gc: &GarbageCollector) {
    let tids = vm.vector_type_ids();''', 1)
e = '''/// Lazily populates `FastVectorTypeIds` from already-loaded `jdk.incubator.vector` and'''
assert e in s
s = s.replace(e, '''/// Refreshes `FastVectorTypeIds` only when a class has been linked or initialized since the
/// last refresh. Those are the only events that can change what the refresh finds: a class must
/// be linked before it has a `type_id` and field offsets, and initialized before
/// `$assertionsDisabled` holds its value. Every entry into fast-JIT code calls this, and the full
/// refresh walks the class loader chain under async locks, so skipping it matters for code that
/// crosses between the interpreter and compiled code often (lambdas and streams do).
///
/// A refresh that is skipped only delays the SIMD fast paths: a `0` entry falls back to bytecode.
async fn refresh_vector_type_ids(vm: &VM, gc: &GarbageCollector) {
    let metrics = ristretto_types::VM::metrics(vm);
    // Both counters only grow, so their sum changes whenever either one does.
    let generation = metrics
        .total_loaded_classes
        .load(Ordering::Acquire)
        .wrapping_add(metrics.initialized_classes.load(Ordering::Acquire));
    let seen = vm.vector_type_ids_generation();
    if seen.load(Ordering::Acquire) == generation {
        return;
    }
    refresh_vector_type_ids_now(vm, gc).await;
    seen.store(generation, Ordering::Release);
}

/// Lazily populates `FastVectorTypeIds` from already-loaded `jdk.incubator.vector` and''', 1)
p.write_text(s)

# 3. The two counters are bumped with Release, so a thread that sees a new count also sees the
#    linked class (field layout) and the values its static initializer stored.
p = root / "ristretto_types/src/metrics.rs"
s = p.read_text()
f = '''    pub fn record_class_loaded(&self, total_bytes: u64, method_bytes: u64, elapsed_ns: u64) {
        self.total_loaded_classes.fetch_add(1, Ordering::Relaxed);'''
assert f in s
s = s.replace(f, '''    pub fn record_class_loaded(&self, total_bytes: u64, method_bytes: u64, elapsed_ns: u64) {
        // Release: readers that see the new count also see the linked class.
        self.total_loaded_classes.fetch_add(1, Ordering::Release);''', 1)
g = '''        self.total_loaded_classes.fetch_add(1, Ordering::Relaxed);
        self.method_data_bytes
            .fetch_add(method_bytes, Ordering::Relaxed);
        self.class_load_time_ns
            .fetch_add(elapsed_ns, Ordering::Relaxed);
        true'''
if g not in s:
    # The second increment, in `try_reserve_class_loaded`; match without the trailing `true`.
    g = '''            }
        }
        self.total_loaded_classes.fetch_add(1, Ordering::Relaxed);'''
assert g in s, "try_reserve_class_loaded increment not found"
s = s.replace(g, g.replace("self.total_loaded_classes.fetch_add(1, Ordering::Relaxed);",
                           "self.total_loaded_classes.fetch_add(1, Ordering::Release);"), 1)
h = '''    pub fn record_class_initialized(&self, elapsed_ns: u64) {
        self.initialized_classes.fetch_add(1, Ordering::Relaxed);'''
assert h in s
s = s.replace(h, '''    pub fn record_class_initialized(&self, elapsed_ns: u64) {
        // Release: readers that see the new count also see what `<clinit>` stored.
        self.initialized_classes.fetch_add(1, Ordering::Release);''', 1)
assert s.count("total_loaded_classes.fetch_add(1, Ordering::Release)") == 2
p.write_text(s)
print("stage 4 applied")
