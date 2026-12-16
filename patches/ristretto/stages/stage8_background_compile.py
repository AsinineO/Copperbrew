"""Stage 8 (patch 0008): compile hot methods in the background.

`compile_fast` compiled a method on the thread that needed it once the method had been called
often enough, so that thread waited for Cranelift. The background Tier-2 thread already compiles
without a Java thread; this patch lets it take those first-tier compiles too, while the calling
thread keeps interpreting, and the register interpreter keeps inlining a method while its compile
is queued. Methods outside the JDK that have a loop are still compiled at their first call, on the
calling thread: that first call is often the only one. `-Xbatch` (the configuration's background
compilation switch) keeps every compile on the calling thread, and so does a VM in which classes
may be redefined, because the background thread pauses for debuggers and agents."""
import sys, pathlib
root = pathlib.Path(sys.argv[1])

CFG = '''    #[cfg(all(
        not(target_family = "wasm"),
        target_endian = "little",
        target_pointer_width = "64",
        not(any(
            target_arch = "mips",
            target_arch = "mips64",
            target_os = "dragonfly",
            target_os = "solaris"
        ))
    ))]
'''

p = root / "ristretto_vm/src/jit.rs"
s = p.read_text()

# 1. A job without an old function is a first-tier compile.
a = '''    method: Arc<Method>,
    old_fn: Arc<ristretto_jit::fast::FastFunction>,
    generation: usize,
}'''
assert s.count(a) == 1
s = s.replace(a, '''    method: Arc<Method>,
    /// The Tier-1 function a Tier-2 job replaces; `None` for a first-tier compile.
    old_fn: Option<Arc<ristretto_jit::fast::FastFunction>>,
    generation: usize,
}''', 1)

# 2. Move the queue and worker start-up out of `maybe_enqueue_tier2` into `send_background_job`.
b = '''            old_fn: old_fn.clone(),
            generation,
        };
'''
assert s.count(b) == 1
s = s.replace(b, '''            old_fn: Some(old_fn.clone()),
            generation,
        };
''', 1)
start = s.index('''        let tx = {
            let mut slot = self
                .tier2_tx''')
end_marker = '''        if tx.is_none_or(|sender| sender.try_send(job).is_err()) {
            self.tier2_in_flight.remove(&key);
        }
    }
'''
end = s.index(end_marker, start) + len(end_marker)
moved = s[start:end - len("    }\n")]
assert "compiler.compile_tier2_sync(" in moved and "sync_channel::<Tier2Job>(64)" in moved
moved = moved.replace("sync_channel::<Tier2Job>(64)", "sync_channel::<Tier2Job>(1024)", 1)
old_call = '''                            compiler.compile_tier2_sync(
                                ctx,
                                &job.class,
                                &job.method,
                                &job.old_fn,
                                job.generation,
                            );'''
assert moved.count(old_call) == 1
moved = moved.replace(old_call, '''                            compiler.compile_background_sync(
                                ctx,
                                &job.class,
                                &job.method,
                                job.old_fn.as_ref(),
                                job.generation,
                            );''', 1)
old_skip = '''                            if compiler
                                .shut_down
                                .load(std::sync::atomic::Ordering::Acquire)
                                || jvmti.is_active()
                            {
                                continue;
                            }'''
assert moved.count(old_skip) == 1
moved = moved.replace(old_skip, '''                            if compiler
                                .shut_down
                                .load(std::sync::atomic::Ordering::Acquire)
                                || jvmti.is_active()
                            {
                                // Let the method be queued again later.
                                compiler.tier2_in_flight.remove(&cache_key(&job.method));
                                continue;
                            }''', 1)
