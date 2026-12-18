//! Copperbrew's bridge in Horizon: the Fabric mods' blocks and items are declared by the generated
//! content mod (`scripts/horizon_pack.py`); this mod runs their own Java code for them. At start
//! it starts Copperbrew (the command in `bridge_config.rs`, written by the packer), which loads the mods
//! and serves the bridge on its stdin and stdout. When a bridged block item places its block, the
//! block's own `setPlacedBy` runs there; its block reads and writes come back here as questions,
//! answered from and applied to Horizon's world, before it answers.
//!
//! The protocol is the one `runtime/fabric/game-src/.../Bridge.java` describes: one JSON object a
//! line; Copperbrew's lines start with `\x01cb `, so the game's own printing never mixes in.
use mod_api::{
    self, BlockPart, Hooks, InteractionResult, ItemPart, OnBlockPlacedByEvent, PlayerRef, Registrar,
    RegistrationContext, ServerHost, SoundSource, Text, UseWithoutItemEvent,
};
use serde_json::{Value, json};
use std::io::{BufRead, BufReader, Write};
use std::process::{Child, ChildStdin, ChildStdout, Command, Stdio};
use std::sync::{Mutex, OnceLock};

const MARK: &str = "\u{1}cb ";
/// What the packer wrote for this instance (JSON in `src/bridge_config.rs`: the launcher's build
/// takes only Rust sources): the command that starts Copperbrew, its folder, and the block items
/// whose code it runs.
mod bridge_config;
use bridge_config::CONFIG;

struct Link {
    _child: Child,
    to: ChildStdin,
    from: BufReader<ChildStdout>,
    ready: bool,
}

static LINK: OnceLock<Mutex<Option<Link>>> = OnceLock::new();

fn log(line: &str) {
    eprintln!("Copperbrew bridge: {line}");
}

fn start(config: &Value) -> Option<Link> {
    let command: Vec<String> = config["command"].as_array()?.iter().filter_map(|v| v.as_str().map(str::to_owned)).collect();
    let (program, args) = command.split_first()?;
    let mut cmd = Command::new(program);
    cmd.args(args).stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::inherit());
    if let Some(dir) = config["dir"].as_str() {
        cmd.current_dir(dir);
    }
    match cmd.spawn() {
        Ok(mut child) => {
            let to = child.stdin.take()?;
            let from = BufReader::new(child.stdout.take()?);
            log(&format!("started {program} ({} arguments)", args.len()));
            Some(Link { _child: child, to, from, ready: false })
        }
        Err(e) => {
            log(&format!("could not start {}: {e}", command.join(" ")));
            None
        }
    }
}

impl Link {
    /// The next message from Copperbrew, passing its other output to the game's log.
    fn receive(&mut self) -> Option<Value> {
        let mut line = String::new();
        loop {
            line.clear();
            if self.from.read_line(&mut line).ok()? == 0 {
                log("Copperbrew stopped");
                return None;
            }
            match line.strip_prefix(MARK) {
                Some(message) => return serde_json::from_str(message).ok(),
                None => {
                    let text = line.trim_end();
                    if !text.is_empty() {
                        eprintln!("  [copperbrew] {text}");
                    }
                }
            }
        }
    }

    fn send(&mut self, message: &Value) -> Option<()> {
        writeln!(self.to, "{message}").ok()?;
        self.to.flush().ok()
    }

    fn wait_ready(&mut self) -> Option<()> {
        while !self.ready {
            let message = self.receive()?;
            self.ready = message["ready"].as_bool() == Some(true);
        }
        Some(())
    }
}

