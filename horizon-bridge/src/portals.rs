//! The mods' portals (blocks whose class is vanilla's `Portal`). Horizon tells the block when an
//! entity stands in it; each server tick, an entity that stood in one asks the block's own code
//! (in Java) whether it has waited long enough (`getPortalTransitionTime`) and where it goes
//! (`getPortalDestination`, which may build the far side's portal), and Horizon sends it there,
//! with the portal cooldown vanilla gives it.

use super::see_through::{self, Portal};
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
    windows_tick(host);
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
        if windowed(&dimension, pos.map(|n| f64::from(n) + 0.5)) && player_of(host, &dimension, id).is_some() {
            continue; // they walk through it
        }
        let Some(state) = host.level(&dimension).and_then(|l| l.block_state(host, pos)).and_then(|s| host.block_state_string(s)) else {
            continue;
        };
        let mut request = json!({
            "op": "portal", "dim": dimension, "pos": pos, "state": state, "waited": waited,
            "world_seed": host.level(&dimension).and_then(|l| l.seed(host)),
        });
        match player_of(host, &dimension, id) {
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

fn player_of(host: &dyn ServerHost, dimension: &str, id: u32) -> Option<mod_api::PlayerRef> {
    host.level(dimension)?.online_players(host)?.into_iter().find(|p| p.entity().id() == id)
}

/// The portal blocks named in the config, for registration.
pub(super) fn blocks(config: &Value) -> Vec<String> {
    let all: Vec<String> = config["portal_blocks"].as_array().into_iter().flatten().filter_map(|b| b.as_str().map(str::to_owned)).collect();
    if let Ok(mut askable) = ASKABLE.lock() {
        askable.clone_from(&all);
    }
    all
}

// --- windows: with a mod that makes portals see-through, every mod's portal is one ---
//
// Where a portal leads is asked of its block beforehand (modern `Portal` blocks), or learnt when
// a player first goes through it (every other kind, whichever way it sends them). Both sides are
// kept with the world, drawn by `see_through`, and crossed without the portal's own wait.

type V = [f64; 3];

/// A portal's blocks: their dimension and the box around them.
#[derive(Clone, PartialEq, Debug)]
struct Blocks {
    dim: String,
    id: String,
    lo: [i32; 3],
    hi: [i32; 3],
}

#[derive(Clone, PartialEq, Debug)]
enum Far {
    Portal(Blocks),
    /// No portal there: the ground a traveller arrives on.
    Place(String, V),
}

#[derive(Clone, Debug)]
struct Link {
    near: Blocks,
    far: Far,
}

/// Who came through a portal whose far side is not known yet.
struct Sought {
    near: Blocks,
    dim: String,
    at: V,
    player: Option<u32>,
    tries: u32,
}

/// Where a player was last tick.
#[derive(Clone)]
struct Trail {
    dim: String,
    feet: V,
    /// The portal they last stood in, and the ticks since.
    stood: Option<(Blocks, u32)>,
}

#[derive(Default)]
struct Windows {
    links: Vec<Link>,
    sought: Vec<Sought>,
    trails: HashMap<u32, Trail>,
    /// Where each player came into the dimension they are in, and the ticks since its land was there.
    came: HashMap<u32, (V, u32)>,
    /// Portals seen near a player that lead nowhere known: how often each was asked.
    asked: Vec<(Blocks, u32)>,
    /// Players a floor window let through, until they have been out of every portal a while.
    landed: HashMap<u32, u32>,
    /// The dimension each player was in a tick ago.
    dims: HashMap<u32, String>,
    turn: usize,
    file: Option<std::path::PathBuf>,
}
static WINDOWS: Mutex<Option<Windows>> = Mutex::new(None);

const EYES: f64 = 1.62;
/// The height of a floor window in its block, just over the portal's own surface.
const SURFACE: f64 = 0.82;
/// How far over the far floor portal a traveller comes out: a drop too short to hurt.
const DROP: f64 = 1.8;

fn id_at(host: &dyn ServerHost, dim: &str, at: [i32; 3]) -> Option<String> {
    let name = host.level(dim)?.block_state(host, at).and_then(|s| host.block_state_string(s))?;
    Some(name.split('[').next().unwrap_or_default().to_owned())
}

/// Whether a block one can stand in is a portal, by its name: older versions have no other sign.
fn is_portal(id: &str) -> bool {
    id.contains("portal") && !id.contains("frame") && !id.starts_with("immersive_portals:") && id != "minecraft:nether_portal"
}

/// The blocks of one portal, from one of them. None when they lie in no single plane.
fn blocks_from(host: &dyn ServerHost, dim: &str, id: &str, start: [i32; 3]) -> Option<Blocks> {
    let (mut all, mut next) = (std::collections::HashSet::from([start]), vec![start]);
    while let Some(at) = next.pop() {
        for (axis, by) in [(0, 1), (0, -1), (1, 1), (1, -1), (2, 1), (2, -1)] {
            let mut to = at;
            to[axis] += by;
            if all.len() < 1024 && !all.contains(&to) && id_at(host, dim, to).as_deref() == Some(id) {
                all.insert(to);
                next.push(to);
            }
        }
    }
    let side = |i: usize| (all.iter().map(|b| b[i]).min(), all.iter().map(|b| b[i]).max());
    let (x, y, z) = (side(0), side(1), side(2));
    let found = Blocks { dim: dim.to_owned(), id: id.to_owned(), lo: [x.0?, y.0?, z.0?], hi: [x.1?, y.1?, z.1?] };
    (0..3).any(|i| found.lo[i] == found.hi[i]).then_some(found)
}

impl Blocks {
    fn middle(&self) -> V {
        [0, 1, 2].map(|i| f64::from(self.lo[i] + self.hi[i] + 1) / 2.0)
    }
    fn half(&self) -> V {
        [0, 1, 2].map(|i| f64::from(self.hi[i] - self.lo[i] + 1) / 2.0)
    }
    /// The axis it is thin along: 1 for a pool, else 0 or 2.
    fn thin(&self) -> usize {
        [1, 0, 2].into_iter().find(|&i| self.lo[i] == self.hi[i]).unwrap_or(1)
    }
    /// Whether a point is in it or within `by` blocks of it.
    fn close(&self, dim: &str, at: V, by: f64) -> bool {
        self.dim == dim && (0..3).all(|i| at[i] > f64::from(self.lo[i]) - by && at[i] < f64::from(self.hi[i] + 1) + by)
    }
    fn json(&self) -> Value {
        json!({ "dim": self.dim, "id": self.id, "lo": self.lo, "hi": self.hi })
    }
    fn read(v: &Value) -> Option<Blocks> {
        let corner = |v: &Value| Some([v[0].as_i64()? as i32, v[1].as_i64()? as i32, v[2].as_i64()? as i32]);
        Some(Blocks { dim: v["dim"].as_str()?.to_owned(), id: v["id"].as_str()?.to_owned(), lo: corner(&v["lo"])?, hi: corner(&v["hi"])? })
    }
}

impl Link {
    /// Its windows: a pool's one, looking down; a doorway's two, one from each side.
    fn windows(&self) -> Vec<Portal> {
        const SAME: [V; 3] = [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]];
        /// A quarter turn: west-east becomes south-north.
        const QUARTER: [V; 3] = [[0.0, 0.0, -1.0], [0.0, 1.0, 0.0], [1.0, 0.0, 0.0]];
        const BACK: [V; 3] = [[0.0, 0.0, 1.0], [0.0, 1.0, 0.0], [-1.0, 0.0, 0.0]];
        let (middle, half, thin) = (self.near.middle(), self.near.half(), self.near.thin());
        let dim = match &self.far {
            Far::Portal(b) => b.dim.clone(),
            Far::Place(dim, _) => dim.clone(),
        };
        if thin == 1 {
            let to = match &self.far {
                Far::Portal(b) => [b.middle()[0], f64::from(b.hi[1]) + SURFACE + DROP, b.middle()[2]],
                Far::Place(_, at) => [at[0], at[1] + DROP, at[2]],
            };
            let at = [middle[0], f64::from(self.near.hi[1]) + SURFACE, middle[2]];
            return vec![Portal { at, right: [half[0], 0.0, 0.0], up: [0.0, 0.0, -half[2]], to, turn: SAME, dim }];
        }
        [1.0, -1.0]
            .into_iter()
            .map(|side| {
                let mut normal = [0.0; 3];
                normal[thin] = side;
                let right = if thin == 2 { [side * half[0], 0.0, 0.0] } else { [0.0, 0.0, -side * half[2]] };
                let (turn, to) = match &self.far {
                    Far::Portal(b) if b.thin() != 1 => {
                        let turn = match (thin, b.thin()) {
                            (0, 2) => QUARTER,
                            (2, 0) => BACK,
                            _ => SAME,
                        };
                        // Out at the face that looks onward: the two thin blocks count as one.
                        let on = see_through::turned(&turn, normal);
                        let m = b.middle();
                        (turn, [m[0] - on[0] * 0.5, f64::from(b.lo[1]) + half[1], m[2] - on[2] * 0.5])
                    }
                    Far::Portal(b) => (SAME, [b.middle()[0], f64::from(b.hi[1] + 1) + half[1], b.middle()[2]]),
                    Far::Place(_, at) => (SAME, [at[0], at[1] + half[1], at[2]]),
                };
                let at = [0, 1, 2].map(|i| middle[i] + normal[i] * 0.5);
                Portal { at, right, up: [0.0, half[1], 0.0], to, turn, dim: dim.clone() }
            })
            .collect()
    }
}

