"""Stage 1 (patch 0001): fast path for StringConcatFactory call sites, plus the shared helpers."""
import sys, pathlib
root = pathlib.Path(sys.argv[1])

p = root / "ristretto_vm/src/instruction/invokedynamic.rs"
s = p.read_text()
s = s.replace("use std::sync::Arc;\nuse tracing::debug;", "use std::collections::HashMap;\nuse std::sync::{Arc, Mutex, OnceLock, Weak};\nuse tracing::debug;", 1)
anchor = "/// Executes the `invokedynamic` JVM instruction for dynamic method invocation."
assert anchor in s
helpers = r'''// Fast paths for bootstrap methods that the JDK fully defines.
//
// `invokedynamic` normally runs its call site's target `MethodHandle` on every execution, which is
// slow in an interpreter. Some bootstrap methods produce a target whose behaviour is fully defined
// by the JDK and by constants in the class file. For those, the constants are read once into a
// plan, and each execution follows the plan directly, with the same result as the method handle.

/// Reads an on/off switch from the environment once, for comparing with and without a fast path.
fn switched_off(cell: &'static OnceLock<bool>, name: &str) -> bool {
    *cell.get_or_init(|| std::env::var_os(name).is_some())
}

/// Plans by call site. The `Weak<Class>` keeps the class's allocation from being reused while the
/// entry exists and stops upgrading once the class is unloaded, so a plan never reaches another class.
type PlanMap<P> = Mutex<HashMap<(usize, u16), (Weak<Class>, Option<Arc<P>>)>>;

fn cached_plan<P>(
    plans: &'static OnceLock<PlanMap<P>>,
    class: &Arc<Class>,
    method_index: u16,
    build: impl FnOnce() -> Option<P>,
) -> Option<Arc<P>> {
    let key = (Arc::as_ptr(class) as usize, method_index);
    let plans = plans.get_or_init(Default::default);
    if let Some((owner, plan)) = plans.lock().ok()?.get(&key)
        && owner.upgrade().is_some_and(|owner| Arc::ptr_eq(&owner, class))
    {
        return plan.clone();
    }
    let plan = build().map(Arc::new);
    plans
        .lock()
        .ok()?
        .insert(key, (Arc::downgrade(class), plan.clone()));
    plan
}

/// The bootstrap method of an `invokedynamic` site, when it is `bootstrap_class`'s: the
/// `BootstrapMethods` entry, the bootstrap method's name, the call site's name, and the call site's
/// argument types.
type BootstrapTarget = (BootstrapMethod, String, String, Vec<FieldType>);

fn bootstrap_target(
    class: &Class,
    class_file: &ristretto_classfile::ClassFile<'static>,
    method_index: u16,
    bootstrap_class: &str,
) -> Result<Option<BootstrapTarget>> {
    let constant_pool = &class_file.constant_pool;
    let (bootstrap_index, name_and_type_index) =
        get_bootstrap_method_attribute_name_and_type(constant_pool, method_index)?;
    let bootstrap = get_bootstrap_method_attribute(class, class_file, bootstrap_index)?;
    let (_, reference_index) = constant_pool.try_get_method_handle(bootstrap.bootstrap_method_ref)?;
    let Ok((class_index, reference_name_and_type)) =
        constant_pool.try_get_method_ref(*reference_index)
    else {
        return Ok(None);
    };
    if constant_pool.try_get_class(*class_index)?.to_str_lossy() != bootstrap_class {
        return Ok(None);
    }
    let (bootstrap_name_index, _) = constant_pool.try_get_name_and_type(*reference_name_and_type)?;
    let bootstrap_name = constant_pool.try_get_utf8(*bootstrap_name_index)?.to_str_lossy().to_string();
    let (site_name_index, site_descriptor_index) =
        constant_pool.try_get_name_and_type(name_and_type_index)?;
    let site_name = constant_pool.try_get_utf8(*site_name_index)?.to_str_lossy().to_string();
    let (arg_types, _) =
        FieldType::parse_method_descriptor(constant_pool.try_get_utf8(*site_descriptor_index)?)?;
    Ok(Some((bootstrap, bootstrap_name, site_name, arg_types)))
}

/// The UTF-16 code units of a `java.lang.String`, lone surrogates included.
fn java_string_utf16(value: &Value) -> Result<Vec<u16>> {
    let (backing, coder) = {
        let object = value.as_object_ref()?;
        let backing = object.value("value")?;
        (backing, object.value("coder").ok())
    };
    match coder {
        // Java 9 and later: a byte[] holding Latin-1 (coder 0) or UTF-16 (coder 1).
        Some(coder) => {
            let bytes = backing.as_byte_vec_ref()?;
            if coder.as_i32()? == 0 {
                Ok(bytes.iter().map(|&byte| u16::from(byte.cast_unsigned())).collect())
            } else {
                let (pairs, _) = bytes.as_chunks::<2>();
                Ok(pairs
                    .iter()
                    .map(|&[first, second]| u16::from_ne_bytes([first.cast_unsigned(), second.cast_unsigned()]))
                    .collect())
            }
        }
        // Java 8: a char[].
        None => Ok(backing.as_char_vec_ref()?.to_vec()),
    }
}

/// A new `java.lang.String` from UTF-16 code units.
async fn new_java_string(thread: &Arc<Thread>, utf16: Vec<u16>) -> Result<Value> {
    let class = thread.class("java.lang.String").await?;
    let vm = thread.vm()?;
    vm.string_factory()
        .create_utf16_async(class, vm.garbage_collector(), utf16)
        .await
}

/// Appends `value` as `String.valueOf` formats it: integers, booleans, chars and strings directly;
/// floating-point values (Java's number formatting) and other objects (their `toString`) through
/// Java.
async fn append_java_string(
    thread: &Arc<Thread>,
    out: &mut Vec<u16>,
    field_type: &FieldType,
    value: &Value,
) -> Result<()> {
    use ristretto_classfile::BaseType;
    fn text(out: &mut Vec<u16>, s: &str) {
        out.extend(s.encode_utf16());
    }
    match field_type {
        FieldType::Base(BaseType::Int | BaseType::Short | BaseType::Byte) => {
            text(out, &value.as_i32()?.to_string());
        }
        FieldType::Base(BaseType::Long) => text(out, &value.as_i64()?.to_string()),
        FieldType::Base(BaseType::Boolean) => {
            text(out, if value.as_i32()? != 0 { "true" } else { "false" });
        }
        // A char is one UTF-16 code unit, a surrogate half included.
        FieldType::Base(BaseType::Char) => {
            #[expect(
                clippy::cast_possible_truncation,
                clippy::cast_sign_loss,
                reason = "a char value is a UTF-16 code unit"
            )]
            let unit = value.as_i32()? as u16;
            out.push(unit);
        }
        FieldType::Base(BaseType::Float) => {
            let s = thread
                .try_invoke("java/lang/String", "valueOf(F)Ljava/lang/String;", std::slice::from_ref(value))
                .await?;
            out.extend(java_string_utf16(&s)?);
        }
        FieldType::Base(BaseType::Double) => {
            let s = thread
                .try_invoke("java/lang/String", "valueOf(D)Ljava/lang/String;", std::slice::from_ref(value))
                .await?;
            out.extend(java_string_utf16(&s)?);
        }
        _ if value.is_null() => text(out, "null"),
        FieldType::Object(name) if *name == "java/lang/String" => {
            out.extend(java_string_utf16(value)?);
        }
        _ => {
            let s = thread
                .try_invoke(
                    "java/lang/String",
                    "valueOf(Ljava/lang/Object;)Ljava/lang/String;",
                    std::slice::from_ref(value),
                )
                .await?;
            if s.is_null() {
                text(out, "null");
            } else {
                out.extend(java_string_utf16(&s)?);
            }
        }
    }
    Ok(())
}

/// One piece of a string concatenation: literal text, or the nth argument.
#[derive(Debug)]
enum ConcatPiece {
    Text(Vec<u16>),
    Arg(usize),
}

/// A `StringConcatFactory` call site (javac's `"a" + b`): its recipe, read once.
#[derive(Debug)]
pub(crate) struct ConcatPlan {
    pieces: Vec<ConcatPiece>,
    pub(crate) arg_types: Vec<FieldType>,
}

static CONCAT_PLANS: OnceLock<PlanMap<ConcatPlan>> = OnceLock::new();
static CONCAT_OFF: OnceLock<bool> = OnceLock::new();

/// The plan for a `StringConcatFactory` call site, or `None` to take the normal path.
pub(crate) fn concat_plan_for(
    class: &Arc<Class>,
    class_file: &Arc<ristretto_classfile::ClassFile<'static>>,
    method_index: u16,
) -> Option<Arc<ConcatPlan>> {
    if switched_off(&CONCAT_OFF, "RISTRETTO_NO_CONCAT_FAST_PATH") {
        return None;
    }
    cached_plan(&CONCAT_PLANS, class, method_index, || {
        build_concat_plan(class, class_file, method_index).ok().flatten()
    })
}

fn build_concat_plan(
    class: &Class,
    class_file: &ristretto_classfile::ClassFile<'static>,
    method_index: u16,
) -> Result<Option<ConcatPlan>> {
    let Some((bootstrap, bootstrap_name, _, arg_types)) = bootstrap_target(
        class,
        class_file,
        method_index,
        "java/lang/invoke/StringConcatFactory",
    )?
    else {
        return Ok(None);
    };
    let constant_pool = &class_file.constant_pool;
    let mut pieces = vec![];
    match bootstrap_name.as_str() {
        "makeConcat" => pieces.extend((0..arg_types.len()).map(ConcatPiece::Arg)),
        "makeConcatWithConstants" => {
            let Some(&recipe_index) = bootstrap.arguments.first() else {
                return Ok(None);
            };
            let recipe = constant_pool.try_get_string(recipe_index)?.to_utf16()?;
            let mut constants = bootstrap.arguments.iter().skip(1);
            let (mut text, mut next_arg) = (Vec::new(), 0);
            for unit in recipe {
                match unit {
                    // \u0001: the next argument.
                    1 => {
                        if !text.is_empty() {
                            pieces.push(ConcatPiece::Text(std::mem::take(&mut text)));
                        }
                        pieces.push(ConcatPiece::Arg(next_arg));
                        next_arg += 1;
                    }
                    // \u0002: the next constant. javac only emits string constants here; any
                    // other kind of constant takes the normal path.
                    2 => {
                        let Some(&index) = constants.next() else {
                            return Ok(None);
                        };
                        let Ok(constant) = constant_pool.try_get_string(index) else {
                            return Ok(None);
                        };
                        text.extend(constant.to_utf16()?);
                    }
                    unit => text.push(unit),
                }
            }
            if !text.is_empty() {
                pieces.push(ConcatPiece::Text(text));
            }
            if next_arg != arg_types.len() {
                return Ok(None);
            }
        }
        _ => return Ok(None),
    }
    Ok(Some(ConcatPlan { pieces, arg_types }))
}

/// Joins the arguments as the call site's concatenation would.
pub(crate) async fn concat_fast(
    thread: &Arc<Thread>,
    plan: &ConcatPlan,
    args: &[Value],
) -> Result<Value> {
    let mut out = Vec::new();
    for piece in &plan.pieces {
        match piece {
            ConcatPiece::Text(text) => out.extend_from_slice(text),
            ConcatPiece::Arg(index) => {
                let (Some(arg_type), Some(arg)) = (plan.arg_types.get(*index), args.get(*index)) else {
                    return Err(crate::Error::InternalError(
                        "string concatenation argument out of range".to_string(),
                    ));
                };
                append_java_string(thread, &mut out, arg_type, arg).await?;
            }
        }
    }
    new_java_string(thread, out).await
}

'''
s = s.replace(anchor, helpers + anchor, 1)
hook_anchor = '''    let thread = frame.thread()?;
    let current_class = frame.class();

    debug!(
        "invokedynamic: Starting for class '{}' at CP index {}",'''