/// Sends `request` and answers Copperbrew's questions about the world until it is done.
fn call(host: &mut dyn ServerHost, request: Value) -> Option<Value> {
    let mut guard = LINK.get()?.lock().ok()?;
    let link = guard.as_mut()?;
    link.wait_ready()?;
    link.send(&request)?;
    let level = host.level("minecraft:overworld")?;
    loop {
        let message = link.receive()?;
        if message["done"].as_bool() == Some(true) {
            for note in message["notes"].as_array().into_iter().flatten() {
                log(&format!("  {}", note.as_str().unwrap_or_default()));
            }
            if let Some(error) = message["error"].as_str() {
                log(&format!("{} failed in Java: {error}", request["op"]));
                if let Some(trace) = message["trace"].as_str() {
                    for frame in trace.lines().take(12) {
                        eprintln!("    {frame}");
                    }
                }
            }
            deliver(host, &message["players"]);
            return Some(message);
        }
        let pos = position(&message["pos"])?;
        let answer = match message["q"].as_str() {
            Some("get") => {
                let state = level.block_state(host, pos).and_then(|s| host.block_state_string(s));
                json!({ "state": state })
            }
            Some("set") => {
                let name = message["state"].as_str().unwrap_or_default();
                let ok = match host.block_state_id(name) {
                    Some(state) => match level.set_block(host, pos, state, flags(&message["flags"])) {
                        Ok(changed) => changed,
                        Err(e) => {
                            log(&format!("Horizon refused to set {name}: {e:?}"));
                            false
                        }
                    },
                    None => {
                        log(&format!("Horizon does not know the block state {name}"));
                        false
                    }
                };
                json!({ "ok": ok })
            }
            other => {
                log(&format!("unknown question {other:?}"));
                json!({})
            }
        };
        link.send(&answer)?;
    }
}

fn position(value: &Value) -> Option<[i32; 3]> {
    let a = value.as_array()?;
    Some([a.first()?.as_i64()? as i32, a.get(1)?.as_i64()? as i32, a.get(2)?.as_i64()? as i32])
}

/// Minecraft's `Block.UPDATE_*` bits, as `Level.setBlock` takes them.
fn flags(value: &Value) -> mod_api::BlockUpdateFlags {
    use mod_api::BlockUpdateFlags as F;
    let bits = value.as_i64().unwrap_or(3);
    [F::NEIGHBORS, F::CLIENTS, F::INVISIBLE, F::KNOWN_SHAPE, F::SUPPRESS_DROPS, F::MOVE_BY_PISTON,
     F::SKIP_SHAPE_UPDATE_ON_WIRE, F::SKIP_BLOCK_ENTITY_SIDE_EFFECTS, F::SKIP_ON_PLACE]
        .into_iter()
        .filter(|f| bits & i64::from(f.bits()) != 0)
        .fold(F::NONE, |all, f| all | f)
}

/// A Minecraft UUID as Java writes it.
fn uuid_string(uuid: u128) -> String {
    let h = format!("{uuid:032x}");
    format!("{}-{}-{}-{}-{}", &h[0..8], &h[8..12], &h[12..16], &h[16..20], &h[20..32])
}

fn parse_uuid(text: &str) -> Option<u128> {
    u128::from_str_radix(&text.replace('-', ""), 16).ok()
}

/// What the mods' code needs to know of a player: Copperbrew keeps one stand-in per player.
fn player_json(host: &dyn ServerHost, player: PlayerRef) -> Value {
    json!({
        "uuid": uuid_string(player.uuid()),
        "name": player.name(host),
        "pos": player.entity().position(host),
        "sneaking": player.entity().is_shift_key_down(host).unwrap_or(false),
        "creative": player.is_creative(host).unwrap_or(false),
    })
}

/// A text from Copperbrew: `{"translate","with"}` or `{"text"}`, then `"extra"`. Horizon
/// translates it with the mods' language files, which their jar layers bring.
fn text(value: &Value) -> Text {
    let mut out = match value["translate"].as_str() {
        Some(key) => Text::translate(key, value["with"].as_array().into_iter().flatten().map(text).collect()),
        None => Text::literal(value["text"].as_str().unwrap_or_default()),
    };
    for child in value["extra"].as_array().into_iter().flatten() {
        out = out.append(text(child));
    }
    out
}

fn sound_source(name: &str) -> SoundSource {
    match name {
        "music" => SoundSource::Music,
        "record" => SoundSource::Records,
        "weather" => SoundSource::Weather,
        "block" => SoundSource::Blocks,
        "hostile" => SoundSource::Hostile,
        "neutral" => SoundSource::Neutral,
        "player" => SoundSource::Players,
        "ambient" => SoundSource::Ambient,
        "voice" => SoundSource::Voice,
        "ui" => SoundSource::Ui,
        _ => SoundSource::Master,
    }
}

