//! What the mods draw over the game (a tooltip on the block aimed at, food hints): the mods draw it
//! in their server tick, from what the window saw, and each frame shows the last of it.

use std::sync::Mutex;

use mod_api::{ClientHost, CrosshairTarget, DrawContext};
use serde_json::{Value, json};

/// The HUD's size when it was last drawn, taken by each client tick: none while it is hidden (F1).
static SIZE: Mutex<Option<[f32; 2]>> = Mutex::new(None);
static SEEN: Mutex<Value> = Mutex::new(Value::Null);
static DRAWN: Mutex<Vec<Value>> = Mutex::new(Vec::new());

/// What the player looks at now, kept for the mods' next tick.
pub(super) fn client_tick(host: &dyn ClientHost) {
    let Some([width, height]) = SIZE.lock().ok().and_then(|mut s| s.take()) else { return };
    let mut seen = json!({ "size": [width as i32, height as i32] });
    match host.crosshair_target() {
        Some(CrosshairTarget::Block { pos, hit, .. }) => {
            seen["aim"] = json!({ "pos": [pos.x, pos.y, pos.z], "hit": hit.point, "face": hit.face, "inside": hit.inside });
        }
        Some(CrosshairTarget::Entity { entity, point }) => seen["aim"] = json!({ "entity": entity.id(), "hit": point }),
        _ => {}
    }
    if let Ok(mut s) = SEEN.lock() {
        *s = seen;
    }
}

/// For the mods' tick, told once; null when no window drew the HUD since.
pub(super) fn now() -> Value {
    SEEN.lock().map(|mut s| s.take()).unwrap_or_default()
}

/// The mods' drawing from their tick's answer, if they drew.
pub(super) fn learn(answer: &Value) {
    if let (Some(ops), Ok(mut drawn)) = (answer["hud"].as_array(), DRAWN.lock()) {
        if *super::creatures::DEBUG {
            let _ = std::fs::write("copperbrew/hud.json", answer["hud"].to_string());
        }
        drawn.clone_from(ops);
    }
}

pub(super) fn draw(host: &dyn ClientHost, draw: &mut dyn DrawContext) {
    if let Ok(mut size) = SIZE.lock() {
        *size = Some(draw.size());
    }
    let ops = DRAWN.lock().map(|d| d.clone()).unwrap_or_default();
    super::replay(host, draw, &ops);
}
