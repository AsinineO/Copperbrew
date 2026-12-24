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
            match config {
                mod_api::Tag::Compound(map) => map
                    .iter()
                    .find(|(k, _)| k.to_string_lossy() == "fallback")
                    .and_then(|(_, v)| match v {
                        mod_api::Tag::String(s) => Some(vec![mod_api::SpecialModelPart::new(s.to_string_lossy())]),
                        _ => None,
                    })
                    .unwrap_or_default(),
                _ => Vec::new(),
            }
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
        for (i, part) in answer["layers"]["parts"].as_array().into_iter().flatten().enumerate() {
            let Some(model) = part["sprite"].as_str().and_then(sprite_model) else {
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
        if parts.is_empty() {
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
