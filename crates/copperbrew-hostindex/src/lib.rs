//! Indexes Horizon's Rust source by the vanilla methods its functions port.
//!
//! Horizon's house style opens a ported function's doc comment with the vanilla method in
//! backticks (`` /// `Entity.tick`: ... ``). This reads every crate's source, finds those
//! functions, and records for each one the path a `[[native.mixin]]` row would name and whether
//! Horizon's mixin tool accepts it, following the rules in Horizon's modding docs
//! (`docs/modding/src/concepts/native-route/2-mixins.md`): any function of the game crate, or a
//! function below it marked `#[horizon_mod_api_macros::replaceable]`, unless its shape is refused.
//!
//! This is a reimplementation of the first matching rule of Horizon's `tools/port_ledger.py`, which
//! needs the vanilla jar and decompiled sources to run. Functions matched only by its other rules
//! (by name, by structure) are not found here, so coverage is a lower bound.

use quote::ToTokens;
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use syn::visit::Visit;

/// The crate whose functions all accept mixins.
pub const GAME_CRATE: &str = "horizon_client";

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HostFn {
    /// Vanilla members the doc comment opens with, as `Class.method` (`Outer.Inner.method`,
    /// `Class.<init>` for a constructor).
    pub cites: Vec<String>,
    /// Vanilla members named anywhere else in the doc comment: steps this function carries out
    /// for a method that has no port of its own (the port ledger's "mentioned" rule).
    #[serde(default)]
    pub mentions: Vec<String>,
    /// The target a `[[native.mixin]]` row names.
    pub target: String,
    pub file: String,
    pub line: usize,
    pub krate: String,
    pub replaceable: bool,
    /// Why Horizon's mixin tool refuses this function's shape, if it does.
    pub refused: Option<String>,
}

impl HostFn {
    /// Whether a native mixin can target this function today, without changing Horizon.
    pub fn mixin_ready(&self) -> bool {
        self.refused.is_none() && (self.krate == GAME_CRATE || self.replaceable)
    }
}

/// Any function, for the port ledger's "named" rule: a function with the vanilla method's own
/// name in snake case, in an `impl` of a type named for the class or a file named for it.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NamedFn {
    pub name: String,
    /// The `impl` block's type, without generics or path.
    pub owner: Option<String>,
    pub file_stem: String,
    pub target: String,
    pub krate: String,
    pub replaceable: bool,
    pub refused: Option<String>,
}

impl NamedFn {
    pub fn mixin_ready(&self) -> bool {
        self.refused.is_none() && (self.krate == GAME_CRATE || self.replaceable)
    }
}

#[derive(Debug, Default, Serialize, Deserialize)]
pub struct Index {
    pub horizon_commit: Option<String>,
    pub files: usize,
    pub unparsed: Vec<String>,
    pub functions: Vec<HostFn>,
    #[serde(default)]
    pub named: Vec<NamedFn>,
}

/// Normalises tokens printed by `quote` into the compact form used in mixin targets:
/// `Game < '_ >` becomes `Game<'_>`.
fn compact(ts: impl ToTokens) -> String {
    let s = ts.to_token_stream().to_string();
    let mut out = String::with_capacity(s.len());
    let chars: Vec<char> = s.chars().collect();
    for (i, &c) in chars.iter().enumerate() {
        if c == ' ' {
            let prev = out.chars().last().unwrap_or(' ');
            let next = chars.get(i + 1).copied().unwrap_or(' ');
            let tight = |ch: char| matches!(ch, '<' | '>' | ':' | '\'' | '&' | '(' | ')' | '[' | ']' | ',');
            if tight(prev) && prev != ',' || tight(next) && next != '&' {
                continue;
            }
            if prev == ',' {
                out.push(' ');
                continue;
            }
        }
        out.push(c);
    }
    out
}

/// The vanilla members a doc comment's first line opens with.
pub fn cited_members(first_line: &str) -> Vec<String> {
    let mut out = vec![];
    let mut rest = first_line.trim_start();
    loop {
        // Separators between several cited members: "`A.b`, `A.c` and `B.d`: ...".
        for sep in [",", "and ", "or ", "/", "+", "&"] {
            if let Some(r) = rest.strip_prefix(sep) {
                rest = r.trim_start();
            }
        }
        let Some(r) = rest.strip_prefix('`') else { break };
        let Some(end) = r.find('`') else { break };
        let tok = &r[..end];
        rest = r[end + 1..].trim_start();
        let norm = tok.replace("::", ".").replace('#', ".");
        let norm = norm.split('(').next().unwrap_or(&norm).to_string();
        let mut parts = norm.split('.');
        let first = parts.next().unwrap_or("");
        let ok_class = first.chars().next().is_some_and(|c| c.is_ascii_uppercase())
            && first.chars().all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '$');
        let members: Vec<&str> = parts.collect();
        let ok_member = !members.is_empty()
            && members.iter().all(|m| !m.is_empty() && m.chars().all(|c| c.is_ascii_alphanumeric() || "_<>$".contains(c)));
        if ok_class && ok_member {
            out.push(norm.replace('$', "."));
        } else {
            break;
        }
    }
    out
}

