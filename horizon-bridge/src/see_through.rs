//! Seeing through a mod's portal, and stepping through without a loading screen. The mods' portals
//! near the player come from Java ([`learn`]). The server keeps the far side loaded and sends it to
//! the player's client, which Horizon then enters without a loading screen ([`server_tick`]), and
//! hands the blocks there to the client ([`QUEUE`]). A portal is drawn as a window whose shader
//! (`assets/copperbrew_bridge/shaders/pipeline/portal.wgsl`) follows each line of sight through
//! those blocks, so Horizon needs no change.
//! shortcut: creatures, the sun, and portals seen through a portal are not drawn; far sides of a
//! server on another computer neither (they are read in this process). Do when asked for.

use mod_api::{ClientHost, EnvironmentValue, Identifier, PipelineQuad, RenderPipeline, ServerHost};
use serde_json::Value;
use std::collections::{HashMap, HashSet, VecDeque};
use std::hash::{Hash, Hasher};
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, Ordering};

type V = [f64; 3];

/// Far sides kept at once, nearest first: each has a pipeline with its own buffers.
const SIDES: usize = 2;
/// Sections of a far side along x and z, and up.
const WIDE: i32 = 16;
const HIGH: i32 = 8;
const SECTIONS: usize = (WIDE * WIDE * HIGH) as usize;
/// Portals drawn into one far side at once.
const DRAWN: usize = 4;
/// Where the shader finds things in `looks`, in words: 16 rows a portal, a word a section (0 when
/// empty), 16 words a block state, 256 texels a picture.
const GRID: usize = 256;
const ENTRIES: usize = GRID + SECTIONS;
const STATES: usize = 8192;
const IMAGES: usize = ENTRIES + STATES * 16;
const PICTURES: usize = 3072;

#[derive(Clone, Debug, PartialEq)]
pub(super) struct Portal {
    /// Its middle, and from there to its right and top edge.
    pub(super) at: V,
    pub(super) right: V,
    pub(super) up: V,
    /// The same middle on the far side, and where one block along x, y and z goes there.
    pub(super) to: V,
    pub(super) turn: [V; 3],
    pub(super) dim: String,
}

impl Portal {
    /// Whether the way from `from` to `to` goes in through its front.
    pub(super) fn crossed(&self, from: V, to: V) -> bool {
        let normal = unit(cross(self.right, self.up));
        let (before, after) = (dot(less(from, self.at), normal), dot(less(to, self.at), normal));
        if before <= 0.0 || after > 0.0 {
            return false;
        }
        let on = less(add(from, times(less(to, from), before / (before - after))), self.at);
        [self.right, self.up].iter().all(|side| (dot(on, *side) / dot(*side, *side)).abs() <= 1.0)
    }
}

/// The blocks around a portal's far side.
#[derive(Clone, Debug, PartialEq)]
struct Side {
    dim: String,
    /// Its lowest corner, in sections.
    from: [i32; 3],
    /// Fog and sky colour, with the fog's start and end.
    fog: [f32; 4],
    sky: [f32; 4],
    /// The light everywhere (and 1 for the Nether's shading), the sky's (and what of it reaches
    /// where nothing is known) and that of torches.
    light: [[f32; 4]; 3],
    /// Its grass, foliage and water.
    tints: [u32; 3],
}

enum News {
    /// The place holds another far side now.
    Side(usize, Side),
    /// The same one in another light.
    Look(usize, Side),
    Section { side: usize, at: usize, data: Option<mod_api::SectionData> },
}

/// The portals near the player, with the dimension they stand in.
static PORTALS: Mutex<(String, Vec<Portal>)> = Mutex::new((String::new(), Vec::new()));
static QUEUE: Mutex<VecDeque<News>> = Mutex::new(VecDeque::new());
/// The client dropped what it was sent (new pictures, another world): everything is sent again.
static AGAIN: AtomicBool = AtomicBool::new(false);
/// The frame's camera: where, yaw and pitch.
static CAMERA: Mutex<(V, f32, f32)> = Mutex::new(([0.0; 3], 0.0, 0.0));

fn dot(a: V, b: V) -> f64 {
    a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
}
fn add(a: V, b: V) -> V {
    [a[0] + b[0], a[1] + b[1], a[2] + b[2]]
}
fn times(a: V, by: f64) -> V {
    [a[0] * by, a[1] * by, a[2] * by]
}
pub(super) fn less(a: V, b: V) -> V {
    add(a, times(b, -1.0))
}
fn cross(a: V, b: V) -> V {
    [a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]]
}
fn unit(a: V) -> V {
    times(a, 1.0 / dot(a, a).sqrt().max(1e-9))
}

pub(super) fn vector(v: &Value) -> Option<V> {
    Some([v[0].as_f64()?, v[1].as_f64()?, v[2].as_f64()?])
}

/// Whether a mod makes the portals here (its engine told of some, or of none so far).
static MAKES: AtomicBool = AtomicBool::new(false);
/// Every other mod's portals near the player (see portals.rs).
static OTHERS: Mutex<(String, Vec<Portal>)> = Mutex::new((String::new(), Vec::new()));

pub(super) fn makes() -> bool {
    MAKES.load(Ordering::Relaxed)
}

pub(super) fn others(dimension: &str, found: Vec<Portal>) {
    if let Ok(mut others) = OTHERS.lock() {
        *others = (dimension.to_owned(), found);
    }
}

/// The dimensions whose chunks the player's client holds beside its own.
static VIEWED: Mutex<Vec<String>> = Mutex::new(Vec::new());

pub(super) fn viewed(dimension: &str) -> bool {
    VIEWED.lock().is_ok_and(|v| v.iter().any(|d| d == dimension))
}

