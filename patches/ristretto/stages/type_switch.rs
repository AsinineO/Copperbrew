//! Native linking of pattern-matching `switch` call sites.
//!
//! javac compiles a `switch` with type patterns, `case null` or guards into an `invokedynamic`
//! whose bootstrap method is `SwitchBootstraps.typeSwitch`, and such a `switch` over an enum type
//! into one whose bootstrap method is `SwitchBootstraps.enumSwitch`. The call site takes the
//! selector and a restart index and returns the index of the first label, from the restart index
//! on, that the selector matches: -1 for `null`, the number of labels when none matches. The JDK
//! builds it as a chain of method handles (JDK 21) or as a generated class reached through one
//! (JDK 22 and later). Ristretto interprets method handles slowly, so this module reads the labels
//! once and matches them directly, by the JDK's rules:
//!
//! - a `Class` label matches an instance of the class; from JDK 23, a label equal to the
//!   selector's static type matches any selector;
//! - a `String` label matches an equal string; JDK 21 asks the selector's own `equals`, later JDKs
//!   `String.equals`;
//! - an `Integer` label matches a `Number` whose `intValue()`, or a `Character` whose value,
//!   equals it;
//! - a qualified enum constant (`case Color.RED`, a dynamic constant javac builds with
//!   `ConstantBootstraps.invoke` and `EnumDesc.of`) matches the constant of that name of an enum
//!   whose declaring class is that class;
//! - an `enumSwitch` label is the name of one of the enum's constants, or the enum class itself.
//!
//! Call sites with other labels (the primitive-type labels of the primitive patterns preview, or
//! dynamic constants of another shape) keep the JDK's path, which also reports any error in a call
//! site. `RISTRETTO_NO_SWITCH_FAST_PATH=1` turns this off.

use super::invokedynamic::{
    PlanMap, bootstrap_target, get_bootstrap_method_attribute,
    get_bootstrap_method_attribute_name_and_type, java_string_utf16, new_java_string,
    switched_off,
};
use crate::Error::{InternalError, Throwable};
use crate::Result;
use crate::thread::Thread;
use ristretto_classfile::{
    BaseType, ClassAccessFlags, ClassFile, Constant, ConstantPool, FieldType, JavaStr,
    ReferenceKind,
};
use ristretto_classloader::{Class, Value};
use ristretto_types::Assignable;
use ristretto_types::method_resolution::receiver_class;
use std::sync::{Arc, OnceLock};
use tracing::debug;

/// One `case` label of a pattern-matching `switch`.
#[derive(Debug)]
enum SwitchLabel {
    /// Matches an instance of the class.
    Instance(Arc<Class>),
    /// Matches every selector: a class label equal to the selector's static type (JDK 23 and
    /// later), or an `enumSwitch` label naming the enum class.
    Any,
    /// Matches a string with these UTF-16 code units.
    Text(Vec<u16>),
    /// Matches a `Number` whose `intValue()`, or a `Character` whose value, is this.
    Integer(i32),
    /// Matches the enum constant with this name.
    EnumConstant(Vec<u16>),
    /// Matches the constant with this name of an enum declared by this class.
    QualifiedEnum { class: Arc<Class>, name: Vec<u16> },
}

/// A linked `typeSwitch` or `enumSwitch` call site.
#[derive(Debug)]
pub(crate) struct SwitchPlan {
    labels: Vec<SwitchLabel>,
    /// JDK 21 compares a string label through the selector's own `equals`.
    selector_equals: bool,
}

static SWITCH_PLANS: OnceLock<PlanMap<SwitchPlan>> = OnceLock::new();
static SWITCH_OFF: OnceLock<bool> = OnceLock::new();

/// The plan for a `SwitchBootstraps` call site, read on first use, or `None` to take the JDK's
/// path.
pub(crate) async fn switch_plan_for(
    thread: &Arc<Thread>,
    class: &Arc<Class>,
    class_file: &Arc<ClassFile<'static>>,
    method_index: u16,
) -> Option<Arc<SwitchPlan>> {
    if switched_off(&SWITCH_OFF, "RISTRETTO_NO_SWITCH_FAST_PATH") {
        return None;
    }
    let key = (Arc::as_ptr(class) as usize, method_index);
    let plans = SWITCH_PLANS.get_or_init(Default::default);
    let cached = {
        let plans = plans.lock().ok()?;
        plans.get(&key).and_then(|(owner, plan)| {
            owner
                .upgrade()
                .filter(|owner| Arc::ptr_eq(owner, class))
                .map(|_| plan.clone())
        })
    };
    if let Some(plan) = cached {
        return plan;
    }
    let plan = match build_switch_plan(thread, class, class_file, method_index).await {
        Ok(plan) => plan.map(Arc::new),
        Err(error) => {
            debug!(
                "switch call site {}#{method_index} keeps the JDK path: {error}",
                class.name()
            );
            None
        }
    };
    let mut plans = plans.lock().ok()?;
    let entry = plans
        .entry(key)
        .or_insert_with(|| (Arc::downgrade(class), plan.clone()));
    if !entry.0.upgrade().is_some_and(|owner| Arc::ptr_eq(&owner, class)) {
        *entry = (Arc::downgrade(class), plan);
    }
    entry.1.clone()
}

