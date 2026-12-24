//! Crafting table recipes of the mods' own kinds: Horizon keeps the files and asks this kind which
//! match a grid; the mods' code answers (`BridgeRecipeData.craft`), once for all of them a grid.

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

use mod_api::{CraftingGrid, CraftingRecipeCodec, CraftingRecipeKind, ItemKey, ItemStack, Registrar, ServerHost, Tag};
use serde_json::{Value, json};

use super::log;

/// The field the pack adds to each such recipe: its id.
const ID: &str = "copperbrew:id";

/// Each item's id: a grid comes with no host to ask.
static NAMES: OnceLock<HashMap<ItemKey, String>> = OnceLock::new();
/// The last grids asked about, by loader and request, and the recipes that matched.
static ANSWERS: Mutex<Vec<((usize, String), Value)>> = Mutex::new(Vec::new());

pub(super) fn register(r: &mut dyn Registrar, config: &Value) {
    for kind in config["crafting_kinds"].as_array().into_iter().flatten().filter_map(Value::as_str) {
        r.register_crafting_recipe_serializer(kind, JavaCrafting { group: super::owner(kind).unwrap_or(0) });
    }
}

pub(super) fn server_tick(host: &dyn ServerHost) {
    NAMES.get_or_init(|| {
        let config: Value = serde_json::from_str(&super::CONFIG).unwrap_or_default();
        let (Some(dir), Some(file)) = (config["dir"].as_str(), config["item_ids"].as_str()) else { return HashMap::new() };
        let ids: Vec<String> = std::fs::read_to_string(std::path::Path::new(dir).join(file))
            .ok()
            .and_then(|text| serde_json::from_str(&text).ok())
            .unwrap_or_default();
        ids.into_iter().filter_map(|id| Some((host.item_key(&mod_api::Identifier::parse(&id).ok()?)?, id))).collect()
    });
}

struct JavaCrafting {
    group: usize,
}

impl JavaCrafting {
    /// What the mods make of `grid` by the recipe `value`, if it matches.
    fn made(&self, value: &str, grid: &CraftingGrid) -> Option<Value> {
        let id = recipe_id(value)?;
        if grid.cells.iter().all(Option::is_none) {
            return None;
        }
        let cells: Vec<Option<String>> = grid.cells.iter().map(|c| c.as_ref().map(text)).collect();
        let request = json!({ "op": "craft", "width": grid.width, "height": grid.height, "cells": cells });
        let key = (self.group, request.to_string());
        let mut answers = ANSWERS.lock().ok()?;
        if let Some((_, known)) = answers.iter().find(|(k, _)| *k == key) {
            return known.get(&id).cloned();
        }
        let recipes = super::call_anywhere(self.group, request)?["recipes"].take();
        let made = recipes.get(&id).cloned();
        answers.truncate(7);
        answers.insert(0, (key, recipes));
        made
    }
}

fn recipe_id(value: &str) -> Option<String> {
    Some(serde_json::from_str::<Value>(value).ok()?[ID].as_str()?.to_owned())
}

/// The stack's SNBT; an item with no known id is one no recipe names.
fn text(stack: &ItemStack) -> String {
    let id = NAMES.get().and_then(|n| n.get(&stack.item())).map_or("copperbrew:unknown", String::as_str);
    let mut components = stack.components().map(|c| c.as_nbt().clone()).unwrap_or_default();
    if let Some(damage) = stack.damage_component() {
        components.insert("minecraft:damage".into(), Tag::Int(damage as i32));
    }
    format!("{{id:\"{id}\",count:{},components:{}}}", stack.count(), super::snbt(&Tag::Compound(components)))
}

