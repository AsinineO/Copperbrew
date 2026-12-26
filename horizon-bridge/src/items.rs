//! Items whose model the mods' own code decides (a mod's item model type, property or tint
//! source). The pack replaces such an item's model with a special model of type
//! `copperbrew:java`; this renderer asks the Java side what the item's real model draws for the
//! stack (each sprite with its tint and offset, as Minecraft's `ItemModelResolver` works it out)
//! and answers one pack model per sprite (`copperbrew_bridge:copperbrew_sprite/<namespace>/<path>`, a flat
//! item of that sprite, which the pack writes for every item texture of those mods).

use super::{CONFIG, call_client, log, snbt};
use serde_json::{Value, json};
use std::collections::{HashMap, HashSet};
use std::sync::{Arc, Mutex, OnceLock};

/// The special model type the pack names.
pub const KIND: &str = "copperbrew:java";

/// The sprites the pack wrote a model for.
fn sprite_models() -> &'static HashSet<String> {
    static SPRITES: OnceLock<HashSet<String>> = OnceLock::new();
    SPRITES.get_or_init(|| {
        let config: Value = serde_json::from_str(&CONFIG).unwrap_or_default();
        let (Some(dir), Some(file)) = (config["dir"].as_str(), config["item_sprites"].as_str()) else {
            return HashSet::new();
        };
        match std::fs::read_to_string(std::path::Path::new(dir).join(file))
            .map_err(|e| e.to_string())
            .and_then(|text| serde_json::from_str::<Vec<String>>(&text).map_err(|e| e.to_string()))
        {
            Ok(list) => list.into_iter().collect(),
            Err(e) => {
                log(&format!("item sprites not read: {e}"));
                HashSet::new()
            }
        }
    })
}

/// The pack model drawing `sprite` (`ns:path`) flat.
fn sprite_model(sprite: &str) -> Option<String> {
    let (ns, path) = sprite.split_once(':')?;
    sprite_models().contains(sprite).then(|| format!("copperbrew_bridge:copperbrew_sprite/{ns}/{path}"))
}

/// Answers by stack (its SNBT): kept, as the Java side's answer for one stack does not change.
static ANSWERS: Mutex<Option<HashMap<String, Vec<mod_api::SpecialModelPart>>>> = Mutex::new(None);

pub struct JavaItem;

impl mod_api::SpecialModelRenderer for JavaItem {
    fn extract(
        &self,
        host: &dyn mod_api::ClientHost,
        stack: &mod_api::ItemStack,
        config: &mod_api::Tag,
    ) -> Result<Vec<mod_api::SpecialModelPart>, String> {
        let fallback = || -> Vec<mod_api::SpecialModelPart> {
            let mod_api::Tag::Compound(map) = config else {
                return Vec::new();
            };
            let find = |name: &str| map.iter().find(|(k, _)| k.to_string_lossy() == name).map(|(_, v)| v);
            let Some(mod_api::Tag::String(model)) = find("fallback") else {
                return Vec::new();
            };
            let tints: Vec<u32> = find("tints")
                .and_then(|t| serde_json::from_str::<Vec<i64>>(&snbt(t).replace("I;", "")).ok())
                .map(|t| t.into_iter().map(|tint| tint as u32).collect())
                .unwrap_or_default();
            vec![mod_api::SpecialModelPart::new(model.to_string_lossy()).with_tints(tints)]
        };
        let Some(tag) = stack.to_nbt(host) else {
            return Ok(fallback());
        };
        let text = snbt(&mod_api::Tag::Compound(tag));
        if let Some(parts) = ANSWERS.lock().ok().and_then(|a| a.as_ref().and_then(|a| a.get(&text).cloned())) {
            return Ok(parts);
        }
        let item = stack.item().id(host).to_string();
        // Not answered now (the Java side busy or starting): the fallback this frame, asked again next.
        let Some(answer) = call_client(json!({ "op": "item_layers", "item": item, "stack": text })) else {
            return Ok(fallback());
        };
        let mut parts = Vec::new();
        let mut whole = true;
        for (i, part) in answer["layers"]["parts"].as_array().into_iter().flatten().enumerate() {
            let Some(model) = part["sprite"].as_str().and_then(sprite_model) else {
                // A fluid cut out by a mask; an item's own picture the mod makes as it runs is only left out.
                whole &= part["sprite"].as_str().is_some_and(|s| s.contains(":item/") && !s.starts_with("minecraft:"));
                continue;
            };
            let offset = |k: usize| part["offset"][k].as_f64().unwrap_or(0.0) as f32;
            // Layers drawn one over another a hair apart, so later ones show where both draw.
            let mut drawn = mod_api::SpecialModelPart::new(model).translated([offset(0), offset(1), i as f32 * 0.0005]);
            if let Some(tint) = part["tint"].as_i64().filter(|t| *t != -1) {
                drawn = drawn.with_tints(vec![tint as u32]);
            }
            parts.push(drawn);
        }
        if parts.is_empty() || !whole {
            if let Some(e) = answer["layers"]["error"].as_str().or(answer["error"].as_str()) {
                log(&format!("item model of {item} not resolved: {e}"));
            }
            parts = fallback();
        }
        if let Ok(mut answers) = ANSWERS.lock() {
            let answers = answers.get_or_insert_with(HashMap::new);
            if answers.len() > 4096 {
                answers.clear();
            }
            answers.insert(text, parts.clone());
        }
        Ok(parts)
    }
}

