//! `LambdaMetafactory.metafactory` call sites, linked without running the JDK's lambda factory.
//!
//! javac compiles each lambda and method reference into an `invokedynamic` instruction whose
//! bootstrap method is `LambdaMetafactory.metafactory`. The JDK links such a call site by running
//! `InnerClassLambdaMetafactory`, which writes a small class with its bytecode writer, defines it,
//! and builds method handles around it. Interpreted, that costs about ten million instructions per
//! call site, and a modded game has tens of thousands of call sites.
//!
//! Everything in that class follows from constants in the caller's class file, so this module
//! writes the same class directly: final and synthetic, named `<caller>$$Lambda`, implementing the
//! functional interface, with one private final field per captured value, a private constructor
//! that stores them, and a public method that converts its arguments, calls the target and converts
//! the result by the JDK's rules (`TypeConvertingMethodAdapter`). The class is defined as the JDK
//! defines its own: a hidden nestmate of the caller, through `MethodHandles.Lookup.defineHiddenClass`
//! with `NESTMATE` and `STRONG`. A call site that captures nothing returns one shared instance, as
//! in the JDK; the class holds it in a `LAMBDA_INSTANCE$` field, the shape the JDK itself uses when
//! eager initialization is off.
//!
//! Call sites the JDK treats specially keep the JDK's path: `altMetafactory` (serializable lambdas,
//! marker interfaces, bridges), `invokespecial` targets, protected targets in another class, hidden
//! callers and targets, and interfaces that extend `Serializable`. So does a call site this module
//! cannot read as expected, and the JDK then reports any error as it normally would.
//! `RISTRETTO_NO_LAMBDA_FAST_PATH=1` turns the path off.

use super::invokedynamic::{
    PlanMap, bootstrap_target, get_bootstrap_method_attribute_name_and_type, switched_off,
};
use super::method_resolver::resolve_method_ref_for_class_file;
use crate::JavaObject;
use crate::Result;
use crate::method_ref_cache::InvokeKind;
use crate::thread::Thread;
use ristretto_classfile::attributes::{Attribute, Instruction};
use ristretto_classfile::{
    BaseType, ClassAccessFlags, ClassFile, ConstantPool, FieldAccessFlags, FieldType, JavaString,
    MethodAccessFlags, ReferenceKind, Version,
};
use ristretto_classloader::{Class, Method, Object, ObjectArray, Reference, Value};
use ristretto_types::Assignable;
use std::collections::HashSet;
use std::sync::{Arc, Mutex, OnceLock};
use tracing::debug;

const LAMBDA_INSTANCE: &str = "LAMBDA_INSTANCE$";
const OBJECT: &str = "java/lang/Object";
const LOOKUP: &str = "java/lang/invoke/MethodHandles$Lookup";
const CLASS_OPTION: &str = "java/lang/invoke/MethodHandles$Lookup$ClassOption";

/// A linked lambda call site.
pub(crate) struct LambdaPlan {
    /// The class written for the call site.
    class: Arc<Class>,
    /// Its constructor, which takes the captured values.
    constructor: Arc<Method>,
    /// The captured values' types: the call site's argument types.
    pub(crate) captured: Vec<FieldType>,
}

impl LambdaPlan {
    /// Whether the call site captures nothing, and so always returns its one instance.
    pub(crate) fn is_constant(&self) -> bool {
        self.captured.is_empty()
    }

    /// The one instance of a call site that captures nothing.
    pub(crate) fn instance(&self) -> Result<Value> {
        Ok(self.class.static_value(LAMBDA_INSTANCE)?)
    }

    pub(crate) fn class(&self) -> &Arc<Class> {
        &self.class
    }

    pub(crate) fn constructor(&self) -> &Arc<Method> {
        &self.constructor
    }
}

static LAMBDA_PLANS: OnceLock<PlanMap<LambdaPlan>> = OnceLock::new();
static LAMBDA_OFF: OnceLock<bool> = OnceLock::new();
/// Threads that are writing and defining a lambda class right now.
static LAMBDA_BUILDING: OnceLock<Mutex<HashSet<usize>>> = OnceLock::new();

/// Marks a thread as building a lambda class until dropped, so the mark is cleared on every path
/// out, errors included.
struct BuildingGuard(usize);

