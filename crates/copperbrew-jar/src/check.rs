//! Checks a set of jars against each other and against the Minecraft version Copperbrew runs:
//! which jars run natively, which need a version pack, and which dependencies are missing or
//! the wrong version.

use crate::version::{compare, satisfies, satisfies_forge};
use crate::{JarReport, Loader, Naming};
use serde::Serialize;
use std::cmp::Ordering;

/// Ids the host provides itself, through Copperbrew's loader bridges.
const HOST_IDS: &[&str] = &[
    "minecraft", "java", "fabricloader", "fabric-loader", "quilt_loader", "neoforge", "forge", "fml",
    "javafml", "lowcodefml", "mcp", "mixinextras", "FML", "Forge", "mod_MinecraftForge",
];

#[derive(Debug, Clone, Serialize)]
#[serde(tag = "kind", rename_all = "kebab-case")]
pub enum Era {
    /// Built for the target version: runs without a version pack.
    Native,
    /// Built for an older version: needs that version pack.
    Older { version: String },
    /// Built only for a newer version than the target: cannot run.
    Newer { version: String },
    Unknown,
}

#[derive(Debug, Clone, Serialize)]
#[serde(tag = "kind", rename_all = "kebab-case")]
pub enum DepStatus {
    Host,
    Found { file: String, version: String },
    WrongVersion { file: String, version: String },
    Missing,
}

#[derive(Debug, Clone, Serialize)]
pub struct DepCheck {
    pub id: String,
    pub requirement: String,
    pub required: bool,
    pub status: DepStatus,
}

#[derive(Debug, Clone, Serialize)]
pub struct JarCheck {
    pub file: String,
    pub era: Era,
    pub deps: Vec<DepCheck>,
}

/// The lowest version a requirement names, as a hint of what the mod was built for.
fn named_version(req: &str) -> Option<String> {
    let mut best: Option<String> = None;
    for tok in req.split(|c: char| !(c.is_ascii_alphanumeric() || c == '.' || c == '-')) {
        let tok = tok.trim_matches('-');
        if tok.chars().next().is_some_and(|c| c.is_ascii_digit()) && tok.contains('.') {
            let tok = tok.trim_end_matches(".x").to_string();
            if best.as_ref().is_none_or(|b| compare(&tok, b) == Ordering::Less) {
                best = Some(tok);
            }
        }
    }
    best
}

fn meets(loader: Loader, have: &str, req: &str) -> bool {
    match loader {
        Loader::LegacyForge if req == "*" || !have.starts_with(|c: char| c.is_ascii_digit()) => true, // known only once it runs
        Loader::Forge | Loader::NeoForge | Loader::LegacyForge => satisfies_forge(have, req),
        _ => satisfies(have, req),
    }
}

/// What a jar's other metadata says about the Minecraft version it was built for, when its
/// `minecraft` requirement is open-ended (`>=1.21`) and so says nothing about the upper end.
fn version_hint(r: &JarReport) -> Option<String> {
    for d in &r.depends {
        match d.id.as_str() {
            // NeoForge versions encode Minecraft's: 21.1.x is 1.21.1, 26.3.x is 26.3.
            "neoforge" => {
                let v = named_version(&d.requirement)?;
                let p: Vec<&str> = v.split('.').collect();
                if p.len() >= 2 {
                    let (major, minor) = (p[0].parse::<u32>().ok()?, p[1]);
                    if major == 20 && r.loader == Loader::NeoForge {
                        // `neoforge.mods.toml` came with 1.20.5, so an older minimum is left from before: 1.21.1's mods.
                        return Some("1.21.1".into());
                    }
                    return Some(if major >= 26 { format!("{major}.{minor}") } else if minor == "0" { format!("1.{major}") } else { format!("1.{major}.{minor}") });
                }
            }
            // Fabric API builds carry the Minecraft version as build metadata: 0.116.6+1.21.1.
            "fabric-api" | "fabric" => {
                if let Some((_, mc)) = d.requirement.split_once('+') {
                    let mc: String = mc.chars().take_while(|c| c.is_ascii_digit() || *c == '.').collect();
                    if !mc.is_empty() {
                        return Some(mc);
                    }
                }
            }
            _ => {}
        }
    }
    forge_generation(r)
}

/// The last Minecraft of the generation a Forge mod's code belongs to, when only its code tells:
/// `func_1234_a` names ended with 1.16.5, `mcmod.info` with 1.12.2, the `cpw.mods.fml` package with 1.7.10.
fn forge_generation(r: &JarReport) -> Option<String> {
    let v = match r.loader {
        Loader::Forge if r.naming == Naming::Srg => "1.16.5",
        Loader::LegacyForge if r.cpw_classes > 0 => "1.7.10",
        Loader::LegacyForge => "1.12.2",
        _ => return None,
    };
    Some(v.into())
}

/// What an undeclared Fabric jar's code was built for at the latest: the last classes of 1.20.1 and of 1.21.1.
fn fabric_generation(r: &JarReport) -> Option<String> {
    match r.nested.iter().map(|n| n.newest_class).fold(r.newest_class, u32::max) {
        _ if r.loader != Loader::Fabric => None,
        1..=8587 => Some("1.20.1".into()),
        8588..=9830 => Some("1.21.1".into()),
        _ => None,
    }
}

