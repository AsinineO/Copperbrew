//! `copperbrew scan <folder or jars> [--target 26.3] [--json]`
//!
//! Reads mod jars without running them and reports, for each one, its loader and Minecraft
//! version, whether it runs natively or needs a version pack, what it asks of the game, and
//! whether its dependencies are present in the same set.

use copperbrew_jar::check::{check, duplicates, DepStatus, Era};
use copperbrew_jar::{read_jar, JarReport};
use std::path::PathBuf;

fn usage() -> ! {
    eprintln!("usage: copperbrew scan <folder or .jar files> [--target VERSION] [--json]");
    std::process::exit(2)
}

fn main() {
    let mut args = std::env::args().skip(1);
    if args.next().as_deref() != Some("scan") {
        usage();
    }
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
    let mut files = vec![];
    for p in paths {
        if p.is_dir() {
            let mut v: Vec<_> = std::fs::read_dir(&p)
                .unwrap_or_else(|e| panic!("{}: {e}", p.display()))
                .filter_map(|e| e.ok().map(|e| e.path()))
                .filter(|p| p.extension().is_some_and(|e| e == "jar"))
                .collect();
            v.sort();
            files.extend(v);
        } else {
            files.push(p);
        }
    }
    // Jars are only read, never written or moved: the jars folder is read-only by rule.
    let mut reports: Vec<JarReport> = vec![];
    for f in &files {
        let name = f.file_name().unwrap().to_string_lossy().to_string();
        match std::fs::read(f).map_err(|e| e.to_string()).and_then(|b| read_jar(&name, &b)) {
            Ok(r) => reports.push(r),
            Err(e) => eprintln!("skipped {name}: {e}"),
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