impl BuildingGuard {
    /// `None` if the thread is already building one. Defining the class runs JDK code
    /// (`Lookup.defineHiddenClass`), and in JDK 22 and later that code reads the class with the
    /// JDK's class-file API, whose own static initializers contain lambdas. Linking those through
    /// this fast path again would define another class, which reads it again, without end: the
    /// JDK's path handles them, as it does in the JVM, where a class being initialized by the
    /// current thread is used as it stands.
    fn enter(thread: &Arc<Thread>) -> Option<Self> {
        let key = Arc::as_ptr(thread) as usize;
        let building = LAMBDA_BUILDING.get_or_init(Default::default);
        // The lock is released before a guard exists: dropping a guard takes it again.
        let entered = building.lock().ok()?.insert(key);
        entered.then(|| Self(key))
    }
}

impl Drop for BuildingGuard {
    fn drop(&mut self) {
        if let Some(building) = LAMBDA_BUILDING.get()
            && let Ok(mut building) = building.lock()
        {
            building.remove(&self.0);
        }
    }
}

/// The plan for a `LambdaMetafactory.metafactory` call site, linking it on first use, or `None` to
/// take the JDK's path.
pub(crate) async fn lambda_plan_for(
    thread: &Arc<Thread>,
    class: &Arc<Class>,
    class_file: &Arc<ClassFile<'static>>,
    method_index: u16,
) -> Option<Arc<LambdaPlan>> {
    if switched_off(&LAMBDA_OFF, "RISTRETTO_NO_LAMBDA_FAST_PATH") {
        return None;
    }
    let key = (Arc::as_ptr(class) as usize, method_index);
    let plans = LAMBDA_PLANS.get_or_init(Default::default);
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
    // A call site reached while this thread builds another lambda's class takes the JDK's path,
    // and its plan is not stored, so a later call can still link it here.
    let _building = BuildingGuard::enter(thread)?;
    let plan = match build_lambda_plan(thread, class, class_file, method_index).await {
        Ok(plan) => plan.map(Arc::new),
        Err(error) => {
            debug!(
                "lambda call site {}#{method_index} keeps the JDK path: {error}",
                class.name()
            );
            None
        }
    };
    // When two threads link the same call site at once, the first plan stored wins, as the first
    // call site installed does in the JVM.
    let mut plans = plans.lock().ok()?;
    let entry = plans
        .entry(key)
        .or_insert_with(|| (Arc::downgrade(class), plan.clone()));
    if !entry.0.upgrade().is_some_and(|owner| Arc::ptr_eq(&owner, class)) {
        *entry = (Arc::downgrade(class), plan);
    }
    entry.1.clone()
}

/// A new instance for a call site that captures values, or the shared one for one that does not.
pub(crate) async fn lambda_fast(
    thread: &Arc<Thread>,
    plan: &LambdaPlan,
    captured: Vec<Value>,
) -> Result<Value> {
    if plan.is_constant() {
        return plan.instance();
    }
    let gc = thread.vm()?.garbage_collector().clone();
    let instance = Object::new_in_async(&gc, plan.class.clone()).await?;
    let object = Value::try_from_object_async(&gc, instance).await?;
    let mut parameters = Vec::with_capacity(captured.len() + 1);
    parameters.push(object.clone());
    parameters.extend(captured);
    Box::pin(thread.execute(&plan.class, &plan.constructor, &parameters)).await?;
    Ok(object)
}

