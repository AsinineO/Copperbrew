//! What a jar uses from outside itself: the Minecraft and loader members its code calls or reads,
//! and its network payload classes. This sizes the bridge each mod needs.

use crate::classfile::{self, MemberUse};
use serde::Serialize;
use std::collections::{BTreeMap, BTreeSet};
use std::io::Read;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord, Serialize)]
#[serde(rename_all = "kebab-case")]
pub enum Origin {
    Minecraft,
    FabricApi,
    FabricLoader,
    NeoForge,
    Forge,
    Java,
    Other,
}

/// Where a referenced class comes from, by package.
pub fn origin(owner: &str) -> Origin {
    let o = owner.trim_start_matches('[').trim_start_matches('L');
    if o.starts_with("net/minecraft/") || o.starts_with("com/mojang/") {
        Origin::Minecraft
    } else if o.starts_with("net/fabricmc/fabric/") {
        Origin::FabricApi
    } else if o.starts_with("net/fabricmc/") {
        Origin::FabricLoader
    } else if o.starts_with("net/neoforged/") {
        Origin::NeoForge
    } else if o.starts_with("net/minecraftforge/") || o.starts_with("cpw/mods/") {
        Origin::Forge
    } else if o.starts_with("java/") || o.starts_with("javax/") || o.starts_with("jdk/") || o.starts_with("sun/") {
        Origin::Java
    } else {
        Origin::Other
    }
}

#[derive(Debug, Clone, Default, Serialize)]
pub struct JarUses {
    pub jar: String,
    pub classes: usize,
    /// Distinct members used, by origin. Members of the jar's own classes are left out.
    pub members: BTreeMap<Origin, BTreeSet<MemberUse>>,
    /// Classes implementing Minecraft's `CustomPacketPayload`: the mod's own network messages.
    pub payloads: Vec<String>,
}

/// Reads a jar's outside uses. Nested jars are read separately, as their own entries.
pub fn read_uses(jar: &str, bytes: &[u8]) -> Result<Vec<JarUses>, String> {
    let mut zip = zip::ZipArchive::new(std::io::Cursor::new(bytes)).map_err(|e| format!("{jar}: {e}"))?;
    let names: Vec<String> = (0..zip.len()).filter_map(|i| zip.by_index(i).ok().map(|f| f.name().to_string())).collect();
    let mut out = vec![];
    let mut this = JarUses { jar: jar.to_string(), ..Default::default() };
    let mut own: BTreeSet<String> = BTreeSet::new();
    let mut uses: Vec<MemberUse> = vec![];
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
            if let Ok(inner) = read_uses(&format!("{jar}!/{n}"), &b) {
                out.extend(inner);
            }
            continue;
        }
        let c = classfile::parse(&b).map_err(|e| format!("{jar}: {n}: {e}"))?;
        this.classes += 1;
        own.insert(c.name.clone());
        if c.interfaces.iter().any(|i| i.ends_with("/CustomPacketPayload")) {
            this.payloads.push(c.name.clone());
        }
        uses.extend(c.member_uses);
    }
    for u in uses {
        if own.contains(&u.owner) {
            continue;
        }
        this.members.entry(origin(&u.owner)).or_default().insert(u);
    }
    this.payloads.sort();
    out.insert(0, this);
    Ok(out)
}