/// What the mods' code did to players during a call: messages, sounds, menus.
fn deliver(host: &mut dyn ServerHost, items: &Value) {
    for item in items.as_array().into_iter().flatten() {
        let kind = item["kind"].as_str().unwrap_or_default();
        if kind == "sound" {
            let at = &item["at"];
            let pos = [at[0].as_f64().unwrap_or(0.0), at[1].as_f64().unwrap_or(0.0), at[2].as_f64().unwrap_or(0.0)];
            if let Some(level) = host.level("minecraft:overworld") {
                level.play_sound(host, item["sound"].as_str().unwrap_or_default(), pos,
                    sound_source(item["source"].as_str().unwrap_or_default()),
                    item["volume"].as_f64().unwrap_or(1.0) as f32, item["pitch"].as_f64().unwrap_or(1.0) as f32);
            }
            continue;
        }
        let Some(player) = item["player"].as_str().and_then(parse_uuid).and_then(|u| host.player(u)) else {
            continue;
        };
        let line = text(&item["text"]);
        let shown = match kind {
            "overlay" => player.action_bar(host, line),
            "menu" => player.tell(host, Text::literal("[Copperbrew] the mod opens a screen Horizon cannot show yet: ").append(line)),
            _ => player.tell(host, line),
        };
        if let Err(e) = shown {
            log(&format!("could not show a message: {e:?}"));
        }
    }
}

/// A bridged block: right-clicking it with an empty hand runs its own `useWithoutItem`.
struct Clicked;

#[mod_api::horizon_part]
impl BlockPart for Clicked {
    fn use_without_item(&self, host: &mut dyn ServerHost, event: &mut UseWithoutItemEvent<'_>) -> Option<InteractionResult> {
        let player = host.player(event.click.player)?;
        let request = json!({
            "op": "use",
            "pos": event.click.pos,
            "state": host.block_state_string(event.state),
            "player": player_json(host, player),
        });
        let answer = call(host, request)?;
        match answer["result"].as_str() {
            Some("success") => Some(InteractionResult::Success),
            Some("fail") => Some(InteractionResult::Fail),
            Some("pass") => Some(InteractionResult::Pass),
            _ => None,
        }
    }
}

/// A bridged block item: its block's `setPlacedBy` runs in Copperbrew.
struct Placer;

#[mod_api::horizon_part]
impl ItemPart for Placer {
    fn on_block_placed_by(&self, host: &mut dyn ServerHost, event: &mut OnBlockPlacedByEvent<'_>) {
        let item = event.stack.item().id(host);
        let state = host.block_state_string(event.state);
        let request = json!({
            "op": "placed",
            "pos": event.pos,
            "state": state,
            "item": item,
            "count": event.stack.count(),
            "player": event.placer.map(|p| player_json(host, p)),
        });
        call(host, request);
    }
}

#[derive(Default)]
struct Mod;

#[mod_api::horizon_mod]
impl Hooks for Mod {
    fn register(&self, r: &mut dyn Registrar, _: &RegistrationContext) {
        let config: Value = match serde_json::from_str(CONFIG) {
            Ok(config) => config,
            Err(e) => {
                log(&format!("bridge_config.rs is not valid JSON: {e}"));
                return;
            }
        };
        let mut placed = 0;
        for item in config["placed_by"].as_array().into_iter().flatten().filter_map(Value::as_str) {
            let key = r.item_key(item);
            r.item_part(key, Placer);
            placed += 1;
        }
        let mut used = 0;
        for block in config["blocks"].as_array().into_iter().flatten().filter_map(Value::as_str) {
            let key = r.block_key(block);
            r.block_part(key, Clicked);
            used += 1;
        }
        log(&format!("{placed} block items and {used} blocks bridged"));
        let _ = LINK.set(Mutex::new(start(&config)));
    }
}
