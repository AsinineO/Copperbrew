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
/// Sprites and items Horizon did not know, reported once each.
static UNKNOWN: Mutex<Option<std::collections::HashSet<String>>> = Mutex::new(None);

fn f(v: &Value) -> f32 {
    v.as_f64().unwrap_or(0.0) as f32
}

fn three(v: &Value) -> [f32; 3] {
    [f(&v[0]), f(&v[1]), f(&v[2])]
}

fn parse(host: &dyn ServerHost, op: &Value) -> Option<Op> {
    match op["t"].as_str()? {
        "quads" => Some(Op::Quads {
            sprite: op["sprite"].as_str()?.to_owned(),
            tint: op["tint"].as_u64().unwrap_or(0xFF_FFFF) as u32,
            v: op["v"].as_array()?.iter().map(f).collect(),
        }),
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
pub(super) fn draw_all(draw: &mut dyn BlockEntityDrawContext, before: &[Op], ops: &[Op], t: f32, tint_of: impl Fn(u32) -> u32) {
    for (i, op) in ops.iter().enumerate() {
        match op {
            Op::Quads { sprite, tint, v } => {
                let old = match before.get(i) {
                    Some(Op::Quads { sprite: s, v: old, .. }) if s == sprite && old.len() == v.len() => old,
                    _ => v,
                };
                for (now, old) in v.chunks_exact(16).zip(old.chunks_exact(16)) {
                    let n = |k: usize| old[k] + (now[k] - old[k]) * t;
                    let corner = |c: usize| [n(c * 3), n(c * 3 + 1), n(c * 3 + 2)];
                    if !draw.quad(sprite, [corner(0), corner(1), corner(2), corner(3)], [now[12], now[13], now[14], now[15]], tint_of(*tint)) {
                        unknown("sprite", sprite);
                        break;
                    }
                }
            }
            Op::Item { stack, display, translate, rotate, scale } => {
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

    fn block_entity_submit(&self, _: &dyn ClientHost, event: &mut BlockEntitySubmitEvent<'_>) {
        let Ok(drawn) = DRAWN.lock() else { return };
        let Some(drawing) = drawn.as_ref().and_then(|d| d.get(&event.pos)) else { return };
        let ops = &drawing.now;
        if !ops.is_empty() && !SUBMITTED.swap(true, std::sync::atomic::Ordering::Relaxed) {
            super::log(&format!("block entity drawing: Horizon asked to draw {:?} ({} ops)", event.pos, ops.len()));
        }
        // Long after the last one it is a change (a door), not a movement.
        let eased = !drawing.after.is_zero() && drawing.after < Duration::from_millis(400);
        let t = if eased { (drawing.came.elapsed().as_secs_f32() / drawing.after.as_secs_f32()).min(1.0) } else { 1.0 };
        draw_all(&mut *event.draw, &drawing.before, ops, t, |tint| tint);
    }
}