/// Fires lit in an obsidian frame, for that mod.
static LIT: Mutex<Vec<(String, [i32; 3])>> = Mutex::new(Vec::new());

/// A fire at `pos` found an empty frame. True where a mod makes the portal instead of Horizon.
pub(super) fn lit(dimension: &str, pos: [i32; 3]) -> bool {
    let makes = MAKES.load(Ordering::Relaxed);
    if let (true, Ok(mut lit)) = (makes, LIT.lock()) {
        lit.push((dimension.to_owned(), pos));
    }
    makes
}

/// The fires lit in `dimension` since it was last asked.
pub(super) fn take_lit(dimension: &str) -> Vec<[i32; 3]> {
    let Ok(mut lit) = LIT.lock() else { return Vec::new() };
    lit.extract_if(.., |(d, _)| d == dimension).map(|(_, pos)| pos).collect()
}

/// The portals a creature tick of `dimension` saw near the player.
pub(super) fn learn(dimension: &str, answer: &Value) {
    let Some(list) = answer["portals"].as_array() else { return };
    MAKES.store(true, Ordering::Relaxed);
    let mut found: Vec<Portal> = list
        .iter()
        .filter_map(|p| {
            Some(Portal {
                at: vector(&p["at"])?,
                right: vector(&p["right"])?,
                up: vector(&p["up"])?,
                to: vector(&p["to"])?,
                turn: [vector(&p["turn"][0])?, vector(&p["turn"][1])?, vector(&p["turn"][2])?],
                dim: p["dim"].as_str()?.to_owned(),
            })
        })
        .collect();
    if let Some(others) = OTHERS.lock().ok().filter(|o| o.0 == dimension) {
        found.extend(others.1.iter().cloned());
    }
    if let Ok(mut portals) = PORTALS.lock() {
        if portals.1 != found {
            super::log(&format!("portals to see through in {dimension}: {found:?}"));
        }
        *portals = (dimension.to_owned(), found);
    }
}

/// Another world is open, or none.
pub(super) fn forget() {
    if let Ok(mut portals) = PORTALS.lock() {
        *portals = Default::default();
    }
    AGAIN.store(true, Ordering::Relaxed);
}

/// What the server keeps of a far side: the side, each section's last sent content, and whose turn
/// it is to be read again.
#[derive(Default)]
struct Kept {
    side: Option<Side>,
    sent: HashMap<usize, u64>,
    turn: usize,
}

/// Keeps what lies behind the portals loaded, sent to the player who sees them, and drawn.
pub(super) fn server_tick(host: &mut dyn ServerHost) {
    static KEPT: Mutex<Vec<Kept>> = Mutex::new(Vec::new());
    let Ok(mut kept) = KEPT.lock() else { return };
    kept.resize_with(SIDES, Kept::default);
    if AGAIN.swap(false, Ordering::Relaxed) {
        kept.iter_mut().for_each(|k| *k = Kept::default());
    }
    let Ok((own, portals)) = PORTALS.lock().map(|p| p.clone()) else { return };
    if portals.is_empty() {
        return;
    }
    let camera = CAMERA.lock().map(|c| c.0).unwrap_or_default();
    let mut near: Vec<&Portal> = portals.iter().collect();
    near.sort_by(|a, b| dot(less(a.at, camera), less(a.at, camera)).total_cmp(&dot(less(b.at, camera), less(b.at, camera))));
    let mut wanted: Vec<&Portal> = Vec::new();
    for p in near {
        if wanted.len() < SIDES && !wanted.iter().any(|w| w.dim == p.dim && dot(less(w.to, p.to), less(w.to, p.to)) < 48.0 * 48.0) {
            wanted.push(p);
        }
    }
    let shows = |k: &Kept, p: &Portal| k.side.as_ref().is_some_and(|s| s.dim == p.dim && within(s, p.to, 80.0));
    let mut changed = false;
    for p in &wanted {
        if kept.iter().any(|k| shows(k, p)) {
            continue;
        }
        // Rather not the side the player just walked into: it is still drawn there, and shown again on the way back.
        let unused = |k: &Kept| !wanted.iter().any(|w| shows(k, w));
        let own_side = |k: &Kept| k.side.as_ref().is_some_and(|s| s.dim == own);
        let Some(free) = kept.iter().position(|k| unused(k) && !own_side(k)).or_else(|| kept.iter().position(unused)) else { continue };
        let Some(side) = side(host, p) else {
            super::open_dimension(host, &p.dim);
            continue;
        };
        super::log(&format!("far side {free}: {side:?}"));
        if let Ok(mut queue) = QUEUE.lock() {
            queue.retain(|n| !matches!(n, News::Section { side, .. } if *side == free));
            queue.push_back(News::Side(free, side.clone()));
        }
        kept[free] = Kept { side: Some(side), ..Kept::default() };
        changed = true;
    }
    if changed {
        let areas: Vec<mod_api::ChunkArea> = kept
            .iter()
            .filter_map(|k| k.side.as_ref())
            .filter_map(|s| {
                let middle = mod_api::ChunkPos::new(s.from[0] + WIDE / 2, s.from[2] + WIDE / 2);
                Some(mod_api::ChunkArea::new(host.level(&s.dim)?, middle, (WIDE / 2) as u32, mod_api::ChunkAreaMode::Loaded))
            })
            .collect();
        if let Ok(mut viewed) = VIEWED.lock() {
            *viewed = kept.iter().filter_map(|k| Some(k.side.as_ref()?.dim.clone())).collect();
        }
        let player = host.level(&own).and_then(|level| level.online_players(host)).and_then(|p| p.into_iter().next());
        if let Some(Err(refused)) = player.map(|p| p.set_chunk_areas(host, &areas)) {
            super::log(&format!("the far side of a portal is not kept loaded: {refused:?}"));
        }
    }
    // Its colours change with the time, and are only sure once it is loaded.
    if super::TICKS.load(Ordering::Relaxed) % 20 == 0 {
        for (i, k) in kept.iter_mut().enumerate() {
            let Some(before) = k.side.clone() else { continue };
            let Some(p) = wanted.iter().find(|p| before.dim == p.dim && within(&before, p.to, 80.0)) else { continue };
            let Some(now) = side(host, p).map(|s| Side { from: before.from, ..s }).filter(|s| *s != before) else { continue };
            k.side = Some(now.clone());
            if let Ok(mut queue) = QUEUE.lock() {
                if now.tints == before.tints {
                    queue.push_back(News::Look(i, now));
                } else {
                    queue.retain(|n| !matches!(n, News::Section { side, .. } if *side == i));
                    queue.push_back(News::Side(i, now));
                    k.sent.clear();
                    k.turn = 0;
                }
            }
        }
    }
    let began = std::time::Instant::now();
    for (i, k) in kept.iter_mut().enumerate() {
        if k.side.as_ref().is_some_and(|s| wanted.iter().any(|w| s.dim == w.dim && within(s, w.to, 80.0))) {
            while began.elapsed().as_millis() < 3 * (i as u128 + 1) && !read(host, i, k) {}
        }
    }
}

