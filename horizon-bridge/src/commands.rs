//! The commands the mods add: each version's are asked for once a world is open, Horizon
//! completes and reads them, and the line goes to the version whose mod has it.

use super::*;
use mod_api::{CommandArgumentValue as Arg, CommandSource, PermissionLevel};

struct ModCommand {
    group: usize,
    level: u8,
    usages: Vec<String>,
}

static KNOWN: Mutex<Vec<ModCommand>> = Mutex::new(Vec::new());

/// A usage without its arguments' kinds, as a run command tells what it was: `tp|who|where`.
fn shape<'a>(words: impl Iterator<Item = &'a str>, arguments: impl Iterator<Item = &'a str>) -> String {
    format!("{}|{}", words.collect::<Vec<_>>().join(" "), arguments.collect::<Vec<_>>().join(" "))
}

fn shape_of(usage: &str) -> String {
    let name = |word: &'_ str| word.strip_prefix('<').and_then(|w| w.split(':').next()).map(str::to_owned);
    let names: Vec<String> = usage.split(' ').filter_map(name).collect();
    shape(usage.split(' ').filter(|w| !w.starts_with('<')), names.iter().map(String::as_str))
}

/// The line `usage` was written as, each argument as its `values` in order.
fn line(usage: &str, mut values: impl Iterator<Item = String>) -> Option<String> {
    let words: Option<Vec<String>> =
        usage.split(' ').map(|w| if w.starts_with('<') { values.next() } else { Some(w.to_owned()) }).collect();
    Some(words?.join(" "))
}

/// Asks every version for its mods' commands, and has Horizon ask for them again if they changed.
pub(super) fn ask(host: &mut dyn ServerHost) {
    let mut all: Vec<ModCommand> = Vec::new();
    let mut taken = std::collections::HashSet::new();
    for g in 0..group_count() {
        let Some(answer) = call_group(host, "minecraft:overworld", g, &json!({ "op": "commands" })) else { continue };
        for one in answer["commands"].as_array().into_iter().flatten() {
            // Two versions' mods with one command (/curios) each add their parts; what both have is the first one's.
            let usages = one["usages"].as_array().into_iter().flatten().filter_map(Value::as_str);
            all.push(ModCommand {
                group: g,
                level: one["level"].as_u64().unwrap_or(4) as u8,
                usages: usages.filter(|u| taken.insert(shape_of(u))).map(str::to_owned).collect(),
            });
        }
    }
    log(&format!("{} commands of the mods", all.len()));
    if let Ok(mut known) = KNOWN.lock() {
        let changed = known.iter().flat_map(|c| &c.usages).ne(all.iter().flat_map(|c| &c.usages));
        *known = all;
        if changed {
            host.commands().refresh_commands();
        }
    }
}

pub(super) fn register(event: &mut mod_api::RegisterCommandsEvent<'_>) {
    if let Ok(known) = KNOWN.lock() {
        event.commands.extend(known.iter().flat_map(|c| c.usages.iter().map(|u| mod_api::Command::op(u, c.level))));
    }
}

/// An argument as it is typed; Horizon has worked out `~` and names.
fn written(host: &dyn ServerHost, value: &Arg, kind: &str) -> Option<String> {
    let spaced = |v: &[f64]| v.iter().map(|n| format!("{n:?}")).collect::<Vec<_>>().join(" ");
    Some(match value {
        Arg::String(s) if kind == "string" => json!(s).to_string(),
        Arg::String(s) => s.clone(),
        Arg::Integer(i) => i.to_string(),
        Arg::Number(n) => n.to_string(),
        Arg::Boolean(b) => b.to_string(),
        Arg::BlockPos([x, y, z]) => format!("{x} {y} {z}"),
        Arg::Vec3(v) => spaced(v),
        Arg::Rotation([yaw, pitch]) => format!("{yaw} {pitch}"),
        Arg::Dimension(level) => level.dimension().id(host)?.to_string(),
        Arg::Id(id) => id.to_string(),
        _ => return None,
    })
}

pub(super) fn run(host: &mut dyn ServerHost, event: &mut mod_api::RunModCommandEvent<'_>) -> Flow {
    let command = &event.command;
    let literals = || command.literals.iter().map(|l| l.as_ref());
    let wanted = shape(literals(), command.arguments.iter().map(|a| a.name.as_ref()));
    let found = KNOWN.lock().ok().and_then(|known| {
        known.iter().find_map(|c| c.usages.iter().find(|u| shape_of(u) == wanted).map(|u| (c.group, u.clone())))
    });
    let Some((g, usage)) = found else { return Flow::Continue };
    let kinds: Vec<&str> = usage.split(' ').filter_map(|w| w.strip_prefix('<')?.strip_suffix('>')?.split(':').nth(1)).collect();
    let values: Option<Vec<String>> =
        command.arguments.iter().zip(kinds).map(|(a, kind)| written(host, &a.value, kind)).collect();
    let Some(line) = values.and_then(|v| line(&usage, v.into_iter())) else {
        log(&format!("/{} not run: an argument could not be written", command.literals[0]));
        return Flow::Cancel;
    };
    let dimension = command.dimension.id(host).map_or_else(|| "minecraft:overworld".to_owned(), |id| id.to_string());
    let level = match event.source.permission() {
        PermissionLevel::All => 0,
        other => other.level(),
    };
    let mut request = json!({ "op": "command", "dim": dimension, "line": line, "level": level, "at": command.position });
    // shortcut: `execute as` is not told, take the invocation's `entity` once the owner's Horizon has it.
    if let CommandSource::Player { player, .. } = &event.source {
        request["player"] = player_json(host, *player);
    }
    if let Some(error) = call_group(host, &dimension, g, &request).and_then(|a| Some(a["error"].as_str()?.to_owned())) {
        log(&format!("/{line} failed: {error}"));
    }
    Flow::Cancel
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_line_is_rebuilt_from_its_usage() {
        let usage = "portal make <w:number> to <dim:dimension> <at:vec3>";
        assert_eq!(shape_of(usage), shape(["portal", "make", "to"].into_iter(), ["w", "dim", "at"].into_iter()));
        let values = ["3", "minecraft:the_nether", "1.0 2.0 3.0"].map(String::from);
        assert_eq!(line(usage, values.into_iter()).as_deref(), Some("portal make 3 to minecraft:the_nether 1.0 2.0 3.0"));
    }
}
