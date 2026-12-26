//! The mods' block entity renderers, as Copperbrew recorded them on the server tick (a casting
//! table's metal, a tank's fluid, the items on a crafting station): each block's latest ops,
//! drawn every frame through Horizon's `block_entity_submit`. Nothing here knows any mod.

use mod_api::{BlockEntityDrawContext, BlockEntityPart, BlockEntitySubmitEvent, BlockPart, ClientHost, ItemDisplayContext, ItemStack, Registrar, ServerHost};
use serde_json::Value;
use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

/// One recorded draw.
pub(super) enum Op {
    /// Faces of a sprite: 16 numbers each, four corners in blocks and the texture rectangle in
    /// texels; 0xRRGGBB tint.
    Quads { sprite: String, tint: u32, v: Vec<f32> },
    /// An item under a pose (moved, turned about an axis by degrees, scaled).
    Item { stack: ItemStack, display: ItemDisplayContext, translate: [f32; 3], rotate: [f32; 4], scale: [f32; 3] },
}

/// Each block's latest ops, by position (the shown dimension's; positions rarely meet across them).
static DRAWN: Mutex<Option<HashMap<[i32; 3], Drawing>>> = Mutex::new(None);

/// What a block's code drew last and before that, when it came and how long after the one before:
/// what turns is eased over that time.
struct Drawing {
    before: Vec<Op>,
    now: Vec<Op>,
    came: Instant,
    after: Duration,
}

impl Drawing {
    /// How far from `before` to `now` it is; long after the last one it is a change (a door), not a movement.
    fn eased(&self) -> f32 {
        let moves = !self.after.is_zero() && self.after < Duration::from_millis(400);
        if moves { (self.came.elapsed().as_secs_f32() / self.after.as_secs_f32()).min(1.0) } else { 1.0 }
    }
}
/// Sprites and items Horizon did not know, reported once each.
static UNKNOWN: Mutex<Option<std::collections::HashSet<String>>> = Mutex::new(None);

fn f(v: &Value) -> f32 {
    v.as_f64().unwrap_or(0.0) as f32
}

fn three(v: &Value) -> [f32; 3] {
    [f(&v[0]), f(&v[1]), f(&v[2])]
}

pub(super) fn quads(op: &Value) -> Option<Op> {
    Some(Op::Quads {
        sprite: op["sprite"].as_str()?.to_owned(),
        tint: op["tint"].as_u64().unwrap_or(0xFF_FFFF) as u32,
        // The numbers' bytes (Java's `Faces.pack`), or for a screen the numbers.
        v: match &op["v"] {
            Value::String(bytes) => super::dimensions::base64(bytes).chunks_exact(4).map(|b| f32::from_le_bytes([b[0], b[1], b[2], b[3]])).collect(),
            numbers => numbers.as_array()?.iter().map(f).collect(),
        },
    })
}

fn parse(host: &dyn ServerHost, op: &Value) -> Option<Op> {
    match op["t"].as_str()? {
        "quads" => quads(op),
        "item" => {
            let item = op["item"].as_str()?;
            // The whole stack when its data reads (its model may depend on it), else the plain item.
            let whole = op["nbt"].as_str().and_then(|text| host.item_from_snbt(text));
            let plain = || ItemStack::new(host.item_key(&mod_api::Identifier::parse(item).ok()?)?, op["count"].as_u64().unwrap_or(1).max(1) as u32);
            let Some(stack) = whole.or_else(plain) else {
                unknown("item", item);
                return None;
            };
            Some(Op::Item {
                stack,
                display: op["display"].as_str().and_then(ItemDisplayContext::from_name).unwrap_or(ItemDisplayContext::Fixed),
                translate: three(&op["translate"]),
                rotate: [f(&op["rotate"][0]), f(&op["rotate"][1]), f(&op["rotate"][2]), f(&op["rotate"][3])],
                scale: three(&op["scale"]),
            })
        }
        _ => None,
    }
}

pub(super) fn parse_all(host: &dyn ServerHost, ops: &[Value]) -> Vec<Op> {
    ops.iter().filter_map(|op| parse(host, op)).collect()
}

/// Says once of each sprite or item that Horizon does not know it.
fn unknown(what: &str, name: &str) {
    if let Ok(mut unknown) = UNKNOWN.lock() {
        if unknown.get_or_insert_with(Default::default).insert(name.to_owned()) {
            super::log(&format!("drawing: Horizon has no {what} {name}"));
        }
    }
}