fn within(side: &Side, at: V, far: f64) -> bool {
    [0, 2].iter().all(|&i| (at[i] - f64::from((side.from[i] + WIDE / 2) * 16)).abs() < far)
        && (at[1] - f64::from((side.from[1] + HIGH / 2) * 16)).abs() < far / 2.0
}

/// Each biome's grass, foliage and water, as the client draws them.
static COLORS: Mutex<Option<HashMap<String, [u32; 3]>>> = Mutex::new(None);
/// A window shows a biome not in `COLORS`: the client is asked for them all.
static COLORS_WANTED: AtomicBool = AtomicBool::new(false);

pub(super) fn biome_colors(biome: &str, colors: &mod_api::BiomeColors) {
    if let Ok(mut known) = COLORS.lock() {
        known.get_or_insert_with(HashMap::new).insert(biome.to_owned(), [colors.grass, colors.foliage, colors.water]);
    }
}

pub(super) fn client_tick(host: &mut dyn ClientHost) {
    if COLORS_WANTED.load(Ordering::Relaxed) && COLORS.lock().is_ok_and(|c| c.is_none()) {
        host.refresh_biome_colors(); // they stay as they are, so nothing is drawn again
    }
}

/// The far side of `portal`, with its dimension's colours there.
fn side(host: &dyn ServerHost, portal: &Portal) -> Option<Side> {
    let level = host.level(&portal.dim)?;
    let at = portal.to;
    let color = |name: &str| match level.environment_value(host, name, at) {
        Some(EnvironmentValue::Rgb(c)) => Some(c),
        _ => None,
    };
    let number = |name: &str| level.environment_float(host, name, at);
    let section = |i: usize| (at[i].floor() as i32) >> 4;
    let fog = color("visual/fog_color").unwrap_or([0.75, 0.85, 1.0]);
    let kind = level.dimension_type(host);
    // Always night there (see `drawn_time`): what the day's own timeline makes of midnight, which the level's values lack.
    let night = super::drawn_time(&portal.dim) == Some(18000);
    let dim = |c: [f32; 3], by: [f32; 3]| if night { std::array::from_fn(|i| c[i] * by[i]) } else { c };
    let fog = dim(fog, [0.059, 0.059, 0.086]);
    let lit = kind.as_ref().is_none_or(|k| k.has_skylight);
    let sky = color("visual/sky_color").filter(|_| lit).map_or(fog, |c| dim(c, [0.0; 3]));
    // An unloaded place has no biome yet: the dimension's usual colours then.
    let biome = level.biome_at(host, at.map(|n| n.floor() as i32)).unwrap_or_else(|| "minecraft:plains".into());
    let (warm, wet) = level
        .biome_properties(host, &biome)
        .map(|p| (p.temperature.clamp(0.0, 1.0), p.downfall.clamp(0.0, 1.0)))
        .unwrap_or((0.8, 0.4));
    let water = level.biome_effects(host, &biome).map_or(0x3f76e4, |e| e.water);
    COLORS_WANTED.store(true, Ordering::Relaxed);
    let own = COLORS.lock().ok().and_then(|c| c.as_ref()?.get(&biome).copied());
    Some(Side {
        dim: portal.dim.clone(),
        from: [section(0) - WIDE / 2, section(1) - HIGH / 2, section(2) - WIDE / 2],
        fog: [fog[0], fog[1], fog[2], number("visual/fog_start_distance").unwrap_or(1024.0)],
        sky: [sky[0], sky[1], sky[2], number("visual/fog_end_distance").unwrap_or(1025.0)],
        light: [
            with(color("visual/ambient_light_color").unwrap_or([0.04; 3]), if portal.dim == "minecraft:the_nether" { 1.0 } else { 0.0 }),
            with(dim(color("visual/sky_light_color").unwrap_or([1.0; 3]), [0.115, 0.115, 0.24]).map(|c| c * number("visual/sky_light_factor").unwrap_or(1.0)), if lit { 1.0 } else { 0.0 }),
            with(color("visual/block_light_tint").unwrap_or([1.0, 0.85, 0.7]), 0.0),
        ],
        tints: own.unwrap_or([
            climate([0x80b497, 0xbfb755, 0x47cd33], warm, wet),
            climate([0x60a17b, 0xaea42a, 0x1abf00], warm, wet),
            water,
        ]),
    })
}

