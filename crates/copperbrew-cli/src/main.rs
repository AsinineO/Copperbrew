//! `copperbrew scan <folder or jars> [--target 26.3] [--json]`
//!
//! Reads mod jars without running them and reports, for each one, its loader and Minecraft
//! version, whether it runs natively or needs a version pack, what it asks of the game, and
//! whether its dependencies are present in the same set.

use copperbrew_jar::check::{check, duplicates, DepStatus, Era};
use copperbrew_jar::{read_jar, JarReport};
use std::path::PathBuf;

mod coverage;

fn usage() -> ! {
    eprintln!("usage:");
    eprintln!("  copperbrew scan <folder or .jar files> [--target VERSION] [--json]");
    eprintln!("  copperbrew horizon-index <horizon checkout> [--out FILE]");
    eprintln!("  copperbrew mixins <folder or .jar files> --horizon <checkout or index.json> [--json] [--rows]");
    eprintln!("  copperbrew calls <folder or .jar files> --horizon <checkout or index.json> [--json] [--top N]");
    std::process::exit(2)
}

fn main() {
    let mut args = std::env::args().skip(1);
    match args.next().as_deref() {
        Some("scan") => scan(args),
        Some("horizon-index") => horizon_index(args),
        Some("mixins") => mixins(args),
        Some("calls") => calls(args),
        _ => usage(),
    }
}

/// Expands folders into the .jar files inside them, sorted.
fn jar_files(paths: &[PathBuf]) -> Vec<PathBuf> {
    let mut files = vec![];
    for p in paths {
        if p.is_dir() {
            let mut v: Vec<_> = std::fs::read_dir(p)
                .unwrap_or_else(|e| panic!("{}: {e}", p.display()))
                .filter_map(|e| e.ok().map(|e| e.path()))
                .filter(|p| p.extension().is_some_and(|e| e == "jar"))
                .collect();
            v.sort();
            files.extend(v);
        } else {
            files.push(p.clone());
        }
    }
    files
}

fn load_index(path: &std::path::Path) -> copperbrew_hostindex::Index {
    if path.is_dir() {
        copperbrew_hostindex::build(path)
    } else {
        let text = std::fs::read_to_string(path).unwrap_or_else(|e| panic!("{}: {e}", path.display()));
        serde_json::from_str(&text).unwrap_or_else(|e| panic!("{}: {e}", path.display()))
    }
}

fn horizon_index(mut args: impl Iterator<Item = String>) {
    let (mut dir, mut out) = (None, None);
    while let Some(a) = args.next() {
        match a.as_str() {
            "--out" => out = args.next(),
            _ => dir = Some(PathBuf::from(a)),
        }
    }
    let Some(dir) = dir else { usage() };
    let index = copperbrew_hostindex::build(&dir);
    let cited: Vec<_> = index.functions.iter().filter(|f| !f.cites.is_empty()).collect();
    let ready = cited.iter().filter(|f| f.mixin_ready()).count();
    let refused = cited.iter().filter(|f| f.refused.is_some()).count();
    eprintln!(
        "{} files read ({} unparsed); {} functions cite a vanilla method; {ready} reachable by a native mixin today; {refused} with a refused shape",
        index.files,
        index.unparsed.len(),
        cited.len()
    );
    let json = serde_json::to_string_pretty(&index).unwrap();
    match out {
        Some(o) => std::fs::write(&o, json).unwrap_or_else(|e| panic!("{o}: {e}")),
        None => println!("{json}"),
    }
}

