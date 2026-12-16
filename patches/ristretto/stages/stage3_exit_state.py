"""Stage 3 (patch 0003): look up the VM's exit state once per thread, not on every safepoint poll."""
import sys, pathlib
root = pathlib.Path(sys.argv[1])

p = root / "ristretto_vm/src/thread.rs"
s = p.read_text()
a = '''    debug_exempt: bool,
    pub(crate) metrics: ristretto_types::ThreadMetrics,
}'''
assert a in s
s = s.replace(a, '''    debug_exempt: bool,
    pub(crate) metrics: ristretto_types::ThreadMetrics,
    /// The VM's exit state, looked up on first use: the lookup goes through the VM's type-keyed
    /// resource map, and `service_safepoints` needs it on every call and return.
    exit_state: std::sync::OnceLock<Arc<ristretto_types::VmExitState>>,
}''', 1)
b = '''            debug_exempt,
            metrics: ristretto_types::ThreadMetrics::new(),'''
assert b in s
s = s.replace(b, b + '''
            exit_state: std::sync::OnceLock::new(),''', 1)
c = '''impl Thread {
    /// Returns this thread's registered GC execution context, if enabled.'''
assert c in s
s = s.replace(c, '''impl Thread {
    /// The VM's exit state, looked up on first use and kept for the thread's lifetime.
    #[inline]
    pub(crate) fn cached_exit_state(&self) -> Option<&Arc<ristretto_types::VmExitState>> {
        if let Some(state) = self.exit_state.get() {
            return Some(state);
        }
        let vm = self.vm().ok()?;
        let state = ristretto_types::VmExitState::for_vm(&*vm).ok()?;
        Some(self.exit_state.get_or_init(|| state))
    }

    /// Returns this thread's registered GC execution context, if enabled.''', 1)
p.write_text(s)

p = root / "ristretto_vm/src/thread/execution.rs"
s = p.read_text()
old = '''        if let Ok(vm) = self.vm()
            && let Ok(exit_state) = ristretto_types::VmExitState::for_vm(&*vm)
            && let Some(code) = exit_state.exit_code()
            && exit_state.is_shutting_down_for(self.id)
        {
            return Err(crate::Error::Exit(code));
        }
        // Service any pending zero-STW GC handshake'''
assert old in s
s = s.replace(old, '''        if let Some(exit_state) = self.cached_exit_state()
            && let Some(code) = exit_state.exit_code()
            && exit_state.is_shutting_down_for(self.id)
        {
            return Err(crate::Error::Exit(code));
        }
        // Service any pending zero-STW GC handshake''', 1)
p.write_text(s)
print("stage 3 applied")
