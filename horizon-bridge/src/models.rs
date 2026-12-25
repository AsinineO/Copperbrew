//! The mods' creatures drawn by their own models. The export carries each creature type's model as
//! its mod's renderer bakes it (parts, boxes, texture); every server tick the twin's renderer poses
//! it by the mod's own code, and the pose comes back with the creature's answer. A frame draws the
//! body with the latest two poses, eased by the frame's partial tick, as vanilla's
//! `LivingEntityRenderer` places a model: turned with the body, tipped over as it dies, flipped
//! into the model's frame.

use super::drawn::Op;
use super::log;
use mod_api::{BlockEntityDrawContext, EntityRenderState, ModelPart, ServerHost};
use serde_json::Value;
use std::collections::HashMap;
use std::sync::{Arc, Mutex, OnceLock};

/// Each creature type's model and its texture (none when each creature names its own).
static MODELS: OnceLock<HashMap<String, (ModelPart, Option<String>)>> = OnceLock::new();

/// The last two poses of each body, by entity id.
static POSES: Mutex<Option<HashMap<u32, Posed>>> = Mutex::new(None);

#[derive(Clone)]
struct Posed {
    previous: Arc<Vec<f32>>,
    current: Arc<Vec<f32>>,
    body: (f32, f32),
    texture: Option<String>,
    /// What the renderer's layers draw over the body (wool, a saddle, eyes), this tick.
    layers: Arc<Vec<Layer>>,
    /// Face by face, in the last two ticks, what a renderer without a plain model drew (a
    /// machine's moving blocks, a spell, a boss); none for one that has a model.
    faces: Option<(Arc<Vec<Op>>, Arc<Vec<Op>>)>,
}

/// One model a layer drew: its key in `LAYER_SHAPES`, its last two poses, texture, ARGB tint and
/// the layer's own move, turn and scale (`poseParts`), if any.
#[derive(Clone)]
struct Layer {
    key: String,
    previous: Arc<Vec<f32>>,
    current: Arc<Vec<f32>>,
    texture: String,
    tint: u32,
    transform: Option<[f32; 10]>,
    /// Drawn from the creature's place with no turn of its body: a part of a multi-part creature
    /// (a Naga's segment, a Hydra's head), which its mod places in the world itself.
    world: bool,
}

/// The layers' models, as the Java side sent each the first time it drew it.
static LAYER_SHAPES: Mutex<Option<HashMap<String, Arc<ModelPart>>>> = Mutex::new(None);

/// Numbers of one part in a pose: x, y, z, three turns, three scales, visible.
const PART: usize = 10;

fn models() -> &'static HashMap<String, (ModelPart, Option<String>)> {
    MODELS.get_or_init(|| {
        let mut out = HashMap::new();
        let Ok(config) = serde_json::from_str::<Value>(&super::CONFIG) else {
            return out;
        };
        let (Some(dir), Some(file)) = (config["dir"].as_str(), config["creature_models"].as_str()) else {
            return out;
        };
        let all: Value = match std::fs::read_to_string(std::path::Path::new(dir).join(file))
            .map_err(|e| e.to_string())
            .and_then(|text| serde_json::from_str(&text).map_err(|e| e.to_string()))
        {
            Ok(all) => all,
            Err(e) => {
                log(&format!("the creatures' models could not be read: {e}"));
                return out;
            }
        };
        for (kind, model) in all.as_object().into_iter().flatten() {
            out.insert(kind.clone(), (part(&model["root"]), model["texture"].as_str().map(str::to_owned)));
        }
        log(&format!("{} creatures drawn by their own models", out.len()));
        out
    })
}

fn f(value: &Value) -> f32 {
    value.as_f64().unwrap_or(0.0) as f32
}