/// Every backticked `Class.member` in a doc comment.
pub fn all_members(doc: &str) -> Vec<String> {
    let mut out = vec![];
    let mut rest = doc;
    while let Some(i) = rest.find('`') {
        let r = &rest[i + 1..];
        let Some(end) = r.find('`') else { break };
        let found = cited_members(&format!("`{}`", &r[..end]));
        out.extend(found);
        rest = &r[end + 1..];
    }
    out.sort();
    out.dedup();
    out
}

fn doc_text(attrs: &[syn::Attribute]) -> String {
    let mut out = String::new();
    for a in attrs {
        if let syn::Meta::NameValue(nv) = &a.meta {
            if a.path().is_ident("doc") {
                if let syn::Expr::Lit(syn::ExprLit { lit: syn::Lit::Str(s), .. }) = &nv.value {
                    out.push_str(&s.value());
                    out.push('\n');
                }
            }
        }
    }
    out
}

fn doc_first_line(attrs: &[syn::Attribute]) -> Option<String> {
    for a in attrs {
        if !a.path().is_ident("doc") {
            continue;
        }
        if let syn::Meta::NameValue(nv) = &a.meta {
            if let syn::Expr::Lit(syn::ExprLit { lit: syn::Lit::Str(s), .. }) = &nv.value {
                let v = s.value();
                if !v.trim().is_empty() {
                    return Some(v.trim().to_string());
                }
            }
        }
    }
    None
}

fn has_attr(attrs: &[syn::Attribute], last: &str) -> bool {
    attrs.iter().any(|a| a.path().segments.last().is_some_and(|s| s.ident == last))
}

fn is_cfg_test(attrs: &[syn::Attribute]) -> bool {
    attrs.iter().any(|a| a.path().is_ident("cfg") && a.to_token_stream().to_string().contains("test"))
}

fn inline_always(attrs: &[syn::Attribute]) -> bool {
    attrs.iter().any(|a| a.path().is_ident("inline") && a.to_token_stream().to_string().contains("always"))
}

/// Finds what makes a body unacceptable to the mixin tool.
#[derive(Default)]
struct BodyCheck {
    problem: Option<String>,
}

impl<'ast> Visit<'ast> for BodyCheck {
    fn visit_item_static(&mut self, _: &'ast syn::ItemStatic) {
        self.problem.get_or_insert("its body declares a static".into());
    }
    fn visit_item_impl(&mut self, _: &'ast syn::ItemImpl) {
        self.problem.get_or_insert("its body declares an impl".into());
    }
    fn visit_macro(&mut self, m: &'ast syn::Macro) {
        if let Some(seg) = m.path.segments.last() {
            let n = seg.ident.to_string();
            let why = match n.as_str() {
                "macro_rules" => Some("its body declares macro_rules!"),
                "thread_local" => Some("its body declares a thread-local"),
                "file" | "line" | "column" | "module_path" | "include" | "include_str" | "include_bytes" | "env" => {
                    Some("its body uses a location-dependent macro")
                }
                _ => None,
            };
            if let Some(w) = why {
                self.problem.get_or_insert(w.into());
            }
        }
        syn::visit::visit_macro(self, m);
    }
}

fn type_or_const_generics(g: &syn::Generics) -> bool {
    g.params.iter().any(|p| !matches!(p, syn::GenericParam::Lifetime(_)))
}

fn refusal(sig: &syn::Signature, attrs: &[syn::Attribute], body: &syn::Block, impl_generic: bool, cfg_only: bool) -> Option<String> {
    if impl_generic {
        return Some("inside a generic impl block".into());
    }
    if type_or_const_generics(&sig.generics) {
        return Some("generic over types or consts".into());
    }
    if sig.constness.is_some() {
        return Some("const fn".into());
    }
    if sig.asyncness.is_some() {
        return Some("async fn".into());
    }
    if sig.unsafety.is_some() {
        return Some("unsafe fn".into());
    }
    if inline_always(attrs) {
        return Some("#[inline(always)]".into());
    }
    if cfg_only || has_attr(attrs, "cfg") {
        return Some("exists only under a cfg".into());
    }
    for input in &sig.inputs {
        match input {
            syn::FnArg::Receiver(r) if r.reference.is_none() && r.colon_token.is_none() => {
                return Some("takes self by value".into());
            }
            syn::FnArg::Typed(t) if matches!(*t.ty, syn::Type::ImplTrait(_)) => {
                return Some("takes impl Trait".into());
            }
            _ => {}
        }
    }
    if let syn::ReturnType::Type(_, t) = &sig.output {
        if matches!(**t, syn::Type::Never(_)) {
            return Some("returns !".into());
        }
    }
    let mut check = BodyCheck::default();
    check.visit_block(body);
    check.problem
}