/// Reads the call site, writes and defines its class. `Ok(None)` leaves the call site to the JDK.
#[expect(clippy::too_many_lines)]
async fn build_lambda_plan(
    thread: &Arc<Thread>,
    caller: &Arc<Class>,
    class_file: &Arc<ClassFile<'static>>,
    method_index: u16,
) -> Result<Option<LambdaPlan>> {
    let Some((bootstrap, bootstrap_name, interface_method, captured)) = bootstrap_target(
        caller,
        class_file,
        method_index,
        "java/lang/invoke/LambdaMetafactory",
    )?
    else {
        return Ok(None);
    };
    // Hidden classes arrived in Java 15 (class file version 59).
    let version = *thread.vm()?.java_class_file_version();
    if bootstrap_name != "metafactory"
        || bootstrap.arguments.len() != 3
        || caller.is_hidden()
        || version.major() < 59
    {
        return Ok(None);
    }
    let constant_pool = &class_file.constant_pool;
    let (_, name_and_type) =
        get_bootstrap_method_attribute_name_and_type(constant_pool, method_index)?;
    let (_, site_descriptor) = constant_pool.try_get_name_and_type(name_and_type)?;
    let (_, Some(FieldType::Object(interface))) =
        FieldType::parse_method_descriptor(constant_pool.try_get_utf8(*site_descriptor)?)?
    else {
        return Ok(None);
    };
    let interface = interface.to_rust_string();

    let [interface_type, implementation, dynamic_type] = bootstrap.arguments.as_slice() else {
        return Ok(None);
    };
    let interface_descriptor =
        constant_pool.try_get_utf8(*constant_pool.try_get_method_type(*interface_type)?)?;
    let (interface_params, interface_return) =
        FieldType::parse_method_descriptor(interface_descriptor)?;
    let interface_descriptor = interface_descriptor.to_str_lossy().to_string();
    let (dynamic_params, _) = FieldType::parse_method_descriptor(
        constant_pool.try_get_utf8(*constant_pool.try_get_method_type(*dynamic_type)?)?,
    )?;

    let (kind, reference) = constant_pool.try_get_method_handle(*implementation)?;
    let (kind, reference) = (*kind, *reference);
    let (class_index, target_name_and_type, interface_ref) =
        if let Ok((class_index, name_and_type)) = constant_pool.try_get_method_ref(reference) {
            (*class_index, *name_and_type, false)
        } else {
            let (class_index, name_and_type) =
                constant_pool.try_get_interface_method_ref(reference)?;
            (*class_index, *name_and_type, true)
        };
    let invoke_kind = match (kind, interface_ref) {
        (ReferenceKind::InvokeStatic, _) => InvokeKind::Static,
        (ReferenceKind::InvokeVirtual, false) => InvokeKind::Virtual,
        (ReferenceKind::InvokeInterface, true) => InvokeKind::Interface,
        (ReferenceKind::NewInvokeSpecial, false) => InvokeKind::Special,
        // `invokespecial` targets: the JDK calls them through a method handle.
        _ => return Ok(None),
    };
    let owner = constant_pool.try_get_class(class_index)?.to_str_lossy().to_string();
    let (target_name, target_descriptor) = {
        let (name, descriptor) = constant_pool.try_get_name_and_type(target_name_and_type)?;
        (
            constant_pool.try_get_utf8(*name)?.to_str_lossy().to_string(),
            constant_pool.try_get_utf8(*descriptor)?,
        )
    };
    let constructs = matches!(kind, ReferenceKind::NewInvokeSpecial);
    if owner.starts_with('[') || constructs != (target_name == "<init>") {
        return Ok(None);
    }
    let (target_params, target_return) = FieldType::parse_method_descriptor(target_descriptor)?;
    let target_descriptor = target_descriptor.to_str_lossy().to_string();

    // Resolve the target as a call in the caller would. The JDK calls protected methods of other
    // classes and methods of hidden classes through a method handle; leave those to it.
    let resolved =
        resolve_method_ref_for_class_file(thread, caller, Some(class_file), reference, invoke_kind)
            .await?;
    if resolved.declaring_class.is_hidden()
        || (resolved
            .method
            .access_flags()
            .contains(MethodAccessFlags::PROTECTED)
            && !Arc::ptr_eq(&resolved.declaring_class, caller))
    {
        return Ok(None);
    }

    // The target's type as a method handle sees it: the receiver first for instance methods, and
    // the new object as the result for constructors.
    let owner_type = FieldType::Object(JavaString::from(owner.as_str()));
    let mut implementation_params = Vec::with_capacity(target_params.len() + 1);
    if matches!(
        kind,
        ReferenceKind::InvokeVirtual | ReferenceKind::InvokeInterface
    ) {
        implementation_params.push(owner_type.clone());
    }
    implementation_params.extend(target_params);
    let implementation_return = if constructs {
        Some(owner_type)
    } else {
        target_return
    };
    if captured.len() + interface_params.len() != implementation_params.len()
        || dynamic_params.len() != interface_params.len()
        || (interface_return.is_some() && implementation_return.is_none())
    {
        return Ok(None);
    }

    let shape = LambdaShape {
        caller: caller.name(),
        interface: &interface,
        interface_method: &interface_method,
        interface_descriptor: &interface_descriptor,
        interface_params: &interface_params,
        interface_return: interface_return.as_ref(),
        dynamic_params: &dynamic_params,
        captured: &captured,
        kind,
        owner: &owner,
        interface_ref,
        target_name: &target_name,
        target_descriptor: &target_descriptor,
        implementation_params: &implementation_params,
        implementation_return: implementation_return.as_ref(),
        version,
    };
    let Some(bytes) = write_lambda_class(&shape)? else {
        return Ok(None);
    };
    let class = define_hidden_nestmate(thread, caller, bytes).await?;

    // For an interface that extends `Serializable` the JDK adds methods that refuse serialization.
    let serializable = thread.class("java/io/Serializable").await?;
    if serializable.is_assignable_from(&**thread, &class).await? {
        return Ok(None);
    }
    let Some(constructor) = class.method("<init>", constructor_descriptor(&captured)) else {
        return Ok(None);
    };
    Ok(Some(LambdaPlan {
        class,
        constructor,
        captured,
    }))
}