pub fn register(event: &mut mod_api::RegisterSpecialModelRendererEvent<'_>) {
    // Every frame: the renderer keeps its own answers by stack, and one not answered yet (the
    // Java side busy) is asked again on the next frame instead of keeping the fallback.
    event.renderers.register_with_context(KIND.into(), mod_api::SpecialModelContext::FRAME, Arc::new(JavaItem));
}

/// How a player's arms turn holding a mod's item, where its code changes that (an item carried
/// over the head): right pitch, yaw, roll, then left. By item and whether the off hand holds it.
static HELD: Mutex<Option<HashMap<(String, bool), Option<[f32; 6]>>>> = Mutex::new(None);
static POSE: OnceLock<mod_api::CustomArmPose> = OnceLock::new();

pub fn register_pose(r: &mut dyn mod_api::Registrar) {
    let _ = POSE.set(r.register_arm_pose("copperbrew_bridge:held", true, true));
}

/// shortcut: asked once an item, standing still; a mod whose pose follows the stack's data or the player's movement needs more
fn arms(host: &dyn mod_api::ClientHost, stack: &mod_api::ItemStack, off: bool) -> Option<[f32; 6]> {
    let item = stack.item().id(host).to_string();
    super::owner(&item)?;
    let key = (item, off);
    if let Some(known) = HELD.lock().ok()?.as_ref().and_then(|held| held.get(&key)) {
        return *known;
    }
    let answer = call_client(json!({ "op": "held", "item": key.0, "off": off }))?;
    let turns: Vec<f32> = answer["arms"].as_array().into_iter().flatten().filter_map(|v| Some(v.as_f64()? as f32)).collect();
    let arms = <[f32; 6]>::try_from(turns).ok();
    HELD.lock().ok()?.get_or_insert_default().insert(key, arms);
    arms
}

pub fn pose(host: &dyn mod_api::ClientHost, event: &mod_api::GetArmPoseEvent<'_>) -> Option<mod_api::ArmPose> {
    if event.humanoid.use_hand.is_some() {
        return None;
    }
    arms(host, event.stack, event.hand != mod_api::Hand::Main)?;
    Some(mod_api::ArmPose::Custom(*POSE.get()?))
}

pub fn turn(host: &dyn mod_api::ClientHost, event: &mut mod_api::ArmPoseTransformEvent<'_>) {
    if Some(&event.pose) != POSE.get() {
        return;
    }
    let held = |stack: Option<&mod_api::ItemStack>, off| stack.and_then(|stack| arms(host, stack, off));
    if let Some([a, b, c, d, e, f]) = held(event.humanoid.main_hand, false).or_else(|| held(event.humanoid.off_hand, true)) {
        (event.angles.right, event.angles.left) = ([a, b, c], [d, e, f]);
    }
}