/// Another world opened: its own portals.
pub(super) fn opened(folder: Option<&std::path::Path>) {
    let file = folder.map(|f| f.join("portals.json"));
    let read = file.as_ref().and_then(|f| std::fs::read(f).ok()).and_then(|b| serde_json::from_slice::<Value>(&b).ok());
    let links = read
        .iter()
        .flat_map(|v| v.as_array().into_iter().flatten())
        .filter_map(|l| {
            let far = &l["far"];
            let far = match Blocks::read(far) {
                Some(b) => Far::Portal(b),
                None => Far::Place(far["dim"].as_str()?.to_owned(), see_through::vector(&far["at"])?),
            };
            Some(Link { near: Blocks::read(&l["near"])?, far })
        })
        .collect();
    if let Ok(mut w) = WINDOWS.lock() {
        *w = Some(Windows { links, file, ..Windows::default() });
    }
}

impl Windows {
    fn keep(&self) {
        let Some(file) = &self.file else { return };
        let all: Vec<Value> = self
            .links
            .iter()
            .map(|l| {
                let far = match &l.far {
                    Far::Portal(b) => b.json(),
                    Far::Place(dim, at) => json!({ "dim": dim, "at": at }),
                };
                json!({ "near": l.near.json(), "far": far })
            })
            .collect();
        if let Err(e) = std::fs::write(file, Value::Array(all).to_string()) {
            log(&format!("where the portals lead was not saved: {e}"));
        }
    }

