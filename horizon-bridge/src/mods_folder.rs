//! The folder players drop mod jars into. What the jars add must be known before the game starts, so
//! when the folder is not as it was last prepared, the game closes, `scripts/test_mods.py` prepares
//! it (no compiling) behind a small window of its progress and starts the game again. While a world is open the player
//! is told instead, and says when (`/addmods restart`): the same world then opens again. `browser` finds
//! and downloads mods.

use std::sync::Mutex;

use mod_api::{ClientHost, Flow, PlayerRef, ServerHost};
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
    // The last start may have ended at such a file, before a tick could see it: its crash report has them.
    let time = |m: std::fs::Metadata| m.modified().ok();
    let prepared = std::fs::metadata("copperbrew/mods_folder.json").ok().and_then(time);
    let newest = std::fs::read_dir("crash-reports").into_iter().flatten().flatten().max_by_key(|f| f.metadata().ok().and_then(time));
    if newest.filter(|f| f.metadata().ok().and_then(time) > prepared).and_then(|f| std::fs::read(f.path()).ok()).is_some_and(|report| write_down(&String::from_utf8_lossy(&report))) {
        prepare(&last, None);
    }
    let Some(now) = last["folder"].as_str().and_then(jars) else { return };
    if now != last["jars"] {
        super::log("the mods folder changed: closing the game to prepare the mods, then starting it again");
        prepare(&last, None);
    }
}

/// Whether a world is open: the game is not closed then for a file refused (`/reload`), which Horizon has left out itself.
pub(super) static PLAYING: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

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
    if PLAYING.load(std::sync::atomic::Ordering::Relaxed) || !write_down(&String::from_utf8_lossy(&new[..end])) {
        return;
    }
    if let Some(last) = std::fs::read_to_string("copperbrew/mods_folder.json").ok().and_then(|t| serde_json::from_str(&t).ok()) {
        prepare(&last, None);
    }
}

/// Adds the files a log says were refused to the list; whether any is new.
fn write_down(log: &str) -> bool {
    let known = std::fs::read_to_string("copperbrew/refused.txt").unwrap_or_default();
    let mut all: std::collections::BTreeSet<String> = known.lines().map(str::to_owned).collect();
    let before = all.len();
    all.extend(refused(log));
    let count = all.len() - before;
    if count == 0 || std::fs::write("copperbrew/refused.txt", all.into_iter().collect::<Vec<_>>().join("\n")).is_err() {
        return false;
    }
    super::log(&format!("Horizon refused {count} of the mods' data files: closing the game to leave them out, then starting it again"));
    true
}

/// The files a log says could not be read, as `mymod:some/file@minecraft:advancement`.
fn refused(log: &str) -> impl Iterator<Item = String> + '_ {
    let told = log.split("Couldn't parse data file ").skip(1).filter_map(|rest| rest.split_once('{')?.1.split('}').next());
    let recipes = log.lines().filter_map(|line| {
        let (file, _) = line.strip_prefix("recipe data/")?.split_once(".json: ")?;
        let (mod_id, path) = file.split_once("/recipe/")?;
        Some(format!("{mod_id}:{path}@minecraft:recipe"))
    });
    told.filter(|id| id.contains('@') && !id.contains('\n')).map(str::to_owned).chain(recipes)
}

#[cfg(test)]
#[test]
fn reads_refusals() {
    let log = "a: Couldn't parse data file {m:a/b@minecraft:advancement}.criteria: x {\"y\"}; Couldn't parse data file data/m/recipe/c.json {m:c@minecraft:recipe}: z\nCouldn't parse data file it\nrecipe data/m/recipe/d/e.json: unknown item m:f";
    assert_eq!(refused(log).collect::<Vec<_>>(), ["m:a/b@minecraft:advancement", "m:c@minecraft:recipe", "m:d/e@minecraft:recipe"]);
}

/// Starts the script, which waits for this game to end; `world` is opened again after.
fn start_preparing(last: &Value, world: Option<&str>) -> std::io::Result<()> {
    let command: Vec<&str> = last["command"].as_array().into_iter().flatten().filter_map(Value::as_str).collect();
    let Some((program, args)) = command.split_first() else { return Err(std::io::ErrorKind::NotFound.into()) };
    let mut prepare = std::process::Command::new(program);
    prepare.args(args).arg(std::process::id().to_string());
    if let Some(world) = world {
        prepare.args(["--world", world]);
    }
    #[cfg(windows)]
    std::os::windows::process::CommandExt::creation_flags(&mut prepare, 0x0800_0000); // no console: it shows a window itself
    prepare.spawn().map(|_| ())
}

fn prepare(last: &Value, world: Option<&str>) {
    match start_preparing(last, world) {
        Ok(()) => std::process::exit(0),
        Err(e) => super::log(&format!("the mods could not be prepared, so the last ones are played: {e}")),
    }
}

