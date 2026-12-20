//! The mods' portals (blocks whose class is vanilla's `Portal`). Horizon tells the block when an
//! entity stands in it; each server tick, an entity that stood in one asks the block's own code
//! (in Java) whether it has waited long enough (`getPortalTransitionTime`) and where it goes
//! (`getPortalDestination`, which may build the far side's portal), and Horizon sends it there,
//! with the portal cooldown vanilla gives it.

use super::{call_in, log, player_json};
use mod_api::{BlockPart, EntityInsideEvent, ServerHost};
use serde_json::{Value, json};
use std::collections::HashMap;
use std::sync::Mutex;

/// The entities that stood in a mod's portal this tick: dimension and the portal block.
static INSIDE: Mutex<Option<HashMap<u32, (String, [i32; 3])>>> = Mutex::new(None);
/// Each one's wait so far: where, and for how many ticks.
static WAITING: Mutex<Option<HashMap<u32, (String, [i32; 3], u32)>>> = Mutex::new(None);

/// Entities a portal sent, and the server ticks since: as on Java, one that arrives standing in
/// a portal must step out of it before it can go back. One is let go once it has been out of
/// every portal for a second (it may stand in none for a moment while the far side loads).
static ARRIVED: Mutex<Option<HashMap<u32, u32>>> = Mutex::new(None);

pub(super) struct InPortal;

#[mod_api::horizon_part]
impl BlockPart for InPortal {
    fn entity_inside(&self, _level: &mut dyn mod_api::LevelRandomHost, event: &mut EntityInsideEvent<'_>) {
        if event.entity < 0 {
            return;
        }
        if let Ok(mut inside) = INSIDE.lock() {
            inside
                .get_or_insert_with(HashMap::new)
                .insert(event.entity as u32, (event.dimension.to_owned(), [event.pos.x, event.pos.y, event.pos.z]));
        }
    }
}

pub(super) fn server_tick(host: &mut dyn ServerHost) {
    let inside = INSIDE.lock().ok().and_then(|mut i| i.take()).unwrap_or_default();
    let Ok(mut guard) = WAITING.lock() else { return };
    let waiting = guard.get_or_insert_with(HashMap::new);
    // Out of the portal: the wait starts again next time.
    waiting.retain(|id, _| inside.contains_key(id));
    let arrived: std::collections::HashSet<u32> = match ARRIVED.lock() {
        Ok(mut a) => {
            let a = a.get_or_insert_with(HashMap::new);
            a.retain(|id, out| {
                if inside.contains_key(id) {
                    *out = 0;
                } else {
                    *out += 1;
                }
                *out < 20
            });
            a.keys().copied().collect()
        }
        Err(_) => Default::default(),
    };
    let inside: HashMap<u32, (String, [i32; 3])> = inside.into_iter().filter(|(id, _)| !arrived.contains(id)).collect();
    if inside.is_empty() {
        return;
    }
    let mut ready = Vec::new();
    for (id, (dimension, pos)) in inside {
        let entry = waiting.entry(id).or_insert((dimension.clone(), pos, 0));
        if entry.0 != dimension || entry.1 != pos {
            *entry = (dimension.clone(), pos, 0);
        }
        entry.2 += 1;
        ready.push((id, dimension, pos, entry.2));
    }
    drop(guard);
    for (id, dimension, pos, waited) in ready {
        let Some(entity) = host.entity(id) else { continue };
        if let Some(cooldown) = entity.portal_cooldown(host).filter(|c| *c > 0) {
            // As vanilla's `setAsInsidePortal`: an entity on cooldown standing in a portal keeps its
            // cooldown topped up, so one that arrives in a portal must step out before it goes back.
            entity.set_portal_cooldown(host, cooldown + 1);
            if let Ok(mut w) = WAITING.lock() {
                if let Some(e) = w.as_mut().and_then(|w| w.get_mut(&id)) {
                    e.2 = 0;
                }
            }
            continue;
        }
        let Some(state) = host.level(&dimension).and_then(|l| l.block_state(host, pos)).and_then(|s| host.block_state_string(s)) else {
            continue;
        };
        let mut request = json!({
            "op": "portal", "dim": dimension, "pos": pos, "state": state, "waited": waited,
            "world_seed": host.level(&dimension).and_then(|l| l.seed(host)),
        });
        let player = host
            .level(&dimension)
            .and_then(|l| l.online_players(host))
            .unwrap_or_default()
            .into_iter()
            .find(|p| p.entity().id() == id);
        match player {
            Some(p) => request["player"] = player_json(host, p),
            None => {
                let Some(kind) = entity.kind(host).map(|k| k.id(host)) else { continue };
                let Some(nbt) = entity.nbt(host) else { continue };
                request["entity"] = json!({ "id": id, "type": kind, "nbt": super::creatures::json_of(&mod_api::Tag::Compound(nbt)) });
            }
        }
        let Some(answer) = call_in(host, &dimension, request) else { continue };
        if std::env::var_os("COPPERBREW_DEBUG_PORTALS").is_some() {
            log(&format!("portal check: entity {id} in {dimension} at {pos:?}, {waited} ticks: {answer}"));
        }
        let Some(to) = answer.get("to") else { continue };
        let (Some(target), Some(at)) = (to["dim"].as_str(), to["pos"].as_array()) else { continue };
        let at = [at[0].as_f64().unwrap_or(0.0), at[1].as_f64().unwrap_or(0.0), at[2].as_f64().unwrap_or(0.0)];
        // A place at the very bottom of the far world is one read before its chunks were there (the
        // mod found no ground): sending the entity would drop it into the void, so it waits in the
        // portal and the far side is asked again.
        if let Some((min_y, _)) = host.level(target).and_then(|l| l.height(host)) {
            if at[1] <= f64::from(min_y) + 1.0 {
                log(&format!("a portal's far side at {:.1} {:.1} {:.1} is the bottom of {target}: asked again", at[0], at[1], at[2]));
                continue;
            }
        }
        let rotation = Some([to["yaw"].as_f64().unwrap_or(0.0) as f32, to["pitch"].as_f64().unwrap_or(0.0) as f32]);
        log(&format!("a portal sends an entity to {target} at {:.1} {:.1} {:.1}", at[0], at[1], at[2]));
        let sent = if target == dimension {
            entity.teleport_to(host, at, rotation)
        } else {
            entity.teleport_to_level(host, target, at, rotation)
        };
        if sent {
            if let Ok(mut a) = ARRIVED.lock() {
                a.get_or_insert_with(HashMap::new).insert(id, 0);
            }
            if let Some(cooldown) = answer["cooldown"].as_i64() {
                entity.set_portal_cooldown(host, cooldown as i32);
            }
            if let Ok(mut w) = WAITING.lock() {
                if let Some(w) = w.as_mut() {
                    w.remove(&id);
                }
            }
        } else {
            log(&format!("a portal could not send an entity to {target}"));
        }
    }
}

/// The portal blocks named in the config, for registration.
pub(super) fn blocks(config: &Value) -> Vec<String> {
    config["portal_blocks"].as_array().into_iter().flatten().filter_map(|b| b.as_str().map(str::to_owned)).collect()
}