/// Defines `bytes` as a hidden nestmate of `caller`, held strongly by its class loader, as
/// `InnerClassLambdaMetafactory` does.
async fn define_hidden_nestmate(
    thread: &Arc<Thread>,
    caller: &Arc<Class>,
    bytes: Vec<u8>,
) -> Result<Arc<Class>> {
    let gc = thread.vm()?.garbage_collector().clone();
    let trusted = thread.class(LOOKUP).await?.static_value("IMPL_LOOKUP")?;
    let caller_mirror = Box::pin(caller.to_object(thread)).await?;
    let lookup = Box::pin(thread.try_invoke(
        LOOKUP,
        "in(Ljava/lang/Class;)Ljava/lang/invoke/MethodHandles$Lookup;",
        &[trusted, caller_mirror],
    ))
    .await?;
    let option_class = thread.class(CLASS_OPTION).await?;
    let options = vec![
        option_class.static_value("NESTMATE")?,
        option_class.static_value("STRONG")?,
    ];
    let array_class = thread.array_class(&option_class, 1).await?;
    let options = Value::try_new_object_async(
        &gc,
        Reference::Array(ObjectArray {
            class: array_class,
            elements: options,
        }),
    )
    .await?;
    let bytes = bytes.into_iter().map(u8::cast_signed).collect::<Vec<i8>>();
    let bytes = Value::try_new_object_async(&gc, Reference::ByteArray(bytes)).await?;
    let defined = Box::pin(thread.try_invoke(
        LOOKUP,
        "defineHiddenClass([BZ[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;",
        &[lookup, bytes, Value::from(true), options],
    ))
    .await?;
    let mirror = Box::pin(thread.try_invoke(LOOKUP, "lookupClass()Ljava/lang/Class;", &[defined]))
        .await?;
    ristretto_intrinsics::java::lang::class::get_class_no_init(&**thread, &mirror).await
}

/// What the class for one call site is written from.
struct LambdaShape<'a> {
    caller: &'a str,
    interface: &'a str,
    interface_method: &'a str,
    interface_descriptor: &'a str,
    interface_params: &'a [FieldType],
    interface_return: Option<&'a FieldType>,
    /// The parameter types the call site was instantiated with (the third bootstrap argument).
    dynamic_params: &'a [FieldType],
    captured: &'a [FieldType],
    kind: ReferenceKind,
    owner: &'a str,
    interface_ref: bool,
    target_name: &'a str,
    target_descriptor: &'a str,
    implementation_params: &'a [FieldType],
    implementation_return: Option<&'a FieldType>,
    version: Version,
}