/// Draws the ops, their faces eased from where `before` had them by `t` when they are the same faces.
/// The axis a face (its corners first in `v`) looks along most, and whether to its greater side.
fn facing(v: &[f32]) -> (usize, bool) {
    let d = |a: usize, b: usize| [v[a * 3] - v[b * 3], v[a * 3 + 1] - v[b * 3 + 1], v[a * 3 + 2] - v[b * 3 + 2]];
    let (a, b) = (d(2, 0), d(3, 1));
    let n = [a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]];
    let axis = (0..3).fold(0, |most, i| if n[i].abs() > n[most].abs() { i } else { most });
    (axis, n[axis] > 0.0)
}

/// The middle of a face's four corners.
fn middle(v: &[f32]) -> [f32; 3] {
    [0, 1, 2].map(|i| (v[i] + v[3 + i] + v[6 + i] + v[9 + i]) / 4.0)
}

#[cfg(test)]
#[test]
fn faces_look_out() {
    assert_eq!(middle(&[4.0, 1.0, 0.0, 4.0, 1.0, 1.0, 5.0, 1.0, 1.0, 5.0, 1.0, 0.0]), [4.5, 1.0, 0.5]);
    // A top face, its corners in the order Minecraft lists them.
    assert_eq!(facing(&[0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 0.0]), (1, true));
    assert_eq!(facing(&[0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 0.0, 1.0]), (1, false));
}

pub(super) fn draw_all(draw: &mut dyn BlockEntityDrawContext, before: &[Op], ops: &[Op], t: f32, tint_of: impl Fn(u32) -> u32) {
    let light = draw.light();
    draw_lit(draw, before, ops, t, tint_of, |_| light);
}

/// Draws the ops, each face with the light `light_of` says for it.
fn draw_lit(draw: &mut dyn BlockEntityDrawContext, before: &[Op], ops: &[Op], t: f32, tint_of: impl Fn(u32) -> u32, mut light_of: impl FnMut(&[f32]) -> u32) {
    let own = draw.light();
    for (i, op) in ops.iter().enumerate() {
        match op {
            Op::Quads { sprite, tint, v } => {
                let old = match before.get(i) {
                    Some(Op::Quads { sprite: s, v: old, .. }) if s == sprite && old.len() == v.len() => old,
                    _ => v,
                };
                for (now, old) in v.chunks_exact(16).zip(old.chunks_exact(16)) {
                    let n = |k: usize| old[k] + (now[k] - old[k]) * t;
                    draw.set_light(light_of(now));
                    let corner = |c: usize| [n(c * 3), n(c * 3 + 1), n(c * 3 + 2)];
                    if !draw.quad(sprite, [corner(0), corner(1), corner(2), corner(3)], [now[12], now[13], now[14], now[15]], tint_of(*tint)) {
                        unknown("sprite", sprite);
                        break;
                    }
                }
            }
            Op::Item { stack, display, translate, rotate, scale } => {
                draw.set_light(own);
                draw.push();
                draw.translate(*translate);
                if rotate[3].abs() > 0.001 {
                    draw.rotate_about([rotate[0], rotate[1], rotate[2]], rotate[3], [0.0, 0.0, 0.0]);
                }
                draw.scale(*scale);
                draw.item(stack, *display, None, 0);
                draw.pop();
            }
        }
    }
}

/// What the mods draw on Horizon's own creatures and players (a hat, a backpack, wings), by the
/// entity's id and the front end that draws it, with the way the body faced there.
static WORN: Mutex<Option<HashMap<u32, HashMap<String, (f32, Drawing)>>>> = Mutex::new(None);

/// `"worn": [{"id", "by", "body", "ops": [...] or null}]`.
pub(super) fn learn_worn(host: &dyn ServerHost, answer: &Value) {
    let Some(list) = answer["worn"].as_array() else { return };
    let Ok(mut worn) = WORN.lock() else { return };
    let worn = worn.get_or_insert_with(HashMap::new);
    for w in list {
        let (Some(id), Some(by)) = (w["id"].as_u64(), w["by"].as_str()) else { continue };
        let on = worn.entry(id as u32).or_default();
        let last = on.remove(by);
        if let Some(ops) = w["ops"].as_array() {
            let came = Instant::now();
            let (before, after) = last.map_or((Vec::new(), Duration::ZERO), |(_, last)| (last.now, came - last.came));
            on.insert(by.to_owned(), (f(&w["body"]), Drawing { before, now: parse_all(host, ops), came, after }));
        }
        if on.is_empty() {
            worn.remove(&(id as u32));
        }
    }
}

