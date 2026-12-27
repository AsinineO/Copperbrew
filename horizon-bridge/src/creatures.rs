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
use std::sync::atomic::{AtomicBool, Ordering};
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
    /// The mods' blocks whose scheduled or random tick came, in order, per dimension.
    block_ticks: HashMap<String, Vec<Value>>,
    /// Hits on bodies since the last tick: (entity, damage type, amount, causing entity).
    hurts: Vec<(u32, String, f32, i32)>,
    /// Who got on or off a body by Horizon's own doing since the last tick: (rider, vehicle, on).
    /// The last is "on", "off", or "inventory" (the rider wants the vehicle's own).
    rides: Vec<(u32, u32, &'static str)>,
    /// This game's player and the body they ride, if that has an inventory screen of its own.
    holds: Option<(u32, u32)>,
    /// UUIDs of bodies that left the world, per dimension.
    gone: HashMap<String, Vec<String>>,
    /// Sections (x, y, z) whose blocks changed since the last tick, per dimension: Copperbrew keeps
    /// its copies of the world around the creatures between ticks and copies these again.
    changed: HashMap<String, HashSet<[i32; 3]>>,
    /// Chunks unloaded since the last tick, per dimension.
    unloaded: HashMap<String, Vec<[i32; 2]>>,
    /// Block entities made since a dimension last ticked in Java.
    made: HashMap<String, Vec<[i32; 3]>>,
}

static STATE: Mutex<Option<State>> = Mutex::new(None);

fn with<R>(f: impl FnOnce(&mut State) -> R) -> Option<R> {
    let mut guard = STATE.lock().ok()?;
    Some(f(guard.get_or_insert_with(State::default)))
}

/// Every dimension: vanilla's and the mods'.
static DIMENSIONS: OnceLock<Vec<String>> = OnceLock::new();

/// `COPPERBREW_DEBUG_CREATURES`: the log says which bodies join, which tick and where each
/// dimension's creature tick goes.
pub(super) static DEBUG: std::sync::LazyLock<bool> = std::sync::LazyLock::new(|| std::env::var_os("COPPERBREW_DEBUG_CREATURES").is_some());

/// A tick is told as slow over this many milliseconds: the number `COPPERBREW_DEBUG_CREATURES` is set to, or 150.
static SLOW: std::sync::LazyLock<u128> = std::sync::LazyLock::new(|| {
    std::env::var("COPPERBREW_DEBUG_CREATURES").ok().and_then(|v| v.parse().ok()).filter(|v| *v > 1).unwrap_or(150)
});

/// Every dimension, vanilla's and the mods'.
pub(crate) fn dimensions() -> &'static [String] {
    DIMENSIONS.get().map(Vec::as_slice).unwrap_or(&[])
}

/// How far from a player Horizon's own entities are shown to the mods' code (blocks).
const NEAR: f64 = 16.0;
/// At most this many of them for each dimension a tick.
const MOST_NEAR: usize = 96;

pub(super) fn register(config: &Value) {
    let mut dimensions: Vec<String> =
        ["minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"].iter().map(|d| d.to_string()).collect();
    let made = config["java_dimensions"].as_array().into_iter().flatten().filter_map(|d| d["id"].as_str());
    for id in made.chain(config["dimensions"].as_array().into_iter().flatten().filter_map(Value::as_str)) {
        if !dimensions.iter().any(|d| d == id) {
            dimensions.push(id.to_owned());
        }
    }
    let _ = DIMENSIONS.set(dimensions);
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
    if *DEBUG {
        log(&format!("debug: {kind} {entity} joined {dimension} (creature: {})", is_creature(kind)));
    }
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
        s.holds.take_if(|(_, body)| *body == entity);
        if let Some(body) = s.bodies.remove(&entity) {
            if let Some(uuid) = body.uuid {
                s.gone.entry(body.dimension).or_default().push(uuid);
            }
        }
    });
}

/// Set while a rider gets on or off because its twin did.
static SEATING: AtomicBool = AtomicBool::new(false);

