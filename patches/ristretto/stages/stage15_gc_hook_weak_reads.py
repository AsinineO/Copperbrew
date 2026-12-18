"""Stage 15 (patch 0015): the collector's class-unloading hooks read weak class metadata without
taking the reference-processing lock.

During a full collection the collector holds `reference_lock` while it runs the class-unloading
fixpoint (`acquire_ref_lock_with_drained_marks` calls `drain_class_unloading_fixpoint` under it).
The VM's hook (`ModuleSystem::trace_full_conditional`, `ClassRegistry::trace_marked_full`,
`Class::visit_unloadable_heap_refs` and the VM's resolved-constant caches) reads unrooted class
metadata through `ClassHeapValue::raw_header` and `unrooted_header_raw`. Both asked the weak handle
`is_cleared()`, which takes `reference_processing_lock()` while SATB marking is active. That is the
lock the collector thread already holds, and `std::sync::Mutex` is not reentrant: the collector
thread waits on itself, and every other thread then waits on the collector. `ClassUnloadingHook`'s
contract forbids taking that lock in a hook.

Seen on a Minecraft start with four Fabric mods: six of seven starts froze at a random
point, all threads blocked, no CPU in use; `cdb` showed `ristretto-gc-3` in
`ModuleSystem::trace_full_conditional -> FlatWeak::is_cleared -> Mutex::lock_contended`.

Every caller of these two methods is collector tracing (young-collection roots or the full-collection
fixpoint), and they return a raw header pointer that only the collector can use, so they now ask
`target_header_raw()`, the lock-free read `FlatWeak` provides for collector callbacks. It checks the
same two things (`cleared`, then a null target)."""
import sys, pathlib
root = pathlib.Path(sys.argv[1])

p = root / "ristretto_classloader/src/gc_object/wrappers.rs"
s = p.read_text()

a = """    /// Returns the raw [`ObjectHeader`] pointer if this entry holds a non-null, uncleared object.
    #[inline]
    #[must_use]
    pub fn raw_header(&self) -> *mut ObjectHeader {
        match self {
            Self::Strong(Value::Object(Some(obj))) => obj.header_ptr(),
            Self::Strong(_) => std::ptr::null_mut(),
            Self::Unrooted { header, weak } => {
                if weak.is_cleared() {
"""
assert s.count(a) == 1
s = s.replace(a, """    /// Returns the raw [`ObjectHeader`] pointer if this entry holds a non-null, uncleared object.
    ///
    /// For collector tracing: never takes the reference-processing lock, which the collector
    /// holds while it runs class-unloading hooks.
    #[inline]
    #[must_use]
    pub fn raw_header(&self) -> *mut ObjectHeader {
        match self {
            Self::Strong(Value::Object(Some(obj))) => obj.header_ptr(),
            Self::Strong(_) => std::ptr::null_mut(),
            Self::Unrooted { header, weak } => {
                if weak.target_header_raw().is_null() {
""")

a = """    /// Returns the raw [`ObjectHeader`] pointer if this entry holds an unrooted, uncleared object,
    /// or null for strong/cleared entries.
    #[inline]
    #[must_use]
    pub fn unrooted_header_raw(&self) -> *mut ObjectHeader {
        match self {
            Self::Strong(_) => std::ptr::null_mut(),
            Self::Unrooted { header, weak } => {
                if weak.is_cleared() {
"""
assert s.count(a) == 1
s = s.replace(a, """    /// Returns the raw [`ObjectHeader`] pointer if this entry holds an unrooted, uncleared object,
    /// or null for strong/cleared entries.
    ///
    /// For collector tracing: never takes the reference-processing lock, which the collector
    /// holds while it runs class-unloading hooks.
    #[inline]
    #[must_use]
    pub fn unrooted_header_raw(&self) -> *mut ObjectHeader {
        match self {
            Self::Strong(_) => std::ptr::null_mut(),
            Self::Unrooted { header, weak } => {
                if weak.target_header_raw().is_null() {
""")
p.write_text(s)