struct Worn;

impl mod_api::EntityRenderLayer for Worn {
    fn submit(&self, entity: &mod_api::EntityRenderState, parts: Option<&mod_api::PosedParts>, draw: &mut dyn BlockEntityDrawContext) -> Result<(), String> {
        if let Some(parts) = parts {
            super::worn::submit(entity.id, parts, draw);
        }
        let Ok(worn) = WORN.lock() else { return Ok(()) };
        for (body, drawing) in worn.as_ref().and_then(|w| w.get(&entity.id)).into_iter().flat_map(HashMap::values) {
            draw.push();
            // Drawn there in the world's directions, and here in the body's.
            draw.rotate_about([0.0, 1.0, 0.0], *body, [0.0; 3]);
            let t = drawing.eased();
            draw_all(draw, &drawing.before, &drawing.now, t, |tint| tint);
            draw.pop();
        }
        Ok(())
    }
}

pub(super) fn register_layers(layers: &mut dyn mod_api::EntityLayers) {
    use mod_api::LayerTarget;
    let layer = std::sync::Arc::new(Worn);
    for model in layers.player_models() {
        let _ = layers.add(LayerTarget::Player(model), layer.clone());
    }
    for kind in layers.entity_types() {
        // Two draw in ways of their own that take no layers.
        if layers.is_living(&kind) && !matches!(kind.as_str(), "minecraft:armor_stand" | "minecraft:ender_dragon") {
            let _ = layers.add(LayerTarget::Entity(kind), layer.clone());
        }
    }
}

/// Pictures the mods' code made, on their way to Horizon's atlas: name, width, height, RGBA.
static PICTURES: Mutex<Vec<(String, u32, u32, Vec<u8>)>> = Mutex::new(Vec::new());

pub(super) fn picture(told: &Value) {
    let (Some(name), Some(rgba)) = (told["name"].as_str(), told["rgba"].as_str()) else { return };
    let side = |i: usize| told["size"][i].as_u64().unwrap_or(0) as u32;
    if let Ok(mut pictures) = PICTURES.lock() {
        pictures.push((name.to_owned(), side(0), side(1), super::dimensions::base64(rgba)));
    }
}

pub(super) fn client_tick(host: &mut dyn ClientHost) {
    let Ok(mut pictures) = PICTURES.lock() else { return };
    for (name, w, h, rgba) in pictures.drain(..) {
        let Ok(id) = mod_api::Identifier::parse(&name) else { continue };
        let mut done = host.create_dynamic_texture(&id, w, h, &rgba);
        if matches!(done, Err(mod_api::DynamicTextureError::NameTaken)) {
            done = host.update_dynamic_texture(&id, w, h, &rgba);
        }
        if let Err(e) = done {
            super::log(&format!("drawing: Horizon takes no picture {name} ({w} by {h}): {e:?}"));
        }
    }
}

/// What Java's answer said was drawn (`"drawn": [{"pos": [x, y, z], "ops": [...] or null}]`).
pub fn learn(host: &dyn ServerHost, answer: &Value) {
    let Some(list) = answer["drawn"].as_array() else { return };
    let Ok(mut drawn) = DRAWN.lock() else { return };
    let drawn = drawn.get_or_insert_with(HashMap::new);
    for d in list {
        let p = &d["pos"];
        let pos = [p[0].as_i64().unwrap_or(0) as i32, p[1].as_i64().unwrap_or(0) as i32, p[2].as_i64().unwrap_or(0) as i32];
        match d["ops"].as_array() {
            Some(ops) => {
                let parsed = parse_all(host, ops);
                if !parsed.is_empty() && !SEEN.swap(true, std::sync::atomic::Ordering::Relaxed) {
                    super::log(&format!("block entity drawing: first block drawn at {pos:?}, {} of {} ops", parsed.len(), ops.len()));
                }
                let came = Instant::now();
                let (before, after) = drawn.remove(&pos).map_or((Vec::new(), Duration::ZERO), |last| (last.now, came - last.came));
                drawn.insert(pos, Drawing { before, now: parsed, came, after });
            }
            None => {
                drawn.remove(&pos);
            }
        }
    }
}