/// Writes the class for a call site, or `None` for a shape this module does not handle.
#[expect(clippy::too_many_lines)]
fn write_lambda_class(shape: &LambdaShape<'_>) -> Result<Option<Vec<u8>>> {
    let mut pool = ConstantPool::default();
    let this_class = pool.add_class(format!("{}$$Lambda", shape.caller))?;
    let object_class = pool.add_class(OBJECT)?;
    let interface_class = pool.add_class(shape.interface)?;
    let code_name = pool.add_utf8("Code")?;

    // One private final field per captured value: arg$1, arg$2, ...
    let mut fields = Vec::with_capacity(shape.captured.len() + 1);
    let mut field_refs = Vec::with_capacity(shape.captured.len());
    for (index, field_type) in shape.captured.iter().enumerate() {
        let name = format!("arg${}", index + 1);
        let descriptor = field_type.descriptor();
        fields.push(ristretto_classfile::Field {
            access_flags: FieldAccessFlags::PRIVATE | FieldAccessFlags::FINAL,
            name_index: pool.add_utf8(&name)?,
            descriptor_index: pool.add_utf8(&descriptor)?,
            field_type: field_type.clone(),
            attributes: Vec::new(),
        });
        field_refs.push(pool.add_field_ref(this_class, name.as_str(), descriptor.as_str())?);
    }

    // The constructor stores the captured values.
    let mut methods = Vec::with_capacity(3);
    let object_init = pool.add_method_ref(object_class, "<init>", "()V")?;
    let mut code = CodeWriter::default();
    code.op(Instruction::Aload(0), 0, 1);
    code.op(Instruction::Invokespecial(object_init), 1, 0);
    let mut slot = 1;
    for (field_type, field_ref) in shape.captured.iter().zip(&field_refs) {
        code.op(Instruction::Aload(0), 0, 1);
        code.load(field_type, slot);
        code.op(Instruction::Putfield(*field_ref), 1 + slots(field_type), 0);
        slot += slots(field_type);
    }
    code.op(Instruction::Return, 0, 0);
    let constructor = constructor_descriptor(shape.captured);
    let Some(method) = code.finish(
        &mut pool,
        MethodAccessFlags::PRIVATE,
        "<init>",
        &constructor,
        slot,
        code_name,
    )?
    else {
        return Ok(None);
    };
    methods.push(method);

    // A call site that captures nothing shares one instance.
    if shape.captured.is_empty() {
        let descriptor = format!("L{};", shape.interface);
        fields.push(ristretto_classfile::Field {
            access_flags: FieldAccessFlags::PRIVATE
                | FieldAccessFlags::STATIC
                | FieldAccessFlags::FINAL,
            name_index: pool.add_utf8(LAMBDA_INSTANCE)?,
            descriptor_index: pool.add_utf8(&descriptor)?,
            field_type: FieldType::Object(JavaString::from(shape.interface)),
            attributes: Vec::new(),
        });
        let instance = pool.add_field_ref(this_class, LAMBDA_INSTANCE, descriptor.as_str())?;
        let this_init = pool.add_method_ref(this_class, "<init>", "()V")?;
        let mut code = CodeWriter::default();
        code.op(Instruction::New(this_class), 0, 1);
        code.op(Instruction::Dup, 0, 1);
        code.op(Instruction::Invokespecial(this_init), 1, 0);
        code.op(Instruction::Putstatic(instance), 1, 0);
        code.op(Instruction::Return, 0, 0);
        let Some(method) = code.finish(
            &mut pool,
            MethodAccessFlags::STATIC,
            "<clinit>",
            "()V",
            0,
            code_name,
        )?
        else {
            return Ok(None);
        };
        methods.push(method);
    }

    // The interface method: captured values, then its own arguments converted, then the call.
    let owner_class = pool.add_class(shape.owner)?;
    let constructs = matches!(shape.kind, ReferenceKind::NewInvokeSpecial);
    let mut code = CodeWriter::default();
    if constructs {
        code.op(Instruction::New(owner_class), 0, 1);
        code.op(Instruction::Dup, 0, 1);
    }
    for (field_type, field_ref) in shape.captured.iter().zip(&field_refs) {
        code.op(Instruction::Aload(0), 0, 1);
        code.op(Instruction::Getfield(*field_ref), 1, slots(field_type));
    }
    let mut slot = 1;
    for (index, param) in shape.interface_params.iter().enumerate() {
        code.load(param, slot);
        slot += slots(param);
        let (Some(target), Some(dynamic)) = (
            shape.implementation_params.get(shape.captured.len() + index),
            shape.dynamic_params.get(index),
        ) else {
            return Ok(None);
        };
        if !convert(&mut code, &mut pool, param, target, dynamic)? {
            return Ok(None);
        }
    }
    let target = if shape.interface_ref {
        pool.add_interface_method_ref(owner_class, shape.target_name, shape.target_descriptor)?
    } else {
        pool.add_method_ref(owner_class, shape.target_name, shape.target_descriptor)?
    };
    let argument_slots: u16 = shape.implementation_params.iter().map(slots).sum();
    let (invoke, popped, pushed) = match shape.kind {
        ReferenceKind::InvokeStatic => (
            Instruction::Invokestatic(target),
            argument_slots,
            shape.implementation_return.map_or(0, slots),
        ),
        ReferenceKind::InvokeVirtual => (
            Instruction::Invokevirtual(target),
            argument_slots,
            shape.implementation_return.map_or(0, slots),
        ),
        ReferenceKind::InvokeInterface => {
            let Ok(count) = u8::try_from(argument_slots) else {
                return Ok(None);
            };
            (
                Instruction::Invokeinterface(target, count),
                argument_slots,
                shape.implementation_return.map_or(0, slots),
            )
        }
        // The constructor also takes the duplicated new object and leaves the other one.
        ReferenceKind::NewInvokeSpecial => {
            (Instruction::Invokespecial(target), argument_slots + 1, 0)
        }
        _ => return Ok(None),
    };
    code.op(invoke, popped, pushed);
    match (shape.implementation_return, shape.interface_return) {
        (Some(from), Some(to)) => {
            if !convert(&mut code, &mut pool, from, to, to)? {
                return Ok(None);
            }
        }
        (Some(from), None) => {
            let pop = if slots(from) == 2 {
                Instruction::Pop2
            } else {
                Instruction::Pop
            };
            code.op(pop, slots(from), 0);
        }
        (None, None) => {}
        (None, Some(_)) => return Ok(None),
    }
    let (instruction, returned) = return_instruction(shape.interface_return);
    code.op(instruction, returned, 0);
    let Some(method) = code.finish(
        &mut pool,
        MethodAccessFlags::PUBLIC,
        shape.interface_method,
        shape.interface_descriptor,
        slot,
        code_name,
    )?
    else {
        return Ok(None);
    };
    methods.push(method);

    let class_file = ClassFile {
        version: shape.version,
        constant_pool: pool,
        access_flags: ClassAccessFlags::SUPER | ClassAccessFlags::FINAL | ClassAccessFlags::SYNTHETIC,
        this_class,
        super_class: object_class,
        interfaces: vec![interface_class],
        fields,
        methods,
        attributes: Vec::new(),
        ..Default::default()
    };
    let mut bytes = Vec::new();
    class_file.to_bytes(&mut bytes)?;
    Ok(Some(bytes))
}

