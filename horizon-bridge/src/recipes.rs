//! Ingredients of a mod's own kind (`tconstruct:no_container`): Horizon asks which items one
//! matches while it loads the recipes. The mods' code answered at export (`BridgeRecipeData`);
//! the answers are in `custom_ingredients.json`, keyed as `key` makes them.

use super::{log, CONFIG};
use mod_api::Tag;
use serde_json::Value;
use std::collections::HashMap;
use std::sync::OnceLock;

static INGREDIENTS: OnceLock<HashMap<String, Vec<String>>> = OnceLock::new();

fn ingredients() -> &'static HashMap<String, Vec<String>> {
    INGREDIENTS.get_or_init(|| {
        let mut out = HashMap::new();
        let Ok(config) = serde_json::from_str::<Value>(&CONFIG) else {
            return out;
        };
        let (Some(dir), Some(file)) = (config["dir"].as_str(), config["custom_ingredients"].as_str()) else {
            return out;
        };
        let all: Value = match std::fs::read_to_string(std::path::Path::new(dir).join(file))
            .map_err(|e| e.to_string())
            .and_then(|text| serde_json::from_str(&text).map_err(|e| e.to_string()))
        {
            Ok(all) => all,
            Err(e) => {
                log(&format!("the mods' ingredients could not be read: {e}"));
                return out;
            }
        };
        for entry in all.as_array().into_iter().flatten() {
            let (Some(key), Some(items)) = (entry["key"].as_str(), entry["items"].as_array()) else { continue };
            out.insert(key.to_owned(), items.iter().filter_map(|i| i.as_str().map(str::to_owned)).collect());
        }
        out
    })
}

/// The items an ingredient of kind `kind` with data `data` matches, if the export resolved it.
pub(crate) fn items(kind: &str, data: &mod_api::Compound) -> Option<&'static Vec<String>> {
    let found = ingredients().get(&key(kind, data));
    if found.is_none() {
        log(&format!("ingredient {kind} was not resolved at export: {}", key(kind, data)));
    }
    found
}

/// As `BridgeRecipeData.key`: the kind, then the fields but the kind's, keys sorted, whole numbers
/// with no fraction.
fn key(kind: &str, data: &mod_api::Compound) -> String {
    let mut out = format!("{kind}|");
    let mut rest = data.clone();
    rest.retain(|k, _| !matches!(k.to_string_lossy().as_str(), "neoforge:ingredient_type" | "fabric:type" | "type"));
    canonical(&Tag::Compound(rest), &mut out);
    out
}

fn canonical(tag: &Tag, out: &mut String) {
    match tag {
        Tag::Compound(map) => {
            let mut entries: Vec<(String, &Tag)> = map.iter().map(|(k, v)| (k.to_string_lossy(), v)).collect();
            entries.sort_by(|a, b| a.0.cmp(&b.0));
            out.push('{');
            for (i, (k, v)) in entries.into_iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                out.push_str(&serde_json::to_string(&k).unwrap_or_default());
                out.push(':');
                canonical(v, out);
            }
            out.push('}');
        }
        Tag::List(items) => {
            out.push('[');
            for (i, v) in items.iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                canonical(v, out);
            }
            out.push(']');
        }
        Tag::Byte(v) => out.push_str(&v.to_string()),
        Tag::Short(v) => out.push_str(&v.to_string()),
        Tag::Int(v) => out.push_str(&v.to_string()),
        Tag::Long(v) => out.push_str(&v.to_string()),
        Tag::Float(bits) => number(f32::from_bits(*bits) as f64, &f32::from_bits(*bits).to_string(), out),
        Tag::Double(bits) => number(f64::from_bits(*bits), &f64::from_bits(*bits).to_string(), out),
        Tag::String(s) => out.push_str(&serde_json::to_string(&s.to_string_lossy()).unwrap_or_default()),
        Tag::ByteArray(v) => list(v.iter().map(|b| b.to_string()), out),
        Tag::IntArray(v) => list(v.iter().map(|b| b.to_string()), out),
        Tag::LongArray(v) => list(v.iter().map(|b| b.to_string()), out),
        Tag::End => out.push_str("null"),
    }
}

fn number(value: f64, text: &str, out: &mut String) {
    if value == value.round() && value.abs() < 9.0e18 {
        out.push_str(&(value as i64).to_string());
    } else {
        out.push_str(text);
    }
}

fn list(items: impl Iterator<Item = String>, out: &mut String) {
    out.push('[');
    out.push_str(&items.collect::<Vec<_>>().join(","));
    out.push(']');
}
