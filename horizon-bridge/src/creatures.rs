//! The mods' creatures. Each creature type has a body in Horizon (a content entity type copying a
//! vanilla mob, which the packer declares), whose own tick is switched off: the creature's own code
//! runs in Copperbrew on a twin of the mod's class. Every server tick the bodies Horizon would have
//! ticked, the hits they took and the players near them go to Copperbrew, one request per
//! dimension; each twin ticks by its own code (its goals, pathfinding, attacks, sounds), and its
//! body moves and turns to match. A twin that dies kills its body (the twin drops its own loot);
//! one the mod's code removes (a despawn) takes its body away.

use super::{call_in, log, uuid_string};
use mod_api::{EntityRef, ServerHost};
use serde_json::{Value, json};
use std::collections::{HashMap, HashSet};
use std::sync::{Mutex, OnceLock};

/// The creature types with bodies (the mods' living entity types).
static KINDS: OnceLock<HashSet<String>> = OnceLock::new();

struct Body {
    dimension: String,
    kind: String,
    fresh: bool,
    uuid: Option<String>,
    /// Whether its twin has been made (from its save, on its first tick).
    started: bool,
}

/// A twin's save (base64 NBT of the mod's entity), kept on its body and saved with it.
static SAVED: mod_api::AttachmentType<String> = mod_api::AttachmentType {
    namespace: "copperbrew",
    name: "twin",
    default: String::new,
    codec: Some(mod_api::AttachmentCodec {
        encode: |value| {
            let mut compound = mod_api::Compound::new();
            compound.insert("nbt".into(), mod_api::Tag::String(value.as_str().into()));
            Ok(compound)
        },
        decode: |compound| match compound.get(&"nbt".into()) {
            Some(mod_api::Tag::String(text)) => Ok(text.to_string_lossy()),
            _ => Ok(String::new()),
        },
    }),
    copy_on_death: false,
    sync: false,
};

#[derive(Default)]
struct State {
    /// Every body in the world, by entity id.
    bodies: HashMap<u32, Body>,
    /// Bodies whose twin died: their death runs in Horizon (its own tick, not switched off).
    dying: HashSet<u32>,
    /// Bodies Horizon would have ticked this tick.
    ticked: Vec<u32>,
    /// Hits on bodies since the last tick: (entity, damage type, amount, causing entity).
    hurts: Vec<(u32, String, f32, i32)>,
    /// UUIDs of bodies that left the world, per dimension.
    gone: HashMap<String, Vec<String>>,
    /// Sections (x, y, z) whose blocks changed since the last tick, per dimension: Copperbrew keeps
    /// its copies of the world around the creatures between ticks and copies these again.
    changed: HashMap<String, HashSet<[i32; 3]>>,
    /// Chunks unloaded since the last tick, per dimension.
    unloaded: HashMap<String, Vec<[i32; 2]>>,
}

static STATE: Mutex<Option<State>> = Mutex::new(None);

fn with<R>(f: impl FnOnce(&mut State) -> R) -> Option<R> {
    let mut guard = STATE.lock().ok()?;
    Some(f(guard.get_or_insert_with(State::default)))
}

pub(super) fn register(config: &Value) {
    let kinds: HashSet<String> =
        config["creatures"].as_array().into_iter().flatten().filter_map(|k| k.as_str().map(str::to_owned)).collect();
    if !kinds.is_empty() {
        log(&format!("{} creature types run by their mods' own code", kinds.len()));
    }
    let _ = KINDS.set(kinds);
}

pub(super) fn is_creature(kind: &str) -> bool {
    KINDS.get().is_some_and(|k| k.contains(kind))
}

pub(super) fn any() -> bool {
    KINDS.get().is_some_and(|k| !k.is_empty())
}

/// A body joins a level: fresh (spawned) or loaded with its chunk.
pub(super) fn joined(dimension: &str, entity: u32, kind: &str, loaded_from_disk: bool) {
    if !is_creature(kind) {
        return;
    }
    with(|s| {
        s.bodies.insert(entity, Body { dimension: dimension.to_owned(), kind: kind.to_owned(), fresh: !loaded_from_disk, uuid: None, started: false });
    });
}

