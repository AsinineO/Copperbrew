//! Reads Minecraft mod jars without running them: which loader and Minecraft version a jar is
//! built for, what it depends on, what it nests, and what it asks of the game (mixins, core
//! mods, access changes, rendering APIs). Nothing here loads or executes mod code.

pub mod check;
pub mod classfile;
pub mod mixin;
pub mod uses;
pub mod version;

use serde::Serialize;
use std::collections::BTreeMap;
use std::io::{Read, Seek};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "kebab-case")]
pub enum Loader {
    Fabric,
    Quilt,
    NeoForge,
    /// Forge 1.13 and later (`META-INF/mods.toml`).
    Forge,
    /// Forge 1.12.2 and earlier (`mcmod.info`).
    LegacyForge,
    /// A plain library with no mod metadata.
    Library,
}

/// How the jar names Minecraft's classes, which decides the mapping table a version pack needs.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "kebab-case")]
pub enum Naming {
    /// Official Mojang names (NeoForge, and every loader from 26.1 on).
    Mojang,
    /// Fabric's Intermediary names (`class_1234`), Fabric up to 1.21.11.
    Intermediary,
    /// Forge's SRG names (`func_1234_a`), Forge up to 1.16.5 and 1.7.10-era mods.
    Srg,
    /// No Minecraft references found.
    None,
}

#[derive(Debug, Clone, Serialize)]
pub struct Dependency {
    pub id: String,
    /// The version requirement as written in the jar.
    pub requirement: String,
    pub required: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct ModEntry {
    pub id: String,
    pub version: String,
    pub name: Option<String>,
    pub license: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize)]
pub struct MixinConfig {
    pub file: String,
    pub package: Option<String>,
    /// A config plugin decides at load time which mixins apply, so its code must run first.
    pub plugin: Option<String>,
    pub common: usize,
    pub client: usize,
    pub server: usize,
}

#[derive(Debug, Clone, Serialize)]
pub struct JarReport {
    pub file: String,
    pub loader: Loader,
    pub mods: Vec<ModEntry>,
    /// Extra mod ids this jar answers to (Fabric `provides`).
    pub provides: Vec<String>,
    pub minecraft: Option<String>,
    pub depends: Vec<Dependency>,
    pub mixin_configs: Vec<MixinConfig>,
    /// Classes that use each mixin annotation, by annotation name.
    pub mixin_kinds: BTreeMap<String, usize>,
    pub access_wideners: Vec<String>,
    pub access_transformers: Vec<String>,
    /// `FMLCorePlugin` (1.7.10 to 1.12.2): code that runs before the game and may rewrite classes.
    pub core_mod: Option<String>,
    pub tweak_class: Option<String>,
    /// `FMLModType` from the manifest (LIBRARY, GAMELIBRARY, LANGPROVIDER).
    pub mod_type: Option<String>,
    /// Service files that make this jar a language provider or loader plugin.
    pub language_providers: Vec<String>,
    pub classes: usize,
    /// Highest class file version, as a Java release (52 is Java 8, 65 Java 21, 69 Java 25).
    pub java: Option<u16>,
    pub naming: Naming,
    /// Classes referring to Forge's own package before 1.8, `cpw.mods.fml`.
    pub cpw_classes: usize,
    /// The Minecraft versions the code itself fits, from what it calls Minecraft's classes and members.
    pub code_since: Option<&'static str>,
    pub code_until: Option<&'static str>,
    /// The highest `class_1234` the code names: Fabric's numbers only grow from one Minecraft to the next.
    pub newest_class: u32,
    pub native_libraries: Vec<String>,
    /// Classes referring to LWJGL OpenGL directly (old rendering).
    pub opengl_classes: usize,
    /// Classes referring to Blaze3D, Minecraft's own rendering layer.
    pub blaze3d_classes: usize,
    pub nested: Vec<JarReport>,
    pub warnings: Vec<String>,
}