fn mixins(mut args: impl Iterator<Item = String>) {
    let (mut horizon, mut json, mut show_rows, mut paths) = (None, false, false, Vec::<PathBuf>::new());
    while let Some(a) = args.next() {
        match a.as_str() {
            "--horizon" => horizon = args.next().map(PathBuf::from),
            "--json" => json = true,
            "--rows" => show_rows = true,
            _ => paths.push(a.into()),
        }
    }
    let Some(horizon) = horizon else { usage() };
    let index = load_index(&horizon);
    let lookup = coverage::Lookup::new(&index);
    let mut all = vec![];
    for f in jar_files(&paths) {
        let name = f.file_name().unwrap().to_string_lossy().to_string();
        match std::fs::read(&f).map_err(|e| e.to_string()).and_then(|b| copperbrew_jar::mixin::read_mixins(&name, &b)) {
            Ok(m) => all.extend(m),
            Err(e) => eprintln!("skipped {name}: {e}"),
        }
    }
    let rows = coverage::rows(&all, &lookup);
    if json {
        println!("{}", serde_json::to_string_pretty(&serde_json::json!({"rows": rows, "summary": coverage::summary(&rows)})).unwrap());
        return;
    }
    if show_rows {
        for r in &rows {
            let kind = match &r.horizon_kind {
                Ok(k) => k.clone(),
                Err(e) => format!("NO KIND: {e}"),
            };
            println!(
                "{:<18} {:<22} {:<14} {:<55} {} | {}",
                format!("{:?}", r.reach),
                r.kind,
                r.point,
                r.target,
                r.horizon_fn.as_deref().unwrap_or("-"),
                kind
            );
        }
        println!();
    }
    for (jar, counts) in coverage::summary(&rows) {
        let total: usize = counts.values().sum();
        let parts: Vec<String> = counts.iter().map(|(k, n)| format!("{k:?} {n}")).collect();
        println!("{jar}: {total} mixin changes: {}", parts.join(", "));
    }
    let no_kind = rows.iter().filter(|r| r.horizon_kind.is_err() && !matches!(r.reach, coverage::Reach::InsideInterpreter)).count();
    println!("{no_kind} changes to Minecraft have no Horizon mixin kind yet");
}

/// Which part of the game a Minecraft class belongs to, by package. Mojang's libraries and
/// Minecraft's plain data types can run as their original bytecode inside the interpreter (from the
/// player's own game files); game-state classes have to reach Horizon through a bridge.
fn area(owner: &str) -> &'static str {
    const LIBRARIES: &[&str] = &[
        "com/mojang/serialization/", "com/mojang/datafixers/", "com/mojang/brigadier/", "com/mojang/authlib/",
        "com/mojang/logging/", "com/mojang/jtracy/", "com/mojang/text2speech/", "com/mojang/jank/",
    ];
    const DATA: &[&str] = &[
        "net/minecraft/core/", "net/minecraft/resources/", "net/minecraft/util/", "net/minecraft/nbt/",
        "net/minecraft/tags/", "net/minecraft/network/chat/", "net/minecraft/network/codec/", "com/mojang/math/",
        "net/minecraft/ChatFormatting", "net/minecraft/SharedConstants", "net/minecraft/Util",
    ];
    if LIBRARIES.iter().any(|p| owner.starts_with(p)) {
        "library"
    } else if DATA.iter().any(|p| owner.starts_with(p)) {
        "data"
    } else {
        "state"
    }
}