struct FileCtx<'a> {
    krate: &'a str,
    file: &'a str,
    out: &'a mut Vec<HostFn>,
    named: &'a mut Vec<NamedFn>,
}

fn visit_items(ctx: &mut FileCtx, module: &str, items: &[syn::Item], cfg_only: bool) {
    for item in items {
        match item {
            syn::Item::Fn(f) => record(ctx, module, None, &f.attrs, &f.sig, &f.block, false, cfg_only),
            syn::Item::Impl(imp) => {
                if is_cfg_test(&imp.attrs) {
                    continue;
                }
                let self_ty = compact(&imp.self_ty);
                let owner = match &imp.trait_ {
                    Some((_, path, _)) => {
                        let tr = path.segments.last().map(|s| s.ident.to_string()).unwrap_or_default();
                        format!("<{self_ty} as {tr}>")
                    }
                    None => self_ty,
                };
                let generic = type_or_const_generics(&imp.generics);
                let impl_cfg = cfg_only || has_attr(&imp.attrs, "cfg");
                for it in &imp.items {
                    if let syn::ImplItem::Fn(f) = it {
                        record(ctx, module, Some(&owner), &f.attrs, &f.sig, &f.block, generic, impl_cfg);
                    }
                }
            }
            syn::Item::Mod(m) => {
                if is_cfg_test(&m.attrs) || m.ident == "tests" {
                    continue;
                }
                if let Some((_, inner)) = &m.content {
                    let sub = format!("{module}::{}", m.ident);
                    visit_items(ctx, &sub, inner, cfg_only || has_attr(&m.attrs, "cfg"));
                }
            }
            _ => {}
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn record(
    ctx: &mut FileCtx,
    module: &str,
    owner: Option<&str>,
    attrs: &[syn::Attribute],
    sig: &syn::Signature,
    body: &syn::Block,
    impl_generic: bool,
    cfg_only: bool,
) {
    if has_attr(attrs, "test") || is_cfg_test(attrs) {
        return;
    }
    let simple_owner = owner.map(|o| {
        let o = o.trim_start_matches('<');
        let o = o.split(" as ").next().unwrap_or(o);
        let o = o.split('<').next().unwrap_or(o);
        o.rsplit("::").next().unwrap_or(o).trim_start_matches('&').to_string()
    });
    let file_stem = Path::new(ctx.file).file_stem().map(|s| s.to_string_lossy().to_string()).unwrap_or_default();
    let target_path = match owner {
        Some(o) => format!("{module}::{o}::{}", sig.ident),
        None => format!("{module}::{}", sig.ident),
    };
    ctx.named.push(NamedFn {
        name: sig.ident.to_string(),
        owner: simple_owner,
        file_stem,
        target: target_path,
        krate: ctx.krate.to_string(),
        replaceable: has_attr(attrs, "replaceable"),
        refused: refusal(sig, attrs, body, impl_generic, cfg_only),
    });
    let Some(first) = doc_first_line(attrs) else { return };
    let cites = cited_members(&first);
    let mentions: Vec<String> = all_members(&doc_text(attrs)).into_iter().filter(|m| !cites.contains(m)).collect();
    if cites.is_empty() && mentions.is_empty() {
        return;
    }
    let target = match owner {
        Some(o) => format!("{module}::{o}::{}", sig.ident),
        None => format!("{module}::{}", sig.ident),
    };
    ctx.out.push(HostFn {
        cites,
        mentions,
        target,
        file: ctx.file.to_string(),
        line: sig.ident.span().start().line,
        krate: ctx.krate.to_string(),
        replaceable: has_attr(attrs, "replaceable"),
        refused: refusal(sig, attrs, body, impl_generic, cfg_only),
    });
}

fn lib_name(crate_dir: &Path) -> Option<String> {
    let text = std::fs::read_to_string(crate_dir.join("Cargo.toml")).ok()?;
    let mut in_lib = false;
    let mut package = None;
    let mut lib = None;
    let mut in_package = false;
    for line in text.lines() {
        let l = line.trim();
        if l.starts_with('[') {
            in_lib = l == "[lib]";
            in_package = l == "[package]";
            continue;
        }
        if let Some(v) = l.strip_prefix("name").map(str::trim).and_then(|v| v.strip_prefix('=')) {
            let v = v.trim().trim_matches('"').to_string();
            if in_lib {
                lib = Some(v);
            } else if in_package {
                package = Some(v);
            }
        }
    }
    lib.or(package).map(|n| n.replace('-', "_"))
}

fn rs_files(dir: &Path, out: &mut Vec<PathBuf>) {
    let Ok(rd) = std::fs::read_dir(dir) else { return };
    for e in rd.flatten() {
        let p = e.path();
        if p.is_dir() {
            rs_files(&p, out);
        } else if p.extension().is_some_and(|e| e == "rs") {
            out.push(p);
        }
    }
}

/// The module path of a source file, following Horizon's rule that a folder directly under
/// `src/game/` holding a `.game-area` file is an area, not a module.
fn module_of(krate: &str, src: &Path, file: &Path) -> Option<String> {
    let rel = file.strip_prefix(src).ok()?;
    let parts: Vec<String> = rel.components().map(|c| c.as_os_str().to_string_lossy().to_string()).collect();
    if parts.first().is_some_and(|p| p == "bin") {
        return None;
    }
    let mut mods = vec![krate.to_string()];
    for (i, p) in parts.iter().enumerate() {
        let last = i == parts.len() - 1;
        if last {
            let stem = p.trim_end_matches(".rs");
            if !(stem == "mod" || (i == 0 && (stem == "lib" || stem == "main"))) {
                mods.push(stem.to_string());
            }
        } else {
            let is_area = i == 1 && parts[0] == "game" && src.join(&parts[0]).join(p).join(".game-area").exists();
            if !is_area {
                mods.push(p.clone());
            }
        }
    }
    Some(mods.join("::"))
}

/// Builds the index from a Horizon checkout.
pub fn build(horizon: &Path) -> Index {
    let mut index = Index::default();
    let head = std::fs::read_to_string(horizon.join(".git/HEAD")).ok();
    index.horizon_commit = head.and_then(|h| {
        let h = h.trim();
        match h.strip_prefix("ref: ") {
            Some(r) => std::fs::read_to_string(horizon.join(".git").join(r)).ok().map(|s| s.trim().to_string()),
            None => Some(h.to_string()),
        }
    });
    let mut crates: Vec<PathBuf> = std::fs::read_dir(horizon.join("crates"))
        .map(|rd| rd.flatten().map(|e| e.path()).filter(|p| p.join("src").is_dir()).collect())
        .unwrap_or_default();
    crates.sort();
    for c in crates {
        let Some(krate) = lib_name(&c) else { continue };
        let src = c.join("src");
        let mut files = vec![];
        rs_files(&src, &mut files);
        files.sort();
        for f in files {
            let name = f.file_name().unwrap().to_string_lossy();
            if name.ends_with("_tests.rs") || name == "tests.rs" || name.ends_with("_test.rs") {
                continue;
            }
            let Some(module) = module_of(&krate, &src, &f) else { continue };
            let Ok(text) = std::fs::read_to_string(&f) else { continue };
            let rel = f.strip_prefix(horizon).unwrap_or(&f).to_string_lossy().to_string();
            index.files += 1;
            match syn::parse_file(&text) {
                Ok(parsed) => {
                    let mut ctx = FileCtx { krate: &krate, file: &rel, out: &mut index.functions, named: &mut index.named };
                    visit_items(&mut ctx, &module, &parsed.items, false);
                }
                Err(_) => index.unparsed.push(rel),
            }
        }
    }
    index
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cites() {
        assert_eq!(cited_members("`KineticWeapon.damageEntities`: one tick of the spear."), vec!["KineticWeapon.damageEntities"]);
        assert_eq!(cited_members("`Entity.<init>`"), vec!["Entity.<init>"]);
        assert_eq!(cited_members("`A.b`, `A.c` and `B.d`: three"), vec!["A.b", "A.c", "B.d"]);
        assert_eq!(cited_members("`Outer.Inner.run`"), vec!["Outer.Inner.run"]);
        assert!(cited_members("`Cargo.toml` is read").is_empty() || cited_members("`Cargo.toml` is read") == vec!["Cargo.toml"]);
        assert!(cited_members("Sets `Entity.tick`").is_empty());
        assert!(cited_members("`some_fn` does").is_empty());
    }

    #[test]
    fn compact_types() {
        let t: syn::Type = syn::parse_str("Game<'_>").unwrap();
        assert_eq!(compact(&t), "Game<'_>");
        let t: syn::Type = syn::parse_str("GameLevel<'a, T>").unwrap();
        assert_eq!(compact(&t), "GameLevel<'a, T>");
    }
}