    fn link(&mut self, near: Blocks, far: Far) {
        log(&format!("a portal is a window now: {near:?} to {far:?}"));
        self.links.retain(|l| l.near != near);
        if let Far::Portal(b) = &far {
            // Its other end leads back here, unless it is known to lead elsewhere.
            if !self.links.iter().any(|l| l.near == *b) {
                self.links.push(Link { near: b.clone(), far: Far::Portal(near.clone()) });
            }
        }
        self.links.push(Link { near, far });
        self.keep();
    }

    /// Looks for the far sides of portals just used or asked.
    fn seek(&mut self, host: &dyn ServerHost) {
        for mut s in std::mem::take(&mut self.sought) {
            // An older mod builds its far side once the traveller and the land are there, and moves them
            // to it; falling is no such move.
            if let Some(t) = s.player.and_then(|p| self.trails.get(&p)).filter(|t| t.dim == s.dim && s.tries < 60) {
                if (t.feet[0] - s.at[0]).abs() > 0.9 || (t.feet[2] - s.at[2]).abs() > 0.9 || t.feet[1] > s.at[1] + 0.9 {
                    s.at = t.feet;
                }
                if host.level(&s.dim).is_some_and(|l| !super::ready(host, l, [s.at[0].floor() as i32 >> 4, s.at[2].floor() as i32 >> 4])) {
                    self.sought.push(s);
                    continue;
                }
            }
            s.tries += 1;
            if s.tries % 10 != 0 {
                self.sought.push(s);
                continue;
            }
            let from = s.at.map(|n| n.floor() as i32);
            let mut around: Vec<[i32; 3]> = (0..11 * 11 * 11).map(|i| [from[0] + i % 11 - 5, from[1] + i / 121 - 5, from[2] + i / 11 % 11 - 5]).collect();
            around.sort_by_key(|b| (0..3).map(|i| (b[i] - from[i]).pow(2)).sum::<i32>());
            let start = around.into_iter().find(|b| id_at(host, &s.dim, *b).as_deref() == Some(&s.near.id));
            let found = start.and_then(|b| blocks_from(host, &s.dim, &s.near.id, b)).filter(|b| *b != s.near);
            match found {
                Some(b) => self.link(s.near, Far::Portal(b)),
                None if s.tries < 100 => self.sought.push(s),
                None if self.links.iter().any(|l| l.near == s.near) => {}
                None => self.link(s.near, Far::Place(s.dim, s.at)),
            }
        }
    }