/// A part as the export writes it (the fields of Horizon's `ModelPart`), built with Horizon's own
/// constructors.
fn part(o: &Value) -> ModelPart {
    let polygons = o["polygons"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|p| {
            let v = p["vertices"].as_array()?;
            if v.len() != 4 {
                return None;
            }
            let vertex = |i: usize| {
                let pos = &v[i]["pos"];
                mod_api::ModelVertex::new([f(&pos[0]), f(&pos[1]), f(&pos[2])], f(&v[i]["u"]), f(&v[i]["v"]))
            };
            let n = &p["normal"];
            Some(mod_api::ModelPolygon::new([vertex(0), vertex(1), vertex(2), vertex(3)], [f(&n[0]), f(&n[1]), f(&n[2])]))
        })
        .collect();
    let children = o["children"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|pair| Some((pair[0].as_str()?.to_owned(), part(&pair[1]))))
        .collect();
    let i = &o["initial_pose"];
    let mut pose = mod_api::PartPose::offset_and_rotation(f(&i["x"]), f(&i["y"]), f(&i["z"]), f(&i["x_rot"]), f(&i["y_rot"]), f(&i["z_rot"]));
    pose.x_scale = f(&i["x_scale"]);
    pose.y_scale = f(&i["y_scale"]);
    pose.z_scale = f(&i["z_scale"]);
    let mut part = ModelPart::new(polygons, children, pose);
    part.x = f(&o["x"]);
    part.y = f(&o["y"]);
    part.z = f(&o["z"]);
    part.x_rot = f(&o["x_rot"]);
    part.y_rot = f(&o["y_rot"]);
    part.z_rot = f(&o["z_rot"]);
    part.x_scale = f(&o["x_scale"]);
    part.y_scale = f(&o["y_scale"]);
    part.z_scale = f(&o["z_scale"]);
    part.visible = o["visible"].as_bool().unwrap_or(true);
    part.skip_draw = o["skip_draw"].as_bool().unwrap_or(false);
    part
}

/// Every kind of entity of the mods, for `register_entity_renderers`: its body is another mob's.
pub(super) fn register(renderers: &mut dyn mod_api::EntityRenderers) {
    let config: Value = serde_json::from_str(&super::CONFIG).unwrap_or_default();
    for kind in config["creatures"].as_array().into_iter().flatten().filter_map(Value::as_str) {
        renderers.register(kind.to_owned(), Arc::new(JavaModel(kind.to_owned())));
    }
}

/// A twin's answer for a tick: its pose, texture and body turn, if its renderer posed it.
pub(super) fn posed(host: &dyn ServerHost, entity: u32, twin: &Value) {
    // Sent when they changed; else as they were.
    let faces = twin["draw"].as_array().map(|ops| Arc::new(super::drawn::parse_all(host, ops)));
    if twin["pose"].is_null() && faces.is_none() {
        if let Ok(mut guard) = POSES.lock() {
            if let Some((before, now)) = guard.as_mut().and_then(|p| p.get_mut(&entity)).and_then(|p| p.faces.as_mut()) {
                *before = now.clone();
            }
        }
        return;
    }
    let numbers: Arc<Vec<f32>> = Arc::new(twin["pose"].as_array().into_iter().flatten().map(f).collect());
    let body = twin["body"].as_f64().unwrap_or(0.0) as f32;
    let texture = twin["texture"].as_str().map(str::to_owned);
    let drawn = twin["layers"].as_array();
    if let Some(drawn) = drawn {
        let shapes: Vec<(String, ModelPart)> = drawn
            .iter()
            .filter(|l| l.get("shape").is_some())
            .filter_map(|l| Some((l["key"].as_str()?.to_owned(), part(&l["shape"]))))
            .collect();
        if !shapes.is_empty() {
            if let Ok(mut guard) = LAYER_SHAPES.lock() {
                let map = guard.get_or_insert_with(HashMap::new);
                for (key, shape) in shapes {
                    map.insert(key, Arc::new(shape));
                }
            }
        }
    }
    if let Ok(mut guard) = POSES.lock() {
        let poses = guard.get_or_insert_with(HashMap::new);
        let old_layers = poses.get(&entity).map(|p| p.layers.clone());
        let layers = Arc::new(
            drawn
                .into_iter()
                .flatten()
                .filter_map(|l| {
                    let key = l["key"].as_str()?.to_owned();
                    let current: Arc<Vec<f32>> = Arc::new(l["pose"].as_array()?.iter().map(f).collect());
                    let previous = old_layers
                        .as_ref()
                        .and_then(|old| old.iter().find(|o| o.key == key).map(|o| o.current.clone()))
                        .unwrap_or_else(|| current.clone());
                    let transform = l["transform"].as_array().filter(|t| t.len() == 10).map(|t| {
                        let mut out = [0.0; 10];
                        for (o, v) in out.iter_mut().zip(t) {
                            *o = f(v);
                        }
                        out
                    });
                    Some(Layer {
                        key,
                        previous,
                        current,
                        texture: l["texture"].as_str()?.to_owned(),
                        tint: l["tint"].as_i64().unwrap_or(-1) as u32,
                        transform,
                        world: l["world"].as_bool().unwrap_or(false),
                    })
                })
                .collect::<Vec<_>>(),
        );
        match poses.get_mut(&entity) {
            Some(posed) => {
                posed.previous = std::mem::replace(&mut posed.current, numbers);
                posed.body = (posed.body.1, body);
                if let Some(now) = faces {
                    posed.faces = Some((posed.faces.take().map_or_else(|| now.clone(), |(_, last)| last), now));
                }
                if texture.is_some() {
                    posed.texture = texture;
                }
                if drawn.is_some() {
                    posed.layers = layers;
                }
            }
            None => {
                poses.insert(entity, Posed { previous: numbers.clone(), current: numbers, body: (body, body), texture, layers, faces: faces.map(|f| (f.clone(), f)) });
            }
        }
    }
}