/// Straight-line method code with its operand stack depth tracked, for `max_stack`.
#[derive(Default)]
struct CodeWriter {
    code: Vec<Instruction>,
    depth: u16,
    max_stack: u16,
    unsupported: bool,
}

impl CodeWriter {
    fn op(&mut self, instruction: Instruction, popped: u16, pushed: u16) {
        self.code.push(instruction);
        self.depth = self.depth.saturating_sub(popped) + pushed;
        self.max_stack = self.max_stack.max(self.depth);
    }

    fn load(&mut self, field_type: &FieldType, slot: u16) {
        let Ok(index) = u8::try_from(slot) else {
            self.unsupported = true;
            return;
        };
        let instruction = match field_type {
            FieldType::Base(BaseType::Long) => Instruction::Lload(index),
            FieldType::Base(BaseType::Float) => Instruction::Fload(index),
            FieldType::Base(BaseType::Double) => Instruction::Dload(index),
            FieldType::Base(_) => Instruction::Iload(index),
            FieldType::Object(_) | FieldType::Array(_) => Instruction::Aload(index),
        };
        self.op(instruction, 0, slots(field_type));
    }

    fn finish(
        self,
        pool: &mut ConstantPool<'_>,
        access_flags: MethodAccessFlags,
        name: &str,
        descriptor: &str,
        max_locals: u16,
        code_name: u16,
    ) -> Result<Option<ristretto_classfile::Method>> {
        if self.unsupported {
            return Ok(None);
        }
        Ok(Some(ristretto_classfile::Method {
            access_flags,
            name_index: pool.add_utf8(name)?,
            descriptor_index: pool.add_utf8(descriptor)?,
            attributes: vec![Attribute::Code {
                name_index: code_name,
                max_stack: self.max_stack,
                max_locals,
                code: self.code,
                exception_table: Vec::new(),
                attributes: Vec::new(),
            }],
        }))
    }
}