/// `rider` gets on or off `vehicle`: Horizon's own doing is told to the mods' side with the next tick.
pub(super) fn mounted(rider: u32, vehicle: u32, on: bool) {
    if !SEATING.load(Ordering::Relaxed) {
        with(|s| {
            if s.bodies.contains_key(&vehicle) {
                s.rides.push((rider, vehicle, if on { "on" } else { "off" }));
            }
        });
    }
}

/// The inventory key pressed by one who rides something with its own inventory: that opens instead.
pub(super) fn vehicle_inventory() -> bool {
    with(|s| s.holds.map(|(rider, vehicle)| s.rides.push((rider, vehicle, "inventory")))).flatten().is_some()
}

/// Whoever rides the twin rides its body. Creatures of the mods go where their own twins do.
fn seat(host: &mut dyn ServerHost, vehicle: EntityRef, twin: &Value) {
    let wanted: Vec<u32> = twin["riders"].as_array().into_iter().flatten().filter_map(|r| r.as_u64().map(|r| r as u32)).collect();
    let now: Vec<u32> = vehicle.passengers(host).unwrap_or_default().iter().map(|p| p.id()).collect();
    // One the mods' side has still to hear of, or a creature, is left alone.
    let settled = |id: &u32| with(|s| !s.bodies.contains_key(id) && !s.rides.iter().any(|r| r.0 == *id)).unwrap_or(false);
    with(|s| {
        match twin["inventory"].as_u64() {
            Some(rider) => s.holds = Some((rider as u32, vehicle.id())),
            None => drop(s.holds.take_if(|(_, body)| *body == vehicle.id())),
        }
    });
    SEATING.store(true, Ordering::Relaxed);
    for id in wanted.iter().filter(|id| !now.contains(id) && settled(id)) {
        if let Some(rider) = host.entity(*id) {
            rider.start_riding(host, vehicle, true);
        }
    }
    for id in now.iter().filter(|id| !wanted.contains(id) && settled(id)) {
        if let Some(rider) = host.entity(*id) {
            rider.stop_riding(host);
        }
    }
    SEATING.store(false, Ordering::Relaxed);
}

/// Whether Horizon's own tick of the body is switched off (it is, but for a dying body's death);
/// a switched-off body is ticked by its twin instead.
pub(super) fn tick_instead(entity: u32, kind: &str) -> bool {
    if !is_creature(kind) {
        return false;
    }
    with(|s| {
        if s.dying.contains(&entity) || !s.bodies.contains_key(&entity) {
            if *DEBUG {
                log(&format!("debug: {kind} {entity} ticks by Horizon (dying {}, body {})",
                    s.dying.contains(&entity), s.bodies.contains_key(&entity)));
            }
            return false;
        }
        s.ticked.push(entity);
        true
    })
    .unwrap_or(false)
}

/// A block changed in Horizon's world (`Level.setBlock`): Copperbrew's copy of its section is stale.
pub(super) fn block_changed(dimension: &str, pos: [i32; 3]) {
    super::forget_section(dimension, pos[0] >> 4, Some(pos[1] >> 4), pos[2] >> 4);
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

/// A mod's block ticks (its scheduled tick, or a `random` one): its own code runs with the
/// dimension's tick in Java, before the creatures, as in Minecraft's order.
pub(super) fn block_tick(dimension: &str, pos: [i32; 3], state: String, random: bool) {
    super::TICKED.set(pos);
    with(|s| {
        s.block_ticks.entry(dimension.to_owned()).or_default().push(json!({ "pos": pos, "state": state, "random": random }));
    });
}

pub(super) fn chunk_unloaded(dimension: &str, chunk: [i32; 2]) {
    super::forget_section(dimension, chunk[0], None, chunk[1]);
    if !any() {
        return;
    }
    with(|s| s.unloaded.entry(dimension.to_owned()).or_default().push(chunk));
}

/// Whether the body only plays its twin's death.
pub(super) fn dying(entity: u32) -> bool {
    with(|s| s.dying.contains(&entity)).unwrap_or(false)
}

/// A hit on a body: the twin takes it (its own armour, its own reaction).
pub(super) fn hurt(entity: u32, damage_type: &str, amount: f32, causing: i32) {
    with(|s| s.hurts.push((entity, damage_type.to_owned(), amount, causing)));
}

/// How many dimensions ticked in Java since the server tick began (the first carries the loaders'
/// server tick start, and [`server_tick`] sends the end).
static TICKED: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);

