//! Reads the mixins in a jar: which game classes each mixin class targets, and for each handler
//! method, the kind of change, the target methods and the injection points. This is what decides
//! where Copperbrew needs a hook point in the host game.

use crate::classfile::{self, Annotation, ClassFile, Value};
use serde::Serialize;
use std::io::Read;

#[derive(Debug, Clone, Serialize, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct MemberRef {
    /// Internal class name (`net/minecraft/world/entity/Entity`), when the reference names one.
    pub owner: Option<String>,
    pub name: String,
    /// Method descriptor `(...)V` or field descriptor, when given.
    pub desc: Option<String>,
}

impl MemberRef {
    /// Parses Mixin's target syntax: `name`, `name(desc)`, `Lowner;name(desc)`, `owner.name`,
    /// `Lowner;field:desc`.
    pub fn parse(s: &str) -> MemberRef {
        let s = s.trim();
        let (owner, rest) = if let Some(stripped) = s.strip_prefix('L') {
            match stripped.find(';') {
                Some(i) => (Some(stripped[..i].to_string()), &stripped[i + 1..]),
                None => (None, s),
            }
        } else {
            (None, s)
        };
        let (name, desc) = if let Some(i) = rest.find('(') {
            (&rest[..i], Some(rest[i..].to_string()))
        } else if let Some(i) = rest.find(':') {
            (&rest[..i], Some(rest[i + 1..].to_string()))
        } else {
            (rest, None)
        };
        MemberRef { owner, name: name.to_string(), desc }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct At {
    /// `HEAD`, `RETURN`, `TAIL`, `INVOKE`, `FIELD`, `NEW`, `CONSTANT`, `INVOKE_ASSIGN`, `LOAD`, ...
    pub value: String,
    pub target: Option<MemberRef>,
    pub ordinal: Option<i64>,
}

#[derive(Debug, Clone, Serialize)]
pub struct Injection {
    /// The annotation's simple name: `Inject`, `WrapOperation`, `Accessor`, `Overwrite`, ...
    pub kind: String,
    /// The mixin's own handler method.
    pub handler: String,
    /// Methods of the target class it changes (for `Accessor`, the field it exposes).
    pub methods: Vec<MemberRef>,
    pub at: Vec<At>,
    pub cancellable: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct MixinClass {
    /// The jar, or `outer.jar!/inner.jar` for a nested one.
    pub jar: String,
    pub class: String,
    /// Internal names of the classes it changes.
    pub targets: Vec<String>,
    pub priority: Option<i64>,
    pub injections: Vec<Injection>,
    /// Interfaces the mixin adds to its targets.
    pub added_interfaces: Vec<String>,
    /// Fields it adds (`@Unique` or plain fields that are not `@Shadow`).
    pub added_fields: Vec<String>,
}

const INJECTORS: &[&str] = &[
    "org/spongepowered/asm/mixin/injection/Inject",
    "org/spongepowered/asm/mixin/injection/Redirect",
    "org/spongepowered/asm/mixin/injection/ModifyArg",
    "org/spongepowered/asm/mixin/injection/ModifyArgs",
    "org/spongepowered/asm/mixin/injection/ModifyVariable",
    "org/spongepowered/asm/mixin/injection/ModifyConstant",
    "org/spongepowered/asm/mixin/Overwrite",
    "org/spongepowered/asm/mixin/gen/Accessor",
    "org/spongepowered/asm/mixin/gen/Invoker",
    "com/llamalad7/mixinextras/injector/wrapoperation/WrapOperation",
    "com/llamalad7/mixinextras/injector/ModifyExpressionValue",
    "com/llamalad7/mixinextras/injector/ModifyReturnValue",
    "com/llamalad7/mixinextras/injector/ModifyReceiver",
    "com/llamalad7/mixinextras/injector/WrapWithCondition",
    "com/llamalad7/mixinextras/injector/v2/WrapWithCondition",
    "com/llamalad7/mixinextras/injector/wrapmethod/WrapMethod",
];

fn lower_first(s: &str) -> String {
    let mut c = s.chars();
    match c.next() {
        Some(f) => f.to_lowercase().collect::<String>() + c.as_str(),
        None => String::new(),
    }
}

fn read_at(a: &Annotation) -> At {
    At {
        value: a.get("value").and_then(Value::as_str).unwrap_or("?").to_string(),
        target: a.get("target").and_then(Value::as_str).map(MemberRef::parse),
        ordinal: match a.get("ordinal") {
            Some(Value::Int(i)) => Some(*i),
            _ => None,
        },
    }
}

fn class_targets(mixin: &Annotation) -> Vec<String> {
    let mut out = vec![];
    if let Some(v) = mixin.get("value") {
        for item in v.items() {
            if let Value::Class(desc) = item {
                out.push(desc.trim_start_matches('L').trim_end_matches(';').to_string());
            }
        }
    }
    if let Some(v) = mixin.get("targets") {
        for s in v.strings() {
            out.push(s.replace('.', "/"));
        }
    }
    out
}

/// Reads the mixin classes of one parsed class, or `None` if it is not a mixin.
pub fn mixin_of(jar: &str, class: &ClassFile) -> Option<MixinClass> {
    let mixin = class.annotations.iter().find(|a| a.type_name() == "org/spongepowered/asm/mixin/Mixin")?;
    let targets = class_targets(mixin);
    let priority = match mixin.get("priority") {
        Some(Value::Int(i)) => Some(*i),
        _ => None,
    };
    let mut injections = vec![];
    for m in &class.methods {
        for a in &m.annotations {
            if !INJECTORS.contains(&a.type_name()) {
                continue;
            }
            let kind = a.simple_name().to_string();
            let mut methods: Vec<MemberRef> =
                a.get("method").map(|v| v.strings().iter().map(|s| MemberRef::parse(s)).collect()).unwrap_or_default();
            match kind.as_str() {
                "Overwrite" => methods = vec![MemberRef { owner: None, name: m.name.clone(), desc: Some(m.descriptor.clone()) }],
                "Accessor" => {
                    let name = a.get("value").and_then(Value::as_str).map(str::to_string).unwrap_or_else(|| {
                        let n = m.name.as_str();
                        lower_first(n.strip_prefix("get").or_else(|| n.strip_prefix("is")).or_else(|| n.strip_prefix("set")).unwrap_or(n))
                    });
                    methods = vec![MemberRef { owner: None, name, desc: None }];
                }
                "Invoker" => {
                    let name = a.get("value").and_then(Value::as_str).map(str::to_string).unwrap_or_else(|| {
                        let n = m.name.as_str();
                        if n.starts_with("new") || n.starts_with("create") {
                            "<init>".to_string()
                        } else {
                            lower_first(n.strip_prefix("call").or_else(|| n.strip_prefix("invoke")).unwrap_or(n))
                        }
                    });
                    methods = vec![MemberRef { owner: None, name, desc: None }];
                }
                _ => {}
            }
            let mut at = vec![];
            if let Some(v) = a.get("at") {
                for item in v.items() {
                    if let Value::Annotation(x) = item {
                        at.push(read_at(x));
                    }
                }
            }
            if kind == "ModifyConstant" {
                at.push(At { value: "CONSTANT".into(), target: None, ordinal: None });
            }
            let cancellable = matches!(a.get("cancellable"), Some(Value::Bool(true)));
            injections.push(Injection { kind, handler: m.name.clone(), methods, at, cancellable });
        }
    }
    let added_fields = class
        .fields
        .iter()
        .filter(|f| !f.annotations.iter().any(|a| a.simple_name() == "Shadow" || a.simple_name() == "Final"))
        .filter(|f| f.access & 0x0008 == 0 || f.annotations.iter().any(|a| a.simple_name() == "Unique"))
        .map(|f| f.name.clone())
        .collect();
    Some(MixinClass {
        jar: jar.to_string(),
        class: class.name.clone(),
        targets,
        priority,
        injections,
        added_interfaces: class.interfaces.clone(),
        added_fields,
    })
}

/// Reads every mixin class in a jar, nested jars included.
pub fn read_mixins(jar: &str, bytes: &[u8]) -> Result<Vec<MixinClass>, String> {
    let mut zip = zip::ZipArchive::new(std::io::Cursor::new(bytes)).map_err(|e| format!("{jar}: {e}"))?;
    let mut out = vec![];
    let names: Vec<String> = (0..zip.len()).filter_map(|i| zip.by_index(i).ok().map(|f| f.name().to_string())).collect();
    for n in &names {
        let is_class = n.ends_with(".class") && !n.ends_with("module-info.class") && !n.starts_with("META-INF/versions/");
        let is_jar = n.ends_with(".jar") && n.starts_with("META-INF/");
        if !is_class && !is_jar {
            continue;
        }
        let mut b = vec![];
        if zip.by_name(n).map_err(|e| e.to_string())?.read_to_end(&mut b).is_err() {
            continue;
        }
        if is_jar {
            if let Ok(inner) = read_mixins(&format!("{jar}!/{n}"), &b) {
                out.extend(inner);
            }
            continue;
        }
        // A quick check before parsing: only mixin classes name the Mixin annotation.
        if !b.windows(31).any(|w| w == b"Lorg/spongepowered/asm/mixin/Mi") {
            continue;
        }
        match classfile::parse(&b) {
            Ok(c) => {
                if let Some(m) = mixin_of(jar, &c) {
                    out.push(m);
                }
            }
            Err(e) => return Err(format!("{jar}: {n}: {e}")),
        }
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn member_refs() {
        let r = MemberRef::parse("Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;");
        assert_eq!(r.owner.as_deref(), Some("net/minecraft/world/level/Level"));
        assert_eq!(r.name, "getBlockState");
        assert!(r.desc.unwrap().starts_with("(Lnet/minecraft/core/BlockPos;)"));
        let f = MemberRef::parse("Lnet/minecraft/world/entity/Entity;level:Lnet/minecraft/world/level/Level;");
        assert_eq!(f.name, "level");
        assert_eq!(MemberRef::parse("tick").name, "tick");
        assert_eq!(MemberRef::parse("<init>(I)V").name, "<init>");
    }
}