/// NBT as Java wrote it: `[type number, value]`.
fn tag(typed: &Value) -> Option<Tag> {
    let value = &typed[1];
    let whole = || value.as_i64();
    let list = || value.as_array().into_iter().flatten().map(tag).collect::<Option<Vec<Tag>>>();
    Some(match typed[0].as_u64()? {
        1 => Tag::Byte(whole()? as i8),
        2 => Tag::Short(whole()? as i16),
        3 => Tag::Int(whole()? as i32),
        4 => Tag::Long(whole()?),
        5 => Tag::Float((value.as_f64()? as f32).to_bits()),
        6 => Tag::Double(value.as_f64()?.to_bits()),
        7 => Tag::ByteArray(list()?.iter().filter_map(|t| if let Tag::Byte(b) = t { Some(*b as u8) } else { None }).collect()),
        8 => Tag::String(value.as_str()?.into()),
        9 => Tag::List(list()?),
        10 => Tag::Compound(value.as_object()?.iter().map(|(k, v)| Some((k.as_str().into(), tag(v)?))).collect::<Option<_>>()?),
        11 => Tag::IntArray(list()?.iter().filter_map(|t| if let Tag::Int(n) = t { Some(*n) } else { None }).collect()),
        12 => Tag::LongArray(list()?.iter().filter_map(|t| if let Tag::Long(n) = t { Some(*n) } else { None }).collect()),
        _ => return None,
    })
}

fn stack(typed: &Value) -> Option<ItemStack> {
    let Tag::Compound(tag) = tag(typed)? else { return None };
    let field = |name: &str| tag.get(&name.into());
    let Some(Tag::String(id)) = field("id") else { return None };
    let count = match field("count") {
        Some(Tag::Int(n)) => *n as u32,
        Some(Tag::Byte(n)) => *n as u32,
        _ => 1,
    };
    let id = id.to_string_lossy();
    let key = NAMES.get()?.iter().find(|(_, name)| **name == id).map(|(key, _)| *key)?;
    let mut stack = ItemStack::new(key, count)?;
    if let Some(Tag::Compound(components)) = field("components") {
        if let Err(e) = stack.set_components(components.clone()) {
            log(&format!("a recipe's {id} lost its data: {e}"));
        }
    }
    Some(stack)
}

impl CraftingRecipeKind for JavaCrafting {
    /// The recipe's file, as Horizon handed it.
    type Value = String;

    fn codec(&self) -> Option<CraftingRecipeCodec<String>> {
        Some(CraftingRecipeCodec::wire())
    }

    fn decode(&self, json: &str) -> Result<String, String> {
        recipe_id(json).map(|_| json.to_owned()).ok_or_else(|| "a data pack's own recipe of a mod's kind".to_owned())
    }

    fn write(&self, value: &String) -> Result<String, String> {
        Ok(value.clone())
    }

    fn matches(&self, value: &String, grid: CraftingGrid) -> bool {
        self.made(value, &grid).is_some()
    }

    fn assemble(&self, value: &String, grid: CraftingGrid) -> Option<ItemStack> {
        stack(&self.made(value, &grid)?["result"])
    }

    fn remaining_items(&self, value: &String, grid: CraftingGrid) -> Option<Vec<Option<ItemStack>>> {
        let made = self.made(value, &grid)?;
        Some(made["remains"].as_array()?.iter().map(stack).collect())
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn nbt_keeps_its_kinds() {
        let read = super::tag(&serde_json::json!([10, { "a": [1, 3], "b": [9, [[8, "x"]]], "c": [11, [[3, 7]]] }])).unwrap();
        assert_eq!(super::super::snbt(&read), "{\"a\":3b,\"b\":[\"x\"],\"c\":[I;7]}");
        assert!(super::tag(&serde_json::json!([3, "no"])).is_none());
    }

    #[test]
    fn a_recipe_is_known_by_its_id() {
        assert_eq!(super::recipe_id(r#"{"copperbrew:id":"a:b","key":{}}"#).as_deref(), Some("a:b"));
        assert_eq!(super::recipe_id(r#"{"key":{}}"#), None);
    }
}
