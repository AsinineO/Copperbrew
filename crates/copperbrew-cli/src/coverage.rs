//! Matches mods' mixins against Horizon: for each change a mod makes to a vanilla method, is there
//! a Horizon function that ports that method, can a native mixin reach it today, and does Horizon
//! have a mixin kind that does the same thing?

use copperbrew_hostindex::{HostFn, Index, NamedFn};
use copperbrew_jar::mixin::{Injection, MixinClass};
use serde::Serialize;
use std::collections::{BTreeMap, HashMap};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord, Serialize)]
#[serde(rename_all = "kebab-case")]
pub enum Reach {
    /// A Horizon function ports the target method, and a native mixin can target it today.
    Ready,
    /// Matched by name rather than by a doc comment (lower confidence): a function with the
    /// method's own name for the class, which a native mixin can reach today.
    NamedReady,
    /// Matched by name, below the game crate without the marker.
    NamedNeedsMarker,
    /// A Horizon function ports it, but sits below the game crate without the `replaceable`
    /// marker: a one-line change to Horizon.
    NeedsMarker,
    /// A Horizon function ports it, but its shape is one the mixin tool refuses (generic, const,
    /// and so on): needs a wrapper at a caller, or a change to Horizon.
    RefusedShape,
    /// No function ports the method on its own, but one names it in its doc comment as a step it
    /// carries out: the change needs a hook at that function, or in it.
    Mentioned,
    /// A Java-only construct with no function of its own in Rust: a lambda body (inside the
    /// enclosing method's port), a static initialiser (registry data), or a constructor.
    JavaOnly,
    /// No Horizon function cites or mentions the target method.
    NotFound,
    /// The mixin changes another mod's or a library's class, not Minecraft's: Copperbrew applies
    /// it to bytecode inside the interpreter, with no host involvement.
    InsideInterpreter,
    /// Accessors and invokers only expose a field or method: a bridge, not a change.
    Bridge,
}

#[derive(Debug, Clone, Serialize)]
pub struct Row {
    pub jar: String,
    pub mixin: String,
    pub kind: String,
    pub point: String,
    pub target: String,
    pub reach: Reach,
    /// The Horizon mixin kind that does the same thing, or why there is none.
    pub horizon_kind: Result<String, String>,
    pub horizon_fn: Option<String>,
    /// For call-site injections: whether Horizon has a port of the called method too, which the
    /// row's selector must name.
    pub callee_found: Option<bool>,
}

fn is_vanilla(class: &str) -> bool {
    class.starts_with("net/minecraft/") || class.starts_with("com/mojang/")
}

/// `net/minecraft/world/entity/Entity$RemovalReason` becomes `Entity.RemovalReason`.
pub fn class_key(internal: &str) -> String {
    internal.rsplit('/').next().unwrap_or(internal).replace('$', ".")
}

/// The Horizon mixin kind for a Java injection, per the table in the plan.
pub fn horizon_kind(inj: &Injection) -> Result<String, String> {
    let point = inj.at.first().map(|a| a.value.as_str()).unwrap_or("");
    let field = || Err("changes a field access; Horizon mixins act on calls, values and bodies".to_string());
    match (inj.kind.as_str(), point) {
        ("Inject", "HEAD") => Ok(if inj.cancellable { "HEAD (cancellable)" } else { "HEAD" }.into()),
        ("Inject", "RETURN" | "TAIL") => Ok("RETURN".into()),
        ("Inject", "INVOKE" | "NEW") => Ok("BEFORE_CALL / AFTER_CALL".into()),
        ("Inject", "INVOKE_ASSIGN") => Ok("AFTER_ASSIGN".into()),
        ("Inject", "FIELD") => field(),
        ("Inject", p) => Err(format!("injects at {p}, which has no Horizon kind")),
        ("Redirect" | "WrapOperation" | "WrapWithCondition", "INVOKE" | "NEW") => Ok("WRAP_OPERATION".into()),
        ("Redirect" | "WrapOperation" | "WrapWithCondition", "FIELD") => field(),
        ("ModifyArg", _) => Ok("MODIFY_ARG".into()),
        ("ModifyArgs", _) => Ok("MODIFY_ARGS".into()),
        ("ModifyReceiver", _) => Ok("MODIFY_ARGS (receiver)".into()),
        ("ModifyVariable", _) => Ok("MODIFY_VARIABLE (Java locals mapped to Rust locals)".into()),
        ("ModifyConstant", _) | ("ModifyExpressionValue", "CONSTANT") => Ok("MODIFY_CONSTANT".into()),
        ("ModifyExpressionValue", "INVOKE" | "NEW") => Ok("MODIFY_EXPRESSION_VALUE".into()),
        ("ModifyExpressionValue", "FIELD") => field(),
        ("ModifyReturnValue", _) => Ok("RETURN".into()),
        ("Overwrite", _) => Ok("OVERWRITE (one mod per function)".into()),
        ("WrapMethod", _) => Err("wraps a whole method; Horizon has no whole-function wrap kind yet".into()),
        ("Accessor", _) => Ok("bridge (field)".into()),
        ("Invoker", _) => Ok("bridge (function)".into()),
        (k, p) => Err(format!("{k} at {p} has no mapping yet")),
    }
}