/// The blocks whose block entities the mods draw: they get a Horizon block entity type, so
/// Horizon keeps one there and asks for it to be drawn.
pub fn register(r: &mut dyn Registrar, config: &Value) {
    let blocks: Vec<&str> = config["block_entity_blocks"].as_array().into_iter().flatten().filter_map(Value::as_str).collect();
    if blocks.is_empty() {
        return;
    }
    let kind = r.block_entity_type("java_block_entity").blocks(&blocks).build();
    if let Err(e) = r.block_entity_part(&kind, Drawn) {
        super::log(&format!("block entity drawing not set up: {e:?}"));
        return;
    }
    let _ = REGISTERED.set(blocks.len());
    super::log(&format!("{} blocks have block entities the mods draw", blocks.len()));
}

static REGISTERED: OnceLock<usize> = OnceLock::new();
/// Block entities Horizon made since the last level tick ended, by position: all in that level.
static MADE: Mutex<Vec<[i32; 3]>> = Mutex::new(Vec::new());

/// What Horizon made in the level whose tick just ended, for Java (`made_block_entities`).
pub fn take_made() -> Vec<[i32; 3]> {
    MADE.lock().map(|mut m| std::mem::take(&mut *m)).unwrap_or_default()
}
static SEEN: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);
static SUBMITTED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

struct Drawn;

#[mod_api::horizon_part]
impl BlockPart for Drawn {}

#[mod_api::horizon_part]
impl BlockEntityPart for Drawn {
    /// Horizon made or loaded the block entity of a mod's block (placed by anyone, a command,
    /// a chunk loading): Java makes the mod's own block entity there on the next tick.
    fn block_entity_on_load(&self, host: mod_api::HostSide, event: &mut mod_api::BlockEntityOnLoadEvent) {
        if let mod_api::HostSide::Server(h) = host {
            if let Some(pos) = event.entity.position(h).into_iter().next() {
                if let Ok(mut made) = MADE.lock() {
                    made.push(pos);
                }
            }
        }
    }

    fn block_entity_submit(&self, host: &dyn ClientHost, event: &mut BlockEntitySubmitEvent<'_>) {
        let Ok(drawn) = DRAWN.lock() else { return };
        let Some(drawing) = drawn.as_ref().and_then(|d| d.get(&event.pos)) else { return };
        let ops = &drawing.now;
        if !ops.is_empty() && !SUBMITTED.swap(true, std::sync::atomic::Ordering::Relaxed) {
            super::log(&format!("block entity drawing: Horizon asked to draw {:?} ({} ops)", event.pos, ops.len()));
        }
        let t = drawing.eased();
        let pos = event.pos;
        let at = |p: [i32; 3]| {
            let level = host.level(host.dimension())?;
            let one = |layer| level.brightness(host, layer, p);
            Some((one(mod_api::LightLayer::Sky)? as u32 * 16, one(mod_api::LightLayer::Block)? as u32 * 256))
        };
        let own = event.draw.light();
        let mut sides = [None; 6];
        let mut beyond = HashMap::new();
        // No light gets inside a solid block: a face is lit from the side it looks to, as in the world's mesh.
        draw_lit(&mut *event.draw, &drawing.before, ops, t, |tint| tint, |v| {
            let (axis, up) = facing(v);
            // A face away from the block (a quarry's arm) has the light of where it is.
            let cell = middle(v).map(|m| m.floor() as i32);
            if cell.iter().any(|c| !(-1..=1).contains(c)) {
                return *beyond.entry(cell).or_insert_with(|| {
                    at([pos[0] + cell[0], pos[1] + cell[1], pos[2] + cell[2]]).map_or(own, |(sky, block)| sky.max(own & 0xFF) | block.max(own & 0xFF00))
                });
            }
            *sides[axis * 2 + up as usize].get_or_insert_with(|| {
                let mut p = pos;
                p[axis] += if up { 1 } else { -1 };
                at(p).map_or(own, |(sky, block)| sky.max(own & 0xFF) | block.max(own & 0xFF00))
            })
        });
        event.draw.set_light(own);
    }
}