/// Reads a `SwitchBootstraps` call site's labels. `Ok(None)` leaves the call site to the JDK.
async fn build_switch_plan(
    thread: &Arc<Thread>,
    caller: &Arc<Class>,
    class_file: &ClassFile<'static>,
    method_index: u16,
) -> Result<Option<SwitchPlan>> {
    let Some((bootstrap, bootstrap_name, _, arg_types)) = bootstrap_target(
        caller,
        class_file,
        method_index,
        "java/lang/runtime/SwitchBootstraps",
    )?
    else {
        return Ok(None);
    };
    let enum_switch = match bootstrap_name.as_str() {
        "typeSwitch" => false,
        "enumSwitch" => true,
        _ => return Ok(None),
    };
    // Before Java 21 these bootstraps were a preview API.
    let java_version = thread.vm()?.java_major_version();
    if java_version < 21 {
        return Ok(None);
    }
    // The call site's type must be (selector, restart index) -> int.
    let [FieldType::Object(selector_type), FieldType::Base(BaseType::Int)] = arg_types.as_slice()
    else {
        return Ok(None);
    };
    if !returns_int(class_file, method_index)? {
        return Ok(None);
    }
    let selector_class = thread
        .load_referenced_class(caller, selector_type)
        .await?;
    if enum_switch && !is_enum(&selector_class)? {
        return Ok(None);
    }

    let constant_pool = &class_file.constant_pool;
    let mut labels = Vec::with_capacity(bootstrap.arguments.len());
    for &index in &bootstrap.arguments {
        let label = match constant_pool.try_get(index)? {
            Constant::Class(name_index) => {
                let name = constant_pool.try_get_utf8(*name_index)?;
                let class = thread.load_referenced_class(caller, name).await?;
                if Arc::ptr_eq(&class, &selector_class) && (enum_switch || java_version >= 23) {
                    SwitchLabel::Any
                } else if enum_switch {
                    // An enumSwitch class label must be the enum class.
                    return Ok(None);
                } else {
                    SwitchLabel::Instance(class)
                }
            }
            Constant::String(utf8_index) => {
                let units = constant_pool.try_get_utf8(*utf8_index)?.to_utf16()?;
                if enum_switch {
                    SwitchLabel::EnumConstant(units)
                } else {
                    SwitchLabel::Text(units)
                }
            }
            Constant::Integer(value) if !enum_switch => SwitchLabel::Integer(*value),
            Constant::Dynamic { .. } if !enum_switch => {
                let Some((binary_name, name)) = qualified_enum_label(caller, class_file, index)?
                else {
                    return Ok(None);
                };
                let internal_name = binary_name.replace('.', "/");
                let class = thread
                    .load_referenced_class(caller, &JavaStr::cow_from_str(&internal_name))
                    .await?;
                if !is_enum(&class)? {
                    return Ok(None);
                }
                SwitchLabel::QualifiedEnum { class, name }
            }
            _ => return Ok(None),
        };
        labels.push(label);
    }
    Ok(Some(SwitchPlan {
        labels,
        selector_equals: java_version < 22,
    }))
}

/// Whether the `invokedynamic` at `method_index` returns an `int`.
fn returns_int(class_file: &ClassFile<'static>, method_index: u16) -> Result<bool> {
    let constant_pool = &class_file.constant_pool;
    let (_, name_and_type_index) =
        get_bootstrap_method_attribute_name_and_type(constant_pool, method_index)?;
    let (_, descriptor_index) = constant_pool.try_get_name_and_type(name_and_type_index)?;
    let (_, return_type) =
        FieldType::parse_method_descriptor(constant_pool.try_get_utf8(*descriptor_index)?)?;
    Ok(matches!(return_type, Some(FieldType::Base(BaseType::Int))))
}