pub struct Lookup<'a> {
    by_cite: HashMap<&'a str, Vec<&'a HostFn>>,
    by_mention: HashMap<&'a str, Vec<&'a HostFn>>,
    by_name: HashMap<&'a str, Vec<&'a NamedFn>>,
}

/// `getInterpolatedState` becomes `get_interpolated_state`; `EndSpikeFeature` `end_spike_feature`.
pub fn snake(s: &str) -> String {
    let mut out = String::new();
    let chars: Vec<char> = s.chars().collect();
    for (i, &c) in chars.iter().enumerate() {
        if c.is_ascii_uppercase() {
            let prev_lower = i > 0 && (chars[i - 1].is_ascii_lowercase() || chars[i - 1].is_ascii_digit());
            let next_lower = chars.get(i + 1).is_some_and(|n| n.is_ascii_lowercase());
            if i > 0 && (prev_lower || (next_lower && chars[i - 1].is_ascii_uppercase())) {
                out.push('_');
            }
            out.push(c.to_ascii_lowercase());
        } else {
            out.push(c);
        }
    }
    out
}

impl<'a> Lookup<'a> {
    pub fn new(index: &'a Index) -> Self {
        let mut by_cite: HashMap<&str, Vec<&HostFn>> = HashMap::new();
        let mut by_mention: HashMap<&str, Vec<&HostFn>> = HashMap::new();
        for f in &index.functions {
            for c in &f.cites {
                by_cite.entry(c.as_str()).or_default().push(f);
            }
            for c in &f.mentions {
                by_mention.entry(c.as_str()).or_default().push(f);
            }
        }
        let mut by_name: HashMap<&str, Vec<&NamedFn>> = HashMap::new();
        for f in &index.named {
            by_name.entry(f.name.as_str()).or_default().push(f);
        }
        Lookup { by_cite, by_mention, by_name }
    }

    /// The "named" rule: `Class.methodName` as `method_name` (or without Java's `get`) in an
    /// `impl` of a type named for the class, or in a file named for it.
    fn named(&self, class: &str, method: &str) -> Option<(Reach, Option<String>)> {
        let simple = class.rsplit('.').next().unwrap_or(class);
        let class_snake = snake(simple);
        let m = snake(method);
        let mut names = vec![m.clone()];
        if let Some(rest) = m.strip_prefix("get_") {
            names.push(rest.to_string());
        }
        let mut found: Vec<&NamedFn> = vec![];
        for n in &names {
            for f in self.by_name.get(n.as_str()).into_iter().flatten() {
                if f.owner.as_deref() == Some(simple) || f.file_stem == class_snake {
                    found.push(f);
                }
            }
        }
        if found.is_empty() {
            return None;
        }
        let reach = if found.iter().any(|f| f.mixin_ready()) {
            Reach::NamedReady
        } else if found.iter().any(|f| f.refused.is_none()) {
            Reach::NamedNeedsMarker
        } else {
            Reach::RefusedShape
        };
        let best = found.iter().find(|f| f.mixin_ready()).or(found.first()).unwrap();
        Some((reach, Some(best.target.clone())))
    }