pub(super) fn left(entity: u32) {
    super::models::forget(entity);
    with(|s| {
        s.dying.remove(&entity);
        if let Some(body) = s.bodies.remove(&entity) {
            if let Some(uuid) = body.uuid {
                s.gone.entry(body.dimension).or_default().push(uuid);
            }
        }
    });
}

/// Whether Horizon's own tick of the body is switched off (it is, but for a dying body's death);
/// a switched-off body is ticked by its twin instead.
pub(super) fn tick_instead(entity: u32, kind: &str) -> bool {
    if !is_creature(kind) {
        return false;
    }
    with(|s| {
        if s.dying.contains(&entity) || !s.bodies.contains_key(&entity) {
            return false;
        }
        s.ticked.push(entity);
        true
    })
    .unwrap_or(false)
}

/// A block changed in Horizon's world (`Level.setBlock`): Copperbrew's copy of its section is stale.
pub(super) fn block_changed(dimension: &str, pos: [i32; 3]) {
    if !any() {
        return;
    }
    with(|s| {
        let set = s.changed.entry(dimension.to_owned()).or_default();
        if set.len() < 100_000 {
            set.insert([pos[0] >> 4, pos[1] >> 4, pos[2] >> 4]);
        }
    });
}

pub(super) fn chunk_unloaded(dimension: &str, chunk: [i32; 2]) {
    if !any() {
        return;
    }
    with(|s| s.unloaded.entry(dimension.to_owned()).or_default().push(chunk));
}

/// A hit on a body: the twin takes it (its own armour, its own reaction).
pub(super) fn hurt(entity: u32, damage_type: &str, amount: f32, causing: i32) {
    with(|s| s.hurts.push((entity, damage_type.to_owned(), amount, causing)));
}

/// The end of a server tick: the twins of the bodies Horizon would have ticked tick, one
/// request per dimension, and their bodies follow.
pub(super) fn server_tick(host: &mut dyn ServerHost) {
    let Some((ticked, hurts, gone, mut changed, mut unloaded)) = with(|s| {
        (std::mem::take(&mut s.ticked), std::mem::take(&mut s.hurts), std::mem::take(&mut s.gone),
         std::mem::take(&mut s.changed), std::mem::take(&mut s.unloaded))
    }) else {
        return;
    };
    if ticked.is_empty() && gone.is_empty() {
        return;
    }
    let mut by_dimension: HashMap<String, Vec<Value>> = HashMap::new();
    for id in &ticked {
        let Some(entity) = host.entity(*id) else { continue };
        let (Some(pos), Some(rot)) = (entity.position(host), entity.rotation(host)) else { continue };
        let Some(uuid) = entity.uuid(host).map(uuid_string) else { continue };
        let Some((dimension, kind, fresh, starting)) = with(|s| {
            let body = s.bodies.get_mut(id)?;
            body.uuid = Some(uuid.clone());
            let fresh = std::mem::replace(&mut body.fresh, false);
            let starting = !std::mem::replace(&mut body.started, true);
            Some((body.dimension.clone(), body.kind.clone(), fresh, starting))
        })
        .flatten() else {
            continue;
        };
        let mut entry = json!({
            "id": id, "uuid": uuid, "type": kind, "pos": pos, "rot": rot, "fresh": fresh,
        });
        if starting && !fresh {
            if let Ok(Some(saved)) = SAVED.get_existing(host, mod_api::Holder::Entity(*id)) {
                if !saved.is_empty() {
                    entry["saved"] = json!(saved);
                }
            }
        }
        by_dimension.entry(dimension).or_default().push(entry);
    }
    let mut hurts_by_dimension: HashMap<String, Vec<Value>> = HashMap::new();
    for (id, damage_type, amount, causing) in hurts {
        let Some((dimension, Some(uuid))) = with(|s| s.bodies.get(&id).map(|b| (b.dimension.clone(), b.uuid.clone()))).flatten() else {
            continue;
        };
        let attacker = (causing != 0)
            .then(|| host.entity(causing as u32))
            .flatten()
            .and_then(|e| e.uuid(host))
            .map(uuid_string);
        hurts_by_dimension.entry(dimension).or_default().push(json!({
            "uuid": uuid, "type": damage_type, "amount": amount, "attacker": attacker,
        }));
    }
    let mut dimensions: HashSet<String> = by_dimension.keys().cloned().collect();
    dimensions.extend(gone.keys().cloned());
    for dimension in dimensions {
        let players: Vec<Value> = host
            .level(&dimension)
            .and_then(|level| level.online_players(host))
            .unwrap_or_default()
            .into_iter()
            .map(|p| super::player_json(host, p))
            .collect();
        let request = json!({
            "op": "creatures", "dim": dimension, "players": players,
            "creatures": by_dimension.remove(&dimension).unwrap_or_default(),
            "hurts": hurts_by_dimension.remove(&dimension).unwrap_or_default(),
            "gone": gone.get(&dimension).cloned().unwrap_or_default(),
            "changed": changed.remove(&dimension).map(|c| c.into_iter().collect::<Vec<_>>()).unwrap_or_default(),
            "unloaded": unloaded.remove(&dimension).unwrap_or_default(),
            "world_seed": host.level(&dimension).and_then(|l| l.seed(host)),
        });
        let started = std::time::Instant::now();
        let Some(answer) = call_in(host, &dimension, request) else { continue };
        report(&answer, started.elapsed());
        for c in answer["creatures"].as_array().into_iter().flatten() {
            let Some(entity) = c["id"].as_u64().and_then(|id| host.entity(id as u32)) else { continue };
            follow(host, entity, c);
        }
    }
}

