"""Stage 2 (patch 0002): fast path for records' equals, hashCode and toString (ObjectMethods)."""
import sys, pathlib
root = pathlib.Path(sys.argv[1])

p = root / "ristretto_vm/src/instruction/invokedynamic.rs"
s = p.read_text()
anchor = "/// Executes the `invokedynamic` JVM instruction for dynamic method invocation."
assert anchor in s
records = r'''/// Which record method an `ObjectMethods.bootstrap` call site implements.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum RecordMethod {
    Equals,
    HashCode,
    ToString,
}

/// One record component: its name (for `toString`), the field its getter reads, and its type.
#[derive(Debug)]
struct RecordComponent {
    name: Vec<u16>,
    field: String,
    field_type: FieldType,
}

/// A record's `equals`, `hashCode` or `toString` call site (`ObjectMethods.bootstrap`), read once.
#[derive(Debug)]
pub(crate) struct RecordPlan {
    method: RecordMethod,
    simple_name: Vec<u16>,
    components: Vec<RecordComponent>,
    pub(crate) arg_count: usize,
}

static RECORD_PLANS: OnceLock<PlanMap<RecordPlan>> = OnceLock::new();
static RECORD_OFF: OnceLock<bool> = OnceLock::new();

/// The plan for an `ObjectMethods.bootstrap` call site, or `None` to take the normal path.
pub(crate) fn record_plan_for(
    class: &Arc<Class>,
    class_file: &Arc<ristretto_classfile::ClassFile<'static>>,
    method_index: u16,
) -> Option<Arc<RecordPlan>> {
    if switched_off(&RECORD_OFF, "RISTRETTO_NO_RECORD_FAST_PATH") {
        return None;
    }
    cached_plan(&RECORD_PLANS, class, method_index, || {
        build_record_plan(class, class_file, method_index).ok().flatten()
    })
}

fn build_record_plan(
    class: &Class,
    class_file: &ristretto_classfile::ClassFile<'static>,
    method_index: u16,
) -> Result<Option<RecordPlan>> {
    let Some((bootstrap, bootstrap_name, site_name, arg_types)) = bootstrap_target(
        class,
        class_file,
        method_index,
        "java/lang/runtime/ObjectMethods",
    )?
    else {
        return Ok(None);
    };
    if bootstrap_name != "bootstrap" {
        return Ok(None);
    }
    let method = match site_name.as_str() {
        "equals" => RecordMethod::Equals,
        "hashCode" => RecordMethod::HashCode,
        "toString" => RecordMethod::ToString,
        _ => return Ok(None),
    };
    // Static arguments: the record class, the component names joined by ';', and one getter per
    // component (a REF_getField handle on the record's own field).
    let constant_pool = &class_file.constant_pool;
    let [record_class, names, getters @ ..] = bootstrap.arguments.as_slice() else {
        return Ok(None);
    };
    let record_class = constant_pool.try_get_class(*record_class)?.to_str_lossy().to_string();
    let names = constant_pool.try_get_string(*names)?.to_str_lossy().to_string();
    let names: Vec<&str> = if names.is_empty() { vec![] } else { names.split(';').collect() };
    if names.len() != getters.len() {
        return Ok(None);
    }
    let mut components = Vec::with_capacity(names.len());
    for (name, &getter) in names.into_iter().zip(getters) {
        let (kind, field_ref) = constant_pool.try_get_method_handle(getter)?;
        if *kind != ristretto_classfile::ReferenceKind::GetField {
            return Ok(None);
        }
        let (_, field_name_and_type) = constant_pool.try_get_field_ref(*field_ref)?;
        let (field_name_index, field_descriptor_index) =
            constant_pool.try_get_name_and_type(*field_name_and_type)?;
        components.push(RecordComponent {
            name: name.encode_utf16().collect(),
            field: constant_pool.try_get_utf8(*field_name_index)?.to_str_lossy().to_string(),
            field_type: FieldType::parse(
                &constant_pool.try_get_utf8(*field_descriptor_index)?.to_str_lossy(),
            )?,
        });
    }
    // `Class.getSimpleName()` for a nested or local record: after the last '$', without the
    // digits javac puts before a local class's name.
    let after = record_class.rsplit(['/', '$']).next().unwrap_or(&record_class);
    let simple_name = after.trim_start_matches(|c: char| c.is_ascii_digit()).encode_utf16().collect();
    Ok(Some(RecordPlan {
        method,
        simple_name,
        components,
        arg_count: arg_types.len(),
    }))
}

/// `Float.floatToIntBits`: every NaN becomes the canonical NaN.
fn float_bits(value: f32) -> u32 {
    if value.is_nan() { 0x7fc0_0000 } else { value.to_bits() }
}

/// `Double.doubleToLongBits`: every NaN becomes the canonical NaN.
fn double_bits(value: f64) -> u64 {
    if value.is_nan() { 0x7ff8_0000_0000_0000 } else { value.to_bits() }
}

/// The record's component values, read before any Java call so no object view is held across one.
fn record_fields(plan: &RecordPlan, record: &Value) -> Result<Vec<Value>> {
    let object = record.as_object_ref()?;
    plan.components
        .iter()
        .map(|component| object.value(component.field.as_str()).map_err(Into::into))
        .collect()
}

/// A record's `equals`, `hashCode` or `toString`, as `java.lang.runtime.ObjectMethods` defines
/// them.
#[expect(clippy::too_many_lines)]
pub(crate) async fn record_fast(
    thread: &Arc<Thread>,
    plan: &RecordPlan,
    args: &[Value],
) -> Result<Value> {
    use ristretto_classfile::BaseType;
    let Some(receiver) = args.first() else {
        return Err(crate::Error::InternalError("record method without a receiver".to_string()));
    };
    if receiver.is_null() {
        return Err(crate::JavaError::NullPointerException(None).into());
    }
    match plan.method {
        RecordMethod::ToString => {
            let fields = record_fields(plan, receiver)?;
            let mut out = plan.simple_name.clone();
            out.push(u16::from(b'['));
            for (i, (component, value)) in plan.components.iter().zip(&fields).enumerate() {
                if i > 0 {
                    out.extend(", ".encode_utf16());
                }
                out.extend_from_slice(&component.name);
                out.push(u16::from(b'='));
                append_java_string(thread, &mut out, &component.field_type, value).await?;
            }
            out.push(u16::from(b']'));
            new_java_string(thread, out).await
        }
        RecordMethod::HashCode => {
            let fields = record_fields(plan, receiver)?;
            let mut hash: i32 = 0;
            for (component, value) in plan.components.iter().zip(&fields) {
                #[expect(
                    clippy::cast_possible_truncation,
                    clippy::cast_possible_wrap,
                    reason = "Java's hashCode folds wider values into an int"
                )]
                let field_hash = match &component.field_type {
                    FieldType::Base(BaseType::Boolean) => {
                        if value.as_i32()? != 0 { 1231 } else { 1237 }
                    }
                    FieldType::Base(BaseType::Long) => {
                        let bits = value.as_i64()?.cast_unsigned();
                        (bits ^ (bits >> 32)) as i32
                    }
                    FieldType::Base(BaseType::Float) => float_bits(value.as_f32()?) as i32,
                    FieldType::Base(BaseType::Double) => {
                        let bits = double_bits(value.as_f64()?);
                        (bits ^ (bits >> 32)) as i32
                    }
                    FieldType::Base(_) => value.as_i32()?,
                    _ => thread
                        .try_invoke("java/util/Objects", "hashCode(Ljava/lang/Object;)I", std::slice::from_ref(value))
                        .await?
                        .as_i32()?,
                };
                hash = hash.wrapping_mul(31).wrapping_add(field_hash);
            }
            Ok(Value::Int(hash))
        }
        RecordMethod::Equals => {
            let Some(other) = args.get(1) else {
                return Err(crate::Error::InternalError("record equals without an argument".to_string()));
            };
            if let (Value::Object(Some(a)), Value::Object(Some(b))) = (receiver, other)
                && a.ptr_eq(b)
            {
                return Ok(Value::Int(1));
            }
            if other.is_null() {
                return Ok(Value::Int(0));
            }
            // Records are final, so `isInstance` is exactly "the same class".
            let receiver_class = receiver.as_object_ref()?.class().clone();
            let other_class = other.as_object_ref()?.class().clone();
            if !Arc::ptr_eq(&receiver_class, &other_class) {
                return Ok(Value::Int(0));
            }
            let fields = record_fields(plan, receiver)?;
            let other_fields = record_fields(plan, other)?;
            for ((component, a), b) in plan.components.iter().zip(&fields).zip(&other_fields) {
                let equal = match &component.field_type {
                    FieldType::Base(BaseType::Long) => a.as_i64()? == b.as_i64()?,
                    FieldType::Base(BaseType::Float) => float_bits(a.as_f32()?) == float_bits(b.as_f32()?),
                    FieldType::Base(BaseType::Double) => {
                        double_bits(a.as_f64()?) == double_bits(b.as_f64()?)
                    }
                    FieldType::Base(_) => a.as_i32()? == b.as_i32()?,
                    _ => {
                        thread
                            .try_invoke(
                                "java/util/Objects",
                                "equals(Ljava/lang/Object;Ljava/lang/Object;)Z",
                                &[a.clone(), b.clone()],
                            )
                            .await?
                            .as_i32()?
                            != 0
                    }
                };
                if !equal {
                    return Ok(Value::Int(0));
                }
            }
            Ok(Value::Int(1))
        }
    }
}

'''
s = s.replace(anchor, records + anchor, 1)
hook = '''        let result = concat_fast(&thread, &plan, &parameters).await?;
        stack.push(result)?;
        return Ok(ExecutionResult::Continue);
    }
'''
assert hook in s
s = s.replace(hook, hook + '''    if let Some(plan) = record_plan_for(current_class, &frame.class_file_arc(), method_index) {
        let parameters = stack.drain_last(plan.arg_count);
        let result = record_fast(&thread, &plan, &parameters).await?;
        stack.push(result)?;
        return Ok(ExecutionResult::Continue);
    }
''', 1)
p.write_text(s)