/// What each mod calls in Minecraft and its loader, and how much of the Minecraft part Horizon
/// already has a function for: roughly the size of the bridge the mod needs.
fn calls(mut args: impl Iterator<Item = String>) {
    use copperbrew_jar::classfile::RefKind;
    use copperbrew_jar::uses::{read_uses, Origin};
    let (mut horizon, mut json, mut top, mut paths) = (None, false, 15usize, Vec::<PathBuf>::new());
    while let Some(a) = args.next() {
        match a.as_str() {
            "--horizon" => horizon = args.next().map(PathBuf::from),
            "--json" => json = true,
            "--top" => top = args.next().and_then(|n| n.parse().ok()).unwrap_or(15),
            _ => paths.push(a.into()),
        }
    }
    let Some(horizon) = horizon else { usage() };
    let index = load_index(&horizon);
    let lookup = coverage::Lookup::new(&index);
    let mut rows = vec![];
    let mut missing_by: std::collections::BTreeMap<String, std::collections::BTreeSet<String>> = Default::default();
    for f in jar_files(&paths) {
        let name = f.file_name().unwrap().to_string_lossy().to_string();
        let uses = match std::fs::read(&f).map_err(|e| e.to_string()).and_then(|b| read_uses(&name, &b)) {
            Ok(u) => u,
            Err(e) => {
                eprintln!("skipped {name}: {e}");
                continue;
            }
        };
        // The jar itself, without the libraries nested in it.
        let Some(u) = uses.into_iter().next() else { continue };
        let empty = Default::default();
        let mc = u.members.get(&Origin::Minecraft).unwrap_or(&empty);
        let methods: Vec<_> = mc.iter().filter(|m| m.kind != RefKind::Field).collect();
        let mut status: std::collections::BTreeMap<&str, usize> = Default::default();
        let mut areas: std::collections::BTreeMap<&str, usize> = Default::default();
        let mut keys = std::collections::BTreeSet::new();
        for m in &methods {
            let key = format!("{}.{}", coverage::class_key(&m.owner), m.name);
            if !keys.insert(key.clone()) {
                continue;
            }
            let a = area(&m.owner);
            *areas.entry(a).or_default() += 1;
            if a != "state" {
                continue;
            }
            let st = if m.name == "<init>" && lookup.port_status(&key) == "not-found" { "constructor" } else { lookup.port_status(&key) };
            *status.entry(st).or_default() += 1;
            if st == "not-found" {
                missing_by.entry(key).or_default().insert(name.clone());
            }
        }
        let fields = mc.iter().filter(|m| m.kind == RefKind::Field).count();
        let count = |o: Origin| u.members.get(&o).map_or(0, |s| s.len());
        rows.push(serde_json::json!({
            "jar": name,
            "classes": u.classes,
            "minecraft_methods": keys.len(),
            "areas": areas,
            "minecraft_fields": fields,
            "status": status,
            "fabric_api_members": count(Origin::FabricApi),
            "fabric_loader_members": count(Origin::FabricLoader),
            "neoforge_members": count(Origin::NeoForge),
            "forge_members": count(Origin::Forge),
            "other_members": count(Origin::Other),
            "payload_classes": u.payloads.len(),
        }));
    }
    let mut shared: Vec<(String, usize)> = missing_by.iter().map(|(k, v)| (k.clone(), v.len())).collect();
    shared.sort_by(|a, b| b.1.cmp(&a.1).then(a.0.cmp(&b.0)));
    if json {
        println!("{}", serde_json::to_string_pretty(&serde_json::json!({"jars": rows, "missing_shared": shared})).unwrap());
        return;
    }
    for r in &rows {
        let st = r["status"].as_object().unwrap();
        let get = |k: &str| st.get(k).and_then(|v| v.as_u64()).unwrap_or(0);
        let ar = r["areas"].as_object().unwrap();
        let area_n = |k: &str| ar.get(k).and_then(|v| v.as_u64()).unwrap_or(0);
        println!(
            "{}: {} Minecraft methods called ({} Mojang library, {} data types, {} game state). Game state: {} cited by a Horizon port, {} mentioned, {} by name, {} constructors, {} not found. Loader members: Fabric API {}, Fabric Loader {}, NeoForge {}, Forge {}; other libraries {}; {} payload classes",
            r["jar"].as_str().unwrap(), r["minecraft_methods"], area_n("library"), area_n("data"), area_n("state"),
            get("cited"), get("mentioned"), get("named"), get("constructor"), get("not-found"),
            r["fabric_api_members"], r["fabric_loader_members"], r["neoforge_members"], r["forge_members"], r["other_members"], r["payload_classes"]
        );
    }
    println!("\nGame-state methods with no Horizon function found, by how many jars call them:");
    for (k, n) in shared.iter().take(top) {
        println!("  {n:>2}  {k}");
    }
}