/// Converts the value on the stack from `arg` to `target`, casting references to `functional`
/// first, as the JDK's lambda classes do (`TypeConvertingMethodAdapter.convertType`). Returns
/// `false` for a conversion the JDK would not make; the call site then stays with the JDK.
fn convert(
    code: &mut CodeWriter,
    pool: &mut ConstantPool<'_>,
    arg: &FieldType,
    target: &FieldType,
    functional: &FieldType,
) -> Result<bool> {
    if arg == target && arg == functional {
        return Ok(true);
    }
    if let FieldType::Base(from) = arg {
        return match target {
            FieldType::Base(to) => Ok(widen(code, *from, *to)),
            // A primitive into a wrapper type: widen to the wrapper's primitive, then box.
            _ => match wrapped(target) {
                Wrapped::Primitive(to) => {
                    if !widen(code, *from, to) {
                        return Ok(false);
                    }
                    box_value(code, pool, to)?;
                    Ok(true)
                }
                Wrapped::Void => Ok(false),
                // Any other reference type: box, then cast.
                Wrapped::Not => {
                    box_value(code, pool, *from)?;
                    cast(code, pool, &object_type(wrapper(*from)), target)?;
                    Ok(true)
                }
            },
        };
    }
    let source = if matches!(functional, FieldType::Base(_)) {
        arg.clone()
    } else {
        cast(code, pool, arg, functional)?;
        functional.clone()
    };
    let FieldType::Base(to) = target else {
        cast(code, pool, &source, target)?;
        return Ok(true);
    };
    match wrapped(&source) {
        Wrapped::Primitive(from) if signed_or_floating(from) => {
            unbox(code, pool, wrapper(from), *to)?;
            Ok(true)
        }
        // `Character` and `Boolean`: unbox to their own type, then widen.
        Wrapped::Primitive(from) => {
            unbox(code, pool, wrapper(from), from)?;
            Ok(widen(code, from, *to))
        }
        Wrapped::Void => Ok(false),
        // Another reference type, assumed to be a supertype of the target's wrapper.
        Wrapped::Not => {
            let intermediate = if signed_or_floating(*to) {
                "java/lang/Number"
            } else {
                wrapper(*to)
            };
            cast(code, pool, &source, &object_type(intermediate))?;
            unbox(code, pool, intermediate, *to)?;
            Ok(true)
        }
    }
}

/// A widening primitive conversion. Pairs without an instruction emit nothing, as in the JDK; that
/// is only sound when both take the same stack space, so other pairs return `false`.
fn widen(code: &mut CodeWriter, from: BaseType, to: BaseType) -> bool {
    use BaseType::{Byte, Char, Double, Float, Int, Long, Short};
    if from == to {
        return true;
    }
    let instruction = match (from, to) {
        (Byte | Short | Int | Char, Long) => Instruction::I2l,
        (Float, Long) => Instruction::F2l,
        (Byte | Short | Int | Char, Float) => Instruction::I2f,
        (Long, Float) => Instruction::L2f,
        (Byte | Short | Int | Char, Double) => Instruction::I2d,
        (Float, Double) => Instruction::F2d,
        (Long, Double) => Instruction::L2d,
        _ => return base_slots(from) == base_slots(to),
    };
    code.op(instruction, base_slots(from), base_slots(to));
    true
}

fn box_value(code: &mut CodeWriter, pool: &mut ConstantPool<'_>, base: BaseType) -> Result<()> {
    let wrapper_name = wrapper(base);
    let class = pool.add_class(wrapper_name)?;
    let descriptor = format!(
        "({})L{wrapper_name};",
        FieldType::Base(base).descriptor()
    );
    let method = pool.add_method_ref(class, "valueOf", descriptor.as_str())?;
    code.op(Instruction::Invokestatic(method), base_slots(base), 1);
    Ok(())
}