/// The player at this window: who may add mods to this computer.
static HERE: Mutex<Option<String>> = Mutex::new(None);
/// The world to open again with the new mods, once the player asked for it.
static AGAIN: Mutex<Option<String>> = Mutex::new(None);
/// The folder as last looked at, and as last told of.
static LOOKED: Mutex<(Value, Value)> = Mutex::new((Value::Null, Value::Null));

fn recorded() -> Option<Value> {
    serde_json::from_str(&std::fs::read_to_string("copperbrew/mods_folder.json").ok()?).ok()
}

pub(super) fn client_tick(host: &mut dyn ClientHost) {
    if let Ok(mut here) = HERE.lock() {
        *here = host.local_player().map(|p| super::uuid_string(p.uuid()));
    }
    let Some(world) = AGAIN.lock().ok().and_then(|mut a| a.take()) else { return };
    match recorded().ok_or_else(|| std::io::ErrorKind::NotFound.into()).and_then(|last| start_preparing(&last, Some(&world))) {
        Ok(()) => {
            host.request_client_quit(); // saves the world first
        }
        Err(e) => super::log(&format!("the mods could not be prepared: {e}")),
    }
}

fn here(host: &dyn ServerHost) -> Option<PlayerRef> {
    let here = HERE.lock().ok()?.clone()?;
    super::online_player(host, &here)
}

pub(super) fn server_tick(host: &mut dyn ServerHost) {
    static TICKS: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
    if PLAY_AGAIN.swap(false, std::sync::atomic::Ordering::Relaxed) {
        restart(host);
    }
    if TICKS.fetch_add(1, std::sync::atomic::Ordering::Relaxed) % 100 != 99 {
        return;
    }
    let Some(last) = recorded() else { return };
    let Some(now) = last["folder"].as_str().and_then(jars) else { return };
    let Ok(mut looked) = LOOKED.lock() else { return };
    let settled = looked.0 == now; // no file is still being copied
    looked.0 = now.clone();
    if !settled || now == last["jars"] || now == looked.1 {
        return;
    }
    let Some(player) = here(host) else { return };
    let new: Vec<&str> = now.as_object().into_iter().flatten().filter(|(name, about)| last["jars"][name.as_str()] != **about).map(|(name, _)| name.as_str()).collect();
    let said = if new.is_empty() { "Mods were taken out of the mods folder.".to_owned() } else { format!("New in the mods folder: {}.", new.join(", ")) };
    let line = json!([said, " ", { "text": "[Play with them now]", "color": "green", "click_event": { "action": "run_command", "command": "/addmods restart" } },
        " or later: they are made ready the next time the game starts."]);
    player.entity().run_command(host, &format!("tellraw @s {line}"), mod_api::PermissionLevel::Owners);
    looked.1 = now;
}

pub(super) const COMMANDS: [&str; 2] = ["addmods", "addmods restart"];

/// Set by the browser's button; the world's name is known on the server's side.
static PLAY_AGAIN: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

pub(super) fn play_again() {
    PLAY_AGAIN.store(true, std::sync::atomic::Ordering::Relaxed);
}

fn restart(host: &dyn ServerHost) {
    let world = host.world_dir().and_then(|d| Some(d.file_name()?.to_str()?.to_owned()));
    if let Ok(mut again) = AGAIN.lock() {
        *again = world;
    }
}

pub(super) fn command(host: &mut dyn ServerHost, event: &mut mod_api::RunModCommandEvent<'_>) -> Flow {
    let literals: Vec<&str> = event.command.literals.iter().map(|l| l.as_ref()).collect();
    if literals.first() != Some(&"addmods") {
        return Flow::Continue;
    }
    let mod_api::CommandSource::Player { player, .. } = &event.source else { return Flow::Cancel };
    let player = *player;
    if HERE.lock().ok().and_then(|h| h.clone()) != Some(super::uuid_string(player.uuid())) {
        player.entity().run_command(host, "tellraw @s \"Only the player at the game's own computer can add mods.\"", mod_api::PermissionLevel::Owners);
        return Flow::Cancel;
    }
    match literals.get(1) {
        Some(&"restart") => restart(host),
        _ => super::browser::want(false),
    }
    Flow::Cancel
}

/// `scripts/add_mods.py` with `args`, for the folder the game was last prepared from.
pub(super) fn script(args: &[String]) -> Option<std::process::Command> {
    let last = recorded()?;
    let mut run = std::process::Command::new(last["command"][0].as_str()?);
    run.arg(std::path::Path::new(last["command"][1].as_str()?).with_file_name("add_mods.py")).arg(last["folder"].as_str()?).args(args);
    #[cfg(windows)]
    std::os::windows::process::CommandExt::creation_flags(&mut run, 0x0800_0000); // no window
    Some(run)
}