    /// Whether Horizon has a function for a vanilla method a mod calls: `cited` (a doc comment
    /// opens with it), `mentioned`, `named` (by-name rule), `java-only` or `not-found`.
    pub fn port_status(&self, key: &str) -> &'static str {
        let (class, name) = key.rsplit_once('.').unwrap_or((key, ""));
        if name.starts_with("lambda$") || name == "<clinit>" {
            return "java-only";
        }
        if !self.find(key).is_empty() {
            return "cited";
        }
        if self.by_mention.contains_key(key) {
            return "mentioned";
        }
        if self.named(class, name).is_some() {
            return "named";
        }
        "not-found"
    }

    pub fn find(&self, key: &str) -> &[&'a HostFn] {
        self.by_cite.get(key).map(Vec::as_slice).unwrap_or(&[])
    }

    /// The best Horizon function for a vanilla member: one a mixin can reach today, then one
    /// that needs only the marker, then any.
    fn best(&self, key: &str) -> (Reach, Option<String>) {
        let (class, name) = key.rsplit_once('.').unwrap_or((key, ""));
        let name = name.trim_end_matches('*');
        // A regular-expression selector such as `/^lambda\$createResolver\$.*/`.
        let cleaned;
        let name = if name.starts_with('/') {
            cleaned = name.trim_matches('/').trim_start_matches('^').replace("\\$", "$").replace(".*", "");
            cleaned.as_str()
        } else {
            name
        };
        // A lambda body `lambda$tick$3` is part of `tick`'s port.
        if let Some(inner) = name.strip_prefix("lambda$") {
            let enclosing = inner.split('$').next().unwrap_or(inner);
            let (reach, f) = self.best(&format!("{class}.{enclosing}"));
            return match reach {
                Reach::NotFound => (Reach::JavaOnly, None),
                r => (r, f),
            };
        }
        let key = format!("{class}.{name}");
        let key = key.as_str();
        let fns = self.find(key);
        if let Some(f) = fns.iter().find(|f| f.mixin_ready()) {
            return (Reach::Ready, Some(f.target.clone()));
        }
        if let Some(f) = fns.iter().find(|f| f.refused.is_none()) {
            return (Reach::NeedsMarker, Some(f.target.clone()));
        }
        if let Some(f) = fns.first() {
            return (Reach::RefusedShape, Some(f.target.clone()));
        }
        if let Some(r) = self.named(class, name) {
            return r;
        }
        if let Some(f) = self.by_mention.get(key).and_then(|v| v.first()) {
            return (Reach::Mentioned, Some(f.target.clone()));
        }
        if name == "<clinit>" || name == "<init>" || class.chars().last().is_some_and(|c| c.is_ascii_digit()) {
            // Static initialisers, constructors and anonymous classes (`Foo.1`) have no
            // function of their own in Rust.
            return (Reach::JavaOnly, None);
        }
        (Reach::NotFound, None)
    }
}

pub fn rows(mixins: &[MixinClass], lookup: &Lookup) -> Vec<Row> {
    let mut out = vec![];
    for m in mixins {
        for inj in &m.injections {
            let point = inj.at.first().map(|a| a.value.clone()).unwrap_or_default();
            for target_class in &m.targets {
                let methods = if inj.methods.is_empty() { vec![None] } else { inj.methods.iter().map(Some).collect() };
                for mref in methods {
                    let class = mref.and_then(|r| r.owner.clone()).unwrap_or_else(|| target_class.clone());
                    let name = mref.map(|r| r.name.clone()).unwrap_or_else(|| "?".into());
                    let key = format!("{}.{}", class_key(&class), name);
                    let (reach, f) = if !is_vanilla(&class) {
                        (Reach::InsideInterpreter, None)
                    } else if inj.kind == "Accessor" || inj.kind == "Invoker" {
                        let f = if inj.kind == "Invoker" { lookup.find(&key).first().map(|f| f.target.clone()) } else { None };
                        (Reach::Bridge, f)
                    } else {
                        lookup.best(&key)
                    };
                    let callee_found = inj.at.first().and_then(|a| a.target.as_ref()).filter(|_| matches!(point.as_str(), "INVOKE" | "INVOKE_ASSIGN" | "NEW")).and_then(|t| {
                        let owner = t.owner.as_ref()?;
                        if !is_vanilla(owner) {
                            return None;
                        }
                        Some(!lookup.find(&format!("{}.{}", class_key(owner), t.name)).is_empty())
                    });
                    out.push(Row {
                        jar: m.jar.clone(),
                        mixin: m.class.clone(),
                        kind: inj.kind.clone(),
                        point: point.clone(),
                        target: key,
                        reach,
                        horizon_kind: horizon_kind(inj),
                        horizon_fn: f,
                        callee_found,
                    });
                }
            }
        }
    }
    out
}

/// Counts of rows by reach, per jar and in total.
pub fn summary(rows: &[Row]) -> BTreeMap<String, BTreeMap<Reach, usize>> {
    let mut out: BTreeMap<String, BTreeMap<Reach, usize>> = BTreeMap::new();
    for r in rows {
        let top = r.jar.split("!/").next().unwrap_or(&r.jar).to_string();
        *out.entry(top).or_default().entry(r.reach).or_default() += 1;
        *out.entry("(all)".into()).or_default().entry(r.reach).or_default() += 1;
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names() {
        assert_eq!(snake("getInterpolatedState"), "get_interpolated_state");
        assert_eq!(snake("EndSpikeFeature"), "end_spike_feature");
        assert_eq!(snake("HTTPServer"), "http_server");
        assert_eq!(class_key("net/minecraft/world/entity/Entity$RemovalReason"), "Entity.RemovalReason");
    }
}
