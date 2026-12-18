//! Copperbrew's bridge in Horizon: the Fabric mods' blocks and items are declared by the generated
//! content mod (`scripts/horizon_pack.py`); this mod runs their own Java code for them. At start
//! it starts Copperbrew (the command in `bridge_config.rs`, written by the packer), which loads the mods
//! and serves the bridge on its stdin and stdout. When a bridged block item places its block, the
//! block's own `setPlacedBy` runs there; its block reads and writes come back here as questions,
//! answered from and applied to Horizon's world, before it answers.
//!
//! The protocol is the one `runtime/fabric/game-src/.../Bridge.java` describes: one JSON object a
//! line; Copperbrew's lines start with `\x01cb `, so the game's own printing never mixes in.
use mod_api::{self, Hooks, ItemPart, OnBlockPlacedByEvent, Registrar, RegistrationContext, ServerHost};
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
        log(&format!("{placed} block items bridged"));
        let _ = LINK.set(Mutex::new(start(&config)));
    }
}