/// The body goes where its twin went, turned as it is; dies when it died.
fn follow(host: &mut dyn ServerHost, entity: EntityRef, twin: &Value) {
    let pos = &twin["pos"];
    let at = [pos[0].as_f64().unwrap_or(0.0), pos[1].as_f64().unwrap_or(0.0), pos[2].as_f64().unwrap_or(0.0)];
    let (yaw, pitch) = (twin["yaw"].as_f64().unwrap_or(0.0) as f32, twin["pitch"].as_f64().unwrap_or(0.0) as f32);
    if twin["gone"].as_bool() == Some(true) {
        entity.discard(host);
        return;
    }
    entity.teleport_to(host, at, Some([yaw, pitch]));
    super::models::posed(entity.id(), twin);
    // The body shows the twin's health (health bars, other mods reading it).
    if let Some(health) = twin["health"].as_f64().map(|h| h as f32) {
        let living = mod_api::LivingRef::new(entity);
        if health > 0.0 && living.health(host).is_some_and(|h| (h - health).abs() > 0.01) {
            living.set_health(host, health);
        }
    }
    if let Some(saved) = twin["saved"].as_str() {
        if let Err(e) = SAVED.set(host, mod_api::Holder::Entity(entity.id()), saved.to_owned()) {
            log(&format!("a creature's state could not be kept with its body: {e:?}"));
        }
    }
    entity.set_head_yaw(host, twin["head"].as_f64().unwrap_or(yaw as f64) as f32);
    if twin["dead"].as_bool() == Some(true) {
        let id = entity.id();
        with(|s| s.dying.insert(id));
        // Its death plays in Horizon; the loot was the twin's (the body's own drops are cancelled).
        if entity.hurt(host, "minecraft:generic_kill", f32::MAX, None, None) != Some(true) {
            log("a creature's body would not die; removed");
            entity.discard(host);
        }
    }
}

/// Every 200 server ticks with creatures (10 seconds at full speed), the log says how many ticked
/// and how long their tick took, in all and in their code.
fn report(answer: &Value, took: std::time::Duration) {
    use std::sync::atomic::{AtomicU64, Ordering};
    static TICKS: AtomicU64 = AtomicU64::new(0);
    static MICROS: AtomicU64 = AtomicU64::new(0);
    static WALL: AtomicU64 = AtomicU64::new(0);
    let wall = WALL.fetch_add(took.as_micros() as u64, Ordering::Relaxed) + took.as_micros() as u64;
    let ticks = TICKS.fetch_add(1, Ordering::Relaxed) + 1;
    let micros = MICROS.fetch_add(answer["java_us"].as_u64().unwrap_or(0), Ordering::Relaxed);
    if ticks % 200 == 0 {
        log(&format!(
            "creatures: {} ticking in one dimension, {:.2} ms a tick on average, {:.2} ms of it in their code",
            answer["creatures"].as_array().map_or(0, Vec::len),
            wall as f64 / ticks as f64 / 1000.0,
            micros as f64 / ticks as f64 / 1000.0
        ));
    }
}