fn with(c: [f32; 3], w: f32) -> [f32; 4] {
    [c[0], c[1], c[2], w]
}

/// Java's grass and foliage pictures run evenly between their corners: cold, hot and dry, hot and wet.
fn climate(corners: [u32; 3], warm: f32, wet: f32) -> u32 {
    let wet = wet * warm;
    let parts = [1.0 - warm, warm - wet, wet];
    [16, 8, 0].iter().fold(0, |sum, shift| {
        let one: f32 = (0..3).map(|i| ((corners[i] >> shift) & 255) as f32 * parts[i]).sum();
        sum | ((one.round() as u32) << shift)
    })
}

/// Reads one chunk of a far side and queues what changed; true when a round is over or the queue is full.
fn read(host: &dyn ServerHost, i: usize, k: &mut Kept) -> bool {
    let Some(side) = &k.side else { return true };
    let Ok(waiting) = QUEUE.lock().map(|q| q.len()) else { return true };
    if waiting > 512 {
        return true;
    }
    let round = around();
    let [x, z] = round[k.turn % round.len()];
    k.turn += 1;
    let over = k.turn % round.len() == 0;
    let chunk = host.level(&side.dim).and_then(|level| level.chunk_ref(host, [side.from[0] + x, side.from[2] + z]));
    let Some(sections) = chunk.and_then(|c| c.sections(host)) else { return over };
    for data in sections {
        let y = data.y - side.from[1];
        if !(0..HIGH).contains(&y) {
            continue;
        }
        let at = ((y * WIDE + z) * WIDE + x) as usize;
        let mut hash = std::hash::DefaultHasher::new();
        if data.non_empty_blocks > 0 {
            (&data.block_palette, &data.blocks, &data.block_light, &data.sky_light).hash(&mut hash);
        }
        if k.sent.insert(at, hash.finish()) != Some(hash.finish()) {
            if let Ok(mut queue) = QUEUE.lock() {
                queue.push_back(News::Section { side: i, at, data: (data.non_empty_blocks > 0).then_some(data) });
            }
        }
    }
    // Once all are sent, a chunk a tick is enough to see changes.
    over || k.turn > round.len()
}

/// The chunks of a far side, from its middle outwards.
fn around() -> &'static [[i32; 2]] {
    static ROUND: std::sync::LazyLock<Vec<[i32; 2]>> = std::sync::LazyLock::new(|| {
        let mut all: Vec<[i32; 2]> = (0..WIDE).flat_map(|x| (0..WIDE).map(move |z| [x, z])).collect();
        all.sort_by_key(|[x, z]| (2 * x + 1 - WIDE).pow(2) + (2 * z + 1 - WIDE).pow(2));
        all
    });
    &ROUND
}

/// Frames come by the hundred: a trouble is logged once.
fn say_once(what: &str) {
    static SAID: Mutex<Option<HashSet<String>>> = Mutex::new(None);
    if SAID.lock().is_ok_and(|mut said| said.get_or_insert_default().insert(what.to_owned())) {
        super::log(what);
    }
}

fn name(side: usize) -> Identifier {
    Identifier::parse(&format!("copperbrew_bridge:portal_{side}")).expect("a valid id")
}

pub(super) fn register(event: &mut mod_api::RegisterRenderPipelinesEvent<'_>) {
    for side in 0..SIDES {
        event.pipelines.push(
            RenderPipeline::new(
                name(side),
                Identifier::parse("copperbrew_bridge:portal").expect("a valid id"),
                mod_api::PipelineBlend::Translucent,
                mod_api::WorldDepth::Tested,
            )
            .optional()
            .writes_depth()
            .reads_buffer("blocks", (SECTIONS * 4096 * 2) as u32)
            .reads_buffer("lights", (SECTIONS * 4096) as u32)
            .reads_buffer("looks", ((IMAGES + PICTURES * 256) * 4) as u32),
        );
    }
}

/// A walk through a portal that the client still has to follow.
struct Crossing {
    dim: String,
    /// The same point on both sides, and where the axes point on the far one.
    here: V,
    there: V,
    turn: [V; 3],
    /// The view's place and speed, on the near side until `arrived`.
    view: V,
    speed: V,
    seen: std::time::Instant,
    began: std::time::Instant,
    arrived: bool,
}
static CROSSING: Mutex<Option<Crossing>> = Mutex::new(None);
/// The dimension just walked into, and when: until its own blocks are drawn, the window's are.
static LANDED: Mutex<Option<(String, std::time::Instant)>> = Mutex::new(None);

/// How much of the far side is still drawn behind the world just walked into, whose blocks cover it as they come, 1 to 0.
fn fading(since: std::time::Duration) -> f32 {
    (1.0 - (since.as_secs_f32() - 3.5) / 0.4).clamp(0.0, 1.0)
}

pub(super) fn turned(turn: &[V; 3], v: V) -> V {
    add(add(times(turn[0], v[0]), times(turn[1], v[1])), times(turn[2], v[2]))
}

