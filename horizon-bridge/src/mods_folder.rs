//! The folder players drop mod jars into. What the jars add must be known before the game starts, so
//! when the folder is not as it was last prepared, the game closes, `scripts/test_mods.py` prepares
//! it in a window of its own (no compiling) and starts the game again.

use serde_json::{Value, json};

/// The jars of `folder` as the script writes them down: name, then size and time (seconds).
fn jars(folder: &str) -> Option<Value> {
    let mut found = serde_json::Map::new();
    for file in std::fs::read_dir(folder).ok()?.flatten() {
        let name = file.file_name().to_string_lossy().into_owned();
        if !name.to_ascii_lowercase().ends_with(".jar") {
            continue;
        }
        let meta = file.metadata().ok()?;
        let time = meta.modified().ok()?.duration_since(std::time::UNIX_EPOCH).ok()?.as_secs();
        found.insert(name, json!([meta.len(), time]));
    }
    Some(Value::Object(found))
}

/// Closes the game to prepare the mods when a jar was added, taken out or replaced.
pub(super) fn prepare_if_changed() {
    let Ok(text) = std::fs::read_to_string("copperbrew/mods_folder.json") else { return };
    let Ok(last) = serde_json::from_str::<Value>(&text) else { return };
    let Some(now) = last["folder"].as_str().and_then(jars) else { return };
    if now == last["jars"] {
        return;
    }
    let command: Vec<&str> = last["command"].as_array().into_iter().flatten().filter_map(Value::as_str).collect();
    let Some((program, args)) = command.split_first() else { return };
    super::log("the mods folder changed: closing the game to prepare the mods, then starting it again");
    let mut prepare = std::process::Command::new(program);
    prepare.args(args).arg(std::process::id().to_string());
    #[cfg(windows)]
    std::os::windows::process::CommandExt::creation_flags(&mut prepare, 0x10); // a console window of its own
    match prepare.spawn() {
        Ok(_) => std::process::exit(0),
        Err(e) => super::log(&format!("the mods could not be prepared, so the last ones are played: {e}")),
    }
}