/// The end of a server tick, after every level's: the loaders' server tick end.
pub(super) fn server_tick(host: &mut dyn ServerHost) {
    let dimensions = TICKED.swap(0, Ordering::Relaxed);
    ALONE.store(dimensions == 1, Ordering::Relaxed);
    if dimensions > 0 && !ahead() {
        super::call(host, json!({ "op": "server_end" }));
    }
}

/// Whether the last server tick ran one dimension in Java: that dimension's next request goes out at
/// the end of its tick and its answer is collected at the end of the next, so the mods' code
/// runs beside Horizon's tick instead of holding it up; what it does shows a tick later.
/// shortcut: with players in several dimensions each waits for Java as before, when a server needs more
static ALONE: AtomicBool = AtomicBool::new(false);
static AHEAD: Mutex<Option<(String, super::Sent)>> = Mutex::new(None);
/// `COPPERBREW_WAIT`: every tick waits for the mods' code, as in Minecraft.
static WAIT: std::sync::LazyLock<bool> = std::sync::LazyLock::new(|| std::env::var_os("COPPERBREW_WAIT").is_some());

/// Whether a tick is still in Java.
pub(super) fn ahead() -> bool {
    AHEAD.lock().is_ok_and(|a| a.is_some())
}

/// The start of `dimension`'s tick: Java's tick beside it goes on, if it waits for an answer.
pub(super) fn level_tick_pre(host: &mut dyn ServerHost, dimension: &str) {
    if AHEAD.lock().is_ok_and(|a| a.as_ref().is_some_and(|(theirs, _)| theirs == dimension)) {
        super::answer_waiting(host, dimension);
    }
}

/// Chunks not loaded that mods asked a height of, and when: told with the next ticks, or a far storm's 50
/// questions are asked one by one in each.
static HEIGHTLESS: std::sync::Mutex<std::collections::BTreeMap<(String, [i32; 2]), std::time::Instant>> = std::sync::Mutex::new(std::collections::BTreeMap::new());

pub(super) fn heightless(dimension: &str, chunk: [i32; 2]) {
    if let Ok(mut all) = HEIGHTLESS.lock() {
        all.insert((dimension.to_owned(), chunk), std::time::Instant::now());
    }
}

/// Those of `dimension` still not loaded, of the last minutes' questions: forgotten a few at a time, as the mods ask
/// again of all those forgotten in one tick.
fn still_heightless(host: &mut dyn ServerHost, dimension: &str) -> Vec<[i32; 2]> {
    let Ok(mut all) = HEIGHTLESS.lock() else { return Vec::new() };
    all.retain(|(_, [x, z]), asked| asked.elapsed().as_millis() < 60_000 + (x * 31 + z).rem_euclid(1200) as u128 * 50);
    let here: Vec<[i32; 2]> = all.keys().filter(|(d, _)| d == dimension).map(|(_, chunk)| *chunk).collect();
    drop(all);
    let mut blocks = super::ServerBlocks(host, dimension);
    here.into_iter().filter(|[x, z]| super::Blocks::heights(&mut blocks, "MOTION_BLOCKING", x << 4, z << 4).is_none()).collect()
}

/// Collects the tick still in Java, if any.
pub(super) fn settle(host: &mut dyn ServerHost) {
    let Some((dimension, sent)) = AHEAD.lock().ok().and_then(|mut a| a.take()) else { return };
    let started = std::time::Instant::now();
    super::ASKED.with(|a| a.borrow_mut().clear());
    if let Some(answer) = super::collect_all(host, &dimension, sent) {
        answered(host, &dimension, &answer, std::time::Duration::ZERO, started.elapsed());
    }
}

