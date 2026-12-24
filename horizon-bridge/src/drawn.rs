//! The mods' block entity renderers, as Copperbrew recorded them on the server tick (a casting
//! table's metal, a tank's fluid, the items on a crafting station): each block's latest ops,
//! drawn every frame through Horizon's `block_entity_submit`. Nothing here knows any mod.

use mod_api::{BlockEntityPart, BlockEntitySubmitEvent, BlockPart, ClientHost, ItemDisplayContext, ItemStack, Registrar};
use serde_json::Value;
use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

/// One recorded draw.
enum Op {
    /// A quad of a sprite: corners in blocks, texture rectangle in texels, 0xRRGGBB tint.
    Quad { sprite: String, corners: [[f32; 3]; 4], uv: [f32; 4], tint: u32 },
    /// An item under a pose (moved, turned about an axis by degrees, scaled).
    Item { item: String, count: u32, nbt: Option<String>, display: ItemDisplayContext, translate: [f32; 3], rotate: [f32; 4], scale: [f32; 3] },
}

/// Each block's latest ops, by position (the shown dimension's; positions rarely meet across them).
static DRAWN: Mutex<Option<HashMap<[i32; 3], Vec<Op>>>> = Mutex::new(None);
/// Sprites Horizon did not know, reported once each.
static UNKNOWN: Mutex<Option<std::collections::HashSet<String>>> = Mutex::new(None);

fn f(v: &Value) -> f32 {
    v.as_f64().unwrap_or(0.0) as f32
}

fn three(v: &Value) -> [f32; 3] {
    [f(&v[0]), f(&v[1]), f(&v[2])]
}

fn parse(op: &Value) -> Option<Op> {
    match op["t"].as_str()? {
        "quad" => {
            let c = op["c"].as_array()?;
            if c.len() != 12 {
                return None;
            }
            let corner = |i: usize| [f(&c[i * 3]), f(&c[i * 3 + 1]), f(&c[i * 3 + 2])];
            let uv = &op["uv"];
            Some(Op::Quad {
                sprite: op["sprite"].as_str()?.to_owned(),
                corners: [corner(0), corner(1), corner(2), corner(3)],
                uv: [f(&uv[0]), f(&uv[1]), f(&uv[2]), f(&uv[3])],
                tint: op["tint"].as_u64().unwrap_or(0xFF_FFFF) as u32,
            })
        }
        "item" => Some(Op::Item {
            item: op["item"].as_str()?.to_owned(),
            count: op["count"].as_u64().unwrap_or(1).max(1) as u32,
            nbt: op["nbt"].as_str().map(str::to_owned),
            display: op["display"].as_str().and_then(ItemDisplayContext::from_name).unwrap_or(ItemDisplayContext::Fixed),
            translate: three(&op["translate"]),
            rotate: [f(&op["rotate"][0]), f(&op["rotate"][1]), f(&op["rotate"][2]), f(&op["rotate"][3])],
            scale: three(&op["scale"]),
        }),
        _ => None,
    }
}

/// An op and, for a quad drawn from both sides in Java, its back (`"back"`: the corners reversed).
fn parse_both(op: &Value) -> Vec<Op> {
    let Some(front) = parse(op) else { return Vec::new() };
    let back = match (&front, op["back"].as_array()) {
        (Op::Quad { sprite, uv, tint, .. }, Some(b)) if b.len() == 12 => {
            let corner = |i: usize| [f(&b[i * 3]), f(&b[i * 3 + 1]), f(&b[i * 3 + 2])];
            Some(Op::Quad { sprite: sprite.clone(), corners: [corner(0), corner(1), corner(2), corner(3)], uv: *uv, tint: *tint })
        }
        _ => None,
    };
    std::iter::once(front).chain(back).collect()
}

/// What Java's answer said was drawn (`"drawn": [{"pos": [x, y, z], "ops": [...] or null}]`).
pub fn learn(answer: &Value) {
    let Some(list) = answer["drawn"].as_array() else { return };
    let Ok(mut drawn) = DRAWN.lock() else { return };
    let drawn = drawn.get_or_insert_with(HashMap::new);
    for d in list {
        let p = &d["pos"];
        let pos = [p[0].as_i64().unwrap_or(0) as i32, p[1].as_i64().unwrap_or(0) as i32, p[2].as_i64().unwrap_or(0) as i32];
        match d["ops"].as_array() {
            Some(ops) => {
                let parsed: Vec<Op> = ops.iter().flat_map(parse_both).collect();
                if !parsed.is_empty() && !SEEN.swap(true, std::sync::atomic::Ordering::Relaxed) {
                    super::log(&format!("block entity drawing: first block drawn at {pos:?}, {} of {} ops", parsed.len(), ops.len()));
                }
                drawn.insert(pos, parsed);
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
static ITEM_NOTED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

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
        let Some(ops) = drawn.as_ref().and_then(|d| d.get(&event.pos)) else { return };
        if !ops.is_empty() && !SUBMITTED.swap(true, std::sync::atomic::Ordering::Relaxed) {
            super::log(&format!("block entity drawing: Horizon asked to draw {:?} ({} ops)", event.pos, ops.len()));
        }
        let draw = &mut *event.draw;
        for op in ops {
            match op {
                Op::Quad { sprite, corners, uv, tint } => {
                    if !draw.quad(sprite, *corners, *uv, *tint) {
                        if let Ok(mut unknown) = UNKNOWN.lock() {
                            if unknown.get_or_insert_with(Default::default).insert(sprite.clone()) {
                                super::log(&format!("block entity drawing: Horizon has no sprite {sprite}"));
                            }
                        }
                    }
                }
                Op::Item { item, count, nbt, display, translate, rotate, scale } => {
                    let Ok(id) = mod_api::Identifier::parse(item) else { continue };
                    let Some(key) = host.item_key(&id) else {
                        if !ITEM_NOTED.swap(true, std::sync::atomic::Ordering::Relaxed) {
                            super::log(&format!("block entity drawing: Horizon has no item {item}"));
                        }
                        continue;
                    };
                    // The whole stack when its data reads (its model may depend on it), else the plain item.
                    let Some(stack) = nbt.as_deref().and_then(|text| host.item_from_snbt(text)).or_else(|| ItemStack::new(key, *count)) else { continue };
                    draw.push();
                    draw.translate(*translate);
                    if rotate[3].abs() > 0.001 {
                        draw.rotate_about([rotate[0], rotate[1], rotate[2]], rotate[3], [0.0, 0.0, 0.0]);
                    }
                    draw.scale(*scale);
                    let ok = draw.item(&stack, *display, None, 0);
                    draw.pop();
                    if !ITEM_NOTED.swap(true, std::sync::atomic::Ordering::Relaxed) {
                        super::log(&format!("block entity drawing: item {item} as {display:?} at {translate:?} scale {scale:?}: drawn {ok}"));
                    }
                }
            }
        }
    }
}