/// Minecraft classes that came or went (or were renamed) with a version: the first and last it is in.
const VERSION_MARKS: &[(&str, Option<&str>, Option<&str>)] = &[
    ("net/minecraft/resources/Identifier", Some("1.21.11"), None),
    ("net/minecraft/resources/ResourceLocation", None, Some("1.21.10")),
    ("net/minecraft/client/renderer/entity/state/", Some("1.21.2"), None),
    ("net/minecraft/world/InteractionResultHolder", None, Some("1.21.1")),
    ("net/minecraft/world/ItemInteractionResult", Some("1.20.5"), Some("1.21.1")),
    ("net/minecraft/core/component/", Some("1.20.5"), None),
    ("net/neoforged/neoforge/", Some("1.20.2"), None),
    ("net/minecraft/client/gui/GuiGraphics", Some("1.20"), None),
    ("net/minecraft/client/gui/GuiComponent", None, Some("1.19.4")),
    ("net/minecraft/core/registries/BuiltInRegistries", Some("1.19.3"), None),
    ("net/minecraft/util/RandomSource", Some("1.19"), None),
    ("net/minecraft/network/chat/TextComponent", None, Some("1.18.2")),
];

/// Forge's `m_1234_` and `f_1234_` names: 1.17 to 1.20.4.
fn has_numbered_member(b: &[u8]) -> bool {
    b.windows(4).enumerate().any(|(i, w)| {
        matches!(w[0], b'm' | b'f')
            && w[1] == b'_'
            && w[2].is_ascii_digit()
            && w[3].is_ascii_digit()
            && b[i + 2..].iter().position(|c| !c.is_ascii_digit()).is_some_and(|end| end >= 3 && b[i + 2 + end] == b'_')
    })
}

fn newest_class(b: &[u8]) -> u32 {
    let name = b"/class_";
    let numbers = b.windows(name.len()).enumerate().filter(|(_, w)| w == name);
    numbers
        .filter_map(|(i, _)| {
            let digits: String = b[i + name.len()..].iter().take(6).take_while(|c| c.is_ascii_digit()).map(|c| *c as char).collect();
            digits.parse().ok()
        })
        .max()
        .unwrap_or(0)
}

#[test]
fn the_newest_class_is_the_highest_number() {
    assert_eq!(newest_class(b"\x01Lnet/minecraft/class_9331;net/minecraft/class_1297$class_2 my/class_name"), 9331);
}

/// The narrowest span all of a jar's marks agree on. Marks that contradict each other (code for several
/// versions in one jar) say nothing.
fn code_span(marks: &[(Option<&'static str>, Option<&'static str>)]) -> (Option<&'static str>, Option<&'static str>) {
    let since = marks.iter().filter_map(|m| m.0).max_by(|a, b| version::compare(a, b));
    let until = marks.iter().filter_map(|m| m.1).min_by(|a, b| version::compare(a, b));
    match (since, until) {
        (Some(s), Some(u)) if version::compare(s, u) == std::cmp::Ordering::Greater => (None, None),
        span => span,
    }
}

const MIXIN_KINDS: &[(&str, &str)] = &[
    ("Lorg/spongepowered/asm/mixin/injection/Inject;", "Inject"),
    ("Lorg/spongepowered/asm/mixin/injection/Redirect;", "Redirect"),
    ("Lorg/spongepowered/asm/mixin/injection/ModifyArg;", "ModifyArg"),
    ("Lorg/spongepowered/asm/mixin/injection/ModifyArgs;", "ModifyArgs"),
    ("Lorg/spongepowered/asm/mixin/injection/ModifyVariable;", "ModifyVariable"),
    ("Lorg/spongepowered/asm/mixin/injection/ModifyConstant;", "ModifyConstant"),
    ("Lorg/spongepowered/asm/mixin/Overwrite;", "Overwrite"),
    ("Lorg/spongepowered/asm/mixin/gen/Accessor;", "Accessor"),
    ("Lorg/spongepowered/asm/mixin/gen/Invoker;", "Invoker"),
    ("Lorg/spongepowered/asm/mixin/Unique;", "Unique"),
    ("Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;", "WrapOperation"),
    ("Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;", "ModifyExpressionValue"),
    ("Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;", "ModifyReturnValue"),
    ("Lcom/llamalad7/mixinextras/injector/WrapWithCondition;", "WrapWithCondition"),
    ("Lcom/llamalad7/mixinextras/injector/v2/WrapWithCondition;", "WrapWithCondition"),
    ("Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;", "WrapMethod"),
];

/// Reads one jar from bytes. `name` is only used in the report.
pub fn read_jar(name: &str, bytes: &[u8]) -> Result<JarReport, String> {
    let mut zip = zip::ZipArchive::new(std::io::Cursor::new(bytes)).map_err(|e| format!("{name}: not a readable jar: {e}"))?;
    analyse(name, &mut zip, 0)
}

