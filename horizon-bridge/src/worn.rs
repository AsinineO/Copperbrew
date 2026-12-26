//! The mods' armour with a shape of its own (a witch's hat, a dragon's helmet), drawn on whoever
//! wears it. The export carries each one's faces by the part of the body they are on; Horizon
//! hands out where this frame has those parts. Armour of the usual shape is Horizon's to draw.

use super::drawn::{self, Op};
use mod_api::{BlockEntityDrawContext, ClientHost, EquipmentSlot, HumanoidPart};
use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::sync::{Mutex, OnceLock};

type Shape = Vec<(HumanoidPart, Vec<Op>)>;
static SHAPES: OnceLock<HashMap<String, Shape>> = OnceLock::new();
/// Those in view since the last tick, and what the player at this screen wears of the mods' (a client is told no other's).
static SEEN: Mutex<Option<HashSet<u32>>> = Mutex::new(None);
static WEARS: Mutex<Option<HashMap<u32, Vec<String>>>> = Mutex::new(None);
/// What the server's creatures and other players wear of them, by slot.
/// shortcut: one process has both sides; a player joined to someone else's world sees none on others, send it when that is played
static OTHERS: Mutex<Option<HashMap<u32, HashMap<String, String>>>> = Mutex::new(None);

fn shapes() -> &'static HashMap<String, Shape> {
    SHAPES.get_or_init(|| {
        let config: Value = serde_json::from_str(&super::CONFIG).unwrap_or_default();
        let file = std::path::Path::new(config["dir"].as_str().unwrap_or_default()).join("worn_shapes.json");
        let all: Value = std::fs::read_to_string(file).ok().and_then(|text| serde_json::from_str(&text).ok()).unwrap_or_default();
        let part = |name: &str| match name {
            "hat" => Some(HumanoidPart::Head), // once a part of its own that followed the head
            _ => HumanoidPart::ALL.into_iter().find(|p| p.model_name() == name),
        };
        let ops = |ops: &Value| ops.as_array().into_iter().flatten().filter_map(drawn::quads).collect();
        all.as_object()
            .into_iter()
            .flatten()
            .map(|(id, parts)| (id.clone(), parts.as_object().into_iter().flatten().filter_map(|(name, o)| Some((part(name)?, ops(o)))).collect()))
            .collect()
    })
}

pub(super) fn client_tick(host: &mut dyn ClientHost) {
    if shapes().is_empty() {
        return;
    }
    let seen = SEEN.lock().ok().and_then(|mut s| s.take()).unwrap_or_default();
    let slots = [EquipmentSlot::Head, EquipmentSlot::Chest, EquipmentSlot::Legs, EquipmentSlot::Feet];
    let wears = seen
        .into_iter()
        .filter_map(|id| {
            let living = mod_api::LivingRef::new(host.entity(id)?);
            let worn: Vec<String> = slots.iter().filter_map(|&slot| Some(living.equipment(host, slot)?.item().id(host).to_string())).filter(|id| shapes().contains_key(id)).collect();
            (!worn.is_empty()).then_some((id, worn))
        })
        .collect();
    if let Ok(mut known) = WEARS.lock() {
        *known = Some(wears);
    }
}

pub(super) fn left(id: u32) {
    if let Some(others) = OTHERS.lock().ok().as_mut().and_then(|o| o.as_mut()) {
        others.remove(&id);
    }
}

pub(super) fn changed(id: u32, slot: &str, item: Option<String>) {
    let Ok(mut others) = OTHERS.lock() else { return };
    let others = others.get_or_insert_default();
    match item.filter(|item| shapes().contains_key(item)) {
        Some(item) => {
            others.entry(id).or_default().insert(slot.to_owned(), item);
        }
        None => {
            if let Some(worn) = others.get_mut(&id) {
                worn.remove(slot);
                if worn.is_empty() {
                    others.remove(&id);
                }
            }
        }
    }
}

pub(super) fn submit(id: u32, parts: &mod_api::PosedParts, draw: &mut dyn BlockEntityDrawContext) {
    if let Ok(mut seen) = SEEN.lock() {
        seen.get_or_insert_default().insert(id);
    }
    let own = WEARS.lock().ok().and_then(|w| w.as_ref()?.get(&id).cloned());
    let Some(worn) = own.or_else(|| Some(OTHERS.lock().ok()?.as_ref()?.get(&id)?.values().cloned().collect())) else { return };
    draw.push();
    draw.model_frame();
    for (part, ops) in worn.iter().filter_map(|item| shapes().get(item)).flatten() {
        let Some(posed) = parts.get(*part) else { continue };
        let p = posed.pose;
        draw.push();
        draw.translate([p.x / 16.0, p.y / 16.0, p.z / 16.0]);
        for (axis, turn) in [([0.0, 0.0, 1.0], p.z_rot), ([0.0, 1.0, 0.0], p.y_rot), ([1.0, 0.0, 0.0], p.x_rot)] {
            draw.rotate_about(axis, turn.to_degrees(), [0.0; 3]);
        }
        draw.scale([p.x_scale, p.y_scale, p.z_scale]);
        drawn::draw_all(draw, &[], ops, 1.0, |tint| tint);
        draw.pop();
    }
    draw.pop();
}