/// A qualified enum constant label: javac writes `case Color.RED` as the dynamic constant
/// `ConstantBootstraps.invoke(EnumDesc.of, ConstantBootstraps.invoke(ClassDesc.of, "pkg.Color"),
/// "RED")`. Returns the class's binary name and the constant's name, or `None` for any other
/// dynamic constant.
fn qualified_enum_label(
    class: &Class,
    class_file: &ClassFile<'static>,
    index: u16,
) -> Result<Option<(String, Vec<u16>)>> {
    let constant_pool = &class_file.constant_pool;
    let Some(arguments) =
        constant_bootstraps_invoke(class, class_file, index, "java/lang/Enum$EnumDesc", "of")?
    else {
        return Ok(None);
    };
    let [_, class_desc, name] = arguments.as_slice() else {
        return Ok(None);
    };
    let Some(class_arguments) = constant_bootstraps_invoke(
        class,
        class_file,
        *class_desc,
        "java/lang/constant/ClassDesc",
        "of",
    )?
    else {
        return Ok(None);
    };
    let [_, binary_name] = class_arguments.as_slice() else {
        return Ok(None);
    };
    let (Constant::String(binary_name), Constant::String(name)) = (
        constant_pool.try_get(*binary_name)?,
        constant_pool.try_get(*name)?,
    ) else {
        return Ok(None);
    };
    Ok(Some((
        constant_pool.try_get_utf8(*binary_name)?.to_rust_string(),
        constant_pool.try_get_utf8(*name)?.to_utf16()?,
    )))
}

/// The static arguments of a dynamic constant made by `ConstantBootstraps.invoke` with a static
/// method handle on `owner.name` as its first argument, or `None` for any other constant.
fn constant_bootstraps_invoke(
    class: &Class,
    class_file: &ClassFile<'static>,
    index: u16,
    owner: &str,
    name: &str,
) -> Result<Option<Vec<u16>>> {
    let constant_pool = &class_file.constant_pool;
    let Constant::Dynamic {
        bootstrap_method_attr_index,
        ..
    } = constant_pool.try_get(index)?
    else {
        return Ok(None);
    };
    let bootstrap = get_bootstrap_method_attribute(class, class_file, *bootstrap_method_attr_index)?;
    let invoke = is_static_method(
        constant_pool,
        bootstrap.bootstrap_method_ref,
        "java/lang/invoke/ConstantBootstraps",
        "invoke",
    )?;
    let Some(&first) = bootstrap.arguments.first() else {
        return Ok(None);
    };
    if !invoke || !is_static_method(constant_pool, first, owner, name)? {
        return Ok(None);
    }
    Ok(Some(bootstrap.arguments))
}

/// Whether the method handle constant at `index` invokes the static method `owner.name`.
fn is_static_method(
    constant_pool: &ConstantPool<'_>,
    index: u16,
    owner: &str,
    name: &str,
) -> Result<bool> {
    let Constant::MethodHandle {
        reference_kind: ReferenceKind::InvokeStatic,
        reference_index,
    } = constant_pool.try_get(index)?
    else {
        return Ok(false);
    };
    let (class_index, name_and_type_index) = match constant_pool.try_get(*reference_index)? {
        Constant::MethodRef {
            class_index,
            name_and_type_index,
        }
        | Constant::InterfaceMethodRef {
            class_index,
            name_and_type_index,
        } => (*class_index, *name_and_type_index),
        _ => return Ok(false),
    };
    let (name_index, _) = constant_pool.try_get_name_and_type(name_and_type_index)?;
    Ok(constant_pool.try_get_class(class_index)? == owner
        && constant_pool.try_get_utf8(*name_index)? == name)
}

/// `Class.isEnum()`: an enum class whose superclass is `java.lang.Enum`.
fn is_enum(class: &Class) -> Result<bool> {
    if !class
        .class_file()
        .access_flags
        .contains(ClassAccessFlags::ENUM)
    {
        return Ok(false);
    }
    Ok(class
        .parent()?
        .is_some_and(|parent| parent.name() == "java/lang/Enum"))
}