assert hook_anchor in s
s = s.replace(hook_anchor, '''    let thread = frame.thread()?;
    let current_class = frame.class();

    // Fast paths for bootstrap methods the JDK fully defines (see above).
    if let Some(plan) = concat_plan_for(current_class, &frame.class_file_arc(), method_index) {
        let parameters = stack.drain_last(plan.arg_types.len());
        let result = concat_fast(&thread, &plan, &parameters).await?;
        stack.push(result)?;
        return Ok(ExecutionResult::Continue);
    }

    debug!(
        "invokedynamic: Starting for class '{}' at CP index {}",''', 1)
p.write_text(s)

p = root / "ristretto_vm/src/fast_jit/indy.rs"
s = p.read_text()
imp = '''use crate::instruction::{
    check_new_target, invoke_method_handle_for_indy, resolve_call_site_for_class_file,
};'''
assert imp in s
s = s.replace(imp, '''use crate::instruction::{
    check_new_target, concat_fast, concat_plan_for, invoke_method_handle_for_indy,
    resolve_call_site_for_class_file,
};''', 1)
jit_anchor = '''                let (param_types, ret_type) = FieldType::parse_method_descriptor(desc)?;

                let call_site = resolve_call_site_for_class_file('''
assert jit_anchor in s
s = s.replace(jit_anchor, '''                let (param_types, ret_type) = FieldType::parse_method_descriptor(desc)?;

                // Fast paths for bootstrap methods the JDK fully defines (see invokedynamic.rs).
                if let Some(plan) = concat_plan_for(&caller_class, &caller_cf, cp_index) {
                    let mut parameters = Vec::with_capacity(param_types.len());
                    for (ft, raw) in param_types.iter().zip(raw_args_for_async.iter().copied()) {
                        parameters.push(decode_field_bits(&gc, ft, raw as i64));
                    }
                    let result = concat_fast(&thread, &plan, &parameters).await?;
                    return Ok(IndySlowOutcome::Executed { result, ret_type });
                }

                let call_site = resolve_call_site_for_class_file(''', 1)
p.write_text(s)
print("stage 1 applied")

# A conformance case for Ristretto's own suite, checked against OpenJDK by its harness.
from conformance_cases import add_case
add_case(root, "jls/expressions_statements", "s15_18_string_concat_edges", """
[[case]]
id = "JLS.15.18.STRING_CONCAT_EDGES"
spec = ["jls15_18"]
java = "$jdk21_plus"
evidence = ["Test.java#main"]
expect = "String concatenation formats every primitive type, floats and doubles, nulls, objects whose toString is null, constants mixed with arguments, and lone or split surrogates, as OpenJDK does."
""")