/// A player going through a portal to `feet` in `dim`: the server knows where they were a few ticks
/// ago, their view has walked on since. Where and which way they really are, seen from the far side.
pub(super) fn arrive(host: &dyn ServerHost, dim: &str, feet: V, rotation: Option<[f32; 2]>, through: &Value) -> (V, Option<[f32; 2]>) {
    let (Some(eyes), Some(x), Some(y), Some(z)) =
        (vector(&through["eyes"]), vector(&through["turn"][0]), vector(&through["turn"][1]), vector(&through["turn"][2]))
    else {
        return (feet, rotation);
    };
    let turn = [x, y, z];
    let Ok((view, yaw, pitch)) = CAMERA.lock().map(|c| *c) else { return (feet, rotation) };
    let mut ahead = less(view, eyes);
    // A view a frame late is still in front of the portal: arriving there would be going in again.
    if vector(&through["way"]).is_some_and(|way| dot(ahead, way) < 0.0) {
        ahead = [0.0; 3];
    }
    if dot(ahead, ahead) > 9.0 {
        return (feet, rotation); // someone else's view
    }
    let (yaw, pitch) = (f64::from(yaw).to_radians(), f64::from(pitch).to_radians());
    let look = turned(&turn, [-yaw.sin() * pitch.cos(), -pitch.sin(), yaw.cos() * pitch.cos()]);
    let rotation = Some([(-look[0]).atan2(look[2]).to_degrees() as f32, -look[1].clamp(-1.0, 1.0).asin().to_degrees() as f32]);
    let onward = turned(&turn, [ahead[0], 0.0, ahead[2]]);
    let on = add(feet, onward);
    // Not into a wall that stands only on the far side.
    let free = [0.1, 1.5].iter().all(|up| {
        [(-0.3, -0.3), (-0.3, 0.3), (0.3, -0.3), (0.3, 0.3)].iter().all(|(dx, dz)| {
            let at = [on[0] + dx, on[1] + up, on[2] + dz].map(|n| n.floor() as i32);
            let state = host.level(dim).and_then(|l| l.block_state(host, at)).and_then(|s| host.block_state_string(s));
            state.is_some_and(|s| s.contains("air") || s.contains("portal"))
        })
    });
    let feet = if free { on } else { feet };
    if let Ok(mut crossing) = CROSSING.lock() {
        let now = std::time::Instant::now();
        *crossing = Some(Crossing { dim: dim.to_owned(), here: view, there: on, turn, view, speed: [0.0; 3], seen: now, began: now, arrived: false });
    }
    (feet, rotation)
}

/// Where this frame is drawn from: the view goes on from where it was when its player changes
/// worlds in a portal, and falls back to the player's own eyes over the next moments.
pub(super) fn camera(dimension: &str, position: &mut V, yaw: f32, pitch: f32) {
    if let Ok(mut camera) = CAMERA.lock() {
        *camera = (*position, yaw, pitch);
    }
    let Ok(mut crossing) = CROSSING.lock() else { return };
    let Some(c) = crossing.as_mut() else { return };
    let now = std::time::Instant::now();
    let step = now.duration_since(c.seen).as_secs_f64().max(1e-4);
    if now.duration_since(c.began).as_secs_f64() > 3.0 {
        *crossing = None;
        return;
    }
    c.seen = now;
    if !c.arrived {
        if dimension != c.dim {
            c.speed = times(less(*position, c.view), 1.0 / step);
            c.view = *position;
            return;
        }
        // The first frame on the far side.
        let eyes = [c.there[0], position[1], c.there[2]];
        c.view = add(add(eyes, turned(&c.turn, less(c.view, c.here))), times(turned(&c.turn, c.speed), step));
        c.arrived = true;
        if let Ok(mut landed) = LANDED.lock() {
            *landed = Some((dimension.to_owned(), now));
        }
        c.began = now;
    } else {
        let left = (-8.0 * step).exp();
        c.view = add(*position, times(less(c.view, *position), left));
    }
    let off = less(c.view, *position);
    if dot(off, off) > 4.0 || dot(off, off) < 1e-6 {
        *crossing = None;
        return;
    }
    *position = c.view;
}

/// New pictures: what was drawn from the old ones is made again.
pub(super) fn reloaded() {
    AGAIN.store(true, Ordering::Relaxed);
}

/// What the client's buffers hold of one far side.
#[derive(Default)]
struct Shown {
    side: Option<Side>,
    /// Each block state's number, and each picture's.
    states: HashMap<String, u16>,
    pictures: HashMap<Vec<u32>, u32>,
}