/// Runs a switch call site on its two arguments, the selector and the restart index: the index of
/// the first label, from the restart index on, that the selector matches; -1 for `null`; the
/// number of labels when none matches.
pub(crate) async fn switch_fast(
    thread: &Arc<Thread>,
    plan: &SwitchPlan,
    arguments: &[Value],
) -> Result<Value> {
    let (Some(selector), Some(restart)) = (arguments.first(), arguments.get(1)) else {
        return Err(InternalError(
            "a switch call site takes a selector and a restart index".to_string(),
        ));
    };
    let restart = restart.as_i32()?;
    let count = plan.labels.len();
    // The JDK's call site starts with Objects.checkIndex(restart, labels + 1).
    let Some(start) = usize::try_from(restart)
        .ok()
        .filter(|start| *start <= count)
    else {
        let message = format!("Index {restart} out of bounds for length {}", count + 1);
        let message = new_java_string(thread, message.encode_utf16().collect()).await?;
        let exception = thread
            .object(
                "java/lang/IndexOutOfBoundsException",
                "Ljava/lang/String;",
                &[message],
            )
            .await?;
        return Err(Throwable(exception));
    };
    if selector.is_null() {
        return Ok(Value::Int(-1));
    }
    let selector_class = receiver_class(&**thread, selector).await?;
    for (index, label) in plan.labels.iter().enumerate().skip(start) {
        if label_matches(thread, plan, label, selector, &selector_class).await? {
            return Ok(Value::Int(i32::try_from(index)?));
        }
    }
    Ok(Value::Int(i32::try_from(count)?))
}

async fn label_matches(
    thread: &Arc<Thread>,
    plan: &SwitchPlan,
    label: &SwitchLabel,
    selector: &Value,
    selector_class: &Arc<Class>,
) -> Result<bool> {
    match label {
        SwitchLabel::Any => Ok(true),
        SwitchLabel::Instance(class) => class.is_assignable_from(&**thread, selector_class).await,
        SwitchLabel::Text(units) => {
            if selector_class.name() == "java/lang/String" {
                return Ok(java_string_utf16(selector)? == *units);
            }
            if !plan.selector_equals {
                return Ok(false);
            }
            // JDK 21: Objects.equals(selector, label), with the label interned as a constant is.
            let label = new_java_string(thread, units.clone()).await?;
            let label = thread
                .try_invoke("java/lang/String", "intern()Ljava/lang/String;", &[label])
                .await?;
            let equal = thread
                .try_invoke(
                    "java/lang/Object",
                    "equals(Ljava/lang/Object;)Z",
                    &[selector.clone(), label],
                )
                .await?;
            Ok(equal.as_i32()? != 0)
        }
        SwitchLabel::Integer(expected) => {
            Ok(int_value(thread, selector, selector_class).await? == Some(*expected))
        }
        SwitchLabel::EnumConstant(name) => enum_name_is(thread, selector, name).await,
        SwitchLabel::QualifiedEnum { class, name } => {
            // Enum.getDeclaringClass(): the class itself, or for a constant with a body, its
            // superclass.
            let declaring_class = match selector_class.parent()? {
                Some(parent) if parent.name() == "java/lang/Enum" => selector_class.clone(),
                Some(parent) => parent,
                None => return Ok(false),
            };
            if !Arc::ptr_eq(&declaring_class, class) {
                return Ok(false);
            }
            enum_name_is(thread, selector, name).await
        }
    }
}

/// Whether an enum constant's `name` is `name`. Read from `java.lang.Enum`'s own field: an enum
/// may declare a field of the same name.
async fn enum_name_is(thread: &Arc<Thread>, selector: &Value, name: &[u16]) -> Result<bool> {
    let enum_class = thread.class("java/lang/Enum").await?;
    let constant_name = selector
        .as_object_ref()?
        .value_in_class(&enum_class, "name")?;
    Ok(!constant_name.is_null() && java_string_utf16(&constant_name)? == name)
}

/// `Number.intValue()` of a `Number`, or the value of a `Character`; `None` for anything else.
#[expect(
    clippy::cast_possible_truncation,
    reason = "Number.intValue() narrows long, float and double values as Java's casts do"
)]
async fn int_value(
    thread: &Arc<Thread>,
    selector: &Value,
    selector_class: &Arc<Class>,
) -> Result<Option<i32>> {
    let value = || -> ristretto_classloader::Result<Value> { selector.as_object_ref()?.value("value") };
    match selector_class.name() {
        "java/lang/Integer" | "java/lang/Short" | "java/lang/Byte" | "java/lang/Character" => {
            Ok(Some(value()?.as_i32()?))
        }
        "java/lang/Long" => Ok(Some(value()?.as_i64()? as i32)),
        // Rust's float-to-int casts saturate and turn NaN into 0, as Java's do.
        "java/lang/Float" => Ok(Some(value()?.as_f32()? as i32)),
        "java/lang/Double" => Ok(Some(value()?.as_f64()? as i32)),
        _ => {
            let number = thread.class("java/lang/Number").await?;
            if !number.is_assignable_from(&**thread, selector_class).await? {
                return Ok(None);
            }
            let value = thread
                .try_invoke("java/lang/Number", "intValue()I", std::slice::from_ref(selector))
                .await?;
            Ok(Some(value.as_i32()?))
        }
    }
}
