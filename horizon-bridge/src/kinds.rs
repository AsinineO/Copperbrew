//! `type=#list` in the mods' functions: the packer (`kind_lists` in horizon_pack.py) asks for a tag
//! instead, which every entity of the list is given here as it appears.

use std::collections::HashMap;
use std::sync::LazyLock;

use mod_api::ServerHost;

static MARKS: LazyLock<HashMap<String, Vec<String>>> = LazyLock::new(|| {
    let config: serde_json::Value = serde_json::from_str(&super::CONFIG).unwrap_or_default();
    let file = std::path::Path::new(config["dir"].as_str().unwrap_or_default()).join("kinds.json");
    std::fs::read_to_string(file).ok().and_then(|text| serde_json::from_str(&text).ok()).unwrap_or_default()
});

pub(super) fn mark(host: &mut dyn ServerHost, entity: mod_api::EntityRef, kind: &str) {
    let Some(marks) = MARKS.get(kind) else { return };
    for mark in marks {
        entity.add_tag(host, mark);
    }
}