/// The end of `dimension`'s tick, while Horizon has that level in place (it finds an entity by
/// its number only there): the twins of the bodies Horizon would have ticked tick, in one
/// request, and their bodies follow. What concerns other dimensions waits for theirs.
pub(super) fn level_tick(host: &mut dyn ServerHost, dimension: &str) {
    settle(host);
    let began = std::time::Instant::now();
    let Some((ticked, hurts, rides, gone, changed, unloaded)) = with(|s| {
        let State { bodies, ticked, hurts, rides, dying, .. } = s;
        // One whose death `settle` just brought has no twin any more: asked for again, it would get a new one and live on.
        ticked.retain(|id| !dying.contains(id));
        let here = |id: &u32| bodies.get(id).is_some_and(|b| b.dimension == dimension);
        let mine = ticked.extract_if(.., |id| here(id)).collect::<Vec<_>>();
        ticked.retain(|id| bodies.contains_key(id));
        let hit = hurts.extract_if(.., |h| here(&h.0)).collect::<Vec<_>>();
        hurts.retain(|h| bodies.contains_key(&h.0));
        let rode = rides.extract_if(.., |r| here(&r.1)).collect::<Vec<_>>();
        rides.retain(|r| bodies.contains_key(&r.1));
        (mine, hit, rode, s.gone.remove(dimension).unwrap_or_default(),
         s.changed.remove(dimension).unwrap_or_default(), s.unloaded.remove(dimension).unwrap_or_default())
    }) else {
        return;
    };
    let mut creatures: Vec<Value> = Vec::new();
    for id in &ticked {
        let Some(entity) = host.entity(*id) else { continue };
        let (Some(pos), Some(rot)) = (entity.position(host), entity.rotation(host)) else { continue };
        let Some(uuid) = entity.uuid(host).map(uuid_string) else { continue };
        let Some((kind, fresh, starting)) = with(|s| {
            let body = s.bodies.get_mut(id)?;
            body.uuid = Some(uuid.clone());
            let fresh = std::mem::replace(&mut body.fresh, false);
            let starting = !std::mem::replace(&mut body.started, true);
            Some((body.kind.clone(), fresh, starting))
        })
        .flatten() else {
            continue;
        };
        let mut entry = json!({
            "id": id, "uuid": uuid, "type": kind, "pos": pos, "rot": rot, "fresh": fresh,
        });
        if starting && !fresh {
            match SAVED.get_existing(host, mod_api::Holder::Entity(*id)) {
                Ok(Some(saved)) if !saved.is_empty() => entry["saved"] = json!(saved),
                // Made by a command, or the game ended before its first save: what the body has.
                _ => entry["nbt"] = entity.nbt(host).map_or(Value::Null, |n| json_of(&mod_api::Tag::Compound(n))),
            }
        }
        creatures.push(entry);
    }
    let mut hits: Vec<Value> = Vec::new();
    for (id, damage_type, amount, causing) in hurts {
        let Some(Some(uuid)) = with(|s| s.bodies.get(&id).and_then(|b| b.uuid.clone())) else { continue };
        let attacker = (causing != 0)
            .then(|| host.entity(causing as u32))
            .flatten()
            .and_then(|e| e.uuid(host))
            .map(uuid_string);
        hits.push(json!({ "uuid": uuid, "type": damage_type, "amount": amount, "attacker": attacker }));
    }
    if *DEBUG {
        static SAID: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
        if SAID.fetch_add(1, std::sync::atomic::Ordering::Relaxed) % 101 == 0 {
            log(&format!("debug: creature tick: {dimension}: {} bodies ticked, {} sent", ticked.len(), creatures.len()));
        }
    }
    // A dimension with creatures or players ticks in Java: its creatures, and the loaders' tick
    // events (server, level, player) the mods listen to.
    let online = host.level(dimension).and_then(|level| level.online_players(host)).unwrap_or_default();
    let block_ticks = with(|s| s.block_ticks.remove(dimension)).flatten().unwrap_or_default();
    if online.is_empty() && creatures.is_empty() && gone.is_empty() && block_ticks.is_empty() {
        // Nothing to run: what changed is kept for the dimension's next tick in Java.
        with(|s| {
            s.changed.entry(dimension.to_owned()).or_default().extend(changed);
            s.unloaded.entry(dimension.to_owned()).or_default().extend(unloaded);
            s.made.entry(dimension.to_owned()).or_default().extend(super::drawn::take_made());
        });
        return;
    }
    let mut made = with(|s| s.made.remove(dimension)).flatten().unwrap_or_default();
    made.extend(super::drawn::take_made());
    let first = TICKED.fetch_add(1, Ordering::Relaxed) == 0;
    let beside = first && ALONE.load(Ordering::Relaxed) && !*WAIT;
    let entities = near(host, dimension, &online);
    let players: Vec<Value> = online.into_iter().map(|p| super::player_json(host, p)).collect();
    let lights = super::lights(host, LIGHT_WANTED.lock().map(|mut w| std::mem::take(&mut *w)).unwrap_or_default());
    let heightless = still_heightless(host, dimension);
    let level = host.level(dimension);
    let request = json!({
        "heightless": heightless,
        "op": "creatures", "dim": dimension, "players": players,
        "game_time": level.and_then(|l| l.game_time(host)),
        "day_time": level.and_then(|l| l.day_time(host)),
        "clock_time": level.and_then(|l| l.clock_time(host)),
        "weather": level.and_then(|l| l.weather(host)).unwrap_or_default(),
        "block_ticks": block_ticks, "creatures": creatures, "hurts": hits, "gone": gone,
        "rides": rides.iter().map(|(rider, vehicle, what)| json!({ "rider": rider, "vehicle": vehicle, "what": what })).collect::<Vec<_>>(),
        "changed": changed.into_iter().collect::<Vec<_>>(), "unloaded": unloaded,
        "world_seed": host.level(dimension).and_then(|l| l.seed(host)),
        "entities": entities,
        "server_start": first,
        "server_end": beside,
        "made_block_entities": made,
        "lights": lights,
        "keys": super::keys::now(),
        "lit": super::see_through::take_lit(dimension),
        "hud": super::hud::now(),
        "spawn": host.level("minecraft:overworld").and_then(|l| l.respawn_data(host))
            .map(|s| json!({ "dim": "minecraft:overworld", "pos": s.pos, "yaw": s.yaw, "pitch": s.pitch })),
    });
    let prepared = began.elapsed();
    if beside {
        if let Ok(mut ahead) = AHEAD.lock() {
            *ahead = Some((dimension.to_owned(), super::send_all(request, true)));
        }
        return;
    }
    let started = std::time::Instant::now();
    super::ASKED.with(|a| a.borrow_mut().clear());
    let Some(answer) = call_in(host, dimension, request) else { return };
    answered(host, dimension, &answer, prepared, started.elapsed());
}