    /// Reads one of the chunks around a player for portals nobody has used yet.
    fn look(&mut self, host: &dyn ServerHost, dim: &str, feet: V) {
        self.turn += 1;
        if self.turn % 4 != 0 {
            return;
        }
        let i = (self.turn / 4 % 9) as i32;
        let chunk = [((feet[0].floor() as i32) >> 4) + i % 3 - 1, ((feet[2].floor() as i32) >> 4) + i / 3 - 1];
        let Some(sections) = host.level(dim).and_then(|l| l.chunk_ref(host, chunk)).and_then(|c| c.sections(host)) else { return };
        for s in sections.iter().filter(|s| (f64::from(s.y * 16 + 8) - feet[1]).abs() < 24.0) {
            for (n, state) in s.block_palette.iter().enumerate() {
                let id = state.split('[').next().unwrap_or_default();
                // The game's own way into the End says where it leads too (out of it: to each player's own bed).
                let to_end = id == "minecraft:end_portal" && dim != "minecraft:the_end";
                if !is_portal(id) || !to_end && !ASKABLE.lock().is_ok_and(|a| a.iter().any(|b| b == id)) {
                    continue;
                }
                for (i, _) in s.blocks.iter().enumerate().filter(|(_, b)| **b as usize == n) {
                    let at = [chunk[0] * 16 + (i as i32 & 15), s.y * 16 + (i as i32 >> 8), chunk[1] * 16 + (i as i32 >> 4 & 15)];
                    let inside = at.map(|n| f64::from(n) + 0.5);
                    if self.links.iter().map(|l| &l.near).chain(self.asked.iter().map(|a| &a.0)).any(|b| b.close(dim, inside, 0.0)) {
                        continue;
                    }
                    if let Some(found) = blocks_from(host, dim, id, at) {
                        self.asked.push((found, 0));
                    }
                }
            }
        }
    }
}

/// The blocks that say beforehand where they lead.
static ASKABLE: Mutex<Vec<String>> = Mutex::new(Vec::new());

/// Whether a player at `feet` goes by a window: the portal's own code leaves them be.
pub(super) fn windowed(dim: &str, feet: V) -> bool {
    see_through::makes()
        && WINDOWS.lock().is_ok_and(|w| w.as_ref().is_some_and(|w| w.links.iter().any(|l| l.near.close(dim, feet, 1.0))))
}