/// The portals' windows, drawn after the solid blocks.
pub(super) fn draw(host: &dyn ClientHost, event: &mut mod_api::RenderLevelStageEvent<'_>) {
    if event.stage != mod_api::RenderLevelStage::AfterOpaqueBlocks {
        return;
    }
    static SHOWN: Mutex<Vec<Shown>> = Mutex::new(Vec::new());
    /// The portals the camera was last in front of (a two-sided one is two, facing apart), and whether it has gone through since.
    static FRONT: Mutex<Vec<(V, V, bool)>> = Mutex::new(Vec::new());
    // Those of the dimension just left stay listed until the server's next word: at the same place here, one would cover everything.
    let Ok(portals) = PORTALS.lock().map(|p| if p.0 == host.dimension() { p.1.clone() } else { Vec::new() }) else { return };
    let (Ok(mut shown), Ok(mut front)) = (SHOWN.lock(), FRONT.lock()) else { return };
    shown.resize_with(SIDES, Shown::default);
    let landed = LANDED.lock().ok().and_then(|l| l.as_ref().map(|(dim, at)| (dim.clone(), fading(at.elapsed()), at.elapsed().as_millis() < 300))).filter(|l| l.1 > 0.0);
    if portals.is_empty() && landed.is_none() && QUEUE.lock().map_or(true, |q| q.is_empty()) {
        return;
    }
    let news = QUEUE.lock().map_or(0, |q| q.len());
    take_news(host, event, &mut shown);
    let eye = event.view.camera;
    if *super::creatures::DEBUG {
        if let Some((dim, left, _)) = &landed {
            let sides: Vec<_> = shown.iter().filter_map(|s| s.side.as_ref().map(|k| (k.dim.clone(), within(k, eye, 100.0), s.states.len()))).collect();
            super::log(&format!("debug: landed in {dim}, {left}: eye {eye:?}, sides {sides:?}, {news} news"));
        }
    }
    let (yaw, pitch) = CAMERA.lock().map(|c| (f64::from(c.1).to_radians(), f64::from(c.2).to_radians())).unwrap_or_default();
    let look = [-yaw.sin() * pitch.cos(), -pitch.sin(), yaw.cos() * pitch.cos()];
    let mut now_front = Vec::new();
    for (i, s) in shown.iter().enumerate() {
        let Some(side) = &s.side else { continue };
        let pipeline = match host.render_assets().render_pipeline(&name(i)) {
            Ok(pipeline) => pipeline,
            Err(refused) => {
                say_once(&format!("a portal cannot be drawn: {refused:?}"));
                continue;
            }
        };
        let mut heads: Vec<f32> = Vec::new();
        let mut quads = Vec::new();
        // A sheet before the camera: its own near edge would cut a portal open that is this near.
        let sheet = || {
            let right = unit(cross(look, if look[1].abs() > 0.99 { [1.0, 0.0, 0.0] } else { [0.0, 1.0, 0.0] }));
            let up = cross(right, look);
            let middle = add(eye, times(look, 0.2));
            [(-1.0, 1.0), (-1.0, -1.0), (1.0, -1.0), (1.0, 1.0)].map(|(r, u)| add(middle, add(times(right, r * 2.0), times(up, u * 2.0))))
        };
        let corner = [0, 1, 2].map(|i| f64::from(side.from[i] * 16));
        if let Some((_, left, first)) = landed.as_ref().filter(|(dim, ..)| *dim == side.dim && within(side, eye, 100.0)) {
            // At first over everything, as in the portal: the view still has to leave the far portal's own blocks.
            for (v, w) in [([0.0; 3], *left), ([0.0; 3], if *first { 0.0 } else { 1.0 }), ([0.0; 3], 0.0), ([0.0; 3], 0.0), ([1.0, 0.0, 0.0], 0.0), ([0.0, 1.0, 0.0], 0.0), ([0.0, 0.0, 1.0], 0.0), (less(eye, corner), 0.0)] {
                heads.extend([v[0] as f32, v[1] as f32, v[2] as f32, w]);
            }
            heads.extend(side.fog);
            heads.extend(side.sky);
            side.light.iter().for_each(|l| heads.extend(l));
            heads.extend([0.0; 12]);
            quads.push(PipelineQuad::new(sheet(), [[0.5, 0.0]; 4], 0xffff_ffff));
        }
        for p in portals.iter().filter(|p| p.dim == side.dim && within(side, p.to, 100.0)) {
            if quads.len() == DRAWN {
                break;
            }
            let from = less(eye, p.at);
            let normal = unit(cross(p.right, p.up));
            let away = dot(from, normal);
            let (across, over) = (dot(from, p.right) / dot(p.right, p.right), dot(from, p.up) / dot(p.up, p.up));
            // Through the portal, and not on the far side yet (the server says so a little later): the far side is all around.
            let passed = (-6.0..=0.0).contains(&away)
                && front.iter().any(|(at, faces, through)| *at == p.at && *faces == normal && (*through || across.abs() <= 1.0 && over.abs() <= 1.0));
            if away > 0.0 || passed {
                now_front.push((p.at, normal, passed));
            } else {
                continue;
            }
            let corners = if away < 1.5 {
                sheet()
            } else {
                [(-1.0, 1.0), (-1.0, -1.0), (1.0, -1.0), (1.0, 1.0)].map(|(r, u)| add(p.at, add(times(p.right, r), times(p.up, u))))
            };
            let mut row = |v: V, w: f32| heads.extend([v[0] as f32, v[1] as f32, v[2] as f32, w]);
            row(from, if passed { 1.0 } else { 0.0 });
            row(times(p.right, 1.0 / dot(p.right, p.right)), 0.0);
            row(times(p.up, 1.0 / dot(p.up, p.up)), 0.0);
            row(normal, 0.0);
            p.turn.iter().for_each(|t| row(*t, 0.0));
            row(less(p.to, corner), 0.0);
            heads.extend(side.fog);
            heads.extend(side.sky);
            side.light.iter().for_each(|l| heads.extend(l));
            heads.extend([0.0; 12]);
            quads.push(PipelineQuad::new(corners, [[quads.len() as f32 + 0.5, 0.0]; 4], 0xffff_ffff));
        }
        if !quads.is_empty() {
            let bytes: Vec<u8> = heads.iter().flat_map(|n| n.to_le_bytes()).collect();
            let drawn = event.draw.write_pipeline_buffer(pipeline, 2, 0, &bytes).and_then(|()| event.draw.pipeline_quads(pipeline, &quads));
            if let Err(refused) = drawn {
                say_once(&format!("a portal is not drawn: {refused:?}"));
            }
        }
    }
    *front = now_front;
}

