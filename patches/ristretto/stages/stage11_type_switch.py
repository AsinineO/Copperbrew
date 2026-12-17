"""Stage 11 (patch 0011): link pattern-matching `switch` call sites natively.

A `switch` with type patterns, `case null` or guards compiles to an `invokedynamic` on
`SwitchBootstraps.typeSwitch` (or `enumSwitch` for one over an enum type). The JDK answers each
execution through method handles: a chain of guards in JDK 21, a generated class reached through a
method handle in JDK 22 and later. Ristretto interprets method handles slowly: about 1 ms per
switch with JDK 21's class library, against 1.6 µs in the JVM's interpreter. The new
`instruction/type_switch.rs` reads the call site's labels once and matches them directly by the
JDK's rules (see its header), qualified enum constants included. Call sites with primitive-type
labels (a preview feature) keep the JDK's path. `RISTRETTO_NO_SWITCH_FAST_PATH=1` turns it off.
"""
import pathlib, shutil, sys
root = pathlib.Path(sys.argv[1])
here = pathlib.Path(__file__).resolve().parent

shutil.copyfile(here / "type_switch.rs", root / "ristretto_vm/src/instruction/type_switch.rs")


def edit(path, pairs):
    p = root / path
    s = p.read_text()
    for old, new in pairs:
        assert s.count(old) == 1, (path, old)
        s = s.replace(old, new, 1)
    p.write_text(s)


edit("ristretto_vm/src/instruction.rs", [
    ("mod r#static;\nmod wide;\n", "mod r#static;\nmod type_switch;\nmod wide;\n"),
    ("pub(crate) use r#static::*;\npub(crate) use wide::*;\n",
     "pub(crate) use r#static::*;\npub(crate) use type_switch::*;\npub(crate) use wide::*;\n"),
])

edit("ristretto_vm/src/instruction/invokedynamic.rs", [
    ("use super::lambda::{lambda_fast, lambda_plan_for};\n",
     "use super::lambda::{lambda_fast, lambda_plan_for};\n"
     "use super::type_switch::{switch_fast, switch_plan_for};\n"),
    ("fn java_string_utf16(value: &Value) -> Result<Vec<u16>> {",
     "pub(super) fn java_string_utf16(value: &Value) -> Result<Vec<u16>> {"),
    ("fn get_bootstrap_method_attribute(\n",
     "pub(super) fn get_bootstrap_method_attribute(\n"),
    ("async fn new_java_string(thread: &Arc<Thread>, utf16: Vec<u16>) -> Result<Value> {",
     "pub(super) async fn new_java_string(thread: &Arc<Thread>, utf16: Vec<u16>) -> Result<Value> {"),
    ("""        let captured = stack.drain_last(plan.captured.len());
        let result = lambda_fast(&thread, &plan, captured).await?;
        stack.push(result)?;
        return Ok(ExecutionResult::Continue);
    }
""", """        let captured = stack.drain_last(plan.captured.len());
        let result = lambda_fast(&thread, &plan, captured).await?;
        stack.push(result)?;
        return Ok(ExecutionResult::Continue);
    }
    if let Some(plan) = switch_plan_for(
        &thread,
        current_class,
        &frame.class_file_arc(),
        method_index,
    )
    .await
    {
        let arguments = stack.drain_last(2);
        let result = switch_fast(&thread, &plan, &arguments).await?;
        stack.push(result)?;
        return Ok(ExecutionResult::Continue);
    }
"""),
])

edit("ristretto_vm/src/fast_jit/indy.rs", [
    ("""    LambdaPlan, check_new_target, concat_fast, concat_plan_for, invoke_method_handle_for_indy,
    lambda_fast, lambda_plan_for, record_fast, record_plan_for, resolve_call_site_for_class_file,
};""", """    LambdaPlan, check_new_target, concat_fast, concat_plan_for, invoke_method_handle_for_indy,
    lambda_fast, lambda_plan_for, record_fast, record_plan_for, resolve_call_site_for_class_file,
    switch_fast, switch_plan_for,
};"""),
    ("""                    let result = lambda_fast(&thread, &plan, parameters).await?;
                    return Ok(IndySlowOutcome::Executed { result, ret_type });
                }
""", """                    let result = lambda_fast(&thread, &plan, parameters).await?;
                    return Ok(IndySlowOutcome::Executed { result, ret_type });
                }
                // A pattern-matching switch (see instruction/type_switch.rs).
                if let Some(plan) =
                    switch_plan_for(&thread, &caller_class, &caller_cf, cp_index).await
                {
                    let mut parameters = Vec::with_capacity(param_types.len());
                    for (ft, raw) in param_types.iter().zip(raw_args_for_async.iter().copied()) {
                        parameters.push(decode_field_bits(&gc, ft, raw as i64));
                    }
                    let result = switch_fast(&thread, &plan, &parameters).await?;
                    return Ok(IndySlowOutcome::Executed { result, ret_type });
                }
"""),
])
print("stage 11 applied")

# A conformance case for Ristretto's own suite, checked against OpenJDK by its harness.
from conformance_cases import add_case
add_case(root, "jls/modern_features", "s14_11_switch_label_kinds", """
[[case]]
id = "JLS.14.11.SWITCH_LABEL_KINDS"
spec = ["jls14_11", "jls14_30"]
java = "$jdk21_plus"
evidence = ["Test.java#main"]
expect = "Pattern switches match class, string, integer, character, qualified enum constant and enum labels, restart after failed guards, and read Enum.name even when an enum declares its own name field."
""")