fn windows_tick(host: &mut dyn ServerHost) {
    if !see_through::makes() {
        return;
    }
    let mut players = Vec::new();
    for dim in super::creatures::dimensions() {
        for p in host.level(dim).and_then(|l| l.online_players(host)).unwrap_or_default() {
            players.push((dim.to_owned(), p));
        }
    }
    let mut ask = Vec::new();
    let mut through = Vec::new();
    let mut stuck = Vec::new();
    let mut held = Vec::new();
    {
        let Ok(mut guard) = WINDOWS.lock() else { return };
        let Some(w) = guard.as_mut() else { return };
        for (n, (dim, player)) in players.iter().enumerate() {
            let id = player.entity().id();
            let Some(feet) = player.entity().position(host) else { continue };
            let before = w.trails.get(&id).cloned();
            if w.dims.insert(id, dim.clone()).is_some_and(|last| last != *dim) {
                w.came.insert(id, (feet, 0));
                if see_through::viewed(dim) {
                    stuck.push(*player);
                }
            }
            // Nobody drops through land that is not there yet: they stay where they came until it is.
            if let (Some((at, ticks)), Some(level)) = (w.came.get_mut(&id), host.level(dim)) {
                let land = super::ready(host, level, [at[0].floor() as i32 >> 4, at[2].floor() as i32 >> 4]);
                *ticks += u32::from(land);
                let under = level.height(host).is_some_and(|(min_y, _)| feet[1] < f64::from(min_y));
                if under || !land && feet[1] < at[1] - 0.5 {
                    held.push((*player, *at));
                } else if *ticks > 200 {
                    w.came.remove(&id);
                }
            }
            let mut trail = Trail { dim: dim.clone(), feet, stood: before.as_ref().and_then(|t| t.stood.clone()).map(|(b, t)| (b, t + 1)) };
            // The portal they stand in, if any.
            let mut within = None;
            'body: for up in [0.05, 0.9, 1.7] {
                for (dx, dz) in [(0.0, 0.0), (-0.3, -0.3), (-0.3, 0.3), (0.3, -0.3), (0.3, 0.3)] {
                    let at = [feet[0] + dx, feet[1] + up, feet[2] + dz].map(|n: f64| n.floor() as i32);
                    if let Some(id) = id_at(host, dim, at).filter(|id| is_portal(id)) {
                        within = Some((id, at));
                        break 'body;
                    }
                }
            }
            if let Some((block, at)) = &within {
                let known = trail.stood.as_ref().is_some_and(|(b, _)| b.id == *block && b.close(dim, at.map(|n| f64::from(n) + 0.5), 0.0));
                if known {
                    trail.stood = trail.stood.map(|(b, _)| (b, 0));
                } else {
                    trail.stood = blocks_from(host, dim, block, *at).map(|b| (b, 0));
                }
            }
            match (w.landed.get_mut(&id), &within) {
                (Some(out), Some(_)) => *out = 0,
                (Some(out), None) if *out < 20 => *out += 1,
                (Some(_), None) => _ = w.landed.remove(&id),
                (None, _) => {}
            }
            if let Some(before) = &before {
                if before.dim != *dim {
                    // Gone to another dimension out of a portal: that is where it leads. They may stand in
                    // its other end already.
                    trail.stood = trail.stood.filter(|(b, _)| b.dim == *dim);
                    if let Some((near, _)) = before.stood.clone().filter(|(b, t)| b.dim == before.dim && *t < 20) {
                        if !w.links.iter().any(|l| l.near == near) {
                            w.sought.retain(|s| s.near != near); // they know better than what was asked
                            w.sought.push(Sought { near, dim: dim.clone(), at: feet, player: Some(id), tries: 0 });
                        }
                    }
                } else if (0..3).all(|i| (feet[i] - before.feet[i]).abs() < 4.0) {
                    // Not sent elsewhere.
                    'links: for l in w.links.iter().filter(|l| l.near.close(dim, feet, 8.0)) {
                        let pool = l.near.thin() == 1;
                        if pool && w.landed.contains_key(&id) {
                            continue;
                        }
                        let up = if pool { 0.0 } else { EYES };
                        let (from, to) = ([before.feet[0], before.feet[1] + up, before.feet[2]], [feet[0], feet[1] + up, feet[2]]);
                        for p in l.windows() {
                            if p.crossed(from, to) {
                                through.push((*player, dim.clone(), feet, from, to, p, pool));
                                break 'links;
                            }
                        }
                    }
                }
            }
            if n == 0 {
                w.look(host, dim, feet);
                let near = |b: &Blocks| b.close(dim, feet, 96.0);
                see_through::others(dim, w.links.iter().filter(|l| near(&l.near)).flat_map(Link::windows).collect());
                if w.turn % 20 == 0 {
                    // Some mods build the far side only once somebody is there.
                    let bare = w.links.iter().find_map(|l| match &l.far {
                        Far::Place(to, at) if to == dim && (0..3).all(|i| (at[i] - feet[i]).abs() < 16.0) => Some((l.near.clone(), *at)),
                        _ => None,
                    });
                    if let Some((near, at)) = bare.filter(|(near, _)| !w.sought.iter().any(|s| s.near == *near)) {
                        w.sought.push(Sought { near, dim: dim.clone(), at, player: None, tries: 0 });
                    }
                    // One that was broken leads nowhere any more.
                    let count = w.links.len();
                    let whole = |b: &Blocks| !near(b) || id_at(host, dim, b.lo).is_none_or(|id| id == b.id);
                    w.links.retain(|l| whole(&l.near));
                    w.asked.retain(|a| whole(&a.0));
                    if w.links.len() != count {
                        w.keep();
                    }
                    if let Some(i) = w.asked.iter().position(|a| a.1 < 60 && a.0.close(dim, feet, 12.0) && !w.sought.iter().any(|s| s.near == a.0)) {
                        // To the back of the line: one whose far side takes long does not hold up the others.
                        let (near, times) = w.asked.remove(i);
                        ask.push((*player, near.clone()));
                        w.asked.push((near, times + 1));
                    }
                }
            }
            w.trails.insert(id, trail);
        }
        w.seek(host);
        let Windows { links, asked, .. } = w;
        asked.retain(|a| !links.iter().any(|l| l.near == a.0));
    }
    for (player, near) in ask {
        let Some(state) = host.level(&near.dim).and_then(|l| l.block_state(host, near.lo)).and_then(|s| host.block_state_string(s)) else { continue };
        let request = json!({
            "op": "portal", "dim": near.dim, "pos": near.lo, "state": state, "waited": 1_000_000,
            "world_seed": host.level(&near.dim).and_then(|l| l.seed(host)), "player": player_json(host, player),
        });
        let answer = call_in(host, &near.dim.clone(), request);
        if *super::creatures::DEBUG {
            log(&format!("debug: where {near:?} leads: {:?}", answer.as_ref().map(|a| (&a["to"], &a["retry"]))));
        }
        if answer.as_ref().is_some_and(|a| a["retry"] == true) {
            // Its far side is being made: asked again soon, and not one time fewer.
            if let Some(a) = WINDOWS.lock().ok().as_mut().and_then(|w| w.as_mut()?.asked.iter_mut().find(|a| a.0 == near)) {
                a.1 -= 1;
            }
            super::want_around();
            continue;
        }
        let Some(to) = answer.as_ref().and_then(|a| a.get("to")) else { continue };
        let (Some(dim), Some(at)) = (to["dim"].as_str(), see_through::vector(&to["pos"])) else { continue };
        if host.level(dim).and_then(|l| l.height(host)).is_some_and(|(min_y, _)| at[1] <= f64::from(min_y) + 1.0) {
            continue; // read before its chunks were there
        }
        if let Some(w) = WINDOWS.lock().ok().as_mut().and_then(|w| w.as_mut()) {
            if !w.sought.iter().any(|s| s.near == near) {
                w.sought.push(Sought { near, dim: dim.to_owned(), at, player: None, tries: 0 });
            }
        }
    }
    // Horizon's client takes a world it already viewed as its own at once, and then waits for ever for
    // that world to be loaded: its player stands still (`adopt_viewed_world` leaves `loaded_sent` false).
    // A new player in the same world, which is what a changed skin gets, is told that it is.
    for (player, at) in held {
        player.entity().teleport_to(host, at, None);
    }
    for player in stuck {
        player.apply_skin(host);
    }
    for (player, dim, feet, from, seen, p, pool) in through {
        let entity = player.entity();
        let rest = [0, 1, 2].map(|i| feet[i] - p.at[i]);
        let turned = see_through::turned(&p.turn, rest);
        let to = [0, 1, 2].map(|i| p.to[i] + turned[i]);
        let (to, rotation) = see_through::arrive(host, &p.dim, to, entity.rotation(host), &json!({ "eyes": [seen[0], feet[1] + EYES, seen[2]], "way": see_through::less(seen, from), "turn": p.turn }));
        let sent = if p.dim == dim { entity.teleport_to(host, to, rotation) } else { entity.teleport_to_level(host, &p.dim, to, rotation) };
        log(&format!("a window from {dim} to {} at {to:.1?}: {}", p.dim, if sent { "gone through" } else { "refused" }));
        if let Ok(mut a) = ARRIVED.lock() {
            a.get_or_insert_with(HashMap::new).insert(entity.id(), 0);
        }
        if let Some(w) = WINDOWS.lock().ok().as_mut().and_then(|w| w.as_mut()) {
            // This change of dimension is nothing to learn from.
            w.trails.remove(&entity.id());
            if pool {
                w.landed.insert(entity.id(), 0);
            }
        }
    }
}
