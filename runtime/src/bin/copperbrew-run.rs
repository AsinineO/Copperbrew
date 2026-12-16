//! `copperbrew-run`: the runtime's command line.
//!
//!   copperbrew-run call --cp A.jar[:B.jar...] CLASS [METHOD]   (METHOD defaults to run, returning a String)
//!   copperbrew-run link --cp EXTRA.jar[:...] MODS_FOLDER        (load each Fabric mod's entrypoint classes)
//!
//! `--java 25` picks the Java class library (default 25); set `RISTRETTO_JDK_25_HOME` to a local JDK
//! to avoid a download. `--mh-reflection` runs `Method.invoke` through method handles, as the JDK
//! does by default, instead of the faster native accessors. For `link`, put the Minecraft client jar and its libraries on `--cp` to see
//! how far mods get; without them, entrypoints fail at the first Minecraft or loader class, and the
//! report names it.

use copperbrew_runtime::{Runtime, RuntimeConfig, fabric_entrypoints};
use std::io::Read;
use std::path::PathBuf;

fn usage() -> ! {
    eprintln!(
        "usage: copperbrew-run call --cp JARS CLASS [METHOD] | copperbrew-run link [--cp JARS] MODS_FOLDER [--java N] [--mh-reflection]"
    );
    std::process::exit(2)
}

#[tokio::main]
async fn main() {
    let mut args = std::env::args().skip(1);
    let command = args.next().unwrap_or_else(|| usage());
    let (mut cp, mut java, mut rest) = (
        Vec::<PathBuf>::new(),
        "25".to_string(),
        Vec::<String>::new(),
    );
    let mut native_reflection = true;
    while let Some(a) = args.next() {
        match a.as_str() {
            "--cp" => cp.extend(std::env::split_paths(
                &args.next().unwrap_or_else(|| usage()),
            )),
            "--java" => java = args.next().unwrap_or_else(|| usage()),
            "--mh-reflection" => native_reflection = false,
            _ => rest.push(a),
        }
    }
    match command.as_str() {
        "call" => {
            let class = rest.first().cloned().unwrap_or_else(|| usage());
            let method = rest
                .get(1)
                .cloned()
                .unwrap_or_else(|| "run()Ljava/lang/String;".to_string());
            let runtime = start(cp, java, native_reflection).await;
            let start = std::time::Instant::now();
            match runtime.call_static_string(&class, &method).await {
                Ok(out) => {
                    print!("{out}");
                    if !out.ends_with('\n') {
                        println!();
                    }
                    eprintln!("({} ms)", start.elapsed().as_millis());
                }
                Err(e) => {
                    eprintln!("failed: {e}");
                    std::process::exit(1);
                }
            }
        }
        "link" => {
            let folder = PathBuf::from(rest.first().cloned().unwrap_or_else(|| usage()));
            let mut jars: Vec<PathBuf> = std::fs::read_dir(&folder)
                .unwrap_or_else(|e| panic!("{}: {e}", folder.display()))
                .filter_map(|e| e.ok().map(|e| e.path()))
                .filter(|p| p.extension().is_some_and(|x| x == "jar"))
                .collect();
            jars.sort();
            let mut class_path = cp.clone();
            class_path.extend(jars.iter().cloned());
            let runtime = start(class_path, java, native_reflection).await;
            let (mut ok, mut failed) = (0, 0);
            for jar in &jars {
                let name = jar.file_name().unwrap().to_string_lossy().to_string();
                let Some(json) = read_entry(jar, "fabric.mod.json") else {
                    continue;
                };
                for (kind, class) in fabric_entrypoints(&json) {
                    match runtime.try_link(&class).await {
                        Ok(None) => {
                            ok += 1;
                            println!("ok      {name}: {kind} {class}");
                        }
                        Ok(Some(why)) => {
                            failed += 1;
                            println!("FAILED  {name}: {kind} {class}: {why}");
                        }
                        Err(e) => {
                            failed += 1;
                            println!("ERROR   {name}: {kind} {class}: {e}");
                        }
                    }
                }
            }
            println!("{ok} entrypoint classes linked, {failed} did not");
        }
        _ => usage(),
    }
}

async fn start(class_path: Vec<PathBuf>, java_version: String, native_reflection: bool) -> Runtime {
    let config = RuntimeConfig {
        native_reflection,
        ..RuntimeConfig::new(class_path, java_version)
    };
    match Runtime::start(&config).await {
        Ok(r) => r,
        Err(e) => {
            eprintln!("the VM did not start: {e}");
            std::process::exit(1);
        }
    }
}

/// Reads one text file from a jar.
fn read_entry(jar: &PathBuf, name: &str) -> Option<String> {
    let file = std::fs::File::open(jar).ok()?;
    let mut zip = zip::ZipArchive::new(file).ok()?;
    let mut entry = zip.by_name(name).ok()?;
    let mut text = String::new();
    entry.read_to_string(&mut text).ok()?;
    Some(text)
}
