//! `copperbrew-run`: the runtime's command line.
//!
//!   copperbrew-run call --cp A.jar[:B.jar...] CLASS [METHOD]   (METHOD defaults to run, returning a String)
//!   copperbrew-run link --cp EXTRA.jar[:...] MODS_FOLDER        (load each Fabric mod's entrypoint classes)
//!   copperbrew-run fabric --cp GAME.jar[:...] --frontend copperbrew-fabric.jar[:MIXIN.jar...] --game DIR MOD.jar...
//!                                                                (start Fabric mods: run their entrypoints)
//!
//! `fabric` copies the jars bundled in each mod (`META-INF/jars`, at any depth) to
//! `DIR/.copperbrew/jars`, puts the front end (`runtime/fabric`, built by `runtime/fabric/build.py`)
//! with Mixin, MixinExtras and ASM (`--frontend`) on the VM's classpath and `--cp`, the mods and their bundled jars on the front end's game class
//! loader (which applies the mods' access wideners and mixins as classes load), and calls the front end's
//! `dev.copperbrew.fabric.Launch.run()`, which prints one line per entrypoint. `--side server`
//! runs server entrypoints instead of client ones; `-Dname=value` sets a system property, for
//! example `-Dcopperbrew.profile=FILE` to sample where the main thread spends its time.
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
        "usage: copperbrew-run call --cp JARS CLASS [METHOD] | copperbrew-run link [--cp JARS] MODS_FOLDER | copperbrew-run fabric --cp JARS --frontend JAR --game DIR [--side client|server] MOD.jar... [--java N] [--mh-reflection]"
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
    let mut background_compile = true;
    let mut extra_properties = Vec::<(String, String)>::new();
    let (mut frontend, mut game, mut side) =
        (Vec::<PathBuf>::new(), None::<PathBuf>, "client".to_string());
    while let Some(a) = args.next() {
        match a.as_str() {
            "--frontend" => frontend.extend(std::env::split_paths(
                &args.next().unwrap_or_else(|| usage()),
            )),
            "--game" => game = Some(PathBuf::from(args.next().unwrap_or_else(|| usage()))),
            "--side" => side = args.next().unwrap_or_else(|| usage()),
            d if d.starts_with("-D") && d.contains('=') => {
                let (name, value) = d[2..].split_once('=').unwrap_or_default();
                extra_properties.push((name.to_string(), value.to_string()));
            }
            "--cp" => cp.extend(std::env::split_paths(
                &args.next().unwrap_or_else(|| usage()),
            )),
            "--java" => java = args.next().unwrap_or_else(|| usage()),
            "--mh-reflection" => native_reflection = false,
            "--xbatch" => background_compile = false,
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
        "fabric" => {
            let Some(game) = game else { usage() };
            if rest.is_empty() || frontend.is_empty() {
                usage();
            }
            let jars_dir = game.join(".copperbrew").join("jars");
            std::fs::create_dir_all(&jars_dir)
                .unwrap_or_else(|e| panic!("{}: {e}", jars_dir.display()));
            // One line per jar: its path, then a tab and the jar it came bundled in, if any.
            let mut mods = Vec::<(PathBuf, Option<PathBuf>)>::new();
            for jar in &rest {
                let jar = std::path::absolute(jar).unwrap_or_else(|_| PathBuf::from(jar));
                unpack_bundled(&jar, None, &jars_dir, &mut mods);
            }
            let list = game.join(".copperbrew").join("mods.txt");
            let text: String = mods
                .iter()
                .map(|(jar, parent)| match parent {
                    Some(p) => format!("{}\t{}\n", jar.display(), p.display()),
                    None => format!("{}\n", jar.display()),
                })
                .collect();
            std::fs::write(&list, text).unwrap_or_else(|e| panic!("{}: {e}", list.display()));
            // Only the front end goes on the VM's classpath; the game and the mods load through the
            // front end's class loader, which applies Copperbrew's hooks.
            let mut game_class_path = cp.clone();
            game_class_path.extend(mods.iter().map(|(jar, _)| jar.clone()));
            let game_class_path = std::env::join_paths(&game_class_path)
                .unwrap_or_else(|e| panic!("classpath: {e}"))
                .to_string_lossy()
                .to_string();
            let class_path = frontend;
            let game_dir = std::path::absolute(&game).unwrap_or(game);
            let properties = vec![
                ("copperbrew.fabric.classpath".to_string(), game_class_path),
                (
                    "copperbrew.fabric.mods".to_string(),
                    list.display().to_string(),
                ),
                ("copperbrew.fabric.side".to_string(), side),
                (
                    "copperbrew.gameDir".to_string(),
                    game_dir.display().to_string(),
                ),
            ];
            let mut properties = properties;
            properties.extend(extra_properties);
            eprintln!(
                "{} jars ({} bundled)",
                mods.len(),
                mods.iter().filter(|m| m.1.is_some()).count()
            );
            let config = RuntimeConfig {
                native_reflection,
                background_compile,
                properties,
                ..RuntimeConfig::new(class_path, java)
            };
            let runtime = match Runtime::start(&config).await {
                Ok(r) => r,
                Err(e) => {
                    eprintln!("the VM did not start: {e}");
                    std::process::exit(1);
                }
            };
            let start = std::time::Instant::now();
            match runtime
                .call_static_string("dev.copperbrew.fabric.Launch", "run()Ljava/lang/String;")
                .await
            {
                Ok(report) => {
                    print!("{report}");
                    eprintln!("({} ms in the VM)", start.elapsed().as_millis());
                }
                Err(e) => {
                    eprintln!("the front end failed: {e}");
                    std::process::exit(1);
                }
            }
        }
        _ => usage(),
    }
}

/// Lists `jar` and, depth first, the jars bundled in it, copying each bundled jar out to `out`
/// (once: a copy already there with the same size is kept).
fn unpack_bundled(
    jar: &PathBuf,
    parent: Option<&PathBuf>,
    out: &std::path::Path,
    mods: &mut Vec<(PathBuf, Option<PathBuf>)>,
) {
    if mods.iter().any(|(j, _)| j == jar) {
        return;
    }
    mods.push((jar.clone(), parent.cloned()));
    let Ok(file) = std::fs::File::open(jar) else {
        eprintln!("cannot open {}", jar.display());
        return;
    };
    let Ok(mut zip) = zip::ZipArchive::new(file) else {
        eprintln!("{} is not a readable jar", jar.display());
        return;
    };
    let names: Vec<String> = zip
        .file_names()
        .filter(|n| n.starts_with("META-INF/jars/") && n.ends_with(".jar"))
        .map(str::to_string)
        .collect();
    for name in names {
        let Ok(mut entry) = zip.by_name(&name) else {
            continue;
        };
        let file_name = name.rsplit('/').next().unwrap_or(&name).to_string();
        let dest = out.join(&file_name);
        let fresh = std::fs::metadata(&dest).is_ok_and(|m| m.len() == entry.size());
        if !fresh {
            let mut bytes = Vec::with_capacity(entry.size() as usize);
            if entry.read_to_end(&mut bytes).is_err() || std::fs::write(&dest, &bytes).is_err() {
                eprintln!("cannot copy {name} out of {}", jar.display());
                continue;
            }
        }
        drop(entry);
        unpack_bundled(&dest, Some(jar), out, mods);
    }
}

async fn start(class_path: Vec<PathBuf>, java_version: String, native_reflection: bool) -> Runtime {
    let config = RuntimeConfig {
        native_reflection,
        background_compile: true,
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
