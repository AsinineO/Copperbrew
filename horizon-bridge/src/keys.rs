//! The mods' key bindings: listed in Controls, and told to the mods each tick (which are held, and
//! how often each was pressed since the last tick).

use std::collections::BTreeMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Mutex, OnceLock};

use mod_api::{ClientHost, ClientModifiers, KeyRegistration, Registrar};
use serde_json::{Value, json};

/// This mod's id in Horizon.
const ID: &str = "copperbrew_bridge";

/// Each key's id in Horizon and its name in the mods.
static KEYS: OnceLock<Vec<(String, String)>> = OnceLock::new();
static HELD: Mutex<Vec<&str>> = Mutex::new(Vec::new());
/// The keyboard's own keys held since the last tick, for mods that ask it and not the game (none while a screen has it).
static RAW: Mutex<Vec<String>> = Mutex::new(Vec::new());
/// Whether [`RAW`] was told: it stays as it is until the next client tick, so a key held on never seems let go of.
static TOLD: AtomicBool = AtomicBool::new(false);
static CLICKS: Mutex<BTreeMap<&str, u32>> = Mutex::new(BTreeMap::new());

pub(super) fn register(r: &mut dyn Registrar, config: &Value) {
    let mut keys: Vec<(String, String)> = Vec::new();
    for key in config["keys"].as_array().into_iter().flatten() {
        let (Some(name), Some(default)) = (key["name"].as_str(), key["key"].as_str()) else { continue };
        // Horizon's ids have fewer letters than Minecraft's names, and it refuses to start on a second of one id.
        let id: String = name.chars().map(|c| if c.is_ascii_alphanumeric() || "_.-".contains(c) { c } else { '_' }).collect();
        if id.is_empty() || keys.iter().any(|(k, _)| *k == id) {
            continue;
        }
        r.register_key_mapping(
            KeyRegistration::new(&id, default)
                .label(name)
                .category(key["category"].as_str().unwrap_or(""))
                .modifiers(ClientModifiers::new(key["modifiers"].as_u64().unwrap_or(0) as u32)),
        );
        keys.push((id, name.to_owned()));
    }
    let _ = KEYS.set(keys);
}

/// Every key's name the mods' keyboards share with Horizon's.
static BOARD: std::sync::LazyLock<Vec<String>> = std::sync::LazyLock::new(|| {
    let named = "space tab enter backspace insert delete home end page.up page.down up down left right left.shift right.shift left.control \
        right.control left.alt right.alt minus equal left.bracket right.bracket semicolon apostrophe grave.accent backslash comma period slash";
    ('a'..='z').chain('0'..='9').map(String::from)
        .chain((1..=12).map(|n| format!("f{n}")))
        .chain((0..=9).map(|n| format!("keypad.{n}")))
        .chain(named.split_whitespace().map(str::to_owned))
        .map(|k| format!("key.keyboard.{k}"))
        .collect()
});

/// Horizon's state of the keys, kept for the mods' next tick.
pub(super) fn client_tick(host: &mut dyn ClientHost) {
    let by = TURN.lock().map(|mut t| std::mem::take(&mut *t)).unwrap_or_default();
    if by != [0.0; 2] {
        if let Some(look) = host.local_player().and_then(|me| me.entity().rotation(host)) {
            let _ = host.set_local_rotation(look[0] + by[0], look[1] + by[1]);
        }
    }
    if let Ok(mut raw) = RAW.lock() {
        if TOLD.swap(false, Ordering::Relaxed) {
            raw.clear();
        }
        if host.current_screen().is_none() {
            for key in BOARD.iter().filter(|k| host.is_key_down(k)) {
                if !raw.contains(key) {
                    raw.push(key.clone());
                }
            }
        }
    }
    let Some(keys) = KEYS.get() else { return };
    let (Ok(mut held), Ok(mut clicks)) = (HELD.lock(), CLICKS.lock()) else { return };
    held.clear();
    // Minecraft's own that move the player: what they ride goes by them.
    for name in ["key.forward", "key.back", "key.left", "key.right", "key.jump", "key.sneak", "key.sprint"] {
        if host.mapping(name).ok().flatten().is_some_and(|key| key.down) {
            held.push(name);
        }
    }
    for (id, name) in keys {
        if host.is_down(ID, id) {
            held.push(name);
        }
        while host.consume_click(ID, id) {
            *clicks.entry(name).or_default() += 1;
        }
    }
}

/// How far what the player rides turned them since the last client tick (yaw, pitch).
static TURN: Mutex<[f32; 2]> = Mutex::new([0.0; 2]);

pub(super) fn turn(answer: &Value) {
    let (Some(by), Ok(mut turn)) = (answer["turn"].as_array(), TURN.lock()) else { return };
    for (sum, by) in turn.iter_mut().zip(by) {
        *sum += by.as_f64().unwrap_or(0.0) as f32;
    }
}

/// The keys for the mods' tick. Presses are told once.
/// shortcut: in a world with players in two dimensions the first to tick takes them, until the client's tick is its own call.
pub(super) fn now() -> Value {
    let (Ok(held), Ok(mut clicks)) = (HELD.lock(), CLICKS.lock()) else { return json!({ "down": [], "clicks": {}, "raw": [] }) };
    let raw = RAW.lock().map(|raw| raw.clone()).unwrap_or_default();
    TOLD.store(true, Ordering::Relaxed);
    json!({ "down": *held, "clicks": std::mem::take(&mut *clicks), "raw": raw })
}
