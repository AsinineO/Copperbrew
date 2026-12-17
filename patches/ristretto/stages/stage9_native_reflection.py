"""Stage 9 (patch 0009): native reflection checks and converts arguments as the JVM does.

`Method.invoke` and `Constructor.newInstance` reach `NativeMethodAccessorImpl.invoke0` and
`NativeConstructorAccessorImpl.newInstance0` (and their `sun/reflect` and
`DirectMethodHandleAccessor$NativeAccessor` twins) when the JDK uses its native accessors: during
start-up, and always with `-Djdk.reflect.useNativeAccessorOnly=true`. In Ristretto those accessors
are about 16 times faster than the method-handle ones, but they trusted their arguments: a wrong
argument count, a `null` or `String` for an `int`, or a `long` for an `int` reached the callee as
a broken frame and surfaced as an `InternalError`; an `int` for a `long` or `double` was not
widened; an `Integer` was accepted for a `boolean`; and loading the parameter and return types
initialized them, running their static initializers.

This makes both accessors follow the JVM (`Reflection::invoke` in HotSpot):
- the declaring class is initialized; parameter and return types are only loaded;
- the argument count must match ("wrong number of arguments");
- a primitive parameter takes an instance of its wrapper class or of one whose value widens to it
  (JLS 5.1.2), which is unboxed and widened; `null` is an `IllegalArgumentException` without a
  message, and any other value is "argument type mismatch";
- a reference parameter takes `null` or an instance of its type ("argument type mismatch");
- `newInstance0` throws `InstantiationException` for an abstract class or an interface.
"""
import sys, pathlib
root = pathlib.Path(sys.argv[1])

# --- nativeconstructoraccessorimpl.rs: shared argument conversion, and newInstance0 ---
p = root / "ristretto_intrinsics/src/jdk/internal/reflect/nativeconstructoraccessorimpl.rs"
s = p.read_text()