helpers = '''        self.send_background_job(key, job);
    }

    /// Queues a first-tier compile of `method` on the background compiler thread, so the calling
    /// thread keeps interpreting instead of waiting for Cranelift, as `HotSpot` compiles unless
    /// `-Xbatch` is given. Returns `false` when the method must be compiled now instead: while
    /// classes may be redefined (the background thread pauses for debuggers and agents) or the VM
    /// shuts down.
''' + CFG + '''    fn enqueue_first_tier(&self, vm: &VM, class: &Arc<Class>, method: &Arc<Method>) -> bool {
        if self.shut_down.load(std::sync::atomic::Ordering::Acquire)
            || !class.is_linked()
            || can_redefine_classes(vm)
        {
            return false;
        }
        let Some(compiler_arc) = vm.compiler_arc() else {
            return false;
        };
        let key = cache_key(method);
        if !self.tier2_in_flight.insert(key) {
            return true;
        }
        let job = Tier2Job {
            compiler: Arc::downgrade(compiler_arc),
            gc: Arc::downgrade(vm.garbage_collector()),
            method_registry: Arc::clone(vm.method_registry_arc()),
            reg_vm_cache: Arc::clone(vm.reg_vm_cache_arc()),
            verify_mode: vm.configuration().verify_mode(),
            finalization_enabled: ristretto_types::VM::finalization_enabled(vm),
            jvmti: Arc::downgrade(vm.jvmti_manager()),
            class: class.clone(),
            method: method.clone(),
            old_fn: None,
            generation: self.generation.load(std::sync::atomic::Ordering::Acquire),
        };
        self.send_background_job(key, job);
        true
    }

    /// Sends `job` to the background compiler thread, starting the thread on first use. A job
    /// that cannot be queued (full queue, VM shutting down) is dropped and its method can be
    /// queued again.
''' + CFG + '''    fn send_background_job(&self, key: usize, job: Tier2Job) {
''' + moved + '''    }
'''
s = s[:start] + helpers + s[end:]

# 3. The worker compiles both tiers.
fn_start = s.index("    /// Executes a synchronous background Tier-2 compilation")
fn_end_marker = '''        if let Some(prev_entry) = prev {
            self.retire_replaced_entry(&mut retired, key, prev_entry, false);
        }
        drop(retired);
    }
'''
fn_end = s.index(fn_end_marker, fn_start) + len(fn_end_marker)
original = s[fn_start:fn_end]
assert "fn compile_tier2_sync(" in original
new_fn = '''    /// Compiles `method` on the background compiler thread and publishes it in `fast_cache`.
    ///
    /// With `old_fn`, this is a Tier-2 recompilation using the accumulated PIC and Register-VM
    /// receiver profiles: the optimized function atomically replaces `old_fn`, redirecting
    /// callers' `CallIc` entries to the new Tier-2 entry point. Without it, this is a first-tier
    /// compile moved off the thread that wanted it (`enqueue_first_tier`), published unless
    /// another compile of the method got there first.
''' + CFG + '''    #[expect(clippy::too_many_lines)]
    fn compile_background_sync(
        &self,
        ctx: InlineContext<'_>,
        class: &Arc<Class>,
        method: &Arc<Method>,
        old_fn: Option<&Arc<ristretto_jit::fast::FastFunction>>,
        generation: usize,
    ) {
        struct InFlightGuard<'a>(&'a dashmap::DashSet<usize>, usize);
        impl Drop for InFlightGuard<'_> {
            fn drop(&mut self) {
                self.0.remove(&self.1);
            }
        }
        let key = cache_key(method);
        let _guard = InFlightGuard(&self.tier2_in_flight, key);

        if self.shut_down.load(std::sync::atomic::Ordering::Acquire)
            || self.generation.load(std::sync::atomic::Ordering::Acquire) != generation
        {
            return;
        }
        if old_fn.is_some() {
            let mut attempts = self.tier2_attempts.entry(key).or_insert(0);
            if *attempts >= 2 {
                return;
            }
            *attempts += 1;
        }
        let mut cha_guard = ChaCompileGuard::begin(&self.cha);

        let class_file = method
            .class_file()
            .cloned()
            .unwrap_or_else(|| class.current_class_file());
        let root_owner = Arc::new(crate::fast_jit::CompiledClassOwner {
            class: class.clone(),
            class_file: class_file.clone(),
        });
        let inliner = build_sync_inline_provider(
            ctx,
            self,
            &root_owner,
            method,
            old_fn.map(|function| &**function),
            cha_guard.id(),
        );
        let class_ptr = Arc::as_ptr(&root_owner) as usize;
        let method_ptr = Arc::as_ptr(method) as usize;
        let symbols = crate::fast_jit::fast_helper_symbols();
        let heap = crate::fast_jit::flat_heap_abi(ctx.gc.arena().is_always_contiguous());
        let compile_started = ristretto_types::metrics::monotonic_now();
        let compiled = stacker::maybe_grow(2 * 1024 * 1024, 4 * 1024 * 1024, || {
            self.fast_compiler.compile_with_inliner(
                &class_file,
                method.definition(),
                class_ptr,
                method_ptr,
                heap,
                &symbols,
                &inliner,
            )
        });
        let elapsed_ns = compile_started.map_or(0, |s| {
            u64::try_from(s.elapsed().as_nanos()).unwrap_or(u64::MAX)
        });
        let function = match compiled {
            Ok(function) => function,
            Err(error) => {
                if old_fn.is_none() {
                    // As on the calling thread: remember the failure, so the method stays
                    // interpreted instead of being queued again.
                    self.metrics.record_compile(elapsed_ns, 0, false);
                    log_fast_jit_outcome(class, method, Some(&error));
                    let _publication = self
                        .retired_fast_functions
                        .lock()
                        .unwrap_or_else(std::sync::PoisonError::into_inner);
                    if self.generation.load(std::sync::atomic::Ordering::Acquire) == generation
                        && !cha_guard.finish_is_stale()
                    {
                        self.fast_cache.entry(key).or_insert(FastCacheEntry {
                            declaring_class_ptr: Arc::as_ptr(class) as usize,
                            inlined_class_ptrs: Vec::new(),
                            function: None,
                        });
                    }
                }
                return;
            }
        };
        self.metrics
            .record_compile(elapsed_ns, method.code().len() as u64, true);
        let inlined_class_ptrs = collect_inlined_class_ptrs(&function, &inliner);
        function
            .ic_table()
            .retain_owner(Arc::new((root_owner, method.clone())));
        let new_fn = Arc::new(function);

        let mut retired = self
            .retired_fast_functions
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if self.shut_down.load(std::sync::atomic::Ordering::Acquire)
            || self.generation.load(std::sync::atomic::Ordering::Acquire) != generation
            || cha_guard.finish_is_stale()
        {
            return;
        }
        let Some(old_fn) = old_fn else {
            // First tier: publish unless another compile of the method got there first.
            self.fast_cache.entry(key).or_insert(FastCacheEntry {
                declaring_class_ptr: Arc::as_ptr(class) as usize,
                inlined_class_ptrs,
                function: Some(new_fn),
            });
            drop(retired);
            log_fast_jit_outcome(class, method, None);
            return;
        };
        let still_matches_old = self
            .fast_cache
            .get(&key)
            .and_then(|entry| entry.function.clone())
            .is_some_and(|cur| Arc::ptr_eq(&cur, old_fn));
        if !still_matches_old {
            return;
        }
        let prev = self.fast_cache.insert(
            key,
            FastCacheEntry {
                declaring_class_ptr: Arc::as_ptr(class) as usize,
                inlined_class_ptrs,
                function: Some(new_fn),
            },
        );
        if let Some(prev_entry) = prev {
            self.retire_replaced_entry(&mut retired, key, prev_entry, false);
        }
        drop(retired);
    }
'''
s = s[:fn_start] + new_fn + s[fn_end:]

