//! The mods' blocks and items, declared in code from one file (`copperbrew/declared.json`, written by
//! `gathered` in scripts/horizon_pack.py): Horizon takes a content file each too, but the launcher and
//! the game then look at twenty thousand small files several times at every start.

use mod_api::{Block, BlockShapes, BlockStateProperty, Item, PushReaction, RandomTicks, Rarity, RenderShape, StateLight, Tag};
use serde_json::Value;
use std::collections::BTreeMap;

fn text(v: &Value) -> Option<String> {
    v.as_str().map(str::to_owned)
}

fn number(v: &Value) -> Option<f32> {
    v.as_f64().map(|n| n as f32)
}

fn small(v: &Value) -> Option<u8> {
    v.as_u64().and_then(|n| n.try_into().ok())
}

fn list<T>(v: &Value, each: impl Fn(&Value) -> Option<T>) -> Vec<T> {
    v.as_array().into_iter().flatten().filter_map(each).collect()
}

fn map<T>(v: &Value, each: impl Fn(&Value) -> Option<T>) -> BTreeMap<String, T> {
    v.as_object().into_iter().flatten().filter_map(|(k, v)| Some((k.clone(), each(v)?))).collect()
}

fn shapes(v: &Value) -> Option<BlockShapes> {
    let boxes = |v: &Value| Some(list(v, |b| list(b, Value::as_f64).try_into().ok()));
    v.is_object().then(|| BlockShapes {
        properties: list(&v["properties"], text),
        values: map(&v["values"], boxes),
        default: v.get("default").and_then(boxes),
    })
}

/// Plain JSON as a tag; Horizon turns it back into the same JSON.
fn plain(v: &Value) -> Tag {
    match v {
        Value::Null => Tag::End,
        Value::Bool(b) => Tag::Byte(i8::from(*b)),
        Value::Number(n) => match n.as_i64() {
            Some(n) => i32::try_from(n).map_or(Tag::Long(n), Tag::Int),
            None => Tag::Double(n.as_f64().unwrap_or_default().to_bits()),
        },
        Value::String(s) => Tag::String(s.as_str().into()),
        Value::Array(all) => Tag::List(all.iter().map(plain).collect()),
        Value::Object(all) => Tag::Compound(all.iter().map(|(k, v)| (k.as_str().into(), plain(v))).collect()),
    }
}

/// A component whose name starts with `!` is one the template has and this does not.
fn components(v: &Value) -> Vec<(String, Option<Tag>)> {
    v.as_object().into_iter().flatten().map(|(id, v)| match id.strip_prefix('!') {
        Some(id) => (id.to_owned(), None),
        None => (id.clone(), Some(plain(v))),
    }).collect()
}

pub fn block(id: &str, v: &Value) -> Block {
    let mut b = Block::default();
    (b.id, b.template) = (id.to_owned(), text(&v["template"]).unwrap_or_default());
    let (to, from) = (&mut b.properties, &v["properties"]);
    to.hardness = number(&from["hardness"]);
    to.explosion_resistance = number(&from["explosion_resistance"]);
    to.light = small(&from["light"]);
    to.requires_tool = from["requires_tool"].as_bool();
    to.friction = number(&from["friction"]);
    to.map_color = small(&from["map_color"]);
    to.sounds = text(&from["sounds"]);
    to.random_ticks = from["random_ticks"].as_bool().map(RandomTicks::All);
    to.occludes = from["occludes"].as_bool();
    to.render_shape = from["render_shape"].as_str().map(|s| match s {
        "INVISIBLE" => RenderShape::Invisible,
        "ENTITYBLOCK_ANIMATED" => RenderShape::EntityblockAnimated,
        _ => RenderShape::Model,
    });
    to.push_reaction = from["push_reaction"].as_str().map(|s| match s {
        "PUSH" => PushReaction::Push,
        "POPPED" => PushReaction::Popped,
        "IMMOVEABLE" => PushReaction::Immoveable,
        "IGNORE_ENTITY" => PushReaction::IgnoreEntity,
        _ => PushReaction::PushPull,
    });
    b.shapes = shapes(&v["shapes"]);
    b.collision_shapes = shapes(&v["collision_shapes"]);
    b.state_light = v["state_light"].is_object().then(|| StateLight {
        properties: list(&v["state_light"]["properties"], text),
        values: map(&v["state_light"]["values"], small),
        default: small(&v["state_light"]["default"]),
    });
    b.state_properties = map(&v["state_properties"], |p| {
        Some(if p["type"] == "boolean" { BlockStateProperty::Boolean } else { BlockStateProperty::Enum { values: list(&p["values"], text) } })
    });
    b.default_state = map(&v["default_state"], text);
    b.item = v["item"].as_bool().unwrap_or(true);
    b.components = components(&v["components"]);
    b
}

pub fn item(id: &str, v: &Value) -> Item {
    let mut i = Item::default();
    (i.id, i.template) = (id.to_owned(), text(&v["template"]).unwrap_or_default());
    i.max_stack_size = small(&v["max_stack_size"]);
    i.rarity = v["rarity"].as_str().map(|s| match s {
        "uncommon" => Rarity::Uncommon,
        "rare" => Rarity::Rare,
        "epic" => Rarity::Epic,
        _ => Rarity::Common,
    });
    i.components = components(&v["components"]);
    i.block = text(&v["block"]);
    i
}

/// The file's `kind` ("block" or "item"), each made by `make`.
pub fn all<T>(kind: &str, make: impl Fn(&str, &Value) -> T) -> Vec<T> {
    let read = std::fs::read("copperbrew/declared.json").ok().and_then(|b| serde_json::from_slice::<Value>(&b).ok());
    read.as_ref().and_then(|v| v[kind].as_object()).into_iter().flatten().map(|(id, v)| make(id, v)).collect()
}