/// Writes what the server read since into the buffers, a little each frame.
fn take_news(host: &dyn ClientHost, event: &mut mod_api::RenderLevelStageEvent<'_>, shown: &mut [Shown]) {
    const A_FRAME: usize = 24;
    let news: Vec<News> = match QUEUE.lock() {
        Ok(mut queue) => {
            let count = queue.len().min(A_FRAME);
            queue.drain(..count).collect()
        }
        Err(_) => return,
    };
    // Every new block state of a frame at once: reading pictures is dear each time, whatever the number.
    let mut unknown: Vec<HashSet<String>> = vec![HashSet::new(); SIDES];
    for n in &news {
        match n {
            News::Side(i, side) => {
                shown[*i] = Shown { side: Some(side.clone()), ..Shown::default() };
                shown[*i].states.extend(["minecraft:air", "minecraft:cave_air", "minecraft:void_air"].map(|a| (a.to_owned(), 0)));
                unknown[*i].clear();
                if let Ok(pipeline) = host.render_assets().render_pipeline(&name(*i)) {
                    let _ = event.draw.write_pipeline_buffer(pipeline, 2, (GRID * 4) as u32, &[0; (SECTIONS + 16) * 4]);
                }
            }
            News::Look(i, side) => shown[*i].side = Some(side.clone()),
            News::Section { side, data: Some(data), .. } => {
                unknown[*side].extend(data.block_palette.iter().filter(|s| !shown[*side].states.contains_key(*s)).cloned());
            }
            News::Section { .. } => {}
        }
    }
    for (i, states) in unknown.into_iter().enumerate() {
        if !states.is_empty() {
            draw_states(host, event, i, &mut shown[i], states.into_iter().collect());
        }
    }
    for n in news {
        let News::Section { side, at, data } = n else { continue };
        let Ok(pipeline) = host.render_assets().render_pipeline(&name(side)) else { continue };
        if let Some(data) = &data {
            let ids: Vec<u16> = data.block_palette.iter().map(|s| shown[side].states.get(s).copied().unwrap_or(0)).collect();
            let blocks: Vec<u8> = data.blocks.iter().flat_map(|b| ids.get(usize::from(*b)).copied().unwrap_or(0).to_le_bytes()).collect();
            let nibble = |light: &Option<Vec<u8>>, i: usize| light.as_ref().and_then(|l| l.get(i / 2)).map_or(0, |b| (b >> (4 * (i % 2))) & 15);
            let lights: Vec<u8> = (0..4096).map(|i| nibble(&data.sky_light, i) << 4 | nibble(&data.block_light, i)).collect();
            let _ = event.draw.write_pipeline_buffer(pipeline, 0, (at * 8192) as u32, &blocks);
            let _ = event.draw.write_pipeline_buffer(pipeline, 1, (at * 4096) as u32, &lights);
        }
        let _ = event.draw.write_pipeline_buffer(pipeline, 2, ((GRID + at) * 4) as u32, &u32::from(data.is_some()).to_le_bytes());
    }
}