fn era(r: &JarReport, target: &str) -> Era {
    if let Some(until) = r.code_until.filter(|v| compare(target, v) == Ordering::Greater) {
        let named = r.minecraft.as_deref().and_then(named_version).or_else(|| version_hint(r));
        let v = named.filter(|v| compare(v, until) != Ordering::Greater && r.code_since.is_none_or(|s| compare(v, s) != Ordering::Less));
        return Era::Older { version: v.unwrap_or_else(|| until.into()) };
    }
    if let Some(since) = r.code_since.filter(|v| compare(target, v) == Ordering::Less) {
        return Era::Newer { version: since.into() };
    }
    let inner = r.nested.iter().filter(|_| r.loader == Loader::Fabric).map(|n| n.naming); // a jar of jars
    let obfuscated = inner.chain([r.naming]).any(|n| matches!(n, Naming::Intermediary | Naming::Srg));
    let Some(req) = r.minecraft.clone().or_else(|| r.nested.iter().find_map(|n| n.minecraft.clone())) else {
        return match version_hint(r).or_else(|| fabric_generation(r)) {
            Some(_) if r.code_until.is_some() => Era::Native,
            Some(v) => classify(&v, target),
            None if obfuscated => Era::Older { version: "an older version (not declared)".into() },
            None => Era::Unknown,
        };
    };
    if req.contains('$') {
        // An unexpanded build placeholder such as `$mcversion`.
        return if let Some(v) = version_hint(r).or_else(|| fabric_generation(r)) { classify(&v, target) } else if obfuscated { Era::Older { version: "an older version (not declared)".into() } } else { Era::Unknown };
    }
    // Old Forge's mcversion is the exact version, not a minimum.
    let fits = if r.loader == Loader::LegacyForge { compare(target, &req) == Ordering::Equal } else { meets(r.loader, target, &req) };
    if fits {
        if r.code_until.is_some() {
            return Era::Native; // the code says so too, whatever its other requirements' minimums are
        }
        // Minecraft 26.1 dropped obfuscation, so Intermediary or SRG names mean an older build,
        // whatever an open-ended requirement says. Other metadata can also pin the version.
        if obfuscated && compare(target, "26.1") != Ordering::Less {
            let v = version_hint(r).or_else(|| named_version(&req)).unwrap_or_else(|| "an older version".into());
            return Era::Older { version: v };
        }
        if r.loader == Loader::LegacyForge && req != "*" {
            return Era::Native; // named exactly, so its generation's code has nothing to add
        }
        // An old Fabric mod for "1.20 or later" runs on 1.20's versions, not on 1.21's.
        let line = |v: &str| v.split('.').take(2).collect::<Vec<_>>().join(".");
        let made = fabric_generation(r).filter(|_| compare(target, "26.1") == Ordering::Less);
        let least = if made.as_deref() == Some(target) { None } else { made.and_then(|m| named_version(&req).or(Some(m))).filter(|v| line(v) != line(target)) };
        return match version_hint(r).or(least) {
            Some(v) if compare(&v, target) != Ordering::Equal => classify(&v, target),
            _ => Era::Native,
        };
    }
    match named_version(&req) {
        Some(v) => classify(&v, target),
        None => Era::Unknown,
    }
}

fn classify(v: &str, target: &str) -> Era {
    match compare(v, target) {
        Ordering::Greater => Era::Newer { version: v.to_string() },
        Ordering::Equal => Era::Native,
        Ordering::Less => Era::Older { version: v.to_string() },
    }
}

/// Mod ids that more than one jar in the set provides, with the jars: the loader would refuse
/// to start, or pick one silently.
pub fn duplicates(reports: &[JarReport]) -> Vec<(String, Vec<String>)> {
    let mut by_id: std::collections::BTreeMap<String, Vec<String>> = Default::default();
    for r in reports {
        for m in &r.mods {
            by_id.entry(m.id.clone()).or_default().push(format!("{} ({})", r.file, m.version));
        }
    }
    by_id.into_iter().filter(|(_, v)| v.len() > 1).collect()
}

pub fn check(reports: &[JarReport], target: &str) -> Vec<JarCheck> {
    let mut provided: Vec<(String, String, String)> = vec![];
    for r in reports {
        for (id, v) in r.all_ids() {
            provided.push((id, v, r.file.clone()));
        }
    }
    reports
        .iter()
        .map(|r| {
            let era = era(r, target);
            let deps = r
                .depends
                .iter()
                .filter(|d| !r.mods.iter().any(|m| m.id == d.id))
                .map(|d| {
                    // Fabric's API made for Forge names its parts fabric_api, fabric_biome_api_v1.
                    let id = if d.id == "fabric" { "fabric-api" } else { d.id.as_str() };
                    let status = if HOST_IDS.contains(&id) || r.loader == Loader::LegacyForge && HOST_IDS.contains(&id.to_ascii_lowercase().as_str()) {
                        DepStatus::Host
                    } else {
                        let candidates: Vec<_> = provided.iter().filter(|(pid, _, _)| pid == id || pid.replace('_', "-") == id || r.loader == Loader::LegacyForge && pid.eq_ignore_ascii_case(id)).collect();
                        match candidates.iter().find(|(_, v, _)| meets(r.loader, v, &d.requirement)) {
                            Some((_, v, f)) => DepStatus::Found { file: f.clone(), version: v.clone() },
                            None => match candidates.first() {
                                Some((_, v, f)) => DepStatus::WrongVersion { file: f.clone(), version: v.clone() },
                                None => DepStatus::Missing,
                            },
                        }
                    };
                    DepCheck { id: d.id.clone(), requirement: d.requirement.clone(), required: d.required, status }
                })
                .collect();
            JarCheck { file: r.file.clone(), era, deps }
        })
        .collect()
}
