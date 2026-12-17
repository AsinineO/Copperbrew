"""Stage 13 (patch 0013): a panic inside Cranelift rejects the method instead of ending the VM.

Cranelift can panic while compiling a method (seen on the owner's machine: `regalloc2`'s move
resolution unwrapping `None` while Minecraft 26.3 started with Fabric API's mixins applied, which
then left the process to crash). The JIT already treats a compile error as "keep interpreting this
method"; a panic now takes the same path, with the panic message in the error, so one method the
compiler cannot handle no longer stops the program. The default panic hook still reports it."""
import sys, pathlib
root = pathlib.Path(sys.argv[1])

p = root / "ristretto_jit/src/fast/compiler/pipeline.rs"
s = p.read_text()
a = """    let mut ctrl_plane = codegen::control::ControlPlane::default();
    let (alignment, code_bytes) = {
        let compiled = module_ctx
            .compile(target_isa, &mut ctrl_plane)
            .map_err(|error| {
                InternalError(format!(
                    "fast JIT compilation failed for {method_name}{descriptor}: {error:?}"
                ))
            })?;
        (
            u64::from(compiled.buffer.min_alignment),
            compiled.code_buffer().len(),
        )
    };
"""
assert s.count(a) == 1
s = s.replace(a, """    let mut ctrl_plane = codegen::control::ControlPlane::default();
    // A panic inside Cranelift (for example in its register allocator) must not take the VM down:
    // the method is rejected and stays interpreted, as after any other compile error.
    let compiled = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        module_ctx
            .compile(target_isa, &mut ctrl_plane)
            .map(|compiled| {
                (
                    u64::from(compiled.buffer.min_alignment),
                    compiled.code_buffer().len(),
                )
            })
            .map_err(|error| format!("{error:?}"))
    }));
    let (alignment, code_bytes) = match compiled {
        Ok(Ok(sizes)) => sizes,
        Ok(Err(error)) => {
            return Err(InternalError(format!(
                "fast JIT compilation failed for {method_name}{descriptor}: {error}"
            )));
        }
        Err(panic) => {
            let message = panic
                .downcast_ref::<&str>()
                .map(|text| (*text).to_owned())
                .or_else(|| panic.downcast_ref::<String>().cloned())
                .unwrap_or_default();
            return Err(InternalError(format!(
                "fast JIT compilation panicked for {method_name}{descriptor}: {message}"
            )));
        }
    };
""", 1)
p.write_text(s)
print("stage 13 applied")