fn read_entry<R: Read + Seek>(zip: &mut zip::ZipArchive<R>, path: &str) -> Option<Vec<u8>> {
    let mut f = zip.by_name(path).ok()?;
    let mut out = Vec::with_capacity(f.size() as usize);
    f.read_to_end(&mut out).ok()?;
    Some(out)
}

fn read_text<R: Read + Seek>(zip: &mut zip::ZipArchive<R>, path: &str) -> Option<String> {
    read_entry(zip, path).map(|b| String::from_utf8_lossy(&b).trim_start_matches('\u{feff}').to_string())
}

/// A main-section attribute of a jar manifest. The manifest format wraps lines at 72 bytes and
/// continues them on the next line after one space, so a long value (Balm's `MixinConfigs`, for
/// one) has to be joined back together before it is read.
fn manifest_attr(manifest: &str, key: &str) -> Option<String> {
    let mut logical: Vec<String> = Vec::new();
    for line in manifest.lines() {
        match (line.strip_prefix(' '), logical.last_mut()) {
            (Some(rest), Some(last)) => last.push_str(rest),
            _ => logical.push(line.to_string()),
        }
    }
    let prefix = format!("{key}:");
    logical.iter().find_map(|l| l.strip_prefix(&prefix).map(|v| v.trim().to_string())).filter(|v| !v.is_empty())
}

#[cfg(test)]
mod manifest_tests {
    use super::manifest_attr;

    #[test]
    fn joins_continuation_lines() {
        // As Balm 26.3.0.4's manifest has it: the value is wrapped after 72 bytes.
        let manifest = "Manifest-Version: 1.0\r\nMixinConfigs: balm.mixins.json,balm.api.mixins.json,balm.fabric.mixins.j\r\n son\r\nFabric-Mixin-Version: 0.17.4\r\n";
        assert_eq!(
            manifest_attr(manifest, "MixinConfigs").as_deref(),
            Some("balm.mixins.json,balm.api.mixins.json,balm.fabric.mixins.json")
        );
        assert_eq!(manifest_attr(manifest, "Fabric-Mixin-Version").as_deref(), Some("0.17.4"));
        assert_eq!(manifest_attr(manifest, "FMLAT"), None);
    }
}

#[cfg(test)]
mod code_span_tests {
    use super::*;

    #[test]
    fn narrows_and_gives_up_on_contradictions() {
        assert_eq!(code_span(&[(Some("1.17"), Some("1.20.4")), (Some("1.20"), None), (Some("1.19"), None)]), (Some("1.20"), Some("1.20.4")));
        assert_eq!(code_span(&[(Some("1.21.11"), None), (None, Some("1.21.10"))]), (None, None));
        assert!(has_numbered_member(b"xx m_12345_ y") && !has_numbered_member(b"m_12 f_x_ item_1234_"[..12].as_ref()));
    }
}

fn contains(hay: &[u8], needle: &[u8]) -> bool {
    hay.windows(needle.len()).any(|w| w == needle)
}

