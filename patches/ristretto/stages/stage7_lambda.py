"""Stage 7 (patch 0007): link `LambdaMetafactory.metafactory` call sites natively.

Adds `ristretto_vm/src/instruction/lambda.rs` (written next to this script), which writes each
call site's lambda class directly and defines it as the JDK does, and hooks it into the
interpreter's `invokedynamic` and the Fast-JIT's `invokedynamic` slow path next to the string
concatenation and record fast paths of patches 0001 and 0002."""
import sys, pathlib, shutil
root = pathlib.Path(sys.argv[1])
here = pathlib.Path(__file__).resolve().parent

shutil.copyfile(here / "lambda.rs", root / "ristretto_vm/src/instruction/lambda.rs")

p = root / "ristretto_vm/src/instruction.rs"
s = p.read_text()
a = "mod invokedynamic;\n"
assert s.count(a) == 1
s = s.replace(a, a + "mod lambda;\n", 1)
b = "pub(crate) use invokedynamic::*;\n"
assert s.count(b) == 1
s = s.replace(b, b + "pub(crate) use lambda::*;\n", 1)
p.write_text(s)

p = root / "ristretto_vm/src/instruction/invokedynamic.rs"
s = p.read_text()
for old, new in [
    ("\nfn get_bootstrap_method_attribute_name_and_type(", "\npub(super) fn get_bootstrap_method_attribute_name_and_type("),
    ("\nfn switched_off(", "\npub(super) fn switched_off("),
    ("\ntype PlanMap<P> =", "\npub(super) type PlanMap<P> ="),
    ("\ntype BootstrapTarget =", "\npub(super) type BootstrapTarget ="),
    ("\nfn bootstrap_target(", "\npub(super) fn bootstrap_target("),
]:
    assert s.count(old) == 1, old
    s = s.replace(old, new, 1)
hook = '''    if let Some(plan) = record_plan_for(current_class, &frame.class_file_arc(), method_index) {
        let parameters = stack.drain_last(plan.arg_count);
        let result = record_fast(&thread, &plan, &parameters).await?;
        stack.push(result)?;
        return Ok(ExecutionResult::Continue);
    }
'''
assert s.count(hook) == 1
s = s.replace(hook, hook + '''    if let Some(plan) =
        lambda_plan_for(&thread, current_class, &frame.class_file_arc(), method_index).await
    {
        let captured = stack.drain_last(plan.captured.len());
        let result = lambda_fast(&thread, &plan, captured).await?;
        stack.push(result)?;
        return Ok(ExecutionResult::Continue);
    }
''', 1)
use = "use crate::thread::Thread;\n"
assert s.count(use) == 1
s = s.replace(use, use + "use super::lambda::{lambda_fast, lambda_plan_for};\n", 1)
p.write_text(s)

p = root / "ristretto_vm/src/fast_jit/indy.rs"
s = p.read_text()
imp = '''    check_new_target, concat_fast, concat_plan_for, invoke_method_handle_for_indy, record_fast,
    record_plan_for, resolve_call_site_for_class_file,
};'''
assert s.count(imp) == 1
s = s.replace(imp, '''    LambdaPlan, check_new_target, concat_fast, concat_plan_for, invoke_method_handle_for_indy,
    lambda_fast, lambda_plan_for, record_fast, record_plan_for, resolve_call_site_for_class_file,
};''', 1)
hook = '''                if let Some(plan) = record_plan_for(&caller_class, &caller_cf, cp_index) {
                    let mut parameters = Vec::with_capacity(param_types.len());
                    for (ft, raw) in param_types.iter().zip(raw_args_for_async.iter().copied()) {
                        parameters.push(decode_field_bits(&gc, ft, raw as i64));
                    }
                    let result = record_fast(&thread, &plan, &parameters).await?;
                    return Ok(IndySlowOutcome::Executed { result, ret_type });
                }
'''
assert s.count(hook) == 1
s = s.replace(hook, hook + '''                // A natively linked lambda (see instruction/lambda.rs): its one instance, or its
                // compiled constructor, cached in this site's inline cache like the JDK's own.
                if let Some(plan) =
                    lambda_plan_for(&thread, &caller_class, &caller_cf, cp_index).await
                {
                    if plan.is_constant() {
                        return Ok(IndySlowOutcome::Constant {
                            value: plan.instance()?,
                            ret_type,
                        });
                    }
                    if let Some((target_class, type_id, alloc_size, ctor_fn)) =
                        lambda_constructor_fast(&vm, &thread, &gc, &plan).await?
                    {
                        return Ok(IndySlowOutcome::ConstructFast {
                            target_class,
                            type_id,
                            alloc_size,
                            ctor_fn,
                        });
                    }
                    let mut parameters = Vec::with_capacity(param_types.len());
                    for (ft, raw) in param_types.iter().zip(raw_args_for_async.iter().copied()) {
                        parameters.push(decode_field_bits(&gc, ft, raw as i64));
                    }
                    let result = lambda_fast(&thread, &plan, parameters).await?;
                    return Ok(IndySlowOutcome::Executed { result, ret_type });
                }
''', 1)
anchor = "async fn try_resolve_constructor_fast("
assert s.count(anchor) == 1
s = s.replace(anchor, '''/// The compiled constructor of a natively linked lambda's class, so this site's inline cache can
/// allocate and construct its instances directly, as it does for the JDK's lambda classes.
async fn lambda_constructor_fast(
    vm: &Arc<VM>,
    thread: &Arc<Thread>,
    gc: &Arc<ristretto_gc::GarbageCollector>,
    plan: &LambdaPlan,
) -> crate::Result<Option<(Arc<Class>, u32, u32, Arc<FastFunction>)>> {
    let class = plan.class();
    if !class.is_initialized()? {
        thread.initialize_class(class).await?;
    }
    let layout = class.instance_layout()?;
    let instance_size = layout.instance_size;
    if layout.reference_kind.is_some()
        || (instance_size as usize) > ristretto_gc::arena::MAX_IMMIX_OBJECT_SIZE
    {
        return Ok(None);
    }
    let Some(compiler) = vm.compiler() else {
        return Ok(None);
    };
    let Some(ctor_fn) = compiler
        .compile_fast_eager(vm, thread, class, plan.constructor())
        .await
    else {
        return Ok(None);
    };
    if ctor_fn.return_kind() != FastValueKind::Void
        || ctor_fn.arg_kinds().len() != plan.captured.len() + 1
        || ctor_fn.arg_kinds().first() != Some(&FastValueKind::Object)
    {
        return Ok(None);
    }
    for (&actual_kind, ft) in ctor_fn.arg_kinds().iter().skip(1).zip(plan.captured.iter()) {
        if actual_kind != field_type_to_fast_kind(ft) {
            return Ok(None);
        }
    }
    let type_id = class.gc_type_id(gc)?;
    Ok(Some((class.clone(), type_id, instance_size, ctor_fn)))
}

''' + anchor, 1)
p.write_text(s)
print("stage 7 applied")

# A conformance case for Ristretto's own suite, checked against OpenJDK by its harness.
from conformance_cases import add_case
add_case(root, "jls/lambdas_methods", "s15_27_lambda_linkage_edges", """
[[case]]
id = "JLS.15.27.LAMBDA_LINKAGE_EDGES"
spec = ["jls15_27", "jls15_13"]
java = "$jdk21_plus"
evidence = ["Test.java#main"]
expect = "Lambdas and every kind of method reference link with captured values of each type, boxing, unboxing, widening and casts to their targets, default and static interface methods, and serializable, marker and protected-target call sites, as OpenJDK does."
""")
