//! Models whose shape a mod's own code makes: Java baked them at the export (`BridgeBakedModels`)
//! and the pack wrote each as a model of this loader, its faces in one JSON text.

use mod_api::{BakeModelLoaderEvent, Direction, ModelLoaderQuad, Tag};
use serde_json::Value;

pub const LOADER: &str = "copperbrew_bridge:baked";

pub(super) fn bake(event: &mut BakeModelLoaderEvent<'_>) {
    if event.loader != LOADER {
        return;
    }
    let Tag::Compound(config) = event.config else { return };
    let faces = config.iter().find(|(k, _)| k.to_string_lossy() == "faces").and_then(|(_, v)| match v {
        Tag::String(s) => serde_json::from_str::<Vec<Value>>(&s.to_string_lossy()).ok(),
        _ => None,
    });
    match faces {
        Some(faces) => event.quads.extend(faces.iter().filter_map(quad)),
        None => super::log(&format!("the faces of model {} were not read", event.model)),
    }
}

/// `[texture, side or null, tint, shaded, 12 corner coordinates, 8 texture coordinates]`
fn quad(face: &Value) -> Option<ModelLoaderQuad> {
    let at = |i: usize| face[i].as_f64().map(|v| v as f32);
    let mut positions = [[0.0; 3]; 4];
    let mut uvs = [[0.0; 2]; 4];
    for corner in 0..4 {
        for axis in 0..3 {
            positions[corner][axis] = at(4 + corner * 3 + axis)?;
        }
        for axis in 0..2 {
            uvs[corner][axis] = at(16 + corner * 2 + axis)?;
        }
    }
    Some(ModelLoaderQuad {
        positions,
        uvs,
        texture: face[0].as_str()?.into(),
        cull: match face[1].as_str() {
            Some("down") => Some(Direction::Down),
            Some("up") => Some(Direction::Up),
            Some("north") => Some(Direction::North),
            Some("south") => Some(Direction::South),
            Some("west") => Some(Direction::West),
            Some("east") => Some(Direction::East),
            _ => None,
        },
        tint_index: face[2].as_i64()? as i32,
        shade: face[3].as_bool()?,
    })
}

#[cfg(test)]
mod tests {
    #[test]
    fn a_face_is_read() {
        let face = serde_json::json!(["t0", "up", 2, false, 0, 1, 0, 0, 1, 1, 1, 1, 1, 1, 1, 0.5, 0, 0, 0, 1, 1, 1, 1, 0.25]);
        let quad = super::quad(&face).unwrap();
        assert_eq!((quad.texture.as_str(), quad.tint_index, quad.shade), ("t0", 2, false));
        assert_eq!((quad.positions[3], quad.uvs[3]), ([1.0, 1.0, 0.5], [1.0, 0.25]));
        assert!(super::quad(&serde_json::json!(["t0", null, -1, true, 0, 1])).is_none());
    }
}