fn analyse<R: Read + Seek>(name: &str, zip: &mut zip::ZipArchive<R>, depth: u32) -> Result<JarReport, String> {
    let names: Vec<String> = (0..zip.len()).filter_map(|i| zip.by_index(i).ok().map(|f| f.name().to_string())).collect();
    let mut r = JarReport {
        file: name.to_string(),
        loader: Loader::Library,
        mods: vec![],
        provides: vec![],
        minecraft: None,
        depends: vec![],
        mixin_configs: vec![],
        mixin_kinds: BTreeMap::new(),
        access_wideners: vec![],
        access_transformers: vec![],
        core_mod: None,
        tweak_class: None,
        mod_type: None,
        language_providers: vec![],
        classes: 0,
        java: None,
        naming: Naming::None,
        cpw_classes: 0,
        code_since: None,
        code_until: None,
        newest_class: 0,
        native_libraries: vec![],
        opengl_classes: 0,
        blaze3d_classes: 0,
        nested: vec![],
        warnings: vec![],
    };
    let manifest = read_text(zip, "META-INF/MANIFEST.MF").unwrap_or_default();
    r.core_mod = manifest_attr(&manifest, "FMLCorePlugin");
    r.tweak_class = manifest_attr(&manifest, "TweakClass");
    r.mod_type = manifest_attr(&manifest, "FMLModType");
    let impl_version = manifest_attr(&manifest, "Implementation-Version");
    let mut mixin_files: Vec<String> = manifest_attr(&manifest, "MixinConfigs")
        .map(|v| v.split(',').map(|s| s.trim().to_string()).collect())
        .unwrap_or_default();
    let mut nested_paths: Vec<String> = vec![];

    if let Some(text) = read_text(zip, "fabric.mod.json") {
        let text = text.replace(char::is_control, " "); // Fabric takes line breaks inside its texts
        r.loader = Loader::Fabric;
        read_fabric(&text, &mut r, &mut mixin_files, &mut nested_paths);
    } else if let Some(text) = read_text(zip, "quilt.mod.json") {
        r.loader = Loader::Quilt;
        read_quilt(&text, &mut r, &mut mixin_files);
    } else if let Some(text) = read_text(zip, "META-INF/neoforge.mods.toml") {
        r.loader = Loader::NeoForge;
        read_mods_toml(&text, &mut r, &mut mixin_files, impl_version.as_deref(), true);
    } else if let Some(text) = read_text(zip, "META-INF/mods.toml") {
        r.loader = Loader::Forge;
        read_mods_toml(&text, &mut r, &mut mixin_files, impl_version.as_deref(), false);
    } else if let Some(text) = read_text(zip, "mcmod.info") {
        r.loader = Loader::LegacyForge;
        read_mcmod_info(&text, &mut r);
    }
    if r.loader == Loader::LegacyForge || r.core_mod.is_some() {
        if r.loader == Loader::Library {
            r.loader = Loader::LegacyForge;
        }
    }
    if let Some(meta) = read_text(zip, "META-INF/jarjar/metadata.json") {
        if let Ok(v) = serde_json::from_str::<serde_json::Value>(&meta) {
            for j in v["jars"].as_array().into_iter().flatten() {
                if let Some(p) = j["path"].as_str() {
                    nested_paths.push(p.to_string());
                }
            }
        }
    }
    for n in &names {
        if n.starts_with("META-INF/services/") {
            let svc = &n["META-INF/services/".len()..];
            if svc.ends_with("IModLanguageProvider") || svc.ends_with("IModLanguageLoader") || svc.ends_with("LanguageAdapter") {
                r.language_providers.push(svc.to_string());
            }
        }
        if n.ends_with(".accesswidener") || n.ends_with(".classtweaker") {
            r.access_wideners.push(n.clone());
        }
        if n.ends_with("accesstransformer.cfg") || n.ends_with("_at.cfg") {
            r.access_transformers.push(n.clone());
        }
        if [".so", ".dll", ".dylib", ".jnilib"].iter().any(|e| n.ends_with(e)) {
            r.native_libraries.push(n.clone());
        }
        // Mixin configs not declared anywhere still get read: some loaders find them by name.
        if !n.contains('/') && n.ends_with(".json") && n.contains("mixins") && !mixin_files.contains(n) {
            mixin_files.push(n.clone());
        }
    }
    if let Some(at) = manifest_attr(&manifest, "FMLAT") {
        r.access_transformers.push(format!("META-INF/{at}"));
    }
    mixin_files.sort();
    mixin_files.dedup();
    for f in &mixin_files {
        match read_text(zip, f) {
            Some(text) => match serde_json::from_str::<serde_json::Value>(&text) {
                Ok(v) => {
                    let len = |k: &str| v[k].as_array().map_or(0, |a| a.len());
                    r.mixin_configs.push(MixinConfig {
                        file: f.clone(),
                        package: v["package"].as_str().map(str::to_string),
                        plugin: v["plugin"].as_str().map(str::to_string),
                        common: len("mixins"),
                        client: len("client"),
                        server: len("server"),
                    });
                }
                Err(e) => r.warnings.push(format!("mixin config {f} is not valid JSON: {e}")),
            },
            None => r.warnings.push(format!("mixin config {f} is declared but missing")),
        }
    }

    // Class scan: counts, Java version, naming and rendering references.
    let (mut mojang, mut inter, mut srg) = (0usize, 0usize, 0usize);
    let mut marks = std::collections::BTreeSet::new();
    for n in names.iter().filter(|n| n.ends_with(".class")) {
        if n.ends_with("module-info.class") || n.starts_with("META-INF/versions/") {
            continue;
        }
        let Some(b) = read_entry(zip, n) else { continue };
        r.classes += 1;
        if b.len() > 8 && b[..4] == [0xCA, 0xFE, 0xBA, 0xBE] {
            let major = u16::from_be_bytes([b[6], b[7]]);
            let java = major.saturating_sub(44);
            r.java = Some(r.java.map_or(java, |j| j.max(java)));
        }
        if contains(&b, b"org/spongepowered/asm/mixin/Mixin") {
            let mut seen = std::collections::BTreeSet::new();
            for (desc, kind) in MIXIN_KINDS {
                if contains(&b, desc.as_bytes()) && seen.insert(*kind) {
                    *r.mixin_kinds.entry(kind.to_string()).or_default() += 1;
                }
            }
        }
        if contains(&b, b"net/minecraft/class_") || contains(&b, b"method_") && contains(&b, b"net/minecraft/") {
            inter += 1;
            r.newest_class = r.newest_class.max(newest_class(&b));
        } else if contains(&b, b"func_") || contains(&b, b"field_") && contains(&b, b"net/minecraft") {
            srg += 1;
        } else if contains(&b, b"net/minecraft/world/") || contains(&b, b"net/minecraft/core/") || contains(&b, b"net/minecraft/resources/") {
            mojang += 1;
        }
        if contains(&b, b"net/minecraft/") {
            marks.extend(VERSION_MARKS.iter().filter(|(class, ..)| contains(&b, class.as_bytes())).map(|m| (m.1, m.2)));
            if r.loader == Loader::Forge && has_numbered_member(&b) {
                marks.insert((Some("1.17"), Some("1.20.4")));
            }
        }
        if contains(&b, b"cpw/mods/fml/") {
            r.cpw_classes += 1;
        }
        if matches!(r.loader, Loader::LegacyForge | Loader::Library) && (contains(&b, b"/fml/common/Mod;") || contains(&b, b"/fml/common/DummyModContainer")) {
            if let Ok(class) = classfile::parse(&b) {
                read_legacy_class(&class, &mut r);
            }
        }
        if contains(&b, b"org/lwjgl/opengl/") {
            r.opengl_classes += 1;
        }
        if contains(&b, b"com/mojang/blaze3d/") {
            r.blaze3d_classes += 1;
        }
    }
    if r.loader == Loader::Library && r.cpw_classes > 0 {
        r.loader = Loader::LegacyForge;
    }
    if inter == 0 {
        (r.code_since, r.code_until) = code_span(&marks.into_iter().collect::<Vec<_>>());
    }
    r.naming = if inter + srg + mojang == 0 {
        Naming::None
    } else if inter >= srg && inter >= mojang {
        Naming::Intermediary
    } else if srg >= mojang {
        Naming::Srg
    } else {
        Naming::Mojang
    };

    nested_paths.sort();
    nested_paths.dedup();
    for p in nested_paths {
        if depth > 3 {
            break;
        }
        match read_entry(zip, &p) {
            Some(bytes) => match zip::ZipArchive::new(std::io::Cursor::new(bytes)) {
                Ok(mut inner) => match analyse(&p, &mut inner, depth + 1) {
                    Ok(rep) => r.nested.push(rep),
                    Err(e) => r.warnings.push(e),
                },
                Err(e) => r.warnings.push(format!("nested jar {p} is unreadable: {e}")),
            },
            None => r.warnings.push(format!("nested jar {p} is declared but missing")),
        }
    }
    Ok(r)
}