/// The boxes of light the front ends want told with the next tick.
static LIGHT_WANTED: std::sync::Mutex<Vec<Value>> = std::sync::Mutex::new(Vec::new());

/// What the mods' code did in a tick of `dimension` shows on Horizon's side.
fn answered(host: &mut dyn ServerHost, dimension: &str, answer: &Value, prepared: std::time::Duration, took: std::time::Duration) {
    report(answer, took);
    if *DEBUG && took.as_millis() + prepared.as_millis() > *SLOW {
        let asked = super::ASKED.with(|a| a.borrow().iter().map(|(q, (n, t))| format!("{q} {n} in {} ms", t.as_millis())).collect::<Vec<_>>().join(", "));
        log(&format!("debug: slow creature tick: {dimension}: prepared {} ms, called {} ms ({} us in Java), asked: {asked}",
            prepared.as_millis(), took.as_millis(), answer["java_us"]));
    }
    if let (Some(more), Ok(mut wanted)) = (answer["light_wanted"].as_array(), LIGHT_WANTED.lock()) {
        wanted.extend(more.iter().cloned());
    }
    super::drawn::learn(host, answer);
    super::drawn::learn_worn(host, answer);
    super::hud::learn(answer);
    super::keys::turn(answer);
    super::see_through::learn(dimension, answer);
    for c in answer["creatures"].as_array().into_iter().flatten() {
        let Some(entity) = c["id"].as_u64().and_then(|id| host.entity(id as u32)) else { continue };
        follow(host, entity, c);
    }
    apply_entity_changes(host, answer);
}