/// How new block states look: each side's faces drawn into one picture a depth, as the shader reads them.
fn draw_states(host: &dyn ClientHost, event: &mut mod_api::RenderLevelStageEvent<'_>, side: usize, shown: &mut Shown, names: Vec<String>) {
    let Ok(pipeline) = host.render_assets().render_pipeline(&name(side)) else { return };
    let tints = shown.side.as_ref().map_or([0xff_ffff; 3], |s| s.tints);
    let fluid = |n: &str| match n.split('[').next() {
        Some("minecraft:water" | "minecraft:bubble_column") => Some(("minecraft:block/water_still", tints[2])),
        Some("minecraft:lava") => Some(("minecraft:block/lava_still", 0xff_ffff)),
        _ => None,
    };
    let known: Vec<(String, mod_api::BlockState)> =
        names.iter().filter_map(|n| host.block_state_id(n).map(|s| (n.clone(), s))).collect();
    let sprites = host.block_sprites(&known.iter().map(|(_, s)| *s).collect::<Vec<_>>());
    let fluids = host.texture_sprites(&["minecraft:block/water_still", "minecraft:block/lava_still"]);
    // Blocks nobody sees have these as their particles.
    let unseen = host.texture_sprites(&["minecraft:item/barrier", "minecraft:item/structure_void", "minecraft:item/light"]);
    let unseen = |s: &mod_api::SpriteRef| unseen.iter().flatten().any(|u| (u.array, u.layer) == (s.array, s.layer));
    let mut wanted: Vec<mod_api::SpriteRef> = fluids.iter().flatten().copied().collect();
    for s in sprites.iter().flatten() {
        wanted.extend(s.sides.iter().flatten().map(|f| f.sprite).chain(s.particle));
    }
    wanted.sort_by_key(|s| (s.array, s.layer));
    wanted.dedup_by_key(|s| (s.array, s.layer));
    let pixels: HashMap<(u32, u32), Vec<u8>> = match host.sprite_pixels(&wanted) {
        Ok(all) => wanted.iter().zip(all).filter_map(|(s, p)| Some(((s.array, s.layer), p?))).collect(),
        Err(refused) => return say_once(&format!("a portal's far side has no pictures: {refused}")),
    };
    let texel = |sprite: &mod_api::SpriteRef, u: f32, v: f32| -> [f32; 4] {
        let Some(rgba) = pixels.get(&(sprite.array, sprite.layer)) else { return [0.0; 4] };
        let edge = ((rgba.len() / 4) as f64).sqrt() as usize;
        let at = |n: f32| (((n - n.floor()) * edge as f32) as usize).min(edge - 1);
        let i = (at(v) * edge + at(u)) * 4;
        [0, 1, 2, 3].map(|k| f32::from(rgba[i + k]) / 255.0)
    };
    for ((name, state), sprites) in known.iter().zip(sprites) {
        let mut words = [0u32; 16];
        let mut picture = |shown: &mut Shown, look: &dyn Fn(f32, f32) -> [f32; 4]| -> u32 {
            let texels: Vec<u32> = (0..256)
                .map(|i| {
                    let c = look(((i % 16) as f32 + 0.5) / 16.0, ((i / 16) as f32 + 0.5) / 16.0);
                    u32::from_le_bytes(c.map(|n| (n.clamp(0.0, 1.0) * 255.0).round() as u8))
                })
                .collect();
            if let Some(known) = shown.pictures.get(&texels) {
                return known + 1;
            }
            let id = shown.pictures.len() as u32;
            if id as usize >= PICTURES {
                return 0;
            }
            let bytes: Vec<u8> = texels.iter().flat_map(|t| t.to_le_bytes()).collect();
            let _ = event.draw.write_pipeline_buffer(pipeline, 2, ((IMAGES + id as usize * 256) * 4) as u32, &bytes);
            shown.pictures.insert(texels, id);
            id + 1
        };
        let tinted = |c: [f32; 4], tint: u32| {
            [c[0] * ((tint >> 16) & 255) as f32 / 255.0, c[1] * ((tint >> 8) & 255) as f32 / 255.0, c[2] * (tint & 255) as f32 / 255.0, c[3]]
        };
        if let Some((_, tint)) = fluid(name) {
            let water = !name.contains("lava");
            if let Some(sprite) = fluids[usize::from(!water)] {
                let image = picture(shown, &|a, b| tinted(texel(&sprite, a, b), tint));
                words[..12].iter_mut().step_by(2).for_each(|w| *w = image);
                words[2] = image | 32 << 16;
                words[12] = if water { 4 } else { 8 };
            }
        } else if let Some(s) = sprites {
            let faces = s.sides.iter().any(|f| !f.is_empty());
            for (i, faces) in s.sides.iter().enumerate() {
                let mut depths: Vec<f32> = Vec::new();
                for f in faces {
                    if !depths.contains(&f.inset) {
                        depths.push(f.inset);
                    }
                }
                for (k, inset) in depths.iter().take(2).enumerate() {
                    let look = |a: f32, b: f32| {
                        faces.iter().filter(|f| f.inset == *inset).fold([0.0; 4], |under, f| {
                            let [a0, b0, a1, b1] = f.rect;
                            if a < a0 || a > a1 || b < b0 || b > b1 {
                                return under;
                            }
                            let [u0, v0, du_u, du_v, dv_u, dv_v] = f.uv;
                            let tint = match f.tint {
                                None => 0xff_ffff,
                                Some(mod_api::TintSource::Fixed(c)) => c,
                                Some(mod_api::TintSource::Water) => tints[2],
                                Some(mod_api::TintSource::Grass) => tints[0],
                                Some(_) => tints[1],
                            };
                            let c = tinted(texel(&f.sprite, u0 + a * du_u + b * dv_u, v0 + a * du_v + b * dv_v), tint);
                            let keep = under[3] * (1.0 - c[3]);
                            let all = c[3] + keep;
                            if all <= 0.0 {
                                return under;
                            }
                            [0, 1, 2, 3].map(|n| if n == 3 { all } else { (c[n] * c[3] + under[n] * keep) / all })
                        })
                    };
                    let image = picture(shown, &look);
                    if image != 0 {
                        words[i * 2 + k] = image | ((inset.clamp(0.0, 1.0) * 256.0) as u32) << 16;
                    }
                }
            }
            let clear = s.sides.iter().flatten().any(|f| f.sprite.cutout || f.translucent);
            if s.sides.iter().flatten().any(|f| f.translucent) {
                words[12] |= 4;
            }
            if s.cube && !clear && words[..12].iter().step_by(2).all(|w| *w != 0) {
                words[12] |= 1;
            }
            if let Some(sprite) = s.particle.filter(|p| !faces && !unseen(p)) {
                // shortcut: a tinted plant is taken to be tinted as grass, until Horizon tells a particle's tint.
                let tint = host.block_tint_color(*state, 0, [0; 3]).filter(|_| sprite.cutout).map_or(0xff_ffff, |_| tints[0]);
                let image = picture(shown, &|a, b| tinted(texel(&sprite, a, b), tint));
                if sprite.cutout {
                    words[12] |= 2;
                    words[13] = image;
                } else {
                    // Drawn by code, as a chest: a box a little smaller than the block.
                    words[..12].iter_mut().step_by(2).for_each(|w| *w = image | 16 << 16);
                    words[0] = image;
                }
            }
        }
        let id = shown.states.values().copied().max().unwrap_or(0) + 1;
        if usize::from(id) < STATES {
            let bytes: Vec<u8> = words.iter().flat_map(|w| w.to_le_bytes()).collect();
            let _ = event.draw.write_pipeline_buffer(pipeline, 2, ((ENTRIES + usize::from(id) * 16) * 4) as u32, &bytes);
            shown.states.insert(name.clone(), id);
        }
    }
    // One the client does not know is air.
    for name in names {
        shown.states.entry(name).or_insert(0);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_shader_reads_where_this_writes() {
        let shader = include_str!("../assets/copperbrew_bridge/shaders/pipeline/portal.wgsl");
        for (name, is) in [("GRID", GRID), ("ENTRIES", ENTRIES), ("IMAGES", IMAGES)] {
            assert!(shader.contains(&format!("const {name}: u32 = {is}u;")), "{name} is {is}");
        }
        assert!(climate([0x80b497, 0xbfb755, 0x47cd33], 0.8, 0.4).abs_diff(0x91bd59) < 0x08_0000, "plains grass");
        assert_eq!(around().len(), 256);
    }

    #[test]
    fn only_a_way_in_through_the_front_crosses() {
        let same = [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]];
        let door = Portal { at: [0.0; 3], right: [1.0, 0.0, 0.0], up: [0.0, 1.5, 0.0], to: [0.0; 3], turn: same, dim: String::new() };
        assert!(door.crossed([0.5, 1.0, 0.2], [0.5, 1.0, -0.1]));
        assert!(!door.crossed([0.5, 1.0, -0.1], [0.5, 1.0, 0.2]), "out of its back");
        assert!(!door.crossed([1.5, 1.0, 0.2], [1.5, 1.0, -0.1]), "past its side");
        let after = |ms| fading(std::time::Duration::from_millis(ms));
        assert!(after(0) == 1.0 && after(4000) == 0.0 && (0.1..0.9).contains(&after(3700)));
    }
}
