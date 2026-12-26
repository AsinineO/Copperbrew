//! Models whose shape a mod's own code makes: Java baked them at the export (`BridgeBakedModels`)
//! and the pack (`baked_models` in horizon_pack.py) wrote each as a model of this loader, which says
//! where its faces are in one file beside the mod. Horizon keeps every model's own text in memory.

use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::sync::{LazyLock, Mutex};

use mod_api::{BakeModelLoaderEvent, Direction, ModelLoaderQuad, Tag};

pub const LOADER: &str = "copperbrew_bridge:baked";
const FACE: usize = 88;

static FILE: LazyLock<Option<Mutex<File>>> = LazyLock::new(|| {
    let config: serde_json::Value = serde_json::from_str(&super::CONFIG).ok()?;
    File::open(std::path::Path::new(config["dir"].as_str()?).join("baked_faces.bin")).ok().map(Mutex::new)
});

pub(super) fn bake(event: &mut BakeModelLoaderEvent<'_>) {
    if event.loader != LOADER {
        return;
    }
    let Tag::Compound(config) = event.config else { return };
    let faces = config.iter().find(|(k, _)| k.to_string_lossy() == "faces").and_then(|(_, v)| match v {
        Tag::String(s) => faces(&s.to_string_lossy()),
        _ => None,
    });
    match faces {
        Some(faces) => event.quads.extend(faces.as_chunks::<FACE>().0.iter().map(quad)),
        None => super::log(&format!("the faces of model {} were not read", event.model)),
    }
}

/// The bytes `at` names: where they start, how many, and their sum (which only has the model
/// differ when they do).
fn faces(at: &str) -> Option<Vec<u8>> {
    let mut words = at.split(' ');
    let (start, size) = (words.next()?.parse().ok()?, words.next()?.parse().ok()?);
    let mut file = FILE.as_ref()?.lock().ok()?;
    file.seek(SeekFrom::Start(start)).ok()?;
    let mut bytes = vec![0; size];
    file.read_exact(&mut bytes).ok()?;
    Some(bytes)
}

/// 12 corner and 8 texture coordinates, tint (4 bytes), texture number (2), side, shaded.
fn quad(face: &[u8; FACE]) -> ModelLoaderQuad {
    let word = |i: usize| [face[i * 4], face[i * 4 + 1], face[i * 4 + 2], face[i * 4 + 3]];
    let at = |i: usize| f32::from_le_bytes(word(i));
    ModelLoaderQuad {
        positions: std::array::from_fn(|corner| std::array::from_fn(|axis| at(corner * 3 + axis))),
        uvs: std::array::from_fn(|corner| std::array::from_fn(|axis| at(12 + corner * 2 + axis))),
        texture: format!("t{}", u16::from_le_bytes([face[84], face[85]])).into(),
        cull: match face[86] {
            1 => Some(Direction::Down),
            2 => Some(Direction::Up),
            3 => Some(Direction::North),
            4 => Some(Direction::South),
            5 => Some(Direction::West),
            6 => Some(Direction::East),
            _ => None,
        },
        tint_index: i32::from_le_bytes(word(20)),
        shade: face[87] != 0,
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn a_face_is_read() {
        // What `packed_faces` in horizon_pack.py writes, as its check has it.
        let mut face: Vec<u8> = (0..20u8).flat_map(|i| f32::from(i).to_le_bytes()).collect();
        face.extend([2, 0, 0, 0, 3, 0, 2, 0]);
        let quad = super::quad(face.as_slice().try_into().unwrap());
        assert_eq!((quad.texture.as_str(), quad.tint_index, quad.shade), ("t3", 2, false));
        assert_eq!((quad.positions[3], quad.uvs[3]), ([9.0, 10.0, 11.0], [18.0, 19.0]));
        assert_eq!(quad.cull, Some(mod_api::Direction::Up));
    }
}
