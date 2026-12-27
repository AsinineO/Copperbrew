//! An OpenGL that draws nothing, for the hidden copies of the old games whose pictures nobody reads:
//! a real graphics driver costs each of them hundreds of megabytes. GLFW takes it for OSMesa (drawing
//! without a window) and LWJGL for the system's OpenGL. It answers as a working OpenGL would, so
//! that the games and mods load as always; build.py compiles it (`rustc`, no crate).
#![allow(non_snake_case)]

use std::collections::HashMap;
use std::ffi::{CStr, c_char, c_void};
use std::sync::Mutex;
use std::sync::atomic::{AtomicU32, Ordering};

type Address = *const c_void;

/// The next name (of a texture, a shader, …) to give out.
static NAMES: AtomicU32 = AtomicU32::new(1);
/// How large each kind of buffer was last made, and the memory lent for writing it.
static BUFFERS: Mutex<Option<HashMap<u32, (usize, Vec<u64>)>>> = Mutex::new(None);

/// The version asked for, 10 * major + minor: a real driver gives just that too.
static VERSION: AtomicU32 = AtomicU32::new(32);

/// For everything not named below. Any arguments: on x64 Windows the caller clears them away.
extern "system" fn nothing() -> usize {
    0
}
extern "system" fn yes() -> usize {
    1
}
extern "system" fn name() -> usize {
    NAMES.fetch_add(1, Ordering::Relaxed) as usize
}
extern "system" fn complete() -> usize {
    0x8CD5 // GL_FRAMEBUFFER_COMPLETE
}
extern "system" fn signaled() -> usize {
    0x911A // GL_ALREADY_SIGNALED
}
unsafe extern "system" fn names(n: i32, out: *mut u32) {
    for i in 0..n.max(0) as usize {
        // SAFETY: the caller has room for `n` names.
        unsafe { *out.add(i) = NAMES.fetch_add(1, Ordering::Relaxed) };
    }
}
unsafe extern "system" fn names_of(_target: u32, n: i32, out: *mut u32) {
    unsafe { names(n, out) }
}
unsafe extern "system" fn string(what: u32) -> *const c_char {
    match what {
        0x1F00 => c"Copperbrew".as_ptr(),
        0x1F01 => c"nothing drawn".as_ptr(),
        0x1F02 => match VERSION.load(Ordering::Relaxed) {
            ..33 => c"3.2.0".as_ptr(),
            33 => c"3.3.0".as_ptr(),
            34..44 => c"4.3.0".as_ptr(),
            _ => c"4.6.0".as_ptr(),
        },
        0x8B8C => if VERSION.load(Ordering::Relaxed) < 33 { c"1.50".as_ptr() } else { c"3.30".as_ptr() },
        _ => c"".as_ptr(),
    }
}
fn number(what: u32) -> i32 {
    match what {
        0x821B => VERSION.load(Ordering::Relaxed) as i32 / 10,
        0x821C => VERSION.load(Ordering::Relaxed) as i32 % 10,
        0x821E | 0x9126 => 1,                   // forward compatible, core
        0x0D33 | 0x851C | 0x84E8 => 32768,      // largest texture, cube, renderbuffer
        0x88FF | 0x8073 => 2048,                // layers, depth
        0x8872 | 0x8B4C | 0x8869 | 0x8DFB => 16, // texture units, attributes
        0x8B4D => 96,
        0x8824 | 0x8CDF | 0x8D57 => 8,          // draw buffers, attachments, samples
        0x8A2B | 0x8A2D | 0x8A2E | 0x8A2F => 36, // uniform blocks
        0x8A30 => 65536,
        0x8A34 => 256,
        0x8B4A | 0x8B49 => 4096,
        _ => 0,
    }
}
unsafe extern "system" fn integer(what: u32, out: *mut i32) {
    unsafe {
        *out = number(what);
        if matches!(what, 0x0BA2 | 0x0C10) {
            // The viewport and the scissor box are four.
            std::slice::from_raw_parts_mut(out, 4).copy_from_slice(&[0, 0, 854, 480]);
        }
    }
}
unsafe extern "system" fn float(what: u32, out: *mut f32) {
    unsafe { *out = number(what) as f32 }
}
/// A shader's or program's state: well compiled, linked and valid; no log, nothing inside.
unsafe extern "system" fn made(_id: u32, what: u32, out: *mut i32) {
    unsafe { *out = i32::from(matches!(what, 0x8B81..=0x8B83)) }
}
unsafe extern "system" fn log(_id: u32, room: i32, length: *mut i32, out: *mut c_char) {
    unsafe {
        if !length.is_null() {
            *length = 0;
        }
        if room > 0 && !out.is_null() {
            *out = 0;
        }
    }
}
/// A query: done, its answer 1.
unsafe extern "system" fn done(_id: u32, _what: u32, out: *mut u32) {
    unsafe { *out = 1 }
}
/// A texture of the size asked for would do.
unsafe extern "system" fn level(_target: u32, _level: i32, what: u32, out: *mut i32) {
    unsafe { *out = if matches!(what, 0x1000 | 0x1001) { 32768 } else { 0 } }
}
extern "system" fn buffer_data(target: u32, size: isize, _data: Address, _usage: u32) {
    if let Ok(mut all) = BUFFERS.lock() {
        all.get_or_insert_with(HashMap::new).entry(target).or_default().0 = size.max(0) as usize;
    }
}
unsafe extern "system" fn buffer_size(target: u32, what: u32, out: *mut i32) {
    let size = BUFFERS.lock().ok().and_then(|all| all.as_ref()?.get(&target).map(|b| b.0)).unwrap_or(0);
    unsafe { *out = if what == 0x8764 { size as i32 } else { 0 } }
}
/// Memory to write a buffer into, which is all that is ever done with it.
fn lend(target: u32, length: Option<usize>) -> *mut c_void {
    let Ok(mut all) = BUFFERS.lock() else { return std::ptr::null_mut() };
    let (size, memory) = all.get_or_insert_with(HashMap::new).entry(target).or_default();
    let words = length.unwrap_or(*size) / 8 + 1;
    if memory.len() < words {
        memory.resize(words, 0);
    }
    memory.as_mut_ptr().cast()
}
extern "system" fn map(target: u32, _access: u32) -> *mut c_void {
    lend(target, None)
}
extern "system" fn map_range(target: u32, _offset: isize, length: isize, _access: u32) -> *mut c_void {
    lend(target, Some(length.max(0) as usize))
}