old_head = '''use crate::java::lang::class;
use ristretto_classfile::VersionSpecification::Between;
use ristretto_classfile::{JAVA_11, JAVA_21};
use ristretto_classloader::{Class, Object, Value};
use ristretto_macros::intrinsic_method;
use ristretto_types::Error::{self, InternalError};
use ristretto_types::Thread;
use ristretto_types::VM;
use ristretto_types::{Parameters, Result};
use std::sync::Arc;

/// Converts an object in a vector to a primitive value if it is a primitive object.
///
/// # Errors
///
/// If the object is not a primitive or cannot be converted to a primitive.
pub(crate) fn unbox_primitive(values: &mut [Value], index: usize) -> Result<()> {
    let Some(value) = values.get_mut(index) else {
        return Err(InternalError(format!("index out of bounds: {index}")));
    };
    let unboxed_value = {
        let reference = value.as_reference()?;
        let object = reference.as_object_ref()?;
        object.value("value")?
    };
    *value = unboxed_value;
    Ok(())
}
'''
new_head = '''use crate::java::lang::class;
use ristretto_classfile::VersionSpecification::Between;
use ristretto_classfile::{ClassAccessFlags, JAVA_11, JAVA_21};
use ristretto_classloader::{Class, FlatReference, Object, Value};
use ristretto_macros::intrinsic_method;
use ristretto_types::Error;
use ristretto_types::Thread;
use ristretto_types::VM;
use ristretto_types::{Assignable, JavaError, method_resolution};
use ristretto_types::{Parameters, Result};
use std::sync::Arc;

/// A primitive parameter type, or the primitive type a wrapper object holds.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Primitive {
    Boolean,
    Byte,
    Char,
    Short,
    Int,
    Long,
    Float,
    Double,
}

impl Primitive {
    /// The primitive type a primitive `Class` stands for, from its name (such as `int`).
    fn of_class(name: &str) -> Option<Self> {
        match name {
            "boolean" => Some(Self::Boolean),
            "byte" => Some(Self::Byte),
            "char" => Some(Self::Char),
            "short" => Some(Self::Short),
            "int" => Some(Self::Int),
            "long" => Some(Self::Long),
            "float" => Some(Self::Float),
            "double" => Some(Self::Double),
            _ => None,
        }
    }

    /// The primitive type an instance of a wrapper class holds, from the class name (such as
    /// `java/lang/Integer`).
    fn of_wrapper(name: &str) -> Option<Self> {
        match name {
            "java/lang/Boolean" => Some(Self::Boolean),
            "java/lang/Byte" => Some(Self::Byte),
            "java/lang/Character" => Some(Self::Char),
            "java/lang/Short" => Some(Self::Short),
            "java/lang/Integer" => Some(Self::Int),
            "java/lang/Long" => Some(Self::Long),
            "java/lang/Float" => Some(Self::Float),
            "java/lang/Double" => Some(Self::Double),
            _ => None,
        }
    }
}

/// Applies an identity or widening primitive conversion (JLS §5.1.2), the only conversions
/// reflection makes for a primitive parameter. Returns `None` for any other pair of types,
/// including every conversion to or from `boolean`.
#[expect(
    clippy::cast_precision_loss,
    reason = "int and long values round to the nearest float or double, as JLS §5.1.2 specifies"
)]
fn widen(value: Value, from: Primitive, to: Primitive) -> Option<Value> {
    use Primitive::{Byte, Char, Double, Float, Int, Long, Short};
    if from == to {
        return Some(value);
    }
    match (from, to, value) {
        (Byte, Short | Int, Value::Int(v)) | (Char | Short, Int, Value::Int(v)) => {
            Some(Value::Int(v))
        }
        (Byte | Char | Short | Int, Long, Value::Int(v)) => Some(Value::Long(i64::from(v))),
        (Byte | Char | Short | Int, Float, Value::Int(v)) => Some(Value::Float(v as f32)),
        (Byte | Char | Short | Int, Double, Value::Int(v)) => Some(Value::Double(f64::from(v))),
        (Long, Float, Value::Long(v)) => Some(Value::Float(v as f32)),
        (Long, Double, Value::Long(v)) => Some(Value::Double(v as f64)),
        (Float, Double, Value::Float(v)) => Some(Value::Double(f64::from(v))),
        _ => None,
    }
}

/// Loads the parameter types of a reflected method or constructor, without initializing them,
/// and returns them with the parameter part of its descriptor.
///
/// # Errors
///
/// If a parameter type cannot be loaded.
pub(crate) async fn parameter_classes<T: Thread + 'static>(
    thread: &T,
    parameter_types: &[Value],
) -> Result<(Vec<Arc<Class>>, String)> {
    let mut classes = Vec::with_capacity(parameter_types.len());
    let mut descriptor = String::new();
    for parameter_type in parameter_types {
        let class = class::get_class_no_init(thread, parameter_type).await?;
        descriptor.push_str(&Class::convert_to_descriptor(class.name()));
        classes.push(class);
    }
    Ok((classes, descriptor))
}

/// Checks and converts the arguments of a reflective call as the JVM's native reflection does
/// (`Reflection::invoke` in `HotSpot`). The number of arguments must match the number of
/// parameters. A primitive parameter takes an instance of its wrapper class, or of a wrapper
/// whose value widens to it, and receives the unboxed, widened value. A reference parameter takes
/// `null` or an instance of its type.
///
/// # Errors
///
/// An `IllegalArgumentException` if the arguments do not fit the parameters.
pub(crate) async fn convert_arguments<T: Thread + 'static>(
    thread: &T,
    parameter_classes: &[Arc<Class>],
    arguments: &mut [Value],
) -> Result<()> {
    if parameter_classes.len() != arguments.len() {
        return Err(
            JavaError::IllegalArgumentException("wrong number of arguments".to_string()).into(),
        );
    }
    for (parameter_class, argument) in parameter_classes.iter().zip(arguments.iter_mut()) {
        if let Some(to) = Primitive::of_class(parameter_class.name()) {
            if argument.is_null() {
                // The JVM throws this one without a message.
                let exception = thread
                    .object("java/lang/IllegalArgumentException", "", &[])
                    .await?;
                return Err(Error::Throwable(exception));
            }
            let unboxed = {
                let reference = argument.as_reference()?;
                match &*reference {
                    FlatReference::Object(object) => {
                        match Primitive::of_wrapper(object.class().name()) {
                            Some(from) => Some((from, object.value("value")?)),
                            None => None,
                        }
                    }
                    _ => None,
                }
            };
            let Some(value) = unboxed.and_then(|(from, value)| widen(value, from, to)) else {
                return Err(argument_type_mismatch());
            };
            *argument = value;
        } else if !argument.is_null() {
            let argument_class = method_resolution::receiver_class(thread, argument).await?;
            if !parameter_class
                .is_assignable_from(thread, &argument_class)
                .await?
            {
                return Err(argument_type_mismatch());
            }
        }
    }
    Ok(())
}

fn argument_type_mismatch() -> Error {
    JavaError::IllegalArgumentException("argument type mismatch".to_string()).into()
}
'''
assert s.count(old_head) == 1
s = s.replace(old_head, new_head, 1)

