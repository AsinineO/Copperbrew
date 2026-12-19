//! The mods' creatures drawn by their own models. The export carries each creature type's model as
//! its mod's renderer bakes it (parts, boxes, texture); every server tick the twin's renderer poses
//! it by the mod's own code, and the pose comes back with the creature's answer. A frame draws the
//! body with the latest two poses, eased by the frame's partial tick, as vanilla's
//! `LivingEntityRenderer` places a model: turned with the body, tipped over as it dies, flipped
//! into the model's frame.

use super::log;
use mod_api::{BlockEntityDrawContext, EntityRenderState, ModelPart};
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
}

/// Numbers of one part in a pose: x, y, z, three turns, three scales, visible.
const PART: usize = 10;

fn models() -> &'static HashMap<String, (ModelPart, Option<String>)> {
    MODELS.get_or_init(|| {
        let mut out = HashMap::new();
        let Ok(config) = serde_json::from_str::<Value>(super::CONFIG) else {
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

/// The creature types with their own models, for `register_entity_renderers`.
pub(super) fn register(renderers: &mut dyn mod_api::EntityRenderers) {
    for kind in models().keys() {
        renderers.register(kind.clone(), Arc::new(JavaModel(kind.clone())));
    }
}

/// A twin's answer for a tick: its pose, texture and body turn, if its renderer posed it.
pub(super) fn posed(entity: u32, twin: &Value) {
    let Some(pose) = twin["pose"].as_array() else {
        return;
    };
    let numbers: Arc<Vec<f32>> = Arc::new(pose.iter().map(|n| n.as_f64().unwrap_or(0.0) as f32).collect());
    let body = twin["body"].as_f64().unwrap_or(0.0) as f32;
    let texture = twin["texture"].as_str().map(str::to_owned);
    if let Ok(mut guard) = POSES.lock() {
        let poses = guard.get_or_insert_with(HashMap::new);
        match poses.get_mut(&entity) {
            Some(posed) => {
                posed.previous = std::mem::replace(&mut posed.current, numbers);
                posed.body = (posed.body.1, body);
                if texture.is_some() {
                    posed.texture = texture;
                }
            }
            None => {
                poses.insert(entity, Posed { previous: numbers.clone(), current: numbers, body: (body, body), texture });
            }
        }
    }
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

impl mod_api::EntityRenderer for JavaModel {
    fn submit(&self, entity: &EntityRenderState, draw: &mut dyn BlockEntityDrawContext) -> Result<(), String> {
        let Some((base, default_texture)) = models().get(&self.0) else {
            return Ok(());
        };
        let posed = POSES.lock().ok().and_then(|g| g.as_ref().and_then(|p| p.get(&entity.id).cloned()));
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
            if l.death_time > 0.0 {
                let tip = (((l.death_time - 1.0) / 20.0 * 1.6).max(0.0)).sqrt().min(1.0);
                draw.rotate_about([0.0, 0.0, 1.0], tip * 90.0, [0.0; 3]);
            }
        }
        draw.scale([-1.0, -1.0, 1.0]);
        draw.translate([0.0, -1.501, 0.0]);
        let tint = if living.is_some_and(|l| l.has_red_overlay) { 0xFF8080 } else { 0xFFFFFF };
        let drawn = draw.model_part(&model, &texture, tint);
        draw.pop();
        if !drawn {
            static WARNED: OnceLock<()> = OnceLock::new();
            if WARNED.set(()).is_ok() {
                log(&format!("Horizon does not know the creature texture {texture}"));
            }
        }
        Ok(())
    }
}