/// What the mods' code changed on Horizon's own entities, or removed (see `near`).
pub(super) fn apply_entity_changes(host: &mut dyn ServerHost, answer: &Value) {
    for e in answer["entities"].as_array().into_iter().flatten() {
        let Some(entity) = e["id"].as_u64().and_then(|id| host.entity(id as u32)) else { continue };
        if e["gone"].as_bool() == Some(true) {
            entity.discard(host);
        } else if let Some(mod_api::Tag::Compound(changed)) = e.get("nbt").map(tag) {
            if !entity.merge_nbt(host, changed) {
                log("a mod's change to one of Horizon's entities could not be applied");
            }
        }
    }
}

/// Horizon's own entities near the players (not players, not creature bodies), with their saved
/// data, for the mods' searches for entities (see Java's `BridgeNeighbours`).
pub(super) fn near(host: &mut dyn ServerHost, dimension: &str, players: &[mod_api::PlayerRef]) -> Vec<Value> {
    let Some(level) = host.level(dimension) else { return Vec::new() };
    let mut seen: HashSet<u32> = HashSet::new();
    let mut out = Vec::new();
    for player in players {
        let Some(at) = player.entity().position(host) else { continue };
        let found = level
            .entities_in(host, [at[0] - NEAR, at[1] - NEAR, at[2] - NEAR], [at[0] + NEAR, at[1] + NEAR, at[2] + NEAR])
            .unwrap_or_default();
        for entity in found {
            let id = entity.id();
            if out.len() >= MOST_NEAR || !seen.insert(id) || with(|s| s.bodies.contains_key(&id)).unwrap_or(true) {
                continue;
            }
            let Some(kind) = entity.kind(host).map(|k| k.id(host)) else { continue };
            if kind == "minecraft:player" {
                continue;
            }
            out.extend(neighbour(host, entity, &kind));
        }
    }
    out
}

/// One of Horizon's own entities, as the mods' side reads it.
fn neighbour(host: &mut dyn ServerHost, entity: EntityRef, kind: &str) -> Option<Value> {
    Some(json!({ "id": entity.id(), "type": kind, "nbt": json_of(&mod_api::Tag::Compound(entity.nbt(host)?)),
        "head": entity.head_yaw(host), "body": entity.body_yaw(host) }))
}

/// One of Horizon's own mobs, or a player, died: each front end's mods hear of it, and take, change
/// or add drops in turn.
pub(super) fn died(host: &mut dyn ServerHost, event: &mut mod_api::LivingDropsEvent<'_>) {
    let Some(entity) = host.entity(event.entity) else { return };
    let everyone = |host: &dyn ServerHost, dimension: &str| host.level(dimension).and_then(|l| l.online_players(host)).unwrap_or_default();
    let Some(dimension) = entity.level(host).and_then(|l| l.dimension().id(host)) else { return };
    let players = everyone(host, &dimension);
    let told = |host: &dyn ServerHost, id: u32| players.iter().find(|p| p.entity().id() == id).map(|p| super::player_json(host, *p));
    let who = if event.kind == "minecraft:player" { None } else { neighbour(host, entity, event.kind) };
    let killer = event.source.causing as u32;
    let mut request = json!({
        "op": "died", "dim": dimension, "entity": who, "player": told(host, if event.kind == "minecraft:player" { event.entity } else { killer }),
        "type": event.source.damage_type, "attacker": (killer != 0).then_some(killer), "recently_hit": event.recently_hit,
    });
    if killer != 0 && request["player"].is_null() {
        if let Some((attacker, kind)) = host.entity(killer).and_then(|a| Some((a, a.kind(host)?.id(host)))) {
            request["killer"] = json!(neighbour(host, attacker, &kind.to_string()));
        }
    }
    let at = entity.position(host).unwrap_or_default();
    for g in 0..super::group_count() {
        request["drops"] = event.drops.iter().map(|d| json!(d.stack.to_nbt(host).map(|n| super::snbt(&mod_api::Tag::Compound(n))))).collect();
        let Some(answer) = super::call_group(host, &dimension, g, &request) else { continue };
        let gone: HashSet<usize> = answer["taken"].as_array().into_iter().flatten().filter_map(Value::as_u64).map(|i| i as usize).collect();
        let mut index = 0;
        event.drops.retain(|_| {
            index += 1;
            !gone.contains(&(index - 1))
        });
        for text in answer["added"].as_array().into_iter().flatten().filter_map(Value::as_str) {
            if let Some(stack) = host.item_from_snbt(text) {
                event.drops.push(mod_api::ItemDrop::new(stack, [at[0], at[1] + 0.5, at[2]], [0.0, 0.2, 0.0], 10));
            }
        }
    }
}