fn scan(mut args: impl Iterator<Item = String>) {
    let (mut target, mut json, mut paths) = ("26.3".to_string(), false, Vec::<PathBuf>::new());
    while let Some(a) = args.next() {
        match a.as_str() {
            "--target" => target = args.next().unwrap_or_else(|| usage()),
            "--json" => json = true,
            _ => paths.push(a.into()),
        }
    }
    if paths.is_empty() {
        usage();
    }
    let files = jar_files(&paths);
    // Jars are only read, never written or moved: the jars folder is read-only by rule.
    // Each processor takes the next jar.
    let next = std::sync::atomic::AtomicUsize::new(0);
    let read: Vec<std::sync::OnceLock<Result<JarReport, String>>> = files.iter().map(|_| Default::default()).collect();
    std::thread::scope(|all| {
        for _ in 0..std::thread::available_parallelism().map_or(4, |n| n.get()).min(files.len()) {
            all.spawn(|| {
                while let Some((f, slot)) = files.iter().zip(&read).nth(next.fetch_add(1, std::sync::atomic::Ordering::Relaxed)) {
                    let name = f.file_name().unwrap().to_string_lossy().to_string();
                    let _ = slot.set(std::fs::read(f).map_err(|e| e.to_string()).and_then(|b| read_jar(&name, &b)).map_err(|e| format!("skipped {name}: {e}")));
                }
            });
        }
    });
    let mut reports: Vec<JarReport> = vec![];
    for one in read.into_iter().filter_map(std::sync::OnceLock::into_inner) {
        match one {
            Ok(r) => reports.push(r),
            Err(e) => eprintln!("{e}"),
        }
    }
    let checks = check(&reports, &target);
    if json {
        let out = serde_json::json!({ "target": target, "jars": reports, "checks": checks });
        println!("{}", serde_json::to_string_pretty(&out).unwrap());
        return;
    }
    let mut problems = 0;
    for (r, c) in reports.iter().zip(&checks) {
        let ids: Vec<String> = r.mods.iter().map(|m| format!("{} {}", m.id, m.version)).collect();
        println!("{}", r.file);
        println!("  {:?}, {}", r.loader, if ids.is_empty() { "no mod metadata".into() } else { ids.join(", ") });
        let era = match &c.era {
            Era::Native => format!("runs natively on {target}"),
            Era::Older { version } if version.starts_with(|c: char| c.is_ascii_digit()) => {
                format!("built for {version}: needs the {version} version pack")
            }
            Era::Older { .. } => "built for an older version it does not declare: needs a version pack".into(),
            Era::Newer { version } => {
                problems += 1;
                format!("PROBLEM: built for {version}, newer than {target}; get the {target} build")
            }
            Era::Unknown => "Minecraft version not declared".into(),
        };
        println!("  {era}");
        let mut asks = vec![format!("{} classes", r.classes)];
        if let Some(j) = r.java {
            asks.push(format!("Java {j}"));
        }
        asks.push(format!("{:?} names", r.naming));
        let mixins: usize = r.mixin_configs.iter().map(|m| m.common + m.client + m.server).sum();
        if mixins > 0 {
            let kinds: Vec<String> = r.mixin_kinds.iter().map(|(k, n)| format!("{k} {n}")).collect();
            asks.push(format!("{mixins} mixins ({})", kinds.join(", ")));
        }
        if let Some(p) = r.mixin_configs.iter().find_map(|m| m.plugin.as_ref()) {
            asks.push(format!("mixin plugin {p}"));
        }
        if let Some(c) = &r.core_mod {
            asks.push(format!("core mod {c}"));
        }
        if !r.access_wideners.is_empty() || !r.access_transformers.is_empty() {
            asks.push("access changes".into());
        }
        if !r.language_providers.is_empty() {
            asks.push("language provider".into());
        }
        if r.opengl_classes > 0 {
            asks.push(format!("direct OpenGL in {} classes", r.opengl_classes));
        }
        if r.blaze3d_classes > 0 {
            asks.push(format!("Blaze3D in {} classes", r.blaze3d_classes));
        }
        if !r.native_libraries.is_empty() {
            asks.push(format!("{} native libraries", r.native_libraries.len()));
        }
        if !r.nested.is_empty() {
            asks.push(format!("{} nested jars", r.nested.len()));
        }
        println!("  {}", asks.join("; "));
        for d in c.deps.iter().filter(|d| d.required) {
            let line = match &d.status {
                DepStatus::Host => continue,
                DepStatus::Found { file, version } => format!("ok      {} {} (from {file}, {version})", d.id, d.requirement),
                DepStatus::WrongVersion { file, version } => {
                    problems += 1;
                    format!("PROBLEM {} needs {}, but {file} has {version}", d.id, d.requirement)
                }
                DepStatus::Missing => {
                    problems += 1;
                    format!("PROBLEM {} {} is missing", d.id, d.requirement)
                }
            };
            println!("  {line}");
        }
        for w in &r.warnings {
            println!("  note: {w}");
        }
        println!();
    }
    for (id, jars) in duplicates(&reports) {
        problems += 1;
        println!("PROBLEM mod id {id} is in more than one jar: {}", jars.join(", "));
    }
    println!("{} jars, {problems} problems, target Minecraft {target}", reports.len());
}