p = root / "ristretto_vm/src/fast_jit/indy.rs"
s = p.read_text()
imp = '''use crate::instruction::{
    check_new_target, concat_fast, concat_plan_for, invoke_method_handle_for_indy,
    resolve_call_site_for_class_file,
};'''
assert imp in s
s = s.replace(imp, '''use crate::instruction::{
    check_new_target, concat_fast, concat_plan_for, invoke_method_handle_for_indy, record_fast,
    record_plan_for, resolve_call_site_for_class_file,
};''', 1)
jit = '''                    let result = concat_fast(&thread, &plan, &parameters).await?;
                    return Ok(IndySlowOutcome::Executed { result, ret_type });
                }
'''
assert jit in s
s = s.replace(jit, jit + '''                if let Some(plan) = record_plan_for(&caller_class, &caller_cf, cp_index) {
                    let mut parameters = Vec::with_capacity(param_types.len());
                    for (ft, raw) in param_types.iter().zip(raw_args_for_async.iter().copied()) {
                        parameters.push(decode_field_bits(&gc, ft, raw as i64));
                    }
                    let result = record_fast(&thread, &plan, &parameters).await?;
                    return Ok(IndySlowOutcome::Executed { result, ret_type });
                }
''', 1)
p.write_text(s)
print("stage 2 applied")

# A conformance case for Ristretto's own suite, checked against OpenJDK by its harness.
from conformance_cases import add_case
add_case(root, "jls/modern_features", "s8_10_record_method_edges", """
[[case]]
id = "JLS.8.10.RECORD_METHOD_EDGES"
spec = ["jls8_10"]
java = "$jdk21_plus"
evidence = ["Test.java#main"]
expect = "Record equals, hashCode and toString handle every primitive type, -0.0 and NaN, null and array components, nested, empty and local records, and records of different classes, as OpenJDK does."
""")