fn json_strs(v: &serde_json::Value) -> Vec<String> {
    match v {
        serde_json::Value::String(s) => vec![s.clone()],
        serde_json::Value::Array(a) => a.iter().filter_map(|x| x.as_str().map(str::to_string)).collect(),
        _ => vec![],
    }
}

fn read_fabric(text: &str, r: &mut JarReport, mixins: &mut Vec<String>, nested: &mut Vec<String>) {
    let v: serde_json::Value = match serde_json::from_str(text) {
        Ok(v) => v,
        Err(e) => {
            r.warnings.push(format!("fabric.mod.json is not valid JSON: {e}"));
            return;
        }
    };
    r.mods.push(ModEntry {
        id: v["id"].as_str().unwrap_or("?").to_string(),
        version: v["version"].as_str().unwrap_or("?").to_string(),
        name: v["name"].as_str().map(str::to_string),
        license: json_strs(&v["license"]).first().cloned(),
    });
    r.provides = json_strs(&v["provides"]);
    for (key, required) in [("depends", true), ("recommends", false)] {
        if let Some(obj) = v[key].as_object() {
            for (id, req) in obj {
                let requirement = json_strs(req).join(" || ");
                if id == "minecraft" {
                    r.minecraft = Some(requirement.clone());
                }
                r.depends.push(Dependency { id: id.clone(), requirement, required });
            }
        }
    }
    for m in v["mixins"].as_array().into_iter().flatten() {
        if let Some(s) = m.as_str() {
            mixins.push(s.to_string());
        } else if let Some(s) = m["config"].as_str() {
            mixins.push(s.to_string());
        }
    }
    for j in v["jars"].as_array().into_iter().flatten() {
        if let Some(f) = j["file"].as_str() {
            nested.push(f.to_string());
        }
    }
}