# 4. `compile_fast` queues instead of compiling on the calling thread, unless `-Xbatch`.
c = '''            if count + 1 < threshold {
                return None;
            }
        }
        self.compile_fast_eager(vm, thread, class, method).await
    }'''
assert s.count(c) == 1
s = s.replace(c, '''            if count + 1 < threshold {
                return None;
            }
        }
        // Compile in the background and keep interpreting. `batch_compilation_enabled` is the
        // configuration's background-compilation switch, which `-Xbatch` turns off. Methods
        // compiled on first call for their loops still compile now: their first call is often the
        // only one, and it would otherwise run interpreted while the compile waits in the queue.
        if !eager
            && self.batch_compilation_enabled
            && self.enqueue_first_tier(vm, class, method)
        {
            return None;
        }
        self.compile_fast_eager(vm, thread, class, method).await
    }''', 1)
d = """    /// Returns the cached compiled fast-JIT function for `method`, if it has already been compiled.
"""
assert s.count(d) == 1
s = s.replace(d, """    /// Whether `method` waits for, or is in, a first-tier compile on the background thread.
""" + CFG + """    pub(crate) fn is_first_tier_queued(&self, method: &Arc<Method>) -> bool {
        self.tier2_in_flight.contains(&cache_key(method))
    }

""" + d, 1)
assert "compile_tier2_sync" not in s
p.write_text(s)

# The register interpreter keeps inlining a method while its compile is queued, instead of
# leaving through the general call path on every call until the compiled code is published.
p = root / "ristretto_vm/src/reg_vm/exec.rs"
s = p.read_text()
e = """            if compiler.lookup_fast_compiled(method).is_some() {
                return false;
            }
"""
assert s.count(e) == 1
s = s.replace(e, e + """            // Compiling in the background: keep interpreting it here until the code is ready.
            if compiler.is_first_tier_queued(method) {
                return true;
            }
""", 1)
p.write_text(s)
print("stage 8 applied")