old_body = '''    let class = class::get_class(&thread, &class_object).await?;

    let mut descriptor = String::from("(");
    for (index, parameter_type) in parameter_types.iter().enumerate() {
        let parameter_type_class = class::get_class(&thread, parameter_type).await?;
        let class_name = parameter_type_class.name();
        let class_descriptor = Class::convert_to_descriptor(class_name);
        descriptor.push_str(class_descriptor.as_str());
        if parameter_type_class.is_primitive() {
            unbox_primitive(&mut arguments, index)?;
        }
    }
    descriptor.push_str(")V");

    let result = Value::try_from_object_async(
        thread.vm()?.garbage_collector(),
        Object::new_in_async(thread.vm()?.garbage_collector(), class.clone()).await?,
    )
    .await?;
    let constructor = class.try_get_method("<init>", &descriptor)?;
    arguments.insert(0, result.clone());
'''
new_body = '''    // Like the JVM, initialize the declaring class (getting it does) but not the parameter types.
    let class = class::get_class(&thread, &class_object).await?;
    let (parameter_classes, parameter_descriptor) =
        parameter_classes(thread.as_ref(), &parameter_types).await?;
    let descriptor = ["(", &parameter_descriptor, ")V"].concat();
    let constructor = class.try_get_method("<init>", &descriptor)?;

    // `Constructor.newInstance` turns these away before calling here; the JVM checks again.
    if class.is_interface()
        || class
            .class_file()
            .access_flags
            .contains(ClassAccessFlags::ABSTRACT)
    {
        let name = thread
            .intern_string(&class.name().replace('/', "."))
            .await?;
        let exception = thread
            .object(
                "java/lang/InstantiationException",
                "Ljava/lang/String;",
                &[name],
            )
            .await?;
        return Err(Error::Throwable(exception));
    }

    let result = Value::try_from_object_async(
        thread.vm()?.garbage_collector(),
        Object::new_in_async(thread.vm()?.garbage_collector(), class.clone()).await?,
    )
    .await?;
    convert_arguments(thread.as_ref(), &parameter_classes, &mut arguments).await?;
    arguments.insert(0, result.clone());
'''
assert s.count(old_body) == 1
s = s.replace(old_body, new_body, 1)

old_tests = '''    #[tokio::test]
    async fn test_new_instance_0() -> Result<()> {
        new_instance_test(new_instance_0).await
    }
'''
new_tests = '''    #[tokio::test]
    async fn test_new_instance_0() -> Result<()> {
        new_instance_test(new_instance_0).await
    }

    fn same(value: Option<Value>, expected: &Value) -> bool {
        match (value, expected) {
            (Some(Value::Int(left)), Value::Int(right)) => left == *right,
            (Some(Value::Long(left)), Value::Long(right)) => left == *right,
            (Some(Value::Float(left)), Value::Float(right)) => left.to_bits() == right.to_bits(),
            (Some(Value::Double(left)), Value::Double(right)) => left.to_bits() == right.to_bits(),
            _ => false,
        }
    }

    #[test]
    fn test_widen() {
        use Primitive::{Boolean, Byte, Char, Double, Float, Int, Long, Short};
        assert!(same(widen(Value::Int(-3), Byte, Short), &Value::Int(-3)));
        assert!(same(widen(Value::Int(-3), Byte, Int), &Value::Int(-3)));
        assert!(same(widen(Value::Int(65), Char, Int), &Value::Int(65)));
        assert!(same(widen(Value::Int(65), Char, Long), &Value::Long(65)));
        assert!(same(widen(Value::Int(7), Int, Int), &Value::Int(7)));
        assert!(same(widen(Value::Int(7), Int, Double), &Value::Double(7.0)));
        assert!(same(
            widen(Value::Int(16_777_217), Int, Float),
            &Value::Float(16_777_216.0)
        ));
        assert!(same(
            widen(Value::Long(1 << 40), Long, Float),
            &Value::Float(1_099_511_627_776.0)
        ));
        assert!(same(widen(Value::Long(3), Long, Double), &Value::Double(3.0)));
        assert!(same(widen(Value::Float(0.5), Float, Double), &Value::Double(0.5)));
        assert!(same(widen(Value::Int(1), Boolean, Boolean), &Value::Int(1)));
        assert!(widen(Value::Long(1), Long, Int).is_none());
        assert!(widen(Value::Int(1), Int, Short).is_none());
        assert!(widen(Value::Int(1), Char, Short).is_none());
        assert!(widen(Value::Int(1), Short, Char).is_none());
        assert!(widen(Value::Int(1), Byte, Char).is_none());
        assert!(widen(Value::Int(1), Int, Boolean).is_none());
        assert!(widen(Value::Int(1), Boolean, Int).is_none());
        assert!(widen(Value::Double(1.0), Double, Float).is_none());
    }

    #[test]
    fn test_primitive_names() {
        assert_eq!(Primitive::of_class("int"), Some(Primitive::Int));
        assert_eq!(Primitive::of_class("void"), None);
        assert_eq!(Primitive::of_class("java/lang/Integer"), None);
        assert_eq!(Primitive::of_wrapper("java/lang/Character"), Some(Primitive::Char));
        assert_eq!(Primitive::of_wrapper("java/lang/Number"), None);
        assert_eq!(Primitive::of_wrapper("char"), None);
    }
'''
assert s.count(old_tests) == 1
s = s.replace(old_tests, new_tests, 1)
p.write_text(s)