fn read_quilt(text: &str, r: &mut JarReport, mixins: &mut Vec<String>) {
    let Ok(v) = serde_json::from_str::<serde_json::Value>(text) else {
        r.warnings.push("quilt.mod.json is not valid JSON".into());
        return;
    };
    let l = &v["quilt_loader"];
    r.mods.push(ModEntry {
        id: l["id"].as_str().unwrap_or("?").into(),
        version: l["version"].as_str().unwrap_or("?").into(),
        name: l["metadata"]["name"].as_str().map(str::to_string),
        license: None,
    });
    for d in l["depends"].as_array().into_iter().flatten() {
        let (id, requirement) = match d {
            serde_json::Value::String(s) => (s.clone(), "*".to_string()),
            _ => (d["id"].as_str().unwrap_or("?").to_string(), json_strs(&d["versions"]).join(" || ")),
        };
        if id == "minecraft" {
            r.minecraft = Some(requirement.clone());
        }
        r.depends.push(Dependency { id, requirement, required: !d["optional"].as_bool().unwrap_or(false) });
    }
    mixins.extend(json_strs(&v["mixin"]));
}

fn read_mods_toml(text: &str, r: &mut JarReport, mixins: &mut Vec<String>, impl_version: Option<&str>, neo: bool) {
    let v: toml::Value = match toml::from_str(text) {
        Ok(v) => v,
        Err(e) => {
            r.warnings.push(format!("mods.toml is not valid TOML: {}", e.message()));
            return;
        }
    };
    let license = v.get("license").and_then(|x| x.as_str()).map(str::to_string);
    for m in v.get("mods").and_then(|x| x.as_array()).into_iter().flatten() {
        let mut version = m.get("version").and_then(|x| x.as_str()).unwrap_or("?").to_string();
        if version.contains("${file.jarVersion}") {
            version = impl_version.unwrap_or("?").to_string();
        }
        r.mods.push(ModEntry {
            id: m.get("modId").and_then(|x| x.as_str()).unwrap_or("?").to_string(),
            version,
            name: m.get("displayName").and_then(|x| x.as_str()).map(str::to_string),
            license: license.clone(),
        });
    }
    if let Some(deps) = v.get("dependencies").and_then(|x| x.as_table()) {
        for list in deps.values() {
            for d in list.as_array().into_iter().flatten() {
                let id = d.get("modId").and_then(|x| x.as_str()).unwrap_or("?").to_string();
                let requirement = d.get("versionRange").and_then(|x| x.as_str()).unwrap_or("*").to_string();
                let required = if neo {
                    d.get("type").and_then(|x| x.as_str()).map_or(true, |t| t.eq_ignore_ascii_case("required"))
                } else {
                    d.get("mandatory").and_then(|x| x.as_bool()).unwrap_or(true)
                        && d.get("type").and_then(|x| x.as_str()).map_or(true, |t| t.eq_ignore_ascii_case("required"))
                };
                if id == "minecraft" {
                    r.minecraft = Some(requirement.clone());
                }
                if !r.depends.iter().any(|x| x.id == id && x.requirement == requirement) {
                    r.depends.push(Dependency { id, requirement, required });
                }
            }
        }
    }
    for m in v.get("mixins").and_then(|x| x.as_array()).into_iter().flatten() {
        if let Some(c) = m.get("config").and_then(|x| x.as_str()) {
            mixins.push(c.to_string());
        }
    }
}