/// A tag as typed JSON (Java's `BridgeNeighbours` reads and writes the same).
pub(super) fn json_of(tag: &mod_api::Tag) -> Value {
    use mod_api::Tag;
    match tag {
        Tag::End => Value::Null,
        Tag::Byte(v) => json!({ "B": v }),
        Tag::Short(v) => json!({ "S": v }),
        Tag::Int(v) => json!({ "I": v }),
        Tag::Long(v) => json!({ "L": v }),
        Tag::Float(bits) => json!({ "F": f32::from_bits(*bits) as f64 }),
        Tag::Double(bits) => json!({ "D": f64::from_bits(*bits) }),
        Tag::ByteArray(v) => json!({ "BA": v.iter().map(|b| *b as i8).collect::<Vec<_>>() }),
        Tag::String(s) => Value::String(s.to_string_lossy()),
        Tag::List(items) => Value::Array(items.iter().map(json_of).collect()),
        Tag::Compound(fields) => {
            json!({ "C": fields.iter().map(|(k, v)| (k.to_string_lossy(), json_of(v))).collect::<serde_json::Map<_, _>>() })
        }
        Tag::IntArray(v) => json!({ "IA": v }),
        Tag::LongArray(v) => json!({ "LA": v }),
    }
}

fn tag(json: &Value) -> mod_api::Tag {
    use mod_api::Tag;
    match json {
        Value::Array(items) => Tag::List(items.iter().map(tag).collect()),
        Value::String(s) => Tag::String(s.as_str().into()),
        Value::Object(o) => {
            let Some((kind, v)) = o.iter().next() else { return Tag::End };
            let ints = |v: &Value| v.as_array().map(|a| a.iter().map(|x| x.as_i64().unwrap_or(0)).collect::<Vec<_>>()).unwrap_or_default();
            match kind.as_str() {
                "C" => Tag::Compound(
                    v.as_object().into_iter().flatten().map(|(k, v)| (k.as_str().into(), tag(v))).collect(),
                ),
                "B" => Tag::Byte(v.as_i64().unwrap_or(0) as i8),
                "S" => Tag::Short(v.as_i64().unwrap_or(0) as i16),
                "I" => Tag::Int(v.as_i64().unwrap_or(0) as i32),
                "L" => Tag::Long(v.as_i64().unwrap_or(0)),
                "F" => Tag::Float((v.as_f64().unwrap_or(0.0) as f32).to_bits()),
                "D" => Tag::Double(v.as_f64().unwrap_or(0.0).to_bits()),
                "BA" => Tag::ByteArray(ints(v).into_iter().map(|b| b as i8 as u8).collect()),
                "IA" => Tag::IntArray(ints(v).into_iter().map(|i| i as i32).collect()),
                "LA" => Tag::LongArray(ints(v)),
                _ => Tag::End,
            }
        }
        _ => Tag::End,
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
    seat(host, entity, twin);
    super::models::posed(host, entity.id(), twin);
    // The body shows the twin's health (health bars, other mods reading it).
    // A twin without any (a projectile) still has a body that can be killed.
    if let Some(health) = twin["health"].as_f64().or(Some(1.0)).map(|h| h as f32) {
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
