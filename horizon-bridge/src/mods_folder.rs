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
    if now != last["jars"] {
        super::log("the mods folder changed: closing the game to prepare the mods, then starting it again");
        prepare(&last);
    }
}

/// How much of the game's log was read, and when it is to be looked at again.
static LOG: std::sync::Mutex<(u64, u32)> = std::sync::Mutex::new((0, 0));

/// Minecraft leaves out a data file it cannot read; Horizon refuses the whole world for one. The files it
/// names in its log are written down for the script to leave out (`refused` in scripts/horizon_pack.py).
pub(super) fn leave_out_refused() {
    use std::io::{Read, Seek, SeekFrom};
    let Ok(mut log) = LOG.lock() else { return };
    log.1 += 1;
    if log.1 % 40 != 0 {
        return;
    }
    let Ok(mut file) = std::fs::File::open("logs/latest.log") else { return };
    let mut new = Vec::new();
    if file.seek(SeekFrom::Start(log.0)).is_err() || file.read_to_end(&mut new).is_err() {
        return;
    }
    let Some(end) = new.iter().rposition(|b| *b == b'\n') else { return };
    log.0 += end as u64 + 1;
    let known = std::fs::read_to_string("copperbrew/refused.txt").unwrap_or_default();
    let mut all: std::collections::BTreeSet<&str> = known.lines().collect();
    let before = all.len();
    let text = String::from_utf8_lossy(&new[..end]);
    all.extend(refused(&text));
    if all.len() == before {
        return;
    }
    let count = all.len() - before;
    if std::fs::write("copperbrew/refused.txt", all.into_iter().collect::<Vec<_>>().join("\n")).is_err() {
        return;
    }
    super::log(&format!("Horizon refused {count} of the mods' data files: closing the game to leave them out, then starting it again"));
    if let Some(last) = std::fs::read_to_string("copperbrew/mods_folder.json").ok().and_then(|t| serde_json::from_str(&t).ok()) {
        prepare(&last);
    }
}

/// The files a log says could not be read, as `mymod:some/file@minecraft:advancement`.
fn refused(log: &str) -> impl Iterator<Item = &str> {
    log.split("Couldn't parse data file {").skip(1).filter_map(|rest| rest.split('}').next()).filter(|id| id.contains('@') && !id.contains('\n'))
}

#[cfg(test)]
#[test]
fn reads_refusals() {
    let log = "a: Couldn't parse data file {m:a/b@minecraft:advancement}.criteria: x {\"y\"}; Couldn't parse data file {m:c@minecraft:recipe}: z\nCouldn't parse data file it";
    assert_eq!(refused(log).collect::<Vec<_>>(), ["m:a/b@minecraft:advancement", "m:c@minecraft:recipe"]);
}

fn prepare(last: &Value) {
    let command: Vec<&str> = last["command"].as_array().into_iter().flatten().filter_map(Value::as_str).collect();
    let Some((program, args)) = command.split_first() else { return };
    let mut prepare = std::process::Command::new(program);
    prepare.args(args).arg(std::process::id().to_string());
    #[cfg(windows)]
    std::os::windows::process::CommandExt::creation_flags(&mut prepare, 0x10); // a console window of its own
    match prepare.spawn() {
        Ok(_) => std::process::exit(0),
        Err(e) => super::log(&format!("the mods could not be prepared, so the last ones are played: {e}")),
    }
}