/// A tint as Horizon's `model_part` takes it (0xRRGGBB), reddened while the creature is hurt.
fn tinted(argb: u32, hurt: bool) -> u32 {
    let rgb = argb & 0xFF_FFFF;
    if !hurt {
        return rgb;
    }
    let (r, g, b) = ((rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255);
    (r << 16) | ((g / 2) << 8) | (b / 2)
}

pub(super) fn forget(entity: u32) {
    if let Ok(mut guard) = POSES.lock() {
        if let Some(poses) = guard.as_mut() {
            poses.remove(&entity);
        }
    }
}

/// A creature type's drawing: its model posed as its twin is.
struct JavaModel(String);

fn lerp(a: f32, b: f32, t: f32) -> f32 {
    a + (b - a) * t
}

/// How far a dying body has tipped over, in degrees.
fn tip(death_time: f32) -> Option<f32> {
    (death_time > 0.0).then(|| ((death_time - 1.0) / 20.0 * 1.6).max(0.0).sqrt().min(1.0) * 90.0)
}

/// An angle in degrees eased the short way round.
fn lerp_degrees(a: f32, b: f32, t: f32) -> f32 {
    let mut d = (b - a) % 360.0;
    if d > 180.0 {
        d -= 360.0;
    } else if d < -180.0 {
        d += 360.0;
    }
    a + d * t
}

/// Sets each part, in the model's order, to the pose between `previous` and `current`.
fn apply(part: &mut ModelPart, previous: &[f32], current: &[f32], t: f32, at: &mut usize) {
    let i = *at * PART;
    if current.len() >= i + PART && previous.len() >= i + PART {
        let n = |k: usize| lerp(previous[i + k], current[i + k], t);
        part.x = n(0);
        part.y = n(1);
        part.z = n(2);
        part.x_rot = n(3);
        part.y_rot = n(4);
        part.z_rot = n(5);
        part.x_scale = n(6);
        part.y_scale = n(7);
        part.z_scale = n(8);
        part.visible = current[i + 9] > 0.5;
    }
    *at += 1;
    for (_, child) in part.children_mut() {
        apply(child, previous, current, t, at);
    }
}

/// Draws the layers in the body's frame (`world` false) or the creature's place (`world` true).
fn draw_layers(
    draw: &mut dyn BlockEntityDrawContext,
    layers: &[Layer],
    shapes: &[Option<Arc<ModelPart>>],
    t: f32,
    hurt: bool,
    world: bool,
) {
    for (layer, shape) in layers.iter().zip(shapes) {
        if layer.world != world {
            continue;
        }
        let Some(shape) = shape else { continue };
        let mut model = (**shape).clone();
        apply(&mut model, &layer.previous, &layer.current, t, &mut 0);
        draw.push();
        if let Some(x) = layer.transform {
            draw.translate([x[0], x[1], x[2]]);
            if x[6].abs() > 0.001 {
                draw.rotate_about([x[3], x[4], x[5]], x[6], [0.0; 3]);
            }
            draw.scale([x[7], x[8], x[9]]);
        }
        draw.model_part(&model, &layer.texture, tinted(layer.tint, hurt));
        draw.pop();
    }
}

impl mod_api::EntityRenderer for JavaModel {
    fn submit(&self, entity: &EntityRenderState, draw: &mut dyn BlockEntityDrawContext) -> Result<(), String> {
        let posed = POSES.lock().ok().and_then(|g| g.as_ref().and_then(|p| p.get(&entity.id).cloned()));
        if let Some((before, now)) = posed.as_ref().and_then(|p| p.faces.as_ref()) {
            let hurt = entity.living.is_some_and(|l| l.has_red_overlay);
            draw.push();
            if let Some(tip) = entity.living.and_then(|l| tip(l.death_time)) {
                // Over about the way it faces: its own code drew it turned already.
                let turn = 180.0 - posed.as_ref().map_or(entity.yaw, |p| p.body.1);
                draw.rotate_about([0.0, 1.0, 0.0], turn, [0.0; 3]);
                draw.rotate_about([0.0, 0.0, 1.0], tip, [0.0; 3]);
                draw.rotate_about([0.0, 1.0, 0.0], -turn, [0.0; 3]);
            }
            super::drawn::draw_all(draw, before, now, entity.partial.clamp(0.0, 1.0), |tint| tinted(tint, hurt));
            draw.pop();
            return Ok(());
        }
        let Some((base, default_texture)) = models().get(&self.0) else {
            return Ok(());
        };
        let mut model = base.clone();
        let t = entity.partial.clamp(0.0, 1.0);
        let living = entity.living;
        let mut body = living.map_or(entity.yaw, |l| l.body_rot);
        if let Some(posed) = &posed {
            apply(&mut model, &posed.previous, &posed.current, t, &mut 0);
            body = lerp_degrees(posed.body.0, posed.body.1, t);
        }
        let Some(texture) = posed.as_ref().and_then(|p| p.texture.clone()).or_else(|| default_texture.clone()) else {
            return Ok(());
        };
        draw.push();
        if let Some(l) = living {
            if l.scale > 0.0 && (l.scale - 1.0).abs() > 0.001 {
                draw.scale([l.scale; 3]);
            }
        }
        draw.rotate_about([0.0, 1.0, 0.0], 180.0 - body, [0.0; 3]);
        if let Some(l) = living {
            if let Some(tip) = tip(l.death_time) {
                draw.rotate_about([0.0, 0.0, 1.0], tip, [0.0; 3]);
            }
        }
        draw.scale([-1.0, -1.0, 1.0]);
        draw.translate([0.0, -1.501, 0.0]);
        let hurt = living.is_some_and(|l| l.has_red_overlay);
        let tint = if hurt { 0xFF8080 } else { 0xFFFFFF };
        let drawn = draw.model_part(&model, &texture, tint);
        if let Some(posed) = &posed {
            let shapes: Vec<Option<Arc<ModelPart>>> = match LAYER_SHAPES.lock() {
                Ok(g) => posed.layers.iter().map(|l| g.as_ref().and_then(|m| m.get(&l.key).cloned())).collect(),
                Err(_) => Vec::new(),
            };
            draw_layers(draw, &posed.layers, &shapes, t, hurt, false);
        }
        draw.pop();
        if let Some(posed) = &posed {
            let shapes: Vec<Option<Arc<ModelPart>>> = match LAYER_SHAPES.lock() {
                Ok(g) => posed.layers.iter().map(|l| g.as_ref().and_then(|m| m.get(&l.key).cloned())).collect(),
                Err(_) => Vec::new(),
            };
            draw_layers(draw, &posed.layers, &shapes, t, hurt, true);
        }
        if !drawn {
            static WARNED: OnceLock<()> = OnceLock::new();
            if WARNED.set(()).is_ok() {
                log(&format!("Horizon does not know the creature texture {texture}"));
            }
        }
        Ok(())
    }
}