fn read_mcmod_info(text: &str, r: &mut JarReport) {
    let Ok(v) = serde_json::from_str::<serde_json::Value>(text) else {
        r.warnings.push("mcmod.info is not valid JSON".into());
        return;
    };
    let list = if v.is_array() { v } else { v["modList"].clone() };
    for m in list.as_array().into_iter().flatten() {
        let id = m["modid"].as_str().unwrap_or("?").to_string();
        r.mods.push(ModEntry {
            id,
            version: m["version"].as_str().unwrap_or("?").to_string(),
            name: m["name"].as_str().map(str::to_string),
            license: None,
        });
        if let Some(mc) = m["mcversion"].as_str() {
            r.minecraft = Some(mc.to_string());
        }
        // Forge goes by the code's own list (`read_legacy_class`) unless the file says otherwise.
        let required = m["useDependencyInformation"].as_bool().unwrap_or(false) || m["useDependencyInformation"].as_str() == Some("true");
        for key in ["dependencies", "requiredMods"] {
            for d in json_strs(&m[key]) {
                // Old Forge writes "modid@[range]".
                let (id, req) = d.split_once('@').map_or((d.clone(), "*".to_string()), |(a, b)| (a.to_string(), b.to_string()));
                if !r.depends.iter().any(|x| x.id == id) {
                    r.depends.push(Dependency { id, requirement: req, required: required && key == "requiredMods" });
                }
            }
        }
    }
}

/// What an old Forge mod's code says of it: `@Mod`, or a core mod's own container.
fn read_legacy_class(class: &classfile::ClassFile, r: &mut JarReport) {
    if class.super_name.as_deref().is_some_and(|s| s.ends_with("/fml/common/DummyModContainer")) {
        r.loader = Loader::LegacyForge;
        // Its id is one of the strings it names.
        r.provides.extend(class.strings.iter().filter(|s| !s.is_empty() && s.chars().all(|c| c.is_ascii_alphanumeric() || "|_-".contains(c))).cloned());
        return;
    }
    let Some(of) = class.annotations.iter().find(|a| a.type_name().ends_with("/fml/common/Mod")) else { return };
    let text = |key: &str| of.get(key).and_then(|v| v.as_str()).unwrap_or_default().to_string();
    let id = text("modid");
    if id.is_empty() {
        return;
    }
    r.loader = Loader::LegacyForge;
    let version = text("version");
    match r.mods.iter_mut().find(|m| m.id.eq_ignore_ascii_case(&id)) {
        Some(m) if !version.is_empty() => m.version = version,
        Some(_) => {}
        None => r.mods.push(ModEntry { id, version, name: None, license: None }),
    }
    for (required, id, requirement) in legacy_dependencies(&text("dependencies")) {
        match r.depends.iter_mut().find(|d| d.id.eq_ignore_ascii_case(&id)) {
            Some(d) if required => (d.required, d.requirement) = (true, requirement),
            Some(_) => {}
            None => r.depends.push(Dependency { id, requirement, required }),
        }
    }
}

/// `required-after:Mekanism@[9,);after:NotEnoughItems` as (required, id, requirement).
fn legacy_dependencies(text: &str) -> Vec<(bool, String, String)> {
    text.split(';')
        .filter_map(|one| {
            let (how, what) = one.trim().split_once(':')?;
            let (id, requirement) = what.split_once('@').unwrap_or((what, "*"));
            (id != "*").then(|| (how.starts_with("required"), id.trim().to_string(), requirement.trim().to_string()))
        })
        .collect()
}

#[cfg(test)]
mod legacy_tests {
    #[test]
    fn dependencies() {
        let read = super::legacy_dependencies("required-after:Mekanism@[9,);after:NotEnoughItems;before:*;");
        assert_eq!(read, [(true, "Mekanism".into(), "[9,)".into()), (false, "NotEnoughItems".into(), "*".into())]);
    }
}

impl JarReport {
    /// Every mod id this jar and its nested jars make available.
    pub fn all_ids(&self) -> Vec<(String, String)> {
        let mut out = vec![];
        for m in &self.mods {
            out.push((m.id.clone(), m.version.clone()));
            for p in &self.provides {
                out.push((p.clone(), m.version.clone()));
            }
        }
        if self.mods.is_empty() {
            out.extend(self.provides.iter().map(|p| (p.clone(), "?".into())));
        }
        for n in &self.nested {
            out.extend(n.all_ids());
        }
        out
    }
}