fn unbox(
    code: &mut CodeWriter,
    pool: &mut ConstantPool<'_>,
    owner: &str,
    to: BaseType,
) -> Result<()> {
    let class = pool.add_class(owner)?;
    let name = format!("{}Value", primitive_name(to));
    let descriptor = format!("(){}", FieldType::Base(to).descriptor());
    let method = pool.add_method_ref(class, name.as_str(), descriptor.as_str())?;
    code.op(Instruction::Invokevirtual(method), 1, base_slots(to));
    Ok(())
}

/// A `checkcast` from `from` to `to`, unless they are the same or `to` is `Object`.
fn cast(
    code: &mut CodeWriter,
    pool: &mut ConstantPool<'_>,
    from: &FieldType,
    to: &FieldType,
) -> Result<()> {
    let to_name = to.class_name();
    if to_name != from.class_name() && to_name != OBJECT {
        let class = pool.add_class(to_name)?;
        code.op(Instruction::Checkcast(class), 1, 1);
    }
    Ok(())
}

enum Wrapped {
    Primitive(BaseType),
    Void,
    Not,
}

/// Whether `field_type` is one of the primitive wrapper classes.
fn wrapped(field_type: &FieldType) -> Wrapped {
    let FieldType::Object(name) = field_type else {
        return Wrapped::Not;
    };
    match name.to_rust_string().as_str() {
        "java/lang/Boolean" => Wrapped::Primitive(BaseType::Boolean),
        "java/lang/Byte" => Wrapped::Primitive(BaseType::Byte),
        "java/lang/Character" => Wrapped::Primitive(BaseType::Char),
        "java/lang/Short" => Wrapped::Primitive(BaseType::Short),
        "java/lang/Integer" => Wrapped::Primitive(BaseType::Int),
        "java/lang/Long" => Wrapped::Primitive(BaseType::Long),
        "java/lang/Float" => Wrapped::Primitive(BaseType::Float),
        "java/lang/Double" => Wrapped::Primitive(BaseType::Double),
        "java/lang/Void" => Wrapped::Void,
        _ => Wrapped::Not,
    }
}

fn wrapper(base: BaseType) -> &'static str {
    match base {
        BaseType::Boolean => "java/lang/Boolean",
        BaseType::Byte => "java/lang/Byte",
        BaseType::Char => "java/lang/Character",
        BaseType::Short => "java/lang/Short",
        BaseType::Int => "java/lang/Integer",
        BaseType::Long => "java/lang/Long",
        BaseType::Float => "java/lang/Float",
        BaseType::Double => "java/lang/Double",
    }
}

fn primitive_name(base: BaseType) -> &'static str {
    match base {
        BaseType::Boolean => "boolean",
        BaseType::Byte => "byte",
        BaseType::Char => "char",
        BaseType::Short => "short",
        BaseType::Int => "int",
        BaseType::Long => "long",
        BaseType::Float => "float",
        BaseType::Double => "double",
    }
}

/// The wrappers the JDK unboxes through `Number`: signed integers and floating point.
fn signed_or_floating(base: BaseType) -> bool {
    !matches!(base, BaseType::Boolean | BaseType::Char)
}

fn object_type(name: &str) -> FieldType {
    FieldType::Object(JavaString::from(name))
}

fn base_slots(base: BaseType) -> u16 {
    if matches!(base, BaseType::Long | BaseType::Double) {
        2
    } else {
        1
    }
}

fn slots(field_type: &FieldType) -> u16 {
    match field_type {
        FieldType::Base(base) => base_slots(*base),
        FieldType::Object(_) | FieldType::Array(_) => 1,
    }
}

fn return_instruction(field_type: Option<&FieldType>) -> (Instruction, u16) {
    match field_type {
        None => (Instruction::Return, 0),
        Some(FieldType::Base(BaseType::Long)) => (Instruction::Lreturn, 2),
        Some(FieldType::Base(BaseType::Float)) => (Instruction::Freturn, 1),
        Some(FieldType::Base(BaseType::Double)) => (Instruction::Dreturn, 2),
        Some(FieldType::Base(_)) => (Instruction::Ireturn, 1),
        Some(FieldType::Object(_) | FieldType::Array(_)) => (Instruction::Areturn, 1),
    }
}

fn constructor_descriptor(captured: &[FieldType]) -> String {
    let mut descriptor = String::from("(");
    for field_type in captured {
        descriptor.push_str(&field_type.descriptor());
    }
    descriptor.push_str(")V");
    descriptor
}