fn find(name: &str) -> Address {
    match name {
        "glGetString" => string as Address,
        "glGetIntegerv" => integer as Address,
        "glGetFloatv" => float as Address,
        "glGenTextures" | "glGenBuffers" | "glGenVertexArrays" | "glGenFramebuffers" | "glGenRenderbuffers" | "glGenQueries"
        | "glGenSamplers" | "glGenFramebuffersEXT" | "glGenRenderbuffersEXT" | "glGenBuffersARB" | "glCreateBuffers"
        | "glCreateVertexArrays" | "glCreateFramebuffers" | "glCreateRenderbuffers" | "glCreateSamplers" => names as Address,
        "glCreateTextures" | "glCreateQueries" => names_of as Address,
        "glCreateShader" | "glCreateProgram" | "glGenLists" | "glCreateShaderObjectARB" | "glCreateProgramObjectARB" => self::name as Address,
        "glGetShaderiv" | "glGetProgramiv" => made as Address,
        "glGetShaderInfoLog" | "glGetProgramInfoLog" => log as Address,
        "glCheckFramebufferStatus" | "glCheckFramebufferStatusEXT" | "glCheckNamedFramebufferStatus" => complete as Address,
        "glGetTexLevelParameteriv" => level as Address,
        "glGetQueryObjectiv" | "glGetQueryObjectuiv" => done as Address,
        "glClientWaitSync" => signaled as Address,
        "glFenceSync" | "glUnmapBuffer" | "glUnmapNamedBuffer" => yes as Address,
        "glGetBufferParameteriv" => buffer_size as Address,
        "glBufferData" => buffer_data as Address,
        "glMapBuffer" | "glMapNamedBuffer" => map as Address,
        "glMapBufferRange" | "glMapNamedBufferRange" => map_range as Address,
        _ => nothing as Address,
    }
}

#[unsafe(no_mangle)]
unsafe extern "system" fn wglGetProcAddress(name: *const c_char) -> Address {
    // SAFETY: a C string, as OpenGL's own takes.
    find(unsafe { CStr::from_ptr(name) }.to_str().unwrap_or_default())
}
#[unsafe(no_mangle)]
unsafe extern "system" fn OSMesaGetProcAddress(name: *const c_char) -> Address {
    unsafe { wglGetProcAddress(name) }
}
#[unsafe(no_mangle)]
extern "system" fn OSMesaCreateContextExt() -> usize {
    1
}
#[unsafe(no_mangle)]
unsafe extern "system" fn OSMesaCreateContextAttribs(mut wanted: *const i32) -> usize {
    let mut version = 0;
    // SAFETY: pairs of a name and a value, ended by a 0.
    unsafe {
        while *wanted != 0 {
            version += match *wanted {
                0x36 => 10 * *wanted.add(1),
                0x37 => *wanted.add(1),
                _ => 0,
            };
            wanted = wanted.add(2);
        }
    }
    VERSION.store((version as u32).max(32), Ordering::Relaxed);
    1
}
#[unsafe(no_mangle)]
extern "system" fn OSMesaDestroyContext() {}
#[unsafe(no_mangle)]
extern "system" fn OSMesaMakeCurrent() -> u8 {
    1
}
#[unsafe(no_mangle)]
extern "system" fn OSMesaGetColorBuffer() -> u8 {
    0
}
#[unsafe(no_mangle)]
extern "system" fn OSMesaGetDepthBuffer() -> u8 {
    0
}