# --- nativemethodaccessorimpl.rs: invoke0 ---
p = root / "ristretto_intrinsics/src/jdk/internal/reflect/nativemethodaccessorimpl.rs"
s = p.read_text()
old_use = "use crate::jdk::internal::reflect::nativeconstructoraccessorimpl::unbox_primitive;\n"
new_use = ("use crate::jdk::internal::reflect::nativeconstructoraccessorimpl::{\n"
           "    convert_arguments, parameter_classes,\n};\n")
assert s.count(old_use) == 1
s = s.replace(old_use, new_use, 1)

old_params = '''    let class = class::get_class(&thread, &class_object).await?;
    let access_flags = MethodAccessFlags::from_bits_truncate(u16::try_from(modifiers)?);

    let mut method_parameters = String::new();
    for (index, parameter_type) in parameter_types.iter().enumerate() {
        let parameter_type_class = class::get_class(&thread, parameter_type).await?;
        let descriptor = Class::convert_to_descriptor(parameter_type_class.name());
        method_parameters.push_str(&descriptor);
        if parameter_type_class.is_primitive() && index < arguments.len() {
            unbox_primitive(&mut arguments, index)?;
        }
    }

    let return_type_class = class::get_class(&thread, &return_type).await?;
'''
new_params = '''    // Like the JVM, initialize the declaring class (getting it does) but not the parameter and
    // return types.
    let class = class::get_class(&thread, &class_object).await?;
    let access_flags = MethodAccessFlags::from_bits_truncate(u16::try_from(modifiers)?);
    let (parameter_classes, method_parameters) =
        parameter_classes(thread.as_ref(), &parameter_types).await?;

    let return_type_class = class::get_class_no_init(&thread, &return_type).await?;
'''
assert s.count(old_params) == 1
s = s.replace(old_params, new_params, 1)

old_static = '''    let target = if access_flags.contains(MethodAccessFlags::STATIC) {
        resolved
    } else {'''
new_static = '''    let target = if access_flags.contains(MethodAccessFlags::STATIC) {
        convert_arguments(thread.as_ref(), &parameter_classes, &mut arguments).await?;
        resolved
    } else {'''
assert s.count(old_static) == 1
s = s.replace(old_static, new_static, 1)

old_receiver = '''            return Err(JavaError::IllegalArgumentException(
                "object is not an instance of declaring class".to_string(),
            )
            .into());
        }
        let owner = resolved.declaring_class.name();'''
new_receiver = '''            return Err(JavaError::IllegalArgumentException(
                "object is not an instance of declaring class".to_string(),
            )
            .into());
        }
        convert_arguments(thread.as_ref(), &parameter_classes, &mut arguments).await?;
        let owner = resolved.declaring_class.name();'''
assert s.count(old_receiver) == 1
s = s.replace(old_receiver, new_receiver, 1)
p.write_text(s)
print("stage 9 applied")

# A conformance case for Ristretto's own suite, checked against OpenJDK by its harness.
from conformance_cases import add_case
add_case(root, "api/reflect/reflection", "native_accessor_arguments", """
[[case]]
id = "API.REFLECT.NATIVE_ACCESSOR_ARGUMENTS"
spec = ["reflect"]
java = "$jdk21_plus"
jvm_args = ["-Djdk.reflect.useNativeAccessorOnly=true"]
evidence = ["Test.java#main"]
expect = "With native accessors, Method.invoke and Constructor.newInstance check the argument count and receiver, unbox with widening conversions only, reject null primitives and mismatched references, and initialize only the declaring class, as HotSpot does."
""")
