//! `type=#list` in the mods' functions: the packer (`kind_lists` in horizon_pack.py) asks for a tag
//! instead, which every entity of the list is given here as it appears; or every other one, where the
//! list has kinds that appear untold.

use std::collections::HashMap;
use std::sync::LazyLock;

use mod_api::ServerHost;

/// `in`: the marks of each kind. `out`: the kinds each mark is not for.
static MARKS: LazyLock<HashMap<String, HashMap<String, Vec<String>>>> = LazyLock::new(|| {
    let config: serde_json::Value = serde_json::from_str(&super::CONFIG).unwrap_or_default();
    let file = std::path::Path::new(config["dir"].as_str().unwrap_or_default()).join("kinds.json");
    std::fs::read_to_string(file).ok().and_then(|text| serde_json::from_str(&text).ok()).unwrap_or_default()
});

pub(super) fn mark(host: &mut dyn ServerHost, entity: mod_api::EntityRef, kind: &str) {
    let others = MARKS.get("out").into_iter().flatten().filter(|(_, kinds)| !kinds.iter().any(|k| k == kind)).map(|(mark, _)| mark);
    for mark in MARKS.get("in").and_then(|marks| marks.get(kind)).into_iter().flatten().chain(others) {
        entity.add_tag(host, mark);
    }
}

/// One player of each dimension with players has this tag: the mods' functions for every entity begin
/// there (`in_each_dimension` in horizon_pack.py).
pub(super) fn first_players(host: &mut dyn ServerHost) {
    const FIRST: &str = "copperbrew.first";
    for dim in super::creatures::dimensions() {
        let players = host.level(dim).and_then(|l| l.online_players(host)).unwrap_or_default();
        for (i, player) in players.iter().enumerate() {
            let entity = player.entity();
            let has = entity.tags(host).is_some_and(|tags| tags.iter().any(|t| t == FIRST));
            match (i == 0, has) {
                (true, false) => _ = entity.add_tag(host, FIRST),
                (false, true) => _ = entity.remove_tag(host, FIRST),
                _ => {}
            }
        }
    }
}
