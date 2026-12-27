//! Copperbrew's bridge in Horizon: the Fabric mods' blocks and items are declared by the generated
//! content mod (`scripts/horizon_pack.py`); this mod runs their own Java code for them. At start
//! it starts Copperbrew (the command in `bridge_config.json`, written by the packer), which loads the mods
//! and serves the bridge on its stdin and stdout. When a bridged block item places its block, the
//! block's own `setPlacedBy` runs there; its block reads and writes come back here as questions,
//! answered from and applied to Horizon's world, before it answers.
//!
//! The protocol is the one `runtime/fabric/game-src/.../Bridge.java` describes: one JSON object a
//! line; Copperbrew's lines start with `\x01cb `, so the game's own printing never mixes in.
use mod_api::client::hud_layout::{Blend, GuiDraw, PoseOp};
use mod_api::text::TextStyle;
use mod_api::{
    self, BlockPart, ClientHost, ClientTickPostEvent, DrawContext, Flow, Hooks, InteractionResult, ItemPart,
    OnBlockPlacedByEvent, PlayerRef, Registrar, RegistrationContext, ScreenCharTypedPreEvent, ScreenClosingEvent,
    ScreenKeyPressedPreEvent, ScreenKeyReleasedPreEvent, ScreenMouseButtonPressedPreEvent,
    ScreenMouseButtonReleasedPreEvent, ScreenMouseDraggedPreEvent, ScreenMouseScrolledPreEvent,
    ScreenRenderPostEvent, ServerHost, ServerTickEvent, SoundSource, Text, UseWithoutItemEvent,
};
use serde_json::{Value, json};
use std::io::{BufRead, BufReader, Write};
use std::process::{Child, ChildStdin, ChildStdout, Command, Stdio};
use std::borrow::Cow;
use std::sync::atomic::{AtomicBool, AtomicU8, AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};

const MARK: &str = "\u{1}cb ";
/// What the packer wrote for this instance, read from the game folder at each start: one build of
/// the bridge serves any set of mods. Empty settings (no mods) when there is none.
static CONFIG: std::sync::LazyLock<String> = std::sync::LazyLock::new(|| {
    std::fs::read_to_string("copperbrew/bridge_config.json").unwrap_or_else(|e| {
        log(&format!("no copperbrew/bridge_config.json in the game folder: {e}"));
        "{}".to_owned()
    })
});
mod baked;
mod browser;
mod crafting;
mod commands;
mod creatures;
mod declared;
mod keys;
mod kinds;
mod mods_folder;
mod models;
mod recipes;
mod settings;
mod settings_screen;
mod portals;
mod see_through;

mod worn;
mod dimensions;
mod drawn;
mod hud;
mod items;

struct Link {
    child: Child,
    to: ChildStdin,
    from: BufReader<ChildStdout>,
    ready: bool,
    /// Whether it only makes the world (see [`Helper`]).
    helper: bool,
    /// The group (see [`Group`]) this process belongs to.
    group: usize,
    /// A request sent and not collected yet ([`send_ahead`]), and the thread that will.
    owed: Option<std::thread::ThreadId>,
    /// The owed request is a tick's, collected with the next one ([`creatures::level_tick`]): the
    /// link serves others meanwhile, inside or after it.
    ahead: bool,
    /// The owed request's next message (its answer, or a question), read by another request that
    /// came between: Java serves that one inside its question.
    parked: Option<Value>,
}

/// One loader's Java side: a front end (Fabric's or NeoForge's) with its mods, as one process for
/// the game's ticks and hooks and helper processes (the same command,
/// `-Dcopperbrew.bridge.helper=true`) for world generation. Mods of two loaders run in two groups;
/// each request goes to the group owning what it names ([`route`]), and what every mod hears (a
/// tick, the world opening, saving) goes to all.
struct Group {
    name: String,
    link: Mutex<Option<Link>>,
    /// Calls of the game itself waiting for the link: world generation lets them go first.
    wanted: AtomicU64,
    /// When the game last took the link (`now_ms`): its next call mostly follows at once.
    taken: AtomicU64,
    /// The milliseconds world generation had the link since then.
    generated: AtomicU64,
    /// Helpers serve only world generation (mod features, terrain, structures, biomes), whose
    /// requests carry all they need, so Horizon's world generation threads place mods' features
    /// side by side instead of queueing for the one link the game's ticks also use. Each keeps the
    /// setup it was last sent, with the setup's version.
    helpers: Vec<Helper>,
    /// The command a helper runs, for starting one again after it was stopped for being idle.
    helper_command: Value,
    dir: Option<String>,
}

impl Group {
    /// The link, for the game itself: ahead of world generation, whose dozen threads would else take it
    /// again and again before a waiting tick gets it (the lock is not a queue).
    fn first(&self) -> Option<std::sync::MutexGuard<'_, Option<Link>>> {
        let started = std::time::Instant::now();
        self.wanted.fetch_add(1, Ordering::AcqRel);
        let guard = self.link.lock().ok();
        self.taken.store(now_ms(), Ordering::Release);
        self.generated.store(0, Ordering::Release);
        self.wanted.fetch_sub(1, Ordering::AcqRel);
        self.waited(started);
        guard
    }

    /// Says who stood still for this group.
    fn waited(&self, since: std::time::Instant) {
        let ms = since.elapsed().as_millis();
        if ms > 1000 {
            log(&format!("{} waited {ms} ms for {}", std::thread::current().name().unwrap_or("a thread"), self.name));
        }
    }

    /// The link, for world generation: after the game's calls, but never kept waiting for long.
    fn behind(&self) -> Option<std::sync::MutexGuard<'_, Option<Link>>> {
        let started = std::time::Instant::now();
        loop {
            // Never in the lock's own line, where a dozen threads would each go before the waiting tick.
            // Between two calls of a busy game there is time for little things, or for one big one.
            let since = now_ms().saturating_sub(self.taken.load(Ordering::Acquire));
            let room = since >= 5 && self.generated.load(Ordering::Acquire) < 25 || since >= 60;
            if self.wanted.load(Ordering::Acquire) == 0 && room || started.elapsed().as_secs() >= 2 {
                match self.link.try_lock() {
                    Ok(guard) => {
                        self.waited(started);
                        return Some(guard);
                    }
                    Err(std::sync::TryLockError::Poisoned(_)) => return None,
                    Err(std::sync::TryLockError::WouldBlock) => {}
                }
            }
            std::thread::sleep(std::time::Duration::from_micros(200));
        }
    }
}

/// A world generation helper: its link (none while stopped) and the setup version it has, whether
/// it runs, and when it last had work.
struct Helper {
    slot: Mutex<(Option<Link>, usize)>,
    state: AtomicU8,
    last_used: AtomicU64,
}

const HELPER_STOPPED: u8 = 0;
const HELPER_STARTING: u8 = 1;
const HELPER_RUNNING: u8 = 2;

/// Seconds since the bridge started: helpers' idle clock.
fn now_s() -> u64 {
    now_ms() / 1000
}

fn now_ms() -> u64 {
    static START: OnceLock<std::time::Instant> = OnceLock::new();
    START.get_or_init(std::time::Instant::now).elapsed().as_millis() as u64
}

/// How long a helper may go without world generation work before it is stopped to free its
/// memory (`COPPERBREW_HELPER_IDLE`, seconds; 0 keeps helpers running).
fn helper_idle_limit() -> u64 {
    std::env::var("COPPERBREW_HELPER_IDLE").ok().and_then(|v| v.parse().ok()).unwrap_or(120)
}

impl Link {
    /// Ends the process: a helper keeps nothing of its own (the main process keeps the world's data).
    fn stop(mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

/// Starts a stopped helper of group `g` in the background; the main process does its work meanwhile.
fn wake_helper(g: usize) {
    let Some(group) = group(g) else { return };
    // One at a time, so that the next one sees what this one took.
    static STARTING: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);
    if !memory_for_helper() || STARTING.swap(true, Ordering::AcqRel) {
        return;
    }
    let Some(i) = group.helpers.iter().position(|h| {
        h.state.compare_exchange(HELPER_STOPPED, HELPER_STARTING, Ordering::AcqRel, Ordering::Relaxed).is_ok()
    }) else {
        STARTING.store(false, Ordering::Release);
        return;
    };
    std::thread::spawn(move || {
        let Some(group) = self::group(g) else { return };
        let helper = &group.helpers[i];
        let link = start(&own_folder(&group.helper_command, i), group.dir.as_deref(), g).and_then(|mut link| link.wait_ready().map(|_| link));
        match link {
            Some(link) => {
                if let Ok(mut slot) = helper.slot.lock() {
                    *slot = (Some(link), 0);
                }
                helper.last_used.store(now_s(), Ordering::Relaxed);
                helper.state.store(HELPER_RUNNING, Ordering::Release);
                log(&format!("{} world generation helper {} started again", group.name, i + 1));
            }
            None => helper.state.store(HELPER_STOPPED, Ordering::Release),
        }
        STARTING.store(false, Ordering::Release);
    });
}

/// Whether the computer has the memory for one more whole game: without it Windows ends processes,
/// the mods' own among them.
#[cfg(windows)]
fn memory_for_helper() -> bool {
    #[repr(C)]
    #[derive(Default)]
    struct Status {
        length: u32,
        load: u32,
        /// Whole and free: memory, memory with the page file, this process's addresses; then a reserved one.
        sizes: [u64; 7],
    }
    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn GlobalMemoryStatusEx(status: *mut Status) -> i32;
    }
    let mut status = Status { length: size_of::<Status>() as u32, ..Default::default() };
    // SAFETY: the struct is MEMORYSTATUSEX's layout, and `length` says its size.
    let known = unsafe { GlobalMemoryStatusEx(&mut status) } != 0;
    !known || status.sizes[1] > 6 << 30 && status.sizes[3] > 12 << 30
}

/// shortcut: always yes, read /proc/meminfo when Copperbrew runs on Linux.
#[cfg(not(windows))]
fn memory_for_helper() -> bool {
    true
}

/// Stops helpers that had no world generation work for a while, freeing their memory.
fn stop_idle_helpers() {
    let limit = helper_idle_limit();
    if limit == 0 {
        return;
    }
    for g in 0..group_count() {
        let Some(group) = group(g) else { continue };
        for (i, helper) in group.helpers.iter().enumerate() {
            if helper.state.load(Ordering::Acquire) != HELPER_RUNNING
                || now_s().saturating_sub(helper.last_used.load(Ordering::Relaxed)) < limit
            {
                continue;
            }
            let Ok(mut slot) = helper.slot.try_lock() else { continue };
            helper.state.store(HELPER_STOPPED, Ordering::Release);
            if let Some(link) = slot.0.take() {
                link.stop();
                log(&format!("{} world generation helper {} stopped after {limit} s without work (started again when needed)", group.name, i + 1));
            }
        }
    }
}

static GROUPS: OnceLock<Vec<Group>> = OnceLock::new();
/// The group owning each namespace and each id named outside its namespace (a vanilla feature a
/// mod replaced).
static OWNERS: OnceLock<(std::collections::HashMap<String, usize>, std::collections::HashMap<String, usize>)> = OnceLock::new();
/// The requests that set up a world (its folder, its rules), sent again to each helper; with how
/// many times the world changed, so a helper knows when it is behind.
static SETUP: Mutex<(Vec<Value>, usize)> = Mutex::new((Vec::new(), 0));
/// Block entities helpers made, for their group's main process to keep (next server tick).
static ADOPT: Mutex<Vec<(usize, Value)>> = Mutex::new(Vec::new());
/// The group whose screen is open on the client.
static SCREEN_GROUP: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);

fn group(g: usize) -> Option<&'static Group> {
    GROUPS.get()?.get(g)
}

fn group_count() -> usize {
    GROUPS.get().map_or(0, Vec::len)
}

/// How many helpers per group: `COPPERBREW_HELPERS` (0 turns them off), else 2, or 1 each when
/// two loaders run (each helper is a whole game's memory).
fn helper_count(groups: usize) -> usize {
    let default = if groups > 1 { 1 } else { 2 };
    std::env::var("COPPERBREW_HELPERS").ok().and_then(|v| v.parse().ok()).unwrap_or(default).min(16)
}

/// The setting a world generation helper runs with.
const HELPER: &str = "-Dcopperbrew.bridge.helper=true";

/// The groups the config names (`groups`: each a name, a command and what it owns), or one group
/// running `command`.
fn start_groups(config: &Value) {
    let dir = config["dir"].as_str();
    let listed: Vec<Value> = match config["groups"].as_array() {
        Some(groups) if !groups.is_empty() => groups.clone(),
        _ => vec![json!({ "name": "java", "command": config["command"].clone() })],
    };
    let mut namespaces = std::collections::HashMap::new();
    let mut ids = std::collections::HashMap::new();
    let helpers = helper_count(listed.len());
    let mut groups = Vec::new();
    for (g, entry) in listed.iter().enumerate() {
        for ns in entry["namespaces"].as_array().into_iter().flatten().filter_map(Value::as_str) {
            namespaces.entry(ns.to_owned()).or_insert(g);
        }
        for id in entry["ids"].as_array().into_iter().flatten().filter_map(Value::as_str) {
            ids.entry(id.to_owned()).or_insert(g);
        }
        let mut helper = entry["command"].clone();
        if let Some(command) = helper.as_array_mut().filter(|c| !c.is_empty()) {
            command.insert(1, json!(HELPER));
        }
        groups.push(Group {
            name: entry["name"].as_str().unwrap_or("java").to_owned(),
            link: Mutex::new(start(&entry["command"], dir, g)),
            wanted: AtomicU64::new(0),
            taken: AtomicU64::new(0),
            generated: AtomicU64::new(0),
            helpers: (0..helpers)
                .map(|i| {
                    // With many loaders most have no part in most worlds' generation: theirs start when asked.
                    let link = if listed.len() > 2 { None } else { start(&own_folder(&helper, i), dir, g) };
                    Helper {
                        state: AtomicU8::new(if link.is_some() { HELPER_RUNNING } else { HELPER_STOPPED }),
                        slot: Mutex::new((link, 0)),
                        last_used: AtomicU64::new(now_s()),
                    }
                })
                .collect(),
            helper_command: helper,
            dir: dir.map(str::to_owned),
        });
    }
    let _ = OWNERS.set((namespaces, ids));
    if GROUPS.set(groups).is_err() {
        return;
    }
    for g in 0..group_count() {
        // Listened to from the start: a front end writes its log to the same pipe, and one nobody reads stands still.
        std::thread::spawn(move || {
            if let Some(link) = group(g).and_then(|group| group.link.lock().ok()).as_mut().and_then(|slot| slot.as_mut()) {
                if link.wait_ready().is_some() {
                    log(&format!("{} ready after {} s", group(g).map_or("java", |group| group.name.as_str()), now_s()));
                }
            }
        });
        for i in 0..helpers {
            std::thread::spawn(move || {
                let Some(group) = group(g) else { return };
                if let Some(helper) = group.helpers.get(i) {
                    if let Ok(mut slot) = helper.slot.lock() {
                        if let Some(link) = slot.0.as_mut() {
                            if link.wait_ready().is_some() {
                                log(&format!("{} world generation helper {} ready", group.name, i + 1));
                            }
                        }
                    }
                }
            });
        }
    }
}

/// The group owning `id` (a block, feature, structure or dimension id; a state's block name), by
/// the id itself or its namespace.
fn owner(id: &str) -> Option<usize> {
    let (namespaces, ids) = OWNERS.get()?;
    let id = id.split('[').next().unwrap_or(id);
    if let Some(&g) = ids.get(id) {
        return Some(g);
    }
    namespaces.get(id.split(':').next().unwrap_or(id)).copied()
}

/// Where a request goes: every group, for what every mod hears; else the group owning what it
/// names (its block, feature, structure or dimension), or the first group.
enum Route {
    One(usize),
    All,
}

fn route(request: &Value) -> Route {
    if group_count() <= 1 {
        return Route::One(0);
    }
    match request["op"].as_str().unwrap_or_default() {
        "world" | "rules" | "save" | "tick" | "creatures" | "server_end" => return Route::All,
        // Input waiting in the queue goes to the screen it was meant for, even if another
        // loader's screen opened since.
        "render" | "input" => {
            return Route::One(request["screen_group"].as_u64().map_or(SCREEN_GROUP.load(Ordering::Relaxed), |g| g as usize));
        }
        _ => {}
    }
    for field in ["state", "feature", "structure", "dim", "item"] {
        if let Some(g) = request[field].as_str().and_then(owner) {
            return Route::One(g);
        }
    }
    Route::One(0)
}

/// The request as group `g` gets it: its own world folder (the first group keeps
/// `<world>/copperbrew`, so a world played with one loader keeps its data), and only its own
/// creatures.
fn for_group(g: usize, request: &Value) -> Value {
    let mut request = request.clone();
    if group_count() <= 1 {
        return request;
    }
    match request["op"].as_str().unwrap_or_default() {
        "world" if g > 0 => {
            if let Some(dir) = request["dir"].as_str() {
                let name = group(g).map_or("java", |group| group.name.as_str());
                request["dir"] = json!(format!("{dir}-{name}"));
            }
        }
        "creatures" => {
            for (list, by) in [("creatures", "type"), ("block_ticks", "state")] {
                if let Some(list) = request[list].as_array_mut() {
                    list.retain(|c| c[by].as_str().and_then(owner).unwrap_or(0) == g);
                }
            }
        }
        _ => {}
    }
    request
}

/// A world generation request on the group's main link, while it has no helper for it.
fn generate_on_main(g: usize, blocks: Option<&mut dyn Blocks>, request: &Value) -> Option<Value> {
    let group = group(g)?;
    let mut guard = group.behind()?;
    let link = guard.as_mut()?;
    link.wait_ready()?;
    let started = std::time::Instant::now();
    let answer = exchange(link, blocks, request);
    group.generated.fetch_add(started.elapsed().as_millis() as u64, Ordering::AcqRel);
    answer
}

/// A world generation request: on a free helper (brought up to date with the world's setup),
/// else the next one as it frees up; the main link only while no helper runs.
fn call_generation(blocks: Option<&mut dyn Blocks>, request: &Value) -> Option<Value> {
    let g = match route(request) {
        Route::One(g) => g,
        Route::All => 0,
    };
    if let Some(link) = nested_link(g) {
        return exchange(link, blocks, request);
    }
    let answer = match Some(&group(g)?.helpers).filter(|h| !h.is_empty()) {
        Some(helpers) => {
            let running = |h: &&Helper| h.state.load(Ordering::Acquire) == HELPER_RUNNING;
            let mut chosen = helpers.iter().filter(running).find_map(|h| {
                h.slot.try_lock().ok().filter(|s| s.0.as_ref().is_some_and(|l| l.ready)).map(|s| (h, s))
            });
            if chosen.is_none() {
                // Work is waiting: a stopped helper starts again.
                if helpers.iter().any(|h| h.state.load(Ordering::Acquire) == HELPER_STOPPED) {
                    wake_helper(g);
                }
                // Not the main link while a helper runs: the game's tick would stand still behind each request.
                let live: Vec<&Helper> = helpers.iter().filter(running).collect();
                if live.is_empty() {
                    return generate_on_main(g, blocks, request);
                }
                static NEXT: AtomicU64 = AtomicU64::new(0);
                let i = NEXT.fetch_add(1, Ordering::Relaxed) as usize % live.len();
                chosen = live[i].slot.lock().ok().map(|s| (live[i], s));
            }
            let (helper, mut slot) = chosen?;
            helper.last_used.store(now_s(), Ordering::Relaxed);
            if slot.0.is_none() {
                // Stopped while this request waited for it.
                drop(slot);
                return generate_on_main(g, blocks, request);
            }
            let (link, seen) = &mut *slot;
            let link = link.as_mut()?;
            link.wait_ready()?;
            let (setup, version) = SETUP.lock().map(|s| (s.0.clone(), s.1)).unwrap_or_default();
            if *seen != version {
                for request in &setup {
                    exchange(link, None, &for_group(g, request));
                }
                *seen = version;
            }
            exchange(link, blocks, request)?
        }
        None => return generate_on_main(g, blocks, request),
    };
    if let Some(made) = answer["adopt"].as_array().filter(|m| !m.is_empty()) {
        if let Ok(mut adopt) = ADOPT.lock() {
            adopt.extend(made.iter().map(|m| (g, m.clone())));
        }
    }
    Some(answer)
}
/// Every block's key and property names, by name (from the export), for naming the states world
/// generation hands the bridge.
/// The mods' blocks the bridge runs code for, by name.
static BRIDGED: OnceLock<std::collections::HashSet<String>> = OnceLock::new();
static BLOCK_NAMES: OnceLock<std::collections::HashMap<String, (mod_api::BlockKey, Vec<String>)>> = OnceLock::new();
/// The id Horizon knows the mods' screen by while one is open.
const SCREEN: &str = "copperbrew_bridge";
/// What the client should do with the mods' screen at its next tick: nothing, open or close.
static SCREEN_WANTED: AtomicU8 = AtomicU8::new(0);
const SCREEN_OPEN: u8 = 1;
const SCREEN_CLOSE: u8 = 2;
/// Whether the Java side has messages from the mods' client code waiting for the server side.
static PENDING: AtomicBool = AtomicBool::new(false);
/// Whether the mods' screen is open on the Java side.
static JAVA_SCREEN: AtomicBool = AtomicBool::new(false);
/// What the client side did to players while no server was at hand, delivered at the next server tick.
static UNDELIVERED: Mutex<Vec<Value>> = Mutex::new(Vec::new());
/// The last frame's draw ops, drawn again when the link is busy.
static LAST_FRAME: Mutex<Vec<Value>> = Mutex::new(Vec::new());

fn log(line: &str) {
    eprintln!("Copperbrew bridge: {line}");
}

/// Settings for each Java process's memory: smaller objects (compact headers), the heap handed
/// back to Windows when not needed (a collection every 15 s when quiet, little free heap kept),
/// repeated strings stored once, and a cap so one process cannot take a quarter of the PC's RAM.
const JAVA_MEMORY: &[&str] = &[
    "-XX:+UseCompactObjectHeaders",
    "-XX:+UseG1GC",
    "-XX:G1PeriodicGCInterval=15000",
    "-XX:MinHeapFreeRatio=5",
    "-XX:MaxHeapFreeRatio=10",
    "-XX:GCTimeRatio=4", // collect more often before taking more memory: as quick to start, 0.4 GB less at its highest
    "-XX:-G1UseAdaptiveIHOP", // a heap kept this small is always nearly full: Java would look for garbage without end, most of a core in each process
    "-XX:InitiatingHeapOccupancyPercent=93",
    "-XX:ParallelGCThreads=4", // Java would make one for each core in each process, with memory of its own
    "-XX:ConcGCThreads=2",
    "-XX:+UseStringDeduplication",
    "-XX:+UnlockExperimentalVMOptions",
    "-XX:G1MaxNewSizePercent=8", // new objects: Java 8 never gives back what they once took (0.7 GB seen)
    "-Dorg.lwjgl.system.allocator=system", // LWJGL's own keeps what was freed: a gigabyte once the pictures are loaded
    "-Xms64m",
    "-Xmx3g",
    "-XX:ReservedCodeCacheSize=160m",
    "-Xss1m",
];

/// A helper's command with a game folder of its own beside the main process's ("game-helper1"): two
/// processes in one folder fight over the files mods keep open there (a native library written at
/// each start). Only this function's folder is written to.
/// shortcut: only games started with `--gameDir` (the old versions); 26.x keeps a large class cache
/// in its folder, worth sharing until a mod there trips over it.
fn own_folder(command: &Value, helper: usize) -> Value {
    let mut out = command.clone();
    let Some(args) = out.as_array_mut() else { return out };
    let Some(game) = args.iter().position(|a| a == "--gameDir").and_then(|i| args.get(i + 1)?.as_str().map(str::to_owned)) else {
        return out;
    };
    let own = format!("{}-helper{}", game.trim_end_matches(['/', '\\']), helper + 1);
    if let Err(e) = mirror(std::path::Path::new(&game), std::path::Path::new(&own), true) {
        log(&format!("a helper shares its game's folder: {own}: {e}"));
        return out;
    }
    for arg in args.iter_mut() {
        if arg.as_str() == Some(&game) {
            *arg = json!(own);
        } else if arg.as_str() == Some(&format!("-Dcopperbrew.gameDir={game}")) {
            *arg = json!(format!("-Dcopperbrew.gameDir={own}"));
        }
    }
    out
}

/// Makes `to` hold what `from` does: jars linked, not copied; jars no longer in `from` taken out.
fn mirror(from: &std::path::Path, to: &std::path::Path, top: bool) -> std::io::Result<()> {
    let is_jar = |p: &std::path::Path| p.extension().is_some_and(|e| e.eq_ignore_ascii_case("jar"));
    std::fs::create_dir_all(to)?;
    for old in std::fs::read_dir(to)? {
        let old = old?.path();
        if is_jar(&old) && !old.file_name().is_some_and(|n| from.join(n).exists()) {
            std::fs::remove_file(old)?;
        }
    }
    for entry in std::fs::read_dir(from)? {
        let entry = entry?;
        let (path, name) = (entry.path(), entry.file_name());
        let there = to.join(&name);
        if entry.file_type()?.is_dir() {
            // The world's data, the assets and what is only written stay where they are.
            if !(top && ["logs", "saves", "crash-reports", "bridge", "assets"].iter().any(|n| name == *n)) {
                mirror(&path, &there, false)?;
            }
        } else if is_jar(&path) {
            let new = entry.metadata()?;
            let same = there.metadata().is_ok_and(|old| old.len() == new.len() && old.modified().ok() == new.modified().ok());
            if !same {
                if there.exists() {
                    std::fs::remove_file(&there)?;
                }
                if std::fs::hard_link(&path, &there).is_err() {
                    std::fs::copy(&path, &there)?;
                }
            }
        } else {
            let _ = std::fs::copy(&path, &there); // a file in use is one the helper makes itself
        }
    }
    Ok(())
}

/// A computer that crashes can leave the settings it was writing full of zero bytes, and no mod
/// starts with those: they are set aside, and the mods write new ones (as `test_mods.py` does).
fn set_blank_aside(folder: &std::path::Path) {
    for path in std::fs::read_dir(folder).into_iter().flatten().flatten().map(|f| f.path()) {
        if path.is_dir() {
            set_blank_aside(&path);
        } else if path.extension().is_none_or(|e| e != "damaged")
            && std::fs::read(&path).is_ok_and(|b| !b.is_empty() && b.iter().all(|b| *b == 0))
        {
            let mut aside = path.clone().into_os_string();
            aside.push(".damaged");
            log(&format!("{} was blank (a crash?): set aside", path.display()));
            let _ = std::fs::rename(&path, aside);
        }
    }
}

/// Hides the windows a front end opens while it starts (a loader's progress, an old Minecraft's own): the game is
/// the only one the player is to see, and to find in the taskbar.
#[cfg(windows)]
fn hide_windows(process: u32) {
    use std::ffi::c_void;
    #[link(name = "user32")]
    unsafe extern "system" {
        fn EnumWindows(each: extern "system" fn(*mut c_void, isize) -> i32, of: isize) -> i32;
        fn GetWindowThreadProcessId(window: *mut c_void, process: *mut u32) -> u32;
        fn IsWindowVisible(window: *mut c_void) -> i32;
        fn ShowWindowAsync(window: *mut c_void, how: i32) -> i32;
    }
    extern "system" fn each(window: *mut c_void, of: isize) -> i32 {
        let mut process = 0;
        // SAFETY: `window` is the one Windows is telling of; a window gone meanwhile only makes the calls fail.
        unsafe {
            GetWindowThreadProcessId(window, &mut process);
            if process as isize == of && IsWindowVisible(window) != 0 {
                ShowWindowAsync(window, 0); // SW_HIDE
            }
        }
        1
    }
    std::thread::spawn(move || {
        for _ in 0..3000 { // five minutes: they start slowly on a slow computer
            // SAFETY: `each` has the form EnumWindows asks for, and is called before it returns.
            unsafe { EnumWindows(each, process as isize) };
            std::thread::sleep(std::time::Duration::from_millis(100));
        }
    });
}

fn start(command: &Value, dir: Option<&str>, group: usize) -> Option<Link> {
    let command: Vec<String> = command.as_array()?.iter().filter_map(|v| v.as_str().map(str::to_owned)).collect();
    let (program, args) = command.split_first()?;
    let mut cmd = Command::new(program);
    // Memory: these come first, so a setting the command gives itself wins.
    let java = std::path::Path::new(program).file_stem().is_some_and(|s| s.eq_ignore_ascii_case("java"));
    if java {
        cmd.args(JAVA_MEMORY);
    }
    cmd.args(args).stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::inherit());
    if let Some(dir) = dir {
        for settings in ["config", "defaultconfigs"] {
            set_blank_aside(&std::path::Path::new(dir).join(settings));
        }
        cmd.current_dir(dir);
    }
    // Behind the game while both start (the game waits for none of them until a world opens); world
    // generation stays there.
    #[cfg(windows)]
    std::os::windows::process::CommandExt::creation_flags(&mut cmd, 0x4000); // BELOW_NORMAL_PRIORITY_CLASS
    let helper = args.iter().any(|a| a == HELPER);
    match cmd.spawn() {
        Ok(mut child) => {
            #[cfg(windows)]
            hide_windows(child.id());
            let to = child.stdin.take()?;
            let from = BufReader::new(child.stdout.take()?);
            log(&format!("started {program} ({} arguments)", args.len()));
            Some(Link { child, to, from, ready: false, helper, group, owed: None, ahead: false, parked: None })
        }
        Err(e) => {
            log(&format!("could not start {}: {e}", command.join(" ")));
            None
        }
    }
}

impl Link {
    /// The next message from Copperbrew, passing its other output to the game's log.
    fn receive(&mut self) -> Option<Value> {
        self.next_message(false)
    }

    /// Whether another request can go to Java at once: none is owed, or its next message has come.
    fn free(&mut self) -> bool {
        if self.owed.is_some() && self.parked.is_none() {
            self.parked = self.next_message(true);
        }
        self.owed.is_none() || self.parked.is_some()
    }

    /// Whether Java has written something not read yet.
    #[cfg(windows)]
    fn written(&self) -> bool {
        use std::os::windows::io::AsRawHandle;
        #[link(name = "kernel32")]
        unsafe extern "system" {
            fn PeekNamedPipe(pipe: *mut std::ffi::c_void, buffer: *mut u8, size: u32, read: *mut u32, there: *mut u32, left: *mut u32) -> i32;
        }
        let mut there = 0;
        let null = std::ptr::null_mut();
        // SAFETY: the handle is the child's open pipe; nothing is read into a buffer.
        let ok = unsafe { PeekNamedPipe(self.from.get_ref().as_raw_handle().cast(), null, 0, null.cast(), &mut there, null.cast()) };
        !self.from.buffer().is_empty() || ok == 0 || there > 0
    }

    #[cfg(not(windows))]
    fn written(&self) -> bool {
        true
    }

    /// The next message; with `only_written`, none where Java has not written one yet.
    fn next_message(&mut self, only_written: bool) -> Option<Value> {
        let mut line = String::new();
        loop {
            line.clear();
            if only_written && !self.written() {
                return None;
            }
            if self.from.read_line(&mut line).ok()? == 0 {
                log("Copperbrew stopped");
                return None;
            }
            match line.strip_prefix(MARK) {
                Some(message) => {
                    return serde_json::from_str(message)
                        .map_err(|e| log(&format!("an answer is not JSON ({e}): {}", message.chars().take(300).collect::<String>())))
                        .ok()
                }
                None => {
                    let text = line.trim_end();
                    if !text.is_empty() {
                        eprintln!("  [copperbrew] {text}");
                    }
                }
            }
        }
    }

    fn send(&mut self, message: &Value) -> Option<()> {
        // One write: formatted straight into the pipe, each of a section's 4096 numbers is its own.
        self.write(message.to_string())
    }

    fn write(&mut self, mut line: String) -> Option<()> {
        line.push('\n');
        self.to.write_all(line.as_bytes()).ok()?;
        self.to.flush().ok()
    }

    /// Whether another thread's request is on its way here.
    fn taken(&self) -> bool {
        !self.ahead && self.owed.is_some_and(|thread| thread != std::thread::current().id())
    }

    /// The start is over: Windows takes back the memory only that needed (what is used again comes straight
    /// back), and the game's own calls are answered at full speed.
    fn rest(&self) {
        #[cfg(windows)]
        {
            use std::os::windows::io::AsRawHandle;
            #[link(name = "kernel32")]
            unsafe extern "system" {
                fn K32EmptyWorkingSet(process: *mut std::ffi::c_void) -> i32;
                fn SetPriorityClass(process: *mut std::ffi::c_void, class: u32) -> i32;
            }
            // SAFETY: the handle is this link's own child process, open as long as `child` lives.
            unsafe {
                K32EmptyWorkingSet(self.child.as_raw_handle());
                if !self.helper {
                    SetPriorityClass(self.child.as_raw_handle(), 0x20); // NORMAL_PRIORITY_CLASS: ticks wait for it
                }
            }
        }
    }

    fn wait_ready(&mut self) -> Option<()> {
        while !self.ready {
            let message = self.receive()?;
            self.ready = message["ready"].as_bool() == Some(true);
            if self.ready {
                self.rest();
            }
        }
        Some(())
    }
}

/// Sends `request` and answers Copperbrew's questions about the world until it is done.
fn call(host: &mut dyn ServerHost, request: Value) -> Option<Value> {
    call_in(host, "minecraft:overworld", request)
}

/// [`call`], about the level of `dimension`: Copperbrew's questions are answered from it.
fn call_in(host: &mut dyn ServerHost, dimension: &str, request: Value) -> Option<Value> {
    match route(&request) {
        Route::One(g) => call_group(host, dimension, g, &request),
        Route::All => {
            // Every group, answers merged: their lists (creatures, entities...) side by side. All
            // get the request first and work at once; their questions are answered in turn.
            collect_all(host, dimension, send_all(request, false))
        }
    }
}

/// A request sent to every group, as each got it, and whether it is on its way there.
type Sent = Vec<(Value, bool)>;

/// Sends every group its part of `request`; `ahead`: collected with the next tick.
fn send_all(mut request: Value, ahead: bool) -> Sent {
    // The long lists of a tick, the same for every group, are written out once.
    let mut shared = serde_json::Map::new();
    if let Some(all) = request.as_object_mut().filter(|all| all["op"] == "creatures") {
        for key in ["entities", "heightless", "changed", "unloaded", "lights", "made_block_entities"] {
            shared.extend(all.remove_entry(key));
        }
    }
    let text = Value::Object(shared).to_string();
    (0..group_count())
        .map(|g| {
            let mut request = for_group(g, &request);
            let sent = send_ahead(g, &request, &text[1..text.len() - 1], ahead);
            if !sent {
                let shared = serde_json::from_str::<serde_json::Map<String, Value>>(&text).unwrap_or_default();
                request.as_object_mut().into_iter().for_each(|all| all.extend(shared.clone()));
            }
            (request, sent)
        })
        .collect()
}

/// The groups' answers to what [`send_all`] sent, merged.
fn collect_all(host: &mut dyn ServerHost, dimension: &str, sent: Sent) -> Option<Value> {
    let mut merged: Option<Value> = None;
    for (g, (request, ahead)) in sent.iter().enumerate() {
        let waited = std::time::Instant::now();
        let answer = if *ahead { collect(host, dimension, g, request) } else { call_group(host, dimension, g, request) };
        let Some(answer) = answer else { continue };
        if *creatures::DEBUG {
            let name = group(g).map_or("", |group| &group.name);
            let own = answer["java_us"].as_u64().unwrap_or_default() / 1000;
            ASKED.with(|a| a.borrow_mut().insert(format!("[{name} {own} own]"), (1, waited.elapsed())));
        }
        merged = Some(match merged {
            None => answer,
            Some(mut all) => {
                if let (Some(all), Some(more)) = (all.as_object_mut(), answer.as_object()) {
                    for (key, value) in more {
                        match (all.get_mut(key), value) {
                            (Some(Value::Array(list)), Value::Array(extra)) => list.extend(extra.iter().cloned()),
                            (None, _) => {
                                all.insert(key.clone(), value.clone());
                            }
                            _ => {}
                        }
                    }
                }
                all
            }
        });
    }
    merged
}

/// Sends `request` to group `g` without waiting for its answer, which [`collect`] gets; false when
/// the group is in the middle of another request of this thread. `shared`: more of the request, written out already.
fn send_ahead(g: usize, request: &Value, shared: &str, ahead: bool) -> bool {
    if nested_link(g).is_some() {
        return false;
    }
    let Some(mut guard) = group(g).and_then(Group::first) else { return false };
    let Some(link) = guard.as_mut().filter(|link| link.owed.is_none()) else { return false };
    let mut request = request.clone();
    if link.wait_ready().is_none() {
        return false;
    }
    strip_sent(g, &mut request);
    let mut text = request.to_string();
    if !shared.is_empty() {
        text.pop();
        text += &format!(",{shared}}}");
    }
    if link.write(text).is_none() {
        return false;
    }
    link.owed = Some(std::thread::current().id());
    link.ahead = ahead;
    true
}

/// The answer to what [`send_ahead`] sent.
fn collect(host: &mut dyn ServerHost, dimension: &str, g: usize, request: &Value) -> Option<Value> {
    let answer = {
        let mut guard = group(g)?.first()?;
        let link = guard.as_mut()?;
        link.owed = None;
        let late = std::mem::replace(&mut link.ahead, false);
        let mut answer = serve(link, Some(&mut ServerBlocks(&mut *host, dimension)), request)?;
        if late {
            keep_unmoved(host, request, &mut answer);
        }
        answer
    };
    delivered(host, answer)
}

/// [`call_in`] on one group.
fn call_group(host: &mut dyn ServerHost, dimension: &str, g: usize, request: &Value) -> Option<Value> {
    let mut request = request.clone();
    strip_sent(g, &mut request);
    let request = &request;
    let answer = match nested_link(g) {
        Some(link) => exchange(link, Some(&mut ServerBlocks(&mut *host, dimension)), request)?,
        None => {
            let mut guard = group(g)?.first()?;
            let link = guard.as_mut()?;
            link.wait_ready()?;
            exchange(link, Some(&mut ServerBlocks(&mut *host, dimension)), request)?
        }
    };
    delivered(host, answer)
}

/// What the mods did to players and their inventories, passed on.
fn delivered(host: &mut dyn ServerHost, answer: Value) -> Option<Value> {
    queue_inventory_writes(&answer);
    write_inventories(host);
    let mut items: Vec<Value> = std::mem::take(&mut *UNDELIVERED.lock().ok()?);
    items.extend(answer["players"].as_array().cloned().unwrap_or_default());
    deliver(host, &Value::Array(items));
    Some(answer)
}

/// A call from a block hook, answering questions from the level it was handed; what the mods did
/// to players waits for the next server tick.
fn call_level(blocks: &mut dyn Blocks, request: Value) -> Option<Value> {
    let g = match route(&request) {
        Route::One(g) => g,
        Route::All => 0,
    };
    let answer = match nested_link(g) {
        Some(link) => exchange(link, Some(blocks), &request)?,
        None => {
            let mut guard = group(g)?.first()?;
            let link = guard.as_mut()?;
            link.wait_ready()?;
            exchange(link, Some(blocks), &request)?
        }
    };
    queue_inventory_writes(&answer);
    if let Some(items) = answer["players"].as_array() {
        if let Ok(mut undelivered) = UNDELIVERED.lock() {
            undelivered.extend(items.iter().cloned());
        }
        if !items.is_empty() {
            PENDING.store(true, Ordering::Relaxed);
        }
    }
    Some(answer)
}

/// A call from the client side (a frame, input on the screen): never waits for the link, so a
/// long server-side call cannot freeze the game window; None when the link is busy.
fn call_client(request: Value) -> Option<Value> {
    let g = match route(&request) {
        Route::One(g) => g,
        Route::All => 0,
    };
    call_client_in(g, request)
}

/// `call_client` to one loader's group.
fn call_client_in(g: usize, request: Value) -> Option<Value> {
    call_client_waiting(g, request, std::time::Duration::ZERO)
}

/// A call from a callback with no level at hand, on either side: inside the request this thread is
/// serving, if it is serving one.
fn call_anywhere(g: usize, request: Value) -> Option<Value> {
    match nested_link(g) {
        Some(link) => exchange(link, None, &request),
        None => call_client_waiting(g, request, std::time::Duration::from_secs(1)),
    }
}

/// `call_client_in`, waiting up to `wait` for the link when the server side is using it.
fn call_client_waiting(g: usize, request: Value, wait: std::time::Duration) -> Option<Value> {
    let started = std::time::Instant::now();
    let link = &group(g)?.link;
    let mut guard = loop {
        match link.try_lock() {
            Ok(mut guard) => {
                if guard.as_mut().is_none_or(|link| !link.taken() && link.free()) {
                    break guard;
                }
                drop(guard);
                if started.elapsed() >= wait {
                    return None;
                }
                std::thread::sleep(std::time::Duration::from_millis(2));
            }
            Err(_) if started.elapsed() < wait => std::thread::sleep(std::time::Duration::from_millis(2)),
            Err(_) => return None,
        }
    };
    let link = guard.as_mut()?;
    if !link.ready {
        return None;
    }
    let answer = exchange(link, None, &request)?;
    queue_inventory_writes(&answer);
    if let Some(items) = answer["players"].as_array() {
        if let Ok(mut undelivered) = UNDELIVERED.lock() {
            undelivered.extend(items.iter().cloned());
        }
        if !items.is_empty() {
            PENDING.store(true, Ordering::Relaxed);
        }
    }
    Some(answer)
}

thread_local! {
    /// `COPPERBREW_DEBUG_CREATURES`: the questions answered since a creature tick began, by kind.
    static ASKED: std::cell::RefCell<std::collections::BTreeMap<String, (u32, std::time::Duration)>> =
        const { std::cell::RefCell::new(std::collections::BTreeMap::new()) };
    /// The link while this thread answers one of Copperbrew's questions inside `exchange`: a hook
    /// Horizon runs while answering (a neighbour's shape update after a write) sends its request
    /// on the same link, and Copperbrew serves it inside the one it is in.
    /// One per group: a hook run while group A's question is answered may call group B.
    static NESTED: std::cell::RefCell<Vec<*mut Link>> = const { std::cell::RefCell::new(Vec::new()) };
}

/// The link this thread is answering a question on, if any.
fn nested_link(g: usize) -> Option<&'static mut Link> {
    let link = NESTED.with(|nested| nested.borrow().get(g).copied().unwrap_or(std::ptr::null_mut()));
    // Safety: set only by `exchange` on this thread, around `answer_question`, while `exchange`
    // itself does not touch the link; cleared before it does again.
    unsafe { link.as_mut() }
}

/// One request and its answer; Copperbrew's questions about the world are answered from the
/// server's level when there is a server at hand, else as if nothing were there.
fn exchange(link: &mut Link, host: Option<&mut dyn Blocks>, request: &Value) -> Option<Value> {
    if link.owed.is_some() && link.parked.is_none() {
        link.parked = Some(link.receive()?);
    }
    let asked = std::time::Instant::now();
    link.send(request)?;
    // The owed request's message, not this one's. A call nested in this one must not wait for it.
    let (owed, parked) = (link.owed.take(), link.parked.take());
    let answer = serve(link, host, request);
    if *creatures::DEBUG {
        ASKED.with(|a| {
            let what = request["state"].as_str().map_or("", |s| s.split('[').next().unwrap_or(s));
            let mut a = a.borrow_mut();
            let kind = a.entry(format!("({} {what})", request["op"].as_str().unwrap_or("?"))).or_default();
            *kind = (kind.0 + 1, kind.1 + asked.elapsed());
        });
    }
    (link.owed, link.parked) = (owed, parked);
    answer
}

/// Answers Copperbrew's questions until the request sent before is done.
fn serve(link: &mut Link, mut host: Option<&mut dyn Blocks>, request: &Value) -> Option<Value> {
    loop {
        let message = match link.parked.take() {
            Some(parked) => parked,
            None => link.receive()?,
        };
        if message["done"].as_bool() == Some(true) {
            for note in message["notes"].as_array().into_iter().flatten() {
                log(&format!("  {}", note.as_str().unwrap_or_default()));
            }
            if let Some(error) = message["error"].as_str() {
                // Each error a few times only: world generation can meet the same one a hundred thousand times.
                static TOLD: Mutex<std::collections::BTreeMap<String, u32>> = Mutex::new(std::collections::BTreeMap::new());
                let times = {
                    let mut told = TOLD.lock().unwrap_or_else(|e| e.into_inner());
                    let times = told.entry(format!("{} {error}", request["op"])).or_insert(0);
                    *times += 1;
                    *times
                };
                if times <= 3 {
                    log(&format!("{} failed in Java: {error}{}", request["op"], if times == 3 { " (no longer logged)" } else { "" }));
                }
                if let Some(trace) = message["trace"].as_str().filter(|_| times <= 3) {
                    for frame in trace_lines(trace) {
                        eprintln!("    {frame}");
                    }
                }
            }
            for problem in message["problems"].as_array().into_iter().flatten() {
                log("the mods' code threw, and the call went on:");
                for frame in trace_lines(problem.as_str().unwrap_or_default()) {
                    eprintln!("    {frame}");
                }
            }
            screen_state(&message, link.group);
            return Some(message);
        }
        answer_message(link, host.as_deref_mut().map(|host| host as &mut dyn Blocks), &message)?;
    }
}

/// Answers one of Copperbrew's questions.
fn answer_message(link: &mut Link, host: Option<&mut dyn Blocks>, message: &Value) -> Option<()> {
    let answer = match host {
        Some(host) => {
            let g = link.group;
            let outer = NESTED.with(|nested| {
                let mut nested = nested.borrow_mut();
                if nested.len() <= g {
                    nested.resize(g + 1, std::ptr::null_mut());
                }
                std::mem::replace(&mut nested[g], link as *mut Link)
            });
            let asked = std::time::Instant::now();
            // A question about another dimension's world (a portal's far side), where the
            // level handed to this call is the server's.
            let elsewhere = message["dim"].as_str().map(str::to_owned).filter(|_| host.server().is_some());
            let answer = match elsewhere {
                Some(dim) => match host.server() {
                    Some(server) => {
                        if loaded_for(server, &dim, message) {
                            let answer = answer_question(&mut ServerBlocks(&mut *server, &dim), message);
                            if DEBUG_ELSEWHERE.load(Ordering::Relaxed) && message["q"].as_str() != Some("section") {
                                log(&format!("elsewhere {dim}: {message} -> {answer}"));
                            }
                            answer
                        } else {
                            json!({ "missing": true })
                        }
                    }
                    None => json!({ "ok": false }),
                },
                None => answer_question(host, message),
            };
            NESTED.with(|nested| nested.borrow_mut()[g] = outer);
            if *creatures::DEBUG {
                ASKED.with(|a| {
                    let mut a = a.borrow_mut();
                    let kind = a.entry(message["q"].as_str().unwrap_or("?").to_owned()).or_default();
                    *kind = (kind.0 + 1, kind.1 + asked.elapsed());
                });
            }
            answer
        }
        None => match message["q"].as_str() {
            Some("get") => json!({ "state": null }),
            _ => json!({ "ok": false }),
        },
    };
    link.send(&answer)
}

/// The questions Java has asked by now in a tick it runs beside Horizon's, answered: it goes on meanwhile,
/// rather than after it when the tick is collected.
fn answer_waiting(host: &mut dyn ServerHost, dimension: &str) {
    for g in 0..group_count() {
        let Some(mut guard) = group(g).and_then(|group| group.link.try_lock().ok()) else { continue };
        let Some(link) = guard.as_mut().filter(|link| link.ahead) else { continue };
        // A call to Java from within an answer is Java's own question's, not one before the owed tick.
        let owed = link.owed.take();
        while let Some(message) = link.parked.take().or_else(|| link.next_message(true)) {
            if message["done"].as_bool() == Some(true) {
                link.parked = Some(message);
                break;
            }
            if answer_message(link, Some(&mut ServerBlocks(&mut *host, dimension)), &message).is_none() {
                break;
            }
            // Questions come in rows: the next is a moment away, or not before the tick is collected.
            let answered = std::time::Instant::now();
            while !link.written() && answered.elapsed().as_micros() < 150 {
                std::hint::spin_loop();
            }
        }
        link.owed = owed;
    }
}

/// Keeps Horizon's screen in step with the Java side's, and notes waiting server-side work.
fn screen_state(answer: &Value, g: usize) {
    if let Some(pending) = answer["pending"].as_bool() {
        if pending {
            PENDING.store(true, Ordering::Relaxed);
        }
    }
    let screen = &answer["screen"];
    // A group's screen opening makes it the screen's group; another group's closed screen is not
    // news.
    match screen["open"].as_bool() {
        Some(true) => SCREEN_GROUP.store(g, Ordering::Relaxed),
        Some(false) if SCREEN_GROUP.load(Ordering::Relaxed) != g => return,
        _ => {}
    }
    if let Some(open) = screen["open"].as_bool() {
        let was = JAVA_SCREEN.swap(open, Ordering::Relaxed);
        if open != was || screen["changed"].as_bool() == Some(true) {
            SCREEN_WANTED.store(if open { SCREEN_OPEN } else { SCREEN_CLOSE }, Ordering::Relaxed);
        }
    }
}

/// The world the Java side's questions read and change: the server's overworld, or the level a
/// block hook was handed.
trait Blocks {
    fn get(&mut self, pos: [i32; 3]) -> Option<String>;
    /// The state at `pos` as Horizon's value, where the level can say: a section is read with
    /// these, naming each distinct state once.
    fn state(&mut self, _pos: [i32; 3]) -> Option<mod_api::BlockState> {
        None
    }
    /// Whether the chunk is there to be read: one still being made reads as air.
    fn there(&mut self, _chunk: [i32; 2]) -> bool {
        true
    }
    /// The name of a state `state` gave.
    fn name(&mut self, _state: mod_api::BlockState) -> Option<String> {
        None
    }
    fn set(&mut self, pos: [i32; 3], name: &str, flags: mod_api::BlockUpdateFlags) -> bool;
    /// A later update of the block (`fluid` false) or fluid `id` at `pos`; false where the level
    /// handed to this call cannot schedule.
    fn schedule(&mut self, _pos: [i32; 3], _fluid: bool, _id: &str, _delay: i32) -> bool {
        false
    }
    /// The block and sky light at `pos`, where the level handed to this call can say.
    fn light(&mut self, _pos: [i32; 3]) -> Option<(i32, i32)> {
        None
    }
    /// The first free Y above heightmap `kind` (vanilla's name, `WORLD_SURFACE_WG`) at (x, z),
    /// where the level handed to this call can say.
    fn height(&mut self, _kind: &str, _x: i32, _z: i32) -> Option<i32> {
        None
    }
    /// The 256 heights of the chunk at (x, z), where the level handed to this call keeps them.
    fn heights(&mut self, _kind: &str, _x: i32, _z: i32) -> Option<Vec<i32>> {
        None
    }
    /// The data of the block entity at `pos`, where the level handed to this call can say.
    fn block_entity(&mut self, _pos: [i32; 3]) -> Option<Value> {
        None
    }
    /// The structures with a piece at `pos` (or, without `piece`, whose whole box holds it), by id.
    fn structures(&mut self, _pos: [i32; 3], _piece: bool) -> Vec<String> {
        Vec::new()
    }
    /// Takes the block entity away without dropping what it holds.
    fn remove_block_entity(&mut self, _pos: [i32; 3]) -> bool {
        false
    }
    /// The dimension, where this is the server's level of one.
    fn dimension(&self) -> Option<&str> {
        None
    }
    /// The server, where this call has it: questions about other dimensions are answered there.
    fn server(&mut self) -> Option<&mut dyn ServerHost> {
        None
    }
}

/// The open world's level of a dimension (the second field), by Horizon's server.
struct ServerBlocks<'a>(&'a mut dyn ServerHost, &'a str);

impl Blocks for ServerBlocks<'_> {
    fn dimension(&self) -> Option<&str> {
        Some(self.1)
    }

    fn there(&mut self, chunk: [i32; 2]) -> bool {
        // Its neighbours may still be missing: what stands in it can be read all the same.
        self.0.level(self.1).and_then(|level| level.chunk_ref(self.0, chunk)).is_none_or(|c| c.loaded(self.0))
    }

    fn server(&mut self) -> Option<&mut dyn ServerHost> {
        Some(&mut *self.0)
    }

    fn block_entity(&mut self, pos: [i32; 3]) -> Option<Value> {
        let host = &mut *self.0;
        let level = host.level(self.1)?;
        let data = host.block_entity(level, pos)?.data(host)?;
        Some(creatures::json_of(&mod_api::Tag::Compound(data)))
    }

    fn structures(&mut self, pos: [i32; 3], piece: bool) -> Vec<String> {
        let host = &*self.0;
        let found = host.level(self.1).and_then(|level| level.structures_at(host, pos)).unwrap_or_default();
        found.into_iter().filter(|s| if piece { s.in_piece } else { s.in_box }).map(|s| s.structure).collect()
    }

    fn remove_block_entity(&mut self, pos: [i32; 3]) -> bool {
        let host = &mut *self.0;
        host.level(self.1).is_some_and(|level| level.remove_block_entity(host, pos))
    }

    /// The first free Y above the column's highest block that counts for `kind`, from the loaded
    /// chunk's heightmap (Horizon keeps four: the world-generation kinds read as their final ones).
    fn heights(&mut self, kind: &str, x: i32, z: i32) -> Option<Vec<i32>> {
        use mod_api::Heightmap as H;
        let map = match kind {
            "WORLD_SURFACE" | "WORLD_SURFACE_WG" => H::WorldSurface,
            "MOTION_BLOCKING" => H::MotionBlocking,
            "MOTION_BLOCKING_NO_LEAVES" => H::MotionBlockingNoLeaves,
            "OCEAN_FLOOR" | "OCEAN_FLOOR_WG" => H::OceanFloor,
            _ => return None,
        };
        let host = &mut *self.0;
        let chunk = host.level(self.1)?.chunk_ref(host, [x >> 4, z >> 4])?;
        Some(chunk.heightmap(host, map)?.iter().map(|h| *h as i32).collect())
    }

    fn get(&mut self, pos: [i32; 3]) -> Option<String> {
        if let Some(name) = parked_at(self.1, pos) {
            return Some(name);
        }
        let host = &mut *self.0;
        let level = host.level(self.1)?;
        level.block_state(host, pos).and_then(|s| host.block_state_string(s))
    }

    fn state(&mut self, pos: [i32; 3]) -> Option<mod_api::BlockState> {
        let host = &mut *self.0;
        if let Some(state) = parked_at(self.1, pos).and_then(|name| host.block_state_id(&name)) {
            return Some(state);
        }
        host.level(self.1)?.block_state(host, pos)
    }

    fn name(&mut self, state: mod_api::BlockState) -> Option<String> {
        self.0.block_state_string(state)
    }

    fn schedule(&mut self, pos: [i32; 3], fluid: bool, id: &str, delay: i32) -> bool {
        for at in [pos, TICKED.get()] {
            let ticks = self.get(at).is_some_and(|s| TICKING_BLOCKS.get().is_some_and(|t| t.contains(s.split('[').next().unwrap_or(&s))));
            let Some(level) = self.0.level(self.1).filter(|_| ticks) else { continue };
            SCHEDULING.set(Some((pos, fluid, id.to_owned(), delay)));
            level.block_tick(&mut *self.0, at);
            if SCHEDULING.take().is_none() {
                return true;
            }
        }
        false
    }

    fn light(&mut self, pos: [i32; 3]) -> Option<(i32, i32)> {
        let host = &mut *self.0;
        let level = host.level(self.1)?;
        Some((level.brightness(host, mod_api::LightLayer::Block, pos)?, level.brightness(host, mod_api::LightLayer::Sky, pos)?))
    }

    fn set(&mut self, pos: [i32; 3], name: &str, flags: mod_api::BlockUpdateFlags) -> bool {
        let host = &mut *self.0;
        let Some(level) = host.level(self.1) else {
            return false;
        };
        match host.block_state_id(name) {
            Some(state) => match written(host, self.1, level, pos, state, flags) {
                Ok(changed) => changed,
                Err(mod_api::LevelWriteError::Unavailable) => {
                    // A parked level (no player in it): the write waits until it wakes, as the
                    // far side of a portal does when the player arrives (see `write_parked`).
                    if let Ok(mut parked) = PARKED.lock() {
                        parked.push((self.1.to_owned(), pos, name.to_owned(), flags, 0));
                        PARKED_ANY.store(true, Ordering::Relaxed);
                    }
                    forget_section(self.1, pos[0] >> 4, Some(pos[1] >> 4), pos[2] >> 4);
                    true
                }
                Err(e) => {
                    log(&format!("Horizon refused to set {name}: {e:?}"));
                    false
                }
            },
            None => {
                log(&format!("Horizon does not know the block state {name}"));
                false
            }
        }
    }
}

thread_local! {
    /// A tick `ServerBlocks::schedule` wants in Horizon's queue: only a block hook is handed the
    /// queue, so a mod's block is told to tick and `tick_block` queues this instead.
    static SCHEDULING: std::cell::Cell<Option<([i32; 3], bool, String, i32)>> = const { std::cell::Cell::new(None) };
    /// A mod's block that ticked last, for a tick wanted where no mod's block stands.
    static TICKED: std::cell::Cell<[i32; 3]> = const { std::cell::Cell::new([0; 3]) };
}

/// A level a block hook was handed, writable.
struct LevelBlocks<'a>(&'a mut dyn mod_api::LevelWriteHost);

impl Blocks for LevelBlocks<'_> {
    fn light(&mut self, pos: [i32; 3]) -> Option<(i32, i32)> {
        Some((self.0.brightness(mod_api::LightLayer::Block, pos), self.0.brightness(mod_api::LightLayer::Sky, pos)))
    }

    fn get(&mut self, pos: [i32; 3]) -> Option<String> {
        let state = self.0.block_state(pos)?;
        self.0.state_string(state)
    }

    fn state(&mut self, pos: [i32; 3]) -> Option<mod_api::BlockState> {
        self.0.block_state(pos)
    }

    fn name(&mut self, state: mod_api::BlockState) -> Option<String> {
        self.0.state_string(state)
    }

    fn set(&mut self, pos: [i32; 3], name: &str, flags: mod_api::BlockUpdateFlags) -> bool {
        match self.0.block_state_id(name) {
            Some(state) => self.0.set_block(pos, state, flags),
            None => {
                log(&format!("Horizon does not know the block state {name}"));
                false
            }
        }
    }

    fn schedule(&mut self, pos: [i32; 3], fluid: bool, id: &str, delay: i32) -> bool {
        if fluid {
            return self.0.schedule_fluid_tick(pos, id, delay);
        }
        // The block's key, through its default state (a block name parses as one).
        match self.0.block_state_id(id) {
            Some(state) => self.0.schedule_block_tick(pos, state.block(), delay),
            None => false,
        }
    }
}

/// A level a block hook was handed, read only: changes are refused.
struct ReadBlocks<'a>(&'a dyn mod_api::LevelHost);

impl Blocks for ReadBlocks<'_> {
    fn light(&mut self, pos: [i32; 3]) -> Option<(i32, i32)> {
        Some((self.0.brightness(mod_api::LightLayer::Block, pos), self.0.brightness(mod_api::LightLayer::Sky, pos)))
    }

    fn get(&mut self, pos: [i32; 3]) -> Option<String> {
        let state = self.0.block_state(pos)?;
        self.0.state_string(state)
    }

    fn state(&mut self, pos: [i32; 3]) -> Option<mod_api::BlockState> {
        self.0.block_state(pos)
    }

    fn name(&mut self, state: mod_api::BlockState) -> Option<String> {
        self.0.state_string(state)
    }

    fn set(&mut self, _pos: [i32; 3], _name: &str, _flags: mod_api::BlockUpdateFlags) -> bool {
        false
    }
}

/// `COPPERBREW_DEBUG_ELSEWHERE`: each question about another dimension's world (a portal's far
/// side), but its sections, is logged with its answer.
static DEBUG_ELSEWHERE: std::sync::LazyLock<AtomicBool> =
    std::sync::LazyLock::new(|| AtomicBool::new(std::env::var_os("COPPERBREW_DEBUG_ELSEWHERE").is_some()));

/// For how many ticks somebody has been in each dimension, for those somebody is in.
static SETTLED: Mutex<std::collections::BTreeMap<String, u32>> = Mutex::new(std::collections::BTreeMap::new());

/// Whether somebody has been in `dim` for that many ticks.
fn settled(dim: &str, ticks: u32) -> bool {
    SETTLED.lock().is_ok_and(|s| s.get(dim).is_some_and(|so_far| *so_far >= ticks))
}

/// What is written before a player wakes a level, or in its first moments, may be gone again: looked after so long,
/// and no longer: a player there changes blocks too.
const UNSURE: u32 = 40;

/// [`mod_api::LevelRef::set_block`], looked after where it may not stay (see `write_parked`).
fn written(host: &mut dyn ServerHost, dim: &str, level: mod_api::LevelRef, pos: [i32; 3], state: mod_api::BlockState, flags: mod_api::BlockUpdateFlags) -> Result<bool, mod_api::LevelWriteError> {
    if settled(dim, 20) {
        return level.set_block(host, pos, state, flags);
    }
    let before = level.block_state(host, pos);
    let made = level.set_block(host, pos, state, flags);
    if let (Ok(true), Some(before), Ok(mut kept)) = (&made, before, KEPT.lock()) {
        // Written twice: what stood there first is what it goes back to.
        let first = kept.iter().position(|k| k.0 == dim && k.1 == pos).map(|i| kept.remove(i).3);
        kept.push((dim.to_owned(), pos, state, first.unwrap_or(before), flags, 0));
    }
    made
}

/// Block writes to parked levels, in order: dimension, position, state, flags, ticks waited.
static PARKED: Mutex<Vec<(String, [i32; 3], String, mod_api::BlockUpdateFlags, u32)>> = Mutex::new(Vec::new());
static PARKED_ANY: AtomicBool = AtomicBool::new(false);

/// What a mod already wrote at `pos` and Horizon has not taken yet: its code reads it as written, or a
/// portal finds no frame of its own around it and breaks.
fn parked_at(dim: &str, pos: [i32; 3]) -> Option<String> {
    if !PARKED_ANY.load(Ordering::Relaxed) {
        return None;
    }
    PARKED.lock().ok()?.iter().rev().find(|p| p.1 == pos && p.0 == dim).map(|p| p.2.clone())
}

/// The time a mod's dimension is always drawn at, if it is one whose time stands still.
fn drawn_time(dimension: &str) -> Option<i64> {
    static DRAWN: OnceLock<std::collections::HashMap<String, i64>> = OnceLock::new();
    let drawn = DRAWN.get_or_init(|| {
        let config: Value = serde_json::from_str(&CONFIG).unwrap_or_default();
        config["java_dimensions"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(|d| Some((d["id"].as_str()?.to_owned(), d["shape"]["drawn_time"].as_i64()?)))
            .collect()
    });
    drawn.get(dimension).copied()
}

/// Makes the writes kept for parked levels whose level has woken, in their order; gives up on
/// one after five minutes. `ticked`: the dimension whose tick just ended, the one Horizon surely
/// takes writes to then; `None` at the end of the server's tick, for those that do not tick.
fn write_parked(host: &mut dyn ServerHost, ticked: Option<&str>) {
    if let (None, Ok(mut settled)) = (ticked, SETTLED.lock()) {
        let there: std::collections::BTreeSet<String> = creatures::dimensions().into_iter()
            .filter(|dim| host.level(dim).and_then(|l| l.online_players(host)).is_some_and(|all| !all.is_empty()))
            .map(|dim| dim.to_string()).collect();
        settled.retain(|dim, _| there.contains(dim));
        for dim in there {
            *settled.entry(dim).or_insert(0) += 1;
        }
    }
    let waiting = PARKED.lock().map(|p| p.clone()).unwrap_or_default();
    let count = waiting.len();
    let kept = KEPT.lock().map(|mut k| std::mem::take(&mut *k)).unwrap_or_default();
    if waiting.is_empty() && kept.is_empty() {
        return;
    }
    let awake = SETTLED.lock().map(|s| s.clone()).unwrap_or_default();
    let others = |dim: &str| ticked.map_or(awake.contains_key(dim), |t| t != dim);
    let mut keep = Vec::new();
    for (dim, pos, state, before, flags, ticks) in kept {
        if others(&dim) {
            keep.push((dim, pos, state, before, flags, ticks));
            continue;
        }
        if settled(&dim, 20) && ticks % 20 == 0 {
            if let Some(level) = host.level(&dim).filter(|l| l.block_state(host, pos) == Some(before)) {
                let again = level.set_block(host, pos, state, flags);
                if *creatures::DEBUG {
                    log(&format!("debug: written again at {pos:?} in {dim} after {ticks}: {again:?}"));
                }
            }
        }
        if !settled(&dim, UNSURE) && ticks < 6000 {
            keep.push((dim, pos, state, before, flags, ticks + 1));
        }
    }
    let mut still = Vec::new();
    for (dim, pos, name, flags, waited) in waiting {
        if others(&dim) || (1..20).contains(&awake.get(&dim).copied().unwrap_or(0)) {
            still.push((dim, pos, name, flags, waited));
            continue;
        }
        let Some(state) = host.block_state_id(&name) else { continue };
        let Some(level) = host.level(&dim) else {
            if waited < 6000 {
                still.push((dim, pos, name, flags, waited + 1));
            }
            continue;
        };
        // Awake, but this chunk is not there: the write would be refused as if nothing had changed.
        let chunk = [pos[0] >> 4, pos[2] >> 4];
        if waited < 6000 && !ready(host, level, chunk) {
            if let Ok(mut wanted) = WANTED.lock() {
                if !wanted.iter().any(|(d, c)| *d == dim && *c == chunk) {
                    wanted.push((dim.clone(), chunk));
                }
            }
            still.push((dim, pos, name, flags, waited + 1));
            continue;
        }
        let made = written(host, &dim, level, pos, state, flags);
        if *creatures::DEBUG && (waited == 0 || made.is_ok()) {
            log(&format!("debug: parked {name} at {pos:?} in {dim} after {waited}: {made:?}"));
        }
        match made {
            Err(mod_api::LevelWriteError::Unavailable) if waited < 6000 => still.push((dim, pos, name, flags, waited + 1)),
            // Refused as if nothing had changed: its chunk is not ready yet.
            Ok(false) if waited < 6000 && level.block_state(host, pos) != Some(state) => still.push((dim, pos, name, flags, waited + 1)),
            Err(e) => log(&format!("a write to {dim} that waited for the level could not be made: {e:?}")),
            Ok(_) => {}
        }
    }
    if let Ok(mut k) = KEPT.lock() {
        k.extend(keep);
    }
    if let Ok(mut p) = PARKED.lock() {
        p.splice(..count, still); // what came meanwhile stands behind these
        PARKED_ANY.store(!p.is_empty(), Ordering::Relaxed);
    }
}

/// Writes to a level nobody was in: dimension, place, what was written, what it replaced, flags,
/// ticks since.
#[allow(clippy::type_complexity)]
static KEPT: Mutex<Vec<(String, [i32; 3], mod_api::BlockState, mod_api::BlockState, mod_api::BlockUpdateFlags, u32)>> = Mutex::new(Vec::new());

/// Chunks of other dimensions the mods' code asked for while they were not loaded: dimension,
/// chunk. They are loaded after the call (see `load_wanted`); the code asks again later.
static WANTED: Mutex<Vec<(String, [i32; 2])>> = Mutex::new(Vec::new());
/// Chunks the bridge holds loaded for the mods, and the server tick they are let go at.
static HELD: Mutex<Vec<(String, [i32; 2], u64)>> = Mutex::new(Vec::new());
static TICKS: AtomicU64 = AtomicU64::new(0);

/// Whether the chunk a question about another dimension reads is loaded. On Java, reading a
/// chunk loads it (generates it if new); Horizon loads one at once when it is force-loaded, but
/// not in the middle of a call (its generation may need the mods' code, which is waiting), so an
/// unloaded one is noted for `load_wanted` and the question is answered `missing`.
fn loaded_for(server: &mut dyn ServerHost, dim: &str, message: &Value) -> bool {
    let chunk = match message["q"].as_str() {
        Some("section") => position(&message["at"]).map(|at| [at[0], at[2]]),
        Some("height") => message["x"].as_i64().zip(message["z"].as_i64()).map(|(x, z)| [x as i32 >> 4, z as i32 >> 4]),
        _ => position(&message["pos"]).map(|pos| [pos[0] >> 4, pos[2] >> 4]),
    };
    let Some(chunk) = chunk else { return true };
    // A dimension the server has not opened: nothing of it can be read yet (an empty answer would
    // read as air down to the bottom of the world), so the code asks again later.
    let Some(level) = server.level(dim) else {
        static SAID: std::sync::Once = std::sync::Once::new();
        SAID.call_once(|| log(&format!("the mods asked about {dim}, which the server has not opened yet")));
        if let Ok(mut wanted) = WANTED.lock() {
            if !wanted.iter().any(|(d, _)| d == dim) {
                wanted.push((dim.to_owned(), chunk));
            }
        }
        return false;
    };
    if ready(server, level, chunk) {
        return true;
    }
    if let Ok(mut wanted) = WANTED.lock() {
        if !wanted.iter().any(|(d, c)| d == dim && *c == chunk) {
            wanted.push((dim.to_owned(), chunk));
        }
    }
    false
}

/// Ready as a chunk a player could stand in: generated to the end, its blocks writable.
fn ready(host: &dyn ServerHost, level: mod_api::LevelRef, chunk: [i32; 2]) -> bool {
    level.chunk_ref(host, chunk).is_none_or(|c| {
        c.loaded(host) && c.full_status(host).is_some_and(|s| !matches!(s, mod_api::FullChunkStatus::Inaccessible))
    })
}

/// The chunks just asked for, with two more on every side: code that looks around a place (for a
/// portal's far side) reads those next, and would be told of one more each time.
fn want_around() {
    let Ok(mut wanted) = WANTED.lock() else { return };
    for (dim, chunk) in wanted.clone() {
        for i in 0..25 {
            let near = (dim.clone(), [chunk[0] + i % 5 - 2, chunk[1] + i / 5 - 2]);
            if !wanted.contains(&near) {
                wanted.push(near);
            }
        }
    }
}

/// Opens a dimension nobody was in yet: any command that names one does.
fn open_dimension(host: &mut dyn ServerHost, dim: &str) {
    // When each was last asked for: what wants one asks once, not at every tick.
    static ASKED: Mutex<Vec<(String, u64)>> = Mutex::new(Vec::new());
    let now = now_ms();
    if let Ok(mut asked) = ASKED.lock() {
        asked.retain(|(_, at)| now.saturating_sub(*at) < 2000);
        if asked.iter().any(|(d, _)| d == dim) {
            return;
        }
        asked.push((dim.to_owned(), now));
    }
    host.commands().run_command(&format!("execute in {dim} run forceload query"));
}

/// Loads the chunks the mods asked for (force-loading them, as `/forceload` does) and lets go,
/// after 30 seconds, of those held long enough. A chunk someone else forced is left as it was.
fn load_wanted(host: &mut dyn ServerHost) {
    let now = TICKS.fetch_add(1, Ordering::Relaxed);
    let wanted = WANTED.lock().map(|mut w| std::mem::take(&mut *w)).unwrap_or_default();
    let mut held = HELD.lock().map(|h| h.clone()).unwrap_or_default();
    for (dim, chunk) in wanted {
        let Some(level) = host.level(&dim) else {
            open_dimension(host, &dim);
            continue;
        };
        let Some(c) = level.chunk_ref(host, chunk) else { continue };
        if c.set_forced(host, true) {
            held.push((dim, chunk, now + 600));
        }
    }
    held.retain(|(dim, chunk, until)| {
        if *until > now {
            return true;
        }
        if let Some(c) = host.level(dim).and_then(|l| l.chunk_ref(host, *chunk)) {
            c.set_forced(host, false);
        }
        false
    });
    if let Ok(mut h) = HELD.lock() {
        *h = held;
    }
}

/// The light of a box of 8 blocks, one character each (block light * 16 + sky light), x fastest, then z.
fn light_box(blocks: &mut dyn Blocks, [x, y, z]: [i32; 3]) -> Option<String> {
    (0..512).map(|i| blocks.light([x + (i & 7), y + (i >> 6), z + (i >> 3 & 7)]).and_then(|(block, sky)| char::from_u32(0x100 + (block * 16 + sky) as u32))).collect()
}

/// The boxes of light the front ends want refreshed (`light_wanted`), as they are now.
fn lights(host: &mut dyn ServerHost, wanted: Vec<Value>) -> Vec<Value> {
    let mut seen = std::collections::HashSet::new();
    let mut out = Vec::new();
    for mut one in wanted {
        let (Some(dimension), [Some(x), Some(y), Some(z)]) = (one[0].as_str().map(str::to_owned), [1, 2, 3].map(|i| one[i].as_i64())) else { continue };
        let [x, y, z] = [x as i32, y as i32, z as i32];
        if !seen.insert((dimension.clone(), x, y, z)) {
            continue;
        }
        let light = light_box(&mut ServerBlocks(&mut *host, &dimension), [x * 8, y * 8, z * 8]).unwrap_or_default();
        if let Some(one) = one.as_array_mut() {
            one.push(json!(light));
        }
        out.push(one);
    }
    out
}

fn answer_question(blocks: &mut dyn Blocks, message: &Value) -> Value {
    if message["q"].as_str() == Some("section") {
        return section(blocks, &message["at"], message["have"].as_str());
    }
    if message["q"].as_str() == Some("light") {
        let light = position(&message["box"]).and_then(|corner| light_box(blocks, corner));
        return light.map_or_else(|| json!({}), |light| json!({ "light": light }));
    }
    if message["q"].as_str() == Some("height") {
        let (x, z) = (message["x"].as_i64().unwrap_or(0) as i32, message["z"].as_i64().unwrap_or(0) as i32);
        let kind = message["kind"].as_str().unwrap_or_default();
        // The whole chunk's where they are at hand: code asking for one asks for its neighbours next.
        return match blocks.heights(kind, x, z) {
            Some(all) => json!({ "all": all }),
            None => {
                let y = blocks.height(kind, x, z);
                if let (None, Some(dimension)) = (y, blocks.dimension()) {
                    creatures::heightless(dimension, [x >> 4, z >> 4]);
                }
                json!({ "y": y })
            }
        };
    }
    let Some(pos) = position(&message["pos"]) else {
        return json!({});
    };
    match message["q"].as_str() {
        Some("get") => json!({ "state": blocks.get(pos) }),
        Some("block_entity") => json!({ "nbt": blocks.block_entity(pos) }),
        Some("storage") => storage(blocks, pos, message),
        Some("remove_block_entity") => json!({ "ok": blocks.remove_block_entity(pos) }),
        Some("structures") => json!({ "ids": blocks.structures(pos, message["piece"].as_bool().unwrap_or(true)) }),
        Some("tick") => {
            let id = message["id"].as_str().unwrap_or_default();
            let delay = message["delay"].as_i64().unwrap_or(1) as i32;
            let ok = blocks.schedule(pos, message["kind"].as_str() == Some("fluid"), id, delay);
            json!({ "ok": ok })
        }
        Some("set") => {
            let name = message["state"].as_str().unwrap_or_default();
            json!({ "ok": blocks.set(pos, name, flags(&message["flags"])) })
        }
        other => {
            log(&format!("unknown question {other:?}"));
            json!({})
        }
    }
}

/// Another engine's storage at `pos`, for the one that asks: its owner does the `moves` with its mods' own
/// code and says what it holds then (Java's `Storages`). The owner may be in the middle of its tick, which
/// serves this inside its next question.
fn storage(blocks: &mut dyn Blocks, pos: [i32; 3], message: &Value) -> Value {
    let Some(state) = blocks.get(pos) else { return json!({ "none": true }) };
    let id = state.split('[').next().unwrap_or(&state);
    let Some(g) = owner(id).filter(|_| BRIDGED.get().is_some_and(|b| b.contains(id))) else {
        return json!({ "none": true });
    };
    let Some(dimension) = blocks.dimension().map(str::to_owned) else { return json!({ "busy": true }) };
    let Some(server) = blocks.server() else { return json!({ "busy": true }) };
    let mut request = json!({ "op": "storage", "dim": dimension, "pos": pos, "state": state });
    for part in ["side", "moves", "fits"] {
        if !message[part].is_null() {
            request[part] = message[part].clone();
        }
    }
    let Some(answer) = call_group(server, &dimension, g, &request) else { return json!({ "busy": true }) };
    let mut out = json!({});
    for part in ["none", "slots", "limits", "room", "left", "taken"] {
        if !answer[part].is_null() {
            out[part] = answer[part].clone();
        }
    }
    out
}

/// Sections of the server's levels as answered, by dimension and place: seven front ends ask for
/// the same ones. One is dropped when a block in it changes (`forget_section`).
static SECTIONS: Mutex<std::collections::BTreeMap<(String, i32, i32, i32), Value>> = Mutex::new(std::collections::BTreeMap::new());

/// Horizon changed the section (x, y, z) of `dimension`, or, without a y, unloaded its chunk.
fn forget_section(dimension: &str, x: i32, y: Option<i32>, z: i32) {
    let Ok(mut sections) = SECTIONS.lock() else { return };
    match y {
        Some(y) => {
            sections.remove(&(dimension.to_owned(), x, z, y));
        }
        None => {
            let (first, last) = ((dimension.to_owned(), x, z, i32::MIN), (dimension.to_owned(), x, z, i32::MAX));
            let gone: Vec<_> = sections.range(first..=last).map(|(key, _)| key.clone()).collect();
            for key in gone {
                sections.remove(&key);
            }
        }
    }
}

/// A 16x16x16 section of the world (section coordinates `at`): a palette of state names and 4096
/// indices into it, x fastest, then z, then y, each a character from U+0100 on (none when the
/// palette has one state); nothing where the chunk is not there yet.
fn section(blocks: &mut dyn Blocks, at: &Value, have: Option<&str>) -> Value {
    let Some([sx, sy, sz]) = position(at) else {
        return json!({});
    };
    let key = blocks.dimension().map(|d| (d.to_owned(), sx, sz, sy));
    if let Some(known) = key.as_ref().and_then(|key| SECTIONS.lock().ok()?.get(key).cloned()) {
        return known;
    }
    if !blocks.there([sx, sz]) {
        return json!({});
    }
    let mut palette: Vec<Option<String>> = Vec::new();
    let mut data = String::with_capacity(8192);
    // Horizon's state values where it gives them: each distinct state named once.
    let valued = blocks.state([sx * 16, sy * 16, sz * 16]).is_some();
    let mut seen: std::collections::HashMap<Option<mod_api::BlockState>, usize> = std::collections::HashMap::new();
    let mut last = None;
    let mut content = std::hash::DefaultHasher::new();
    for y in 0..16 {
        for z in 0..16 {
            for x in 0..16 {
                let pos = [sx * 16 + x, sy * 16 + y, sz * 16 + z];
                let index = if valued {
                    let state = blocks.state(pos);
                    match last {
                        Some((before, index)) if before == state => index,
                        _ => {
                            let index = *seen.entry(state).or_insert_with(|| {
                                palette.push(state.and_then(|s| blocks.name(s)));
                                palette.len() - 1
                            });
                            last = Some((state, index));
                            std::hash::Hash::hash(&(state, x, y, z), &mut content);
                            index
                        }
                    }
                } else {
                    let state = blocks.get(pos);
                    palette.iter().position(|p| *p == state).unwrap_or_else(|| {
                        palette.push(state);
                        palette.len() - 1
                    })
                };
                data.push(char::from_u32(0x100 + index as u32).unwrap_or('\u{100}'));
            }
        }
    }
    if palette.len() == 1 {
        data.clear();
    }
    // World generation asks again for what another feature may have changed: most often none did.
    if key.is_none() && valued {
        let hash = std::hash::Hasher::finish(&content).to_string();
        return if have == Some(&hash) { json!({ "same": true }) } else { json!({ "palette": palette, "data": data, "hash": hash }) };
    }
    let answer = json!({ "palette": palette, "data": data });
    if let (Some(key), true, Ok(mut sections)) = (key, valued, SECTIONS.lock()) {
        // Only a bound: a player's view holds a few thousand.
        if sections.len() > 4096 {
            sections.clear();
        }
        sections.insert(key, answer.clone());
    }
    answer
}

fn position(value: &Value) -> Option<[i32; 3]> {
    let a = value.as_array()?;
    Some([a.first()?.as_i64()? as i32, a.get(1)?.as_i64()? as i32, a.get(2)?.as_i64()? as i32])
}

/// Minecraft's `Block.UPDATE_*` bits, as `Level.setBlock` takes them.
fn flags(value: &Value) -> mod_api::BlockUpdateFlags {
    use mod_api::BlockUpdateFlags as F;
    let bits = value.as_i64().unwrap_or(3);
    [F::NEIGHBORS, F::CLIENTS, F::INVISIBLE, F::KNOWN_SHAPE, F::SUPPRESS_DROPS, F::MOVE_BY_PISTON,
     F::SKIP_SHAPE_UPDATE_ON_WIRE, F::SKIP_BLOCK_ENTITY_SIDE_EFFECTS, F::SKIP_ON_PLACE]
        .into_iter()
        .filter(|f| bits & i64::from(f.bits()) != 0)
        .fold(F::NONE, |all, f| all | f)
}

/// A Minecraft UUID as Java writes it.
fn uuid_string(uuid: u128) -> String {
    let h = format!("{uuid:032x}");
    format!("{}-{}-{}-{}-{}", &h[0..8], &h[8..12], &h[12..16], &h[16..20], &h[20..32])
}

fn parse_uuid(text: &str) -> Option<u128> {
    u128::from_str_radix(&text.replace('-', ""), 16).ok()
}

/// What the mods' code needs to know of a player: Copperbrew keeps one stand-in per player.
/// The dimension `player` is in: the level whose online players include them (the Overworld if
/// none does, as while changing dimension).
fn player_dimension(host: &dyn ServerHost, player: PlayerRef) -> String {
    let uuid = uuid_string(player.uuid());
    for dimension in creatures::dimensions() {
        let here = host.level(dimension).and_then(|level| level.online_players(host)).unwrap_or_default();
        if here.iter().any(|p| uuid_string(p.uuid()) == uuid) {
            return dimension.clone();
        }
    }
    "minecraft:overworld".to_owned()
}

/// A Java stack trace cut short: its first 12 lines, and each cause with the 6 lines after it.
fn trace_lines(trace: &str) -> Vec<&str> {
    let lines: Vec<&str> = trace.lines().collect();
    let mut keep: Vec<bool> = (0..lines.len()).map(|i| i < 12).collect();
    for (i, line) in lines.iter().enumerate() {
        if line.trim_start().starts_with("Caused by") {
            for k in keep.iter_mut().skip(i).take(7) {
                *k = true;
            }
        }
    }
    lines.into_iter().zip(keep).filter(|(_, k)| *k).map(|(l, _)| l).collect()
}

fn player_json(host: &dyn ServerHost, player: PlayerRef) -> Value {
    let uuid = uuid_string(player.uuid());
    let mut out = json!({
        "uuid": uuid,
        "id": player.entity().id(),
        "body": player.entity().body_yaw(host),
        "name": player.name(host),
        "pos": player.entity().position(host),
        "sneaking": player.entity().is_shift_key_down(host).unwrap_or(false),
        "windowed": player.entity().level(host).and_then(|l| l.dimension().id(host)).zip(player.entity().position(host))
            .is_some_and(|(dimension, feet)| portals::windowed(&dimension, feet)),
        "creative": player.is_creative(host).unwrap_or(false),
        "spectator": player.is_spectator(host).unwrap_or(false),
        "selected": player.selected_slot(host),
        "look": player.entity().rotation(host),
        "health": mod_api::LivingRef::new(player.entity()).health(host),
        "max_health": mod_api::LivingRef::new(player.entity()).max_health(host),
        "food": player.food(host).map(|f| json!([f.level, f.saturation])),
        "effects": mod_api::LivingRef::new(player.entity()).effects(host).map(|all| all.iter().map(|e| json!([e.id.id(host), e.duration, e.amplifier, e.ambient, e.visible, e.show_icon])).collect::<Vec<_>>()),
        "xp": player.experience(host).map(|x| json!({ "level": x.level, "progress": x.progress, "total": x.total })),
    });
    if let Some((inventory, hash)) = inventory(host, player, &uuid) {
        out["inventory"] = inventory;
        out["inventory_hash"] = json!(hash.to_string());
    }
    out
}

/// What each group last had of each player's inventory (a hash of its slots, by group and
/// player): the inventory goes to a group again only when Horizon's differs ([`strip_sent`]).
static SENT_INVENTORY: Mutex<Option<std::collections::HashMap<(usize, String), String>>> = Mutex::new(None);
/// `COPPERBREW_DEBUG_INVENTORY`: each inventory slot the mods change is logged.
static DEBUG_INVENTORY: std::sync::LazyLock<AtomicBool> =
    std::sync::LazyLock::new(|| AtomicBool::new(std::env::var_os("COPPERBREW_DEBUG_INVENTORY").is_some()));
/// Slots the mods changed (player, slot, SNBT or none), waiting for a host that can write them.
static INVENTORY_WRITES: Mutex<Vec<(String, u32, Option<String>)>> = Mutex::new(Vec::new());

/// The player's inventory slots and their hash; none while changes from Java wait to be written,
/// so Horizon's older slots never undo them.
fn inventory(host: &dyn ServerHost, player: PlayerRef, uuid: &str) -> Option<(Value, u64)> {
    if INVENTORY_WRITES.lock().ok()?.iter().any(|(u, _, _)| u == uuid) {
        return None;
    }
    let slots: Vec<(u32, String)> = player
        .inventory_slots(host)?
        .into_iter()
        .filter_map(|(slot, stack)| Some((slot, snbt(&mod_api::Tag::Compound(stack.to_nbt(host)?)))))
        .collect();
    use std::hash::{Hash, Hasher};
    let mut hasher = std::collections::hash_map::DefaultHasher::new();
    slots.hash(&mut hasher);
    let hash = hasher.finish();
    Some((Value::Array(slots.into_iter().map(|(slot, text)| json!([slot, text])).collect()), hash))
}

/// Takes out of a request to group `g` the players' inventories that group already has.
fn strip_sent(g: usize, request: &mut Value) {
    let Ok(mut sent) = SENT_INVENTORY.lock() else { return };
    let sent = sent.get_or_insert_with(Default::default);
    let mut strip = |player: &mut Value| {
        let (Some(uuid), Some(hash)) = (player["uuid"].as_str().map(str::to_owned), player["inventory_hash"].as_str().map(str::to_owned)) else {
            return;
        };
        if let Some(object) = player.as_object_mut() {
            object.remove("inventory_hash");
            if sent.get(&(g, uuid.clone())) == Some(&hash) {
                object.remove("inventory");
            } else {
                sent.insert((g, uuid), hash);
            }
        }
    };
    if request["player"].is_object() {
        strip(&mut request["player"]);
    }
    for player in request["players"].as_array_mut().into_iter().flatten() {
        strip(player);
    }
}

/// The inventory changes in a Java answer (`"inventories": {uuid: [[slot, snbt|null], ...]}`),
/// queued for writing.
fn queue_inventory_writes(answer: &Value) {
    let Some(players) = answer["inventories"].as_object() else { return };
    let Ok(mut writes) = INVENTORY_WRITES.lock() else { return };
    for (uuid, changes) in players {
        for change in changes.as_array().into_iter().flatten() {
            let Some(slot) = change[0].as_u64() else { continue };
            writes.push((uuid.clone(), slot as u32, change[1].as_str().map(str::to_owned)));
        }
    }
}

/// Leaves out of a late `answer` the changes to inventory slots that hold something else by now
/// than when `request` was sent (the player moved the item): the mods get the inventory anew.
fn keep_unmoved(host: &mut dyn ServerHost, request: &Value, answer: &mut Value) {
    let Some(changed) = answer["inventories"].as_object_mut() else { return };
    for (uuid, changes) in changed {
        let sent = request["players"].as_array().into_iter().flatten().find(|p| p["uuid"].as_str() == Some(uuid));
        let now = online_player(host, uuid).and_then(|player| inventory(host, player, uuid));
        let (Some(sent), Some((now, _)), Some(changes)) = (sent, now, changes.as_array_mut()) else { continue };
        let Some(sent) = sent["inventory"].as_array() else { continue };
        let holds = |slots: &[Value], slot: &Value| slots.iter().find(|s| s[0] == *slot).map(|s| s[1].clone());
        changes.retain(|change| holds(sent, &change[0]) == now.as_array().and_then(|now| holds(now, &change[0])));
    }
}

/// Writes the queued inventory changes into Horizon's players.
fn write_inventories(host: &mut dyn ServerHost) {
    let writes: Vec<(String, u32, Option<String>)> = match INVENTORY_WRITES.lock() {
        Ok(mut w) if !w.is_empty() => std::mem::take(&mut *w),
        _ => return,
    };
    for (uuid, slot, text) in writes {
        let Some(player) = online_player(host, &uuid) else { continue };
        let stack = match &text {
            Some(text) => match host.item_from_snbt(text) {
                Some(stack) => Some(stack),
                None => {
                    log(&format!("an item the mods put in slot {slot} could not be read: {text}"));
                    continue;
                }
            },
            None => None,
        };
        if DEBUG_INVENTORY.load(Ordering::Relaxed) {
            log(&format!("inventory slot {slot} <- {}", text.as_deref().unwrap_or("empty")));
        }
        if let Err(e) = player.set_inventory_slot(host, slot, stack) {
            log(&format!("inventory slot {slot} not written: {e:?}"));
        }
    }
}

/// The online player with this UUID, in any dimension.
fn online_player(host: &dyn ServerHost, uuid: &str) -> Option<PlayerRef> {
    for dimension in creatures::dimensions() {
        let here = host.level(dimension).and_then(|level| level.online_players(host)).unwrap_or_default();
        if let Some(p) = here.into_iter().find(|p| uuid_string(p.uuid()) == uuid) {
            return Some(p);
        }
    }
    None
}

/// An NBT value as SNBT, as Minecraft writes it.
fn snbt(tag: &mod_api::Tag) -> String {
    use mod_api::Tag;
    fn quote(s: &str) -> String {
        let mut out = String::with_capacity(s.len() + 2);
        out.push('"');
        for c in s.chars() {
            match c {
                '"' => out.push_str("\\\""),
                '\\' => out.push_str("\\\\"),
                '\n' => out.push_str("\\n"),
                c => out.push(c),
            }
        }
        out.push('"');
        out
    }
    match tag {
        Tag::End => String::new(),
        Tag::Byte(v) => format!("{v}b"),
        Tag::Short(v) => format!("{v}s"),
        Tag::Int(v) => v.to_string(),
        Tag::Long(v) => format!("{v}L"),
        Tag::Float(bits) => format!("{:?}f", f32::from_bits(*bits)),
        Tag::Double(bits) => format!("{:?}d", f64::from_bits(*bits)),
        Tag::ByteArray(v) => format!("[B;{}]", v.iter().map(|b| format!("{}b", *b as i8)).collect::<Vec<_>>().join(",")),
        Tag::String(s) => quote(&s.to_string_lossy()),
        Tag::List(items) => format!("[{}]", items.iter().map(snbt).collect::<Vec<_>>().join(",")),
        Tag::Compound(map) => format!(
            "{{{}}}",
            map.iter().map(|(k, v)| format!("{}:{}", quote(&k.to_string_lossy()), snbt(v))).collect::<Vec<_>>().join(",")
        ),
        Tag::IntArray(v) => format!("[I;{}]", v.iter().map(i32::to_string).collect::<Vec<_>>().join(",")),
        Tag::LongArray(v) => format!("[L;{}]", v.iter().map(|l| format!("{l}L")).collect::<Vec<_>>().join(",")),
    }
}


/// A text from Copperbrew: `{"translate","with"}` or `{"text"}`, then `"extra"`. Horizon
/// translates it with the mods' language files, which their jar layers bring.
fn text(value: &Value) -> Text {
    let mut out = match value["translate"].as_str() {
        Some(key) => Text::translate(key, value["with"].as_array().into_iter().flatten().map(text).collect()),
        None => Text::literal(value["text"].as_str().unwrap_or_default()),
    };
    let flag = |key: &str| value[key].as_bool().filter(|b| *b);
    if value["color"].is_string() || ["bold", "italic", "underlined", "strikethrough", "obfuscated"].iter().any(|k| flag(k).is_some()) {
        let mut style = TextStyle::default();
        style.color = value["color"].as_str().map(str::to_owned);
        style.bold = flag("bold");
        style.italic = flag("italic");
        style.underlined = flag("underlined");
        style.strikethrough = flag("strikethrough");
        style.obfuscated = flag("obfuscated");
        out = out.with_style(style);
    }
    for child in value["extra"].as_array().into_iter().flatten() {
        out = out.append(text(child));
    }
    out
}

/// A GUI sprite's key in Horizon's atlas: `minecraft:widget/button` is `gui/sprites/widget/button`,
/// `mymod:x` is `mymod:gui/sprites/x`.
fn sprite_key(id: &str) -> String {
    match id.split_once(':') {
        Some(("minecraft", path)) => format!("gui/sprites/{path}"),
        Some((ns, path)) => format!("{ns}:gui/sprites/{path}"),
        None => format!("gui/sprites/{id}"),
    }
}

fn num(v: &Value) -> f32 {
    v.as_f64().unwrap_or(0.0) as f32
}

fn int(v: &Value) -> i32 {
    v.as_f64().unwrap_or(0.0).round() as i32
}

fn argb(v: &Value) -> u32 {
    v.as_i64().unwrap_or(-1) as u32
}

/// The turn, stretch and turn that take a unit square's sides to these two (a singular value
/// decomposition): the turns, the last to apply first, and the stretch.
fn slanted(across: [f32; 2], down: [f32; 2]) -> ([f32; 2], [f32; 2]) {
    let (e, f) = ((across[0] + down[1]) / 2.0, (across[0] - down[1]) / 2.0);
    let (g, h) = ((across[1] + down[0]) / 2.0, (across[1] - down[0]) / 2.0);
    let (q, r) = (e.hypot(h), f.hypot(g));
    let (a, b) = (g.atan2(f), h.atan2(e));
    ([(b + a) / 2.0, (b - a) / 2.0], [q + r, q - r])
}

#[cfg(test)]
#[test]
fn slants() {
    for (across, down) in [([3.0, 1.0], [-2.0, 5.0]), ([1.0, 0.0], [0.0, 1.0]), ([4.0, -7.0], [6.0, 2.0])] {
        let ([turn, back], [w, h]) = slanted(across, down);
        let put = |x: f32, y: f32| {
            let (x, y) = ((x * back.cos() - y * back.sin()) * w, (x * back.sin() + y * back.cos()) * h);
            [x * turn.cos() - y * turn.sin(), x * turn.sin() + y * turn.cos()]
        };
        for (is, was) in [(put(1.0, 0.0), across), (put(0.0, 1.0), down)] {
            assert!((is[0] - was[0]).abs() + (is[1] - was[1]).abs() < 1e-4, "{is:?} {was:?}");
        }
    }
}

/// Draws a frame of the mods' screen: the ops `BridgeGraphics.java` recorded, through Horizon's
/// GUI drawing (vanilla's).
fn replay(host: &dyn ClientHost, draw: &mut dyn DrawContext, ops: &[Value]) {
    let mut batch: Vec<GuiDraw> = Vec::new();
    let flush = |draw: &mut dyn DrawContext, batch: &mut Vec<GuiDraw>| {
        if !batch.is_empty() {
            if let Err(e) = draw.gui_paint(batch) {
                log(&format!("Horizon refused a frame part: {e:?}"));
            }
            batch.clear();
        }
    };
    for op in ops {
        let r = &op["r"];
        let posed = op["pose"].as_array().map(|p| {
            vec![PoseOp::Translate(num(&p[2]), num(&p[3])), PoseOp::Scale(num(&p[0]), num(&p[1]))]
        }).or_else(|| op["sides"].as_array().map(|s| {
            let ([turn, back], [w, h]) = slanted([num(&s[2]), num(&s[3])], [num(&s[4]), num(&s[5])]);
            vec![PoseOp::Translate(num(&s[0]), num(&s[1])), PoseOp::Rotate(turn), PoseOp::Scale(w, h), PoseOp::Rotate(back)]
        }));
        let item = match op["o"].as_str().unwrap_or_default() {
            "fill" => Some(GuiDraw::Fill { x0: int(&r[0]), y0: int(&r[1]), x1: int(&r[2]), y1: int(&r[3]), color: argb(&op["c"]) }),
            "grad" => Some(GuiDraw::FillGradient {
                x0: int(&r[0]), y0: int(&r[1]), x1: int(&r[2]), y1: int(&r[3]), top: argb(&op["t"]), bottom: argb(&op["b"]),
            }),
            "text" => {
                let t = &op["t"];
                let empty = t["text"].as_str() == Some("") && t["extra"].as_array().is_none_or(|e| e.is_empty()) && t["translate"].is_null();
                (!empty).then(|| GuiDraw::Text {
                    text: text(t), x: int(&op["at"][0]), y: int(&op["at"][1]), color: argb(&op["c"]), shadow: op["sh"].as_bool().unwrap_or(true),
                })
            }
            "region" => {
                let g = &op["reg"];
                Some(GuiDraw::Sprite {
                    sprite: Cow::Owned(op["n"].as_str().unwrap_or_default().to_owned()),
                    x: int(&r[0]), y: int(&r[1]), w: int(&r[2]), h: int(&r[3]),
                    region: Some([int(&g[0]), int(&g[1]), int(&g[2]), int(&g[3])]),
                    color: argb(&op["c"]), blend: Blend::Textured,
                })
            }
            "blit" => Some(GuiDraw::Blit {
                texture: Cow::Owned(op["tex"].as_str().unwrap_or_default().to_owned()),
                blend: Blend::Textured,
                x: int(&r[0]), y: int(&r[1]), w: int(&r[2]), h: int(&r[3]),
                uv: [num(&op["uv"][0]), num(&op["uv"][1])],
                src: [int(&op["src"][0]), int(&op["src"][1])],
                tex: [int(&op["size"][0]), int(&op["size"][1])],
                color: argb(&op["c"]),
            }),
            "sprite" => {
                flush(draw, &mut batch);
                draw.gui_nine_slice(&sprite_key(op["n"].as_str().unwrap_or_default()), [num(&r[0]), num(&r[1]), num(&r[2]), num(&r[3])], argb(&op["c"]));
                None
            }
            "clip" => {
                flush(draw, &mut batch);
                let _ = draw.push_clip([num(&r[0]), num(&r[1]), num(&r[2]) - num(&r[0]), num(&r[3]) - num(&r[1])]);
                None
            }
            "unclip" => {
                flush(draw, &mut batch);
                let _ = draw.pop_clip();
                None
            }
            "item" => {
                flush(draw, &mut batch);
                let at = [num(&op["at"][0]), num(&op["at"][1])];
                // A stack with data of its own draws whole (its model may read that data).
                let whole = op["stack"].as_str().and_then(|text| host.item_from_snbt(text)).is_some_and(|stack| draw.item_stack(&stack, at, 16.0));
                if !whole {
                    if let Some(key) = op["id"].as_str().and_then(|id| mod_api::Identifier::parse(id).ok()).and_then(|id| host.item_key(&id)) {
                        draw.item(key, at, 16.0);
                    }
                }
                None
            }
            "tip" => {
                flush(draw, &mut batch);
                let lines: Vec<Text> = op["lines"].as_array().into_iter().flatten().map(text).collect();
                let _ = draw.gui_tooltip(&lines, [num(&op["at"][0]), num(&op["at"][1])]);
                None
            }
            "blur" => {
                flush(draw, &mut batch);
                draw.blur_behind();
                None
            }
            _ => None,
        };
        if let Some(item) = item {
            match posed {
                Some(pose) => {
                    batch.push(GuiDraw::Push(pose));
                    batch.push(item);
                    batch.push(GuiDraw::Pop);
                }
                None => batch.push(item),
            }
        }
    }
    flush(draw, &mut batch);
}

fn sound_source(name: &str) -> SoundSource {
    match name {
        "music" => SoundSource::Music,
        "record" => SoundSource::Records,
        "weather" => SoundSource::Weather,
        "block" => SoundSource::Blocks,
        "hostile" => SoundSource::Hostile,
        "neutral" => SoundSource::Neutral,
        "player" => SoundSource::Players,
        "ambient" => SoundSource::Ambient,
        "voice" => SoundSource::Voice,
        "ui" => SoundSource::Ui,
        _ => SoundSource::Master,
    }
}

/// What the mods' code did to players during a call: messages, sounds, menus.
fn deliver(host: &mut dyn ServerHost, items: &Value) {
    for item in items.as_array().into_iter().flatten() {
        let kind = item["kind"].as_str().unwrap_or_default();
        if kind == "sound" {
            let at = &item["at"];
            let pos = [at[0].as_f64().unwrap_or(0.0), at[1].as_f64().unwrap_or(0.0), at[2].as_f64().unwrap_or(0.0)];
            if let Some(level) = host.level(item["dim"].as_str().unwrap_or("minecraft:overworld")) {
                level.play_sound(host, item["sound"].as_str().unwrap_or_default(), pos,
                    sound_source(item["source"].as_str().unwrap_or_default()),
                    item["volume"].as_f64().unwrap_or(1.0) as f32, item["pitch"].as_f64().unwrap_or(1.0) as f32);
            }
            continue;
        }
        if kind == "picture" {
            drawn::picture(item);
            continue;
        }
        if kind == "level_event" {
            // A block's break particles and sound, a door's creak: vanilla's level event.
            let at = &item["at"];
            let pos = [at[0].as_i64().unwrap_or(0) as i32, at[1].as_i64().unwrap_or(0) as i32, at[2].as_i64().unwrap_or(0) as i32];
            if let Some(level) = host.level(item["dim"].as_str().unwrap_or("minecraft:overworld")) {
                level.level_event(host, item["id"].as_i64().unwrap_or(0) as i32, pos, item["data"].as_i64().unwrap_or(0) as i32);
            }
            continue;
        }
        if kind == "particle" {
            // Particles the mods' code sent (a creature's dust, a boss's smoke), as `/particle`.
            let line = format!(
                "execute in {} run particle {} {} {} {} {} {} {} {} {} {}",
                item["dim"].as_str().unwrap_or("minecraft:overworld"),
                item["particle"].as_str().unwrap_or("minecraft:poof"),
                num(&item["at"][0]), num(&item["at"][1]), num(&item["at"][2]),
                num(&item["spread"][0]), num(&item["spread"][1]), num(&item["spread"][2]),
                num(&item["speed"]), item["count"].as_i64().unwrap_or(1),
                if item["force"].as_bool() == Some(true) { "force" } else { "normal" }
            );
            host.commands().run_command(&line);
            continue;
        }
        if kind == "entity_event" {
            // A creature's spawn smoke, teleport sparkles or death poof, shown on its body. Other
            // events mean other things to the body's vanilla template (3 would lay it down dead,
            // a mod's own numbers anything) until the creatures are drawn by their own models.
            if !matches!(item["id"].as_u64(), Some(20 | 46 | 60)) {
                continue;
            }
            if let Some(entity) = item["uuid"].as_str().and_then(parse_uuid).and_then(|u| host.entity_by_uuid(mod_api::EntityUuid(u))) {
                entity.broadcast_event(host, item["id"].as_u64().unwrap_or(0) as u8);
            }
            continue;
        }
        if matches!(kind, "item" | "entity" | "block_data") {
            // What the mods' code added to the world: an item entity (a block's drops), another
            // entity, or a vanilla block's data (a beehive's bees), with its full saved data.
            let at = &item["at"];
            let nbt = item["nbt"].as_str().unwrap_or("{}");
            let dim = item["dim"].as_str().unwrap_or("minecraft:overworld");
            let line = match kind {
                "item" | "entity" => {
                    let (x, y, z) = (at[0].as_f64().unwrap_or(0.0), at[1].as_f64().unwrap_or(0.0), at[2].as_f64().unwrap_or(0.0));
                    let kind = if kind == "item" { "minecraft:item" } else { item["type"].as_str().unwrap_or_default() };
                    match item["dim"].as_str() {
                        Some(dim) => format!("execute in {dim} run summon {kind} {x} {y} {z} {nbt}"),
                        None => format!("summon {kind} {x} {y} {z} {nbt}"),
                    }
                }
                _ => format!("execute in {dim} run data merge block {} {} {} {nbt}", at[0], at[1], at[2]),
            };
            let mut done = host.commands().run_command(&line);
            if !done && kind == "block_data" {
                // Horizon's world generation writes a block without its data (a bee nest with no
                // bees' place at all): the same block is set again with the data, strictly (no
                // neighbour updates), if the block there is still the one the mods placed.
                let pos = [at[0].as_i64().unwrap_or(0) as i32, at[1].as_i64().unwrap_or(0) as i32, at[2].as_i64().unwrap_or(0) as i32];
                let state = host.level(dim).and_then(|level| level.block_state(host, pos)).and_then(|s| host.block_state_string(s));
                if let Some(state) = state.filter(|s| s.split('[').next() == item["block"].as_str()) {
                    let [x, y, z] = pos;
                    done = host.commands().run_command(&format!("execute in {dim} run setblock {x} {y} {z} minecraft:air strict"))
                        && host.commands().run_command(&format!("execute in {dim} run setblock {x} {y} {z} {state}{nbt} strict"));
                }
            }
            if !done {
                // During world generation its chunk is not in the world yet: tried again on the
                // following ticks, for about ten seconds.
                let tries = item["tries"].as_u64().unwrap_or(0);
                if tries < 200 {
                    let mut again = item.clone();
                    again["tries"] = json!(tries + 1);
                    if let Ok(mut undelivered) = UNDELIVERED.lock() {
                        undelivered.push(again);
                    }
                } else {
                    log(&format!("Horizon could not add what the mods made: {}", line.chars().take(300).collect::<String>()));
                }
            }
            continue;
        }
        let Some(player) = item["player"].as_str().and_then(parse_uuid).and_then(|u| host.player(u)) else {
            continue;
        };
        match kind {
            "ui_sound" => {
                // A screen's click, heard by the player at their own position.
                if let (Some(pos), Some(level)) = (player.entity().position(host), host.level("minecraft:overworld")) {
                    level.play_sound(host, item["sound"].as_str().unwrap_or_default(), pos, sound_source("master"),
                        num(&item["volume"]), num(&item["pitch"]));
                }
                continue;
            }
            "teleport" => {
                let at = &item["at"];
                let pos = [at[0].as_f64().unwrap_or(0.0), at[1].as_f64().unwrap_or(0.0), at[2].as_f64().unwrap_or(0.0)];
                let rotation = item["rotation"].as_array().map(|r| [num(&r[0]), num(&r[1])]);
                let (pos, rotation) = match item["dimension"].as_str() {
                    Some(dimension) if item["through"].is_object() => see_through::arrive(host, dimension, pos, rotation, &item["through"]),
                    _ => (pos, rotation),
                };
                let moved = match item["dimension"].as_str() {
                    Some(dimension) if !host.level(dimension).and_then(|l| l.online_players(host)).is_some_and(|all| all.iter().any(|p| p.entity().id() == player.entity().id())) => player.entity().teleport_to_level(host, dimension, pos, rotation),
                    _ => player.entity().teleport_to(host, pos, rotation),
                };
                if !moved {
                    log(&format!("Horizon refused to teleport the player to {pos:?}"));
                }
                continue;
            }
            "hurt" => {
                // A mod's creature (or the mods' code) hurts the player, as its body.
                let attacker = item["attacker"].as_str().and_then(parse_uuid).and_then(|u| host.entity_by_uuid(mod_api::EntityUuid(u)));
                player.entity().hurt(host, item["type"].as_str().unwrap_or("minecraft:generic"), num(&item["amount"]), attacker, attacker);
                continue;
            }
            "vitals" => {
                // What the mods' code healed, fed or gave as an effect.
                if let Some(health) = item["health"].as_f64() {
                    mod_api::LivingRef::new(player.entity()).set_health(host, health as f32);
                }
                if let Some(food) = item["food"].as_i64() {
                    player.set_food_level(host, food as i32);
                }
                continue;
            }
            "motion" => {
                let to = &item["to"];
                player.set_velocity(host, [0, 1, 2].map(|i| to[i].as_f64().unwrap_or(0.0)));
                continue;
            }
            "advancement" => {
                let line = format!("advancement {} @s only {} {}", item["what"].as_str().unwrap_or("grant"),
                    item["id"].as_str().unwrap_or_default(), item["criterion"].as_str().unwrap_or_default());
                player.entity().run_command(host, &line, mod_api::PermissionLevel::Owners);
                continue;
            }
            "cooldown" => {
                player.set_item_cooldown(host, item["group"].as_str().unwrap_or_default(), int(&item["ticks"]));
                continue;
            }
            "effect" => {
                let Some(id) = item["id"].as_str().and_then(|id| host.effect_key(id)) else { continue };
                if item["gone"].as_bool() == Some(true) {
                    mod_api::LivingRef::new(player.entity()).remove_effect(host, id);
                } else {
                    let effect = mod_api::ActiveEffect::new(id, int(&item["duration"]), int(&item["amplifier"]),
                        item["ambient"].as_bool().unwrap_or(false), item["visible"].as_bool().unwrap_or(true), item["icon"].as_bool().unwrap_or(true));
                    mod_api::LivingRef::new(player.entity()).add_effect(host, &effect);
                }
                continue;
            }
            "xp" => {
                let command = match (item["levels"].as_i64(), item["points"].as_i64()) {
                    (Some(levels), _) => format!("xp add @s {levels} levels"),
                    (_, Some(points)) => format!("xp add @s {points} points"),
                    _ => continue,
                };
                player.entity().run_command(host, &command, mod_api::PermissionLevel::Owners);
                continue;
            }
            _ => {}
        }
        let line = text(&item["text"]);
        let shown = match kind {
            "overlay" => player.action_bar(host, line),
            _ => player.tell(host, line),
        };
        if let Err(e) = shown {
            log(&format!("could not show a message: {e:?}"));
        }
    }
}

/// A bridged block: right-clicking it with an empty hand runs its own `useWithoutItem`; bone meal
/// runs its own `isValidBonemealTarget` and `performBonemeal`.
struct Clicked;

/// A mod block that behaves differently from its template (the export compares their classes
/// and settings): its scheduled ticks, random ticks and shape updates run its own code.
struct Behaving;

/// The blocks `Behaving` is on.
/// Blocks whose own code does nothing about a changed neighbour, and those with nothing to say about their shape.
static DEAF: OnceLock<[std::collections::HashSet<String>; 2]> = OnceLock::new();

/// `of`: 0 a changed neighbour, 1 its shape.
fn deaf(of: usize, state: &str) -> bool {
    DEAF.get().is_some_and(|d| d[of].contains(state.split('[').next().unwrap_or(state)))
}

static TICKING_BLOCKS: OnceLock<std::collections::HashSet<String>> = OnceLock::new();

/// A mod's plant, where world generation scatters it: on what its own rule allowed when it was exported.
struct Rooted {
    on: std::collections::HashSet<mod_api::BlockKey>,
    /// Whether dirt is among it: then what is tagged as dirt will do, for the soil of other engines' mods.
    dirt: bool,
}

#[mod_api::horizon_part]
impl BlockPart for Rooted {
    fn may_place_on_v2(&self, context: &dyn mod_api::WorldgenHost, event: &mut mod_api::MayPlaceOnV2Event) -> Option<bool> {
        let ground = event.ground.block();
        Some(self.on.contains(&ground) || self.dirt && context.block_in_tag(ground, "minecraft:dirt") == Some(true))
    }
}

/// Block writes the mods' code made inside a hook whose level is read only, made at the end of
/// the server tick.
static DEFERRED: std::sync::Mutex<Vec<([i32; 3], String, mod_api::BlockUpdateFlags)>> = std::sync::Mutex::new(Vec::new());

/// The level of a shape update: read only, with ticks.
struct TicksBlocks<'a>(&'a mut dyn mod_api::LevelTicksHost);

impl Blocks for TicksBlocks<'_> {
    fn light(&mut self, pos: [i32; 3]) -> Option<(i32, i32)> {
        Some((self.0.brightness(mod_api::LightLayer::Block, pos), self.0.brightness(mod_api::LightLayer::Sky, pos)))
    }

    fn get(&mut self, pos: [i32; 3]) -> Option<String> {
        let state = self.0.block_state(pos)?;
        self.0.state_string(state)
    }

    fn state(&mut self, pos: [i32; 3]) -> Option<mod_api::BlockState> {
        self.0.block_state(pos)
    }

    fn name(&mut self, state: mod_api::BlockState) -> Option<String> {
        self.0.state_string(state)
    }

    /// Horizon hands this hook a level it may only read, but a mod's own `neighborChanged` writes
    /// blocks in Java (a block breaking when its support goes, a lamp turning on): the write is
    /// kept and made at the end of this server tick, through Horizon's own block writes.
    fn set(&mut self, pos: [i32; 3], name: &str, flags: mod_api::BlockUpdateFlags) -> bool {
        if let Ok(mut writes) = DEFERRED.lock() {
            writes.push((pos, name.to_owned(), flags));
        }
        true
    }

    fn schedule(&mut self, pos: [i32; 3], fluid: bool, id: &str, delay: i32) -> bool {
        if fluid {
            return self.0.schedule_fluid_tick(pos, id, delay);
        }
        match self.0.block_state_id(id) {
            Some(state) => self.0.schedule_block_tick(pos, state.block(), delay),
            None => false,
        }
    }
}

#[mod_api::horizon_part]
impl BlockPart for Behaving {
    fn tick_block(&self, level: &mut dyn mod_api::LevelWriteHost, event: &mut mod_api::TickBlockEvent) -> Flow {
        let Some(state) = level.state_string(event.state) else {
            return Flow::Continue;
        };
        if let Some((pos, fluid, id, delay)) = SCHEDULING.take() {
            LevelBlocks(level).schedule(pos, fluid, &id, delay);
            return Flow::Cancel;
        }
        creatures::block_tick(&event.dimension.key().to_string(), [event.pos.x, event.pos.y, event.pos.z], state, false);
        Flow::Cancel
    }

    fn random_tick(&self, level: &mut dyn mod_api::LevelWriteHost, event: &mut mod_api::RandomTickEvent) -> Flow {
        let Some(state) = level.state_string(event.state) else {
            return Flow::Continue;
        };
        creatures::block_tick(&event.dimension.key().to_string(), [event.pos.x, event.pos.y, event.pos.z], state, true);
        Flow::Cancel
    }

    /// A neighbour changed: the block's own `neighborChanged` runs (a waystone's half, a mod's
    /// redstone part); its writes are made at the end of the tick.
    fn neighbor_changed(&self, level: &mut dyn mod_api::LevelWriteHost, event: &mut mod_api::NeighborChangedEvent) {
        let Some(state) = level.state_string(event.state) else {
            return;
        };
        if deaf(0, &state) {
            return;
        }
        let changed = BLOCK_NAMES
            .get()
            .and_then(|names| names.iter().find(|(_, (key, _))| *key == event.changed))
            .map(|(name, _)| name.clone())
            .unwrap_or_else(|| "minecraft:air".to_owned());
        let request = json!({
            "op": "neighbor",
            "pos": [event.pos.x, event.pos.y, event.pos.z],
            "state": state,
            "changed": changed,
            "moved": event.moved,
        });
        call_level(&mut TicksBlocks(level), request);
    }

    fn update_shape(&self, level: &mut dyn mod_api::LevelTicksHost, event: &mut mod_api::UpdateShapeEvent) -> Option<mod_api::BlockState> {
        let state = level.state_string(event.state)?;
        if deaf(1, &state) {
            return Some(event.state);
        }
        let neighbour = level.state_string(event.neighbour)?;
        let request = json!({
            "op": "shape",
            "pos": [event.pos.x, event.pos.y, event.pos.z],
            "state": state,
            "direction": format!("{:?}", event.direction).to_lowercase(),
            "neighbour_pos": [event.neighbour_pos.x, event.neighbour_pos.y, event.neighbour_pos.z],
            "neighbour": neighbour,
        });
        let answer = call_level(&mut TicksBlocks(level), request)?;
        let updated = answer["state"].as_str()?;
        if updated == state {
            return Some(event.state);
        }
        level.block_state_id(updated)
    }
}

#[mod_api::horizon_part]
impl BlockPart for Clicked {
    fn is_valid_bonemeal_target(&self, level: mod_api::LevelSide, event: &mut mod_api::IsValidBonemealTargetEvent) -> Option<bool> {
        // Asked on both sides: the client predicts the click with it, as vanilla does.
        let level: &dyn mod_api::LevelHost = match level {
            mod_api::LevelSide::Server(level) => level,
            mod_api::LevelSide::Client(level) => level,
        };
        let Some(state) = level.state_string(event.state) else {
            log("bone meal: Horizon gave no name for the block's state");
            return None;
        };
        let request = json!({ "op": "bonemeal_target", "pos": [event.pos.x, event.pos.y, event.pos.z], "state": state });
        let valid = call_level(&mut ReadBlocks(level), request).and_then(|a| a["valid"].as_bool());
        log(&format!("bone meal on {state}: valid {valid:?}"));
        valid
    }

    fn is_bonemeal_success(&self, level: &mut dyn mod_api::LevelRandomHost, event: &mut mod_api::IsBonemealSuccessEvent) {
        let Some(state) = level.state_string(event.state) else {
            return;
        };
        let request = json!({ "op": "bonemeal_success", "pos": [event.pos.x, event.pos.y, event.pos.z], "state": state });
        if let Some(success) = call_level(&mut ReadBlocks(level), request).and_then(|a| a["success"].as_bool()) {
            event.success = success;
        }
    }

    fn perform_bonemeal(&self, level: &mut dyn mod_api::LevelWriteHost, event: &mut mod_api::PerformBonemealEvent) {
        let Some(state) = level.state_string(event.state) else {
            return;
        };
        let request = json!({ "op": "bonemeal", "pos": [event.pos.x, event.pos.y, event.pos.z], "state": state });
        call_level(&mut LevelBlocks(level), request);
    }

    fn use_without_item(&self, host: &mut dyn ServerHost, event: &mut UseWithoutItemEvent<'_>) -> Option<InteractionResult> {
        let player = host.player(event.click.player)?;
        let dimension = player_dimension(host, player);
        let request = json!({
            "op": "use",
            "dim": dimension,
            "pos": event.click.pos,
            "hit": event.click.hit.point,
            "face": event.click.hit.face,
            "inside": event.click.hit.inside,
            "side": if matches!(event.click.side, mod_api::LogicalSide::Client) { "client" } else { "server" },
            "state": host.block_state_string(event.state),
            "player": player_json(host, player),
        });
        let answer = call_in(host, &dimension, request)?;
        let result = interaction_result(&answer);
        used_by_main_hand(event.click.player, event.click.pos, result);
        result
    }

    /// The block's `useItemOn`: the player right-clicks it holding something (a bucket on a tank,
    /// an item on a table). The held stack is the Java player's own copy of that slot, so what the
    /// block does to it comes back as an inventory change.
    fn use_item_on(&self, host: &mut dyn ServerHost, event: &mut mod_api::UseItemOnEvent<'_>) -> Option<InteractionResult> {
        let off = matches!(event.click.hand, mod_api::client::first_person::Hand::Off);
        // Minecraft tries the off hand only when the main hand's click did nothing.
        if off && main_hand_used(event.click.player, event.click.pos) {
            return Some(InteractionResult::Pass);
        }
        let player = host.player(event.click.player)?;
        let dimension = player_dimension(host, player);
        let request = json!({
            "op": "use_item",
            "dim": dimension,
            "pos": event.click.pos,
            "hit": event.click.hit.point,
            "face": event.click.hit.face,
            "inside": event.click.hit.inside,
            "hand": if off { "off" } else { "main" },
            "side": if matches!(event.click.side, mod_api::LogicalSide::Client) { "client" } else { "server" },
            "state": host.block_state_string(event.state),
            "player": player_json(host, player),
        });
        let answer = call_in(host, &dimension, request)?;
        let result = interaction_result(&answer);
        if !off {
            used_by_main_hand(event.click.player, event.click.pos, result);
        }
        result
    }
}

/// The last block click a player's main hand used up (player, block, when): Horizon asks the off
/// hand next even then, which Minecraft does not (`MultiPlayerGameMode` stops at the first hand
/// whose click is used), so that ask is answered `Pass` without reaching the mods.
static MAIN_HAND_USED: Mutex<Option<(u128, [i32; 3], std::time::Instant)>> = Mutex::new(None);

fn used_by_main_hand(player: u128, pos: [i32; 3], result: Option<InteractionResult>) {
    let used = matches!(
        result,
        Some(InteractionResult::Success | InteractionResult::SuccessServer | InteractionResult::Consume | InteractionResult::Fail)
    );
    if let Ok(mut last) = MAIN_HAND_USED.lock() {
        *last = used.then(|| (player, pos, std::time::Instant::now()));
    }
}

fn main_hand_used(player: u128, pos: [i32; 3]) -> bool {
    let Ok(mut last) = MAIN_HAND_USED.lock() else { return false };
    let hit = last.is_some_and(|(p, at, when)| p == player && at == pos && when.elapsed() < std::time::Duration::from_millis(500));
    if hit {
        *last = None;
    }
    hit
}

/// The settings in the mods' own files, by the key each has on Copperbrew's page in Options > Mods.
static SETTINGS: OnceLock<std::collections::HashMap<String, (settings::Setting, mod_api::SettingSpec)>> = OnceLock::new();

/// A row for each setting in the mods' files, under a heading for each mod.
fn register_settings(r: &mut dyn Registrar, config: &Value) {
    let mut all = std::collections::HashMap::new();
    let mut mods = 0;
    // Each engine's game folder, and the instance's own for the first.
    let mut folders = vec![("", std::path::Path::new(config["dir"].as_str().unwrap_or(".")).join("config"))];
    for group in config["groups"].as_array().into_iter().flatten() {
        for arg in group["command"].as_array().into_iter().flatten().filter_map(Value::as_str) {
            if let Some(game) = arg.strip_prefix("-Dcopperbrew.gameDir=").or_else(|| arg.strip_prefix("-Dcopperbrew.neoforge.game=")) {
                folders.push((group["name"].as_str().unwrap_or_default(), std::path::Path::new(game).join("config")));
            }
        }
    }
    for (group, folder) in &folders {
        let mut files = Vec::new();
        settings::files(folder, &mut files);
        for file in files {
            let Some(name) = file.strip_prefix(folder).ok().and_then(|p| p.iter().next()).map(|n| std::path::Path::new(n).file_stem().unwrap_or(n)) else { continue };
            let name = name.to_string_lossy();
            let name = settings::words(name.trim_end_matches("-common").trim_end_matches("-client").trim_end_matches("-server"));
            let heading = if group.starts_with("1.") { format!("{name} ({group})") } else { name };
            mods += 1;
            for setting in settings::read(&file) {
                // FNV-1a of where it is kept: the key must be short, and the same at every start.
                let place = format!("{group}/{}/{}", file.strip_prefix(folder).unwrap_or(&file).display(), setting.path);
                let key = format!("s{:016x}", place.bytes().fold(0xcbf2_9ce4_8422_2325_u64, |h, b| (h ^ u64::from(b)).wrapping_mul(0x100_0000_01b3)));
                let label = setting.label.as_str();
                let mut spec = match &setting.kind {
                    settings::Kind::Toggle(on) => mod_api::SettingSpec::toggle(&key, label, *on),
                    settings::Kind::Choice(options, at) => mod_api::SettingSpec::choice(&key, label, options.clone(), *at),
                    settings::Kind::Range(min, max, step, now) => mod_api::SettingSpec::range(&key, label, *min, *max, *step, *now),
                };
                if !setting.tooltip.is_empty() {
                    spec = spec.tooltip(&setting.tooltip);
                }
                if r.register_setting(spec.clone()).is_ok() && r.categorize_setting(&key, &heading).is_ok() {
                    all.insert(key, (setting, spec));
                }
            }
        }
    }
    settings_screen::folders(folders.into_iter().map(|(group, folder)| (group.to_owned(), folder)).collect());
    log(&format!("{} settings from {mods} of the mods' files", all.len()));
    let _ = SETTINGS.set(all);
}

/// Horizon remembers what each row was last set to; the mods' files are what counts.
fn settle_settings(host: &dyn mod_api::ClientHost) {
    for (key, (_, spec)) in SETTINGS.get().into_iter().flatten() {
        let now = spec.store(spec.default_value());
        if let (Some(kept), Some(now)) = (host.setting(SCREEN, key), now) {
            if kept != now {
                host.set_setting(SCREEN, key, &now);
            }
        }
    }
}

/// The player changed a row: the mod's file says so from now on. Mods that watch their file follow at once.
fn save_setting(host: &mut dyn mod_api::ClientHost, key: &str) {
    let Some((setting, _)) = SETTINGS.get().and_then(|all| all.get(key)) else { return };
    let value = match &setting.kind {
        settings::Kind::Toggle(_) => host.setting_bool(key).map(|on| on.to_string()),
        settings::Kind::Choice(options, _) => host.setting_choice(key).and_then(|at| options.get(at as usize).cloned()),
        settings::Kind::Range(_, _, step, _) => host.setting_f64(key).map(|n| if *step >= 1.0 { format!("{n:.0}") } else { format!("{:?}", (n * 1e6).round() / 1e6) }),
    };
    let Some(value) = value else { return };
    match settings::write(setting, &value) {
        Ok(()) => log(&format!("{} set to {value} in {}", setting.path, setting.file.display())),
        Err(e) => log(&format!("{} not saved: {e}", setting.path)),
    }
}

/// One of the export's larger tables, in the file beside the config that `config[what]` names.
fn listed(config: &Value, what: &str) -> Option<Value> {
    let file = std::path::Path::new(config["dir"].as_str()?).join(config[what].as_str()?);
    std::fs::read_to_string(file)
        .map_err(|e| e.to_string())
        .and_then(|text| serde_json::from_str(&text).map_err(|e| e.to_string()))
        .map_err(|e| log(&format!("{what} not read: {e}")))
        .ok()
}

/// The mods' biome regions (TerraBlender's, as the export collected them), declared to Horizon:
/// each region's climate points put its biomes among vanilla's in the Overworld or the Nether.
fn declare_biome_regions(r: &mut dyn Registrar, config: &Value) {
    let Some(regions) = listed(config, "biome_regions") else { return };
    let pair = |v: &Value| (num(&v[0]), num(&v[1]));
    for region in regions.as_array().into_iter().flatten() {
        let id = region["id"].as_str().unwrap_or_default();
        let points: Vec<mod_api::BiomePoint> = region["points"]
            .as_array()
            .into_iter()
            .flatten()
            .map(|p| mod_api::BiomePoint {
                biome: p["biome"].as_str().unwrap_or_default().into(),
                temperature: pair(&p["temperature"]),
                humidity: pair(&p["humidity"]),
                continentalness: pair(&p["continentalness"]),
                erosion: pair(&p["erosion"]),
                depth: pair(&p["depth"]),
                weirdness: pair(&p["weirdness"]),
                offset: num(&p["offset"]),
            })
            .collect();
        let count = points.len();
        let declared = mod_api::BiomeRegion {
            dimension: region["dimension"].as_str().unwrap_or("minecraft:overworld").into(),
            weight: region["weight"].as_u64().unwrap_or(1).clamp(1, 1000) as u32,
            points,
        };
        // The region's id in this mod's namespace: biomesoplenty:overworld_primary becomes
        // copperbrew_bridge:biomesoplenty/overworld_primary.
        let path = id.replace(':', "/");
        match r.declare_biome_region(&path, declared) {
            Ok(_) => log(&format!("biome region {id}: {count} climate points")),
            Err(e) => log(&format!("biome region {id} refused: {e:?}")),
        }
    }
}

/// Reads every block's property names (the export's `block_properties`) and asks Horizon for each
/// block's key.
fn learn_block_names(r: &mut dyn Registrar, config: &Value) {
    let Some(properties) = listed(config, "block_properties") else { return };
    let mut names = std::collections::HashMap::new();
    for (name, props) in properties.as_object().into_iter().flatten() {
        let props = props.as_array().into_iter().flatten().filter_map(Value::as_str).map(str::to_owned).collect();
        names.insert(name.clone(), (r.block_key(name), props));
    }
    let _ = BLOCK_NAMES.set(names);
}

/// A mod's own worldgen feature (a tree, a decoration): the packer points each feature whose
/// settings use a kind of the mod's own at `copperbrew_bridge:java`, naming the feature, and
/// Copperbrew places it from the mod's own file by the mod's own code.
struct JavaFeature {
    /// A placed feature (its placement modifiers too), not a configured one.
    placed: bool,
}

impl mod_api::FeatureType for JavaFeature {
    fn place(&self, context: &mut dyn mod_api::FeatureContext, origin: [i32; 3]) -> Result<bool, mod_api::FeatureError> {
        let feature = match context.config().get("feature") {
            Some(mod_api::DatapackValue::Text(feature)) => feature.clone(),
            _ => return Ok(false),
        };
        // The mod's code draws from its own random, seeded from the one Horizon gave this
        // placement, so a world seed still decides every feature.
        let seed = context.random().next_long();
        // The dimension: Horizon names it to some features; else the mod dimension whose biomes
        // the feature's spot has (a mod dimension's biomes are its mod's own).
        let dimension = context.dimension().map(str::to_owned).or_else(|| {
            if self.placed { dimensions::dimension_of_chunk(origin[0] >> 4, origin[2] >> 4) } else { None }
        });
        let world_seed = context.seed();
        let started = std::time::Instant::now();
        let mut blocks = FeatureBlocks::new(context, origin);
        let answer = call_generation(Some(&mut blocks), &json!({
            "op": "feature", "feature": feature, "at": origin, "seed": seed, "placed": self.placed,
            "dim": dimension, "world_seed": world_seed,
        }));
        // What the mods' code did to players (an advancement...) waits for the next server tick.
        if let Some(items) = answer.as_ref().and_then(|a| a["players"].as_array()).filter(|i| !i.is_empty()) {
            if let Ok(mut undelivered) = UNDELIVERED.lock() {
                undelivered.extend(items.iter().cloned());
            }
            PENDING.store(true, Ordering::Relaxed);
        }
        // The feature's writes come back together with its answer: made here, in its order.
        if let Some(writes) = answer.as_ref().and_then(|a| a["writes"].as_array()) {
            for w in writes {
                let pos = [w[0].as_i64().unwrap_or(0) as i32, w[1].as_i64().unwrap_or(0) as i32, w[2].as_i64().unwrap_or(0) as i32];
                blocks.set(pos, w[3].as_str().unwrap_or_default(), mod_api::BlockUpdateFlags::NEIGHBORS | mod_api::BlockUpdateFlags::CLIENTS);
            }
        }
        let n = FEATURES_PLACED.fetch_add(1, Ordering::Relaxed) + 1;
        let total = FEATURE_MICROS.fetch_add(started.elapsed().as_micros() as u64, Ordering::Relaxed) + started.elapsed().as_micros() as u64;
        if let Some(a) = answer.as_ref() {
            FEATURE_JAVA_MICROS.fetch_add(a["java_us"].as_u64().unwrap_or(0), Ordering::Relaxed);
            FEATURE_ASKS.fetch_add(a["asks"].as_u64().unwrap_or(0), Ordering::Relaxed);
        }
        if *creatures::DEBUG {
            // Which features the time goes to.
            static EACH: Mutex<std::collections::BTreeMap<String, (u64, u64, u64)>> = Mutex::new(std::collections::BTreeMap::new());
            if let Ok(mut each) = EACH.lock() {
                let one = each.entry(feature).or_default();
                let of = |key: &str| answer.as_ref().and_then(|a| a[key].as_u64()).unwrap_or(0);
                *one = (one.0 + 1, one.1 + of("java_us"), one.2 + of("asks"));
                if n % 10_000 == 0 {
                    let mut most: Vec<_> = std::mem::take(&mut *each).into_iter().collect();
                    most.sort_by_key(|m| std::cmp::Reverse(m.1.1));
                    for (feature, (times, us, asks)) in most.into_iter().take(12) {
                        log(&format!("debug: feature {feature}: {times} times, {} ms in Java, {asks} questions", us / 1000));
                    }
                }
            }
        }
        if n % 1000 == 0 {
            log(&format!(
                "{n} mod features placed: {:.1} ms each on average, {:.1} ms of it in Java, {:.0} questions each",
                total as f64 / n as f64 / 1000.0,
                FEATURE_JAVA_MICROS.load(Ordering::Relaxed) as f64 / n as f64 / 1000.0,
                FEATURE_ASKS.load(Ordering::Relaxed) as f64 / n as f64,
            ));
        }
        Ok(answer.is_some_and(|a| a["placed"].as_bool() == Some(true)))
    }
}

static FEATURES_PLACED: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
static FEATURE_MICROS: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
static FEATURE_JAVA_MICROS: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
static FEATURE_ASKS: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

/// A state's name as Java writes it (`minecraft:oak_log[axis=y]`).
fn state_name(metadata: &dyn mod_api::BlockMetadata, state: mod_api::BlockState) -> Option<String> {
    let name = metadata.name(state.block()).ok()?;
    let props = &BLOCK_NAMES.get()?.get(name)?.1;
    if props.is_empty() {
        return Some(name.to_owned());
    }
    let values: Vec<String> = props
        .iter()
        .filter_map(|p| Some(format!("{p}={}", state.property(metadata, p).ok()??)))
        .collect();
    Some(format!("{name}[{}]", values.join(",")))
}

/// The state a name Java wrote stands for.
fn state_of(metadata: &dyn mod_api::BlockMetadata, name: &str) -> Option<mod_api::BlockState> {
    let (block, props) = match name.split_once('[') {
        Some((block, rest)) => (block, rest.trim_end_matches(']')),
        None => (name, ""),
    };
    let (key, _) = BLOCK_NAMES.get()?.get(block)?;
    let constraints: Vec<mod_api::StateConstraint> = props
        .split(',')
        .filter_map(|kv| kv.split_once('='))
        .map(|(k, v)| mod_api::StateConstraint::new(k, v))
        .collect();
    mod_api::BlockState::of(metadata, *key, &constraints).ok()
}

/// Vanilla's name of a heightmap kind.
fn heightmap(kind: &str) -> Option<mod_api::HeightmapType> {
    use mod_api::HeightmapType as H;
    Some(match kind {
        "WORLD_SURFACE_WG" => H::WorldSurfaceWg,
        "WORLD_SURFACE" => H::WorldSurface,
        "OCEAN_FLOOR_WG" => H::OceanFloorWg,
        "OCEAN_FLOOR" => H::OceanFloor,
        "MOTION_BLOCKING" => H::MotionBlocking,
        "MOTION_BLOCKING_NO_LEAVES" => H::MotionBlockingNoLeaves,
        _ => return None,
    })
}

/// The world a feature is generating in, as the bridge's questions see it.
///
/// Horizon answers nothing more, and gives up the feature, after one question about a place it cannot see:
/// only the 3x3 chunks about the one being made, inside the build height, are asked for.
struct FeatureBlocks<'a>(&'a mut dyn mod_api::FeatureContext, Seen, Last);

/// What the feature did last, named when Horizon gives a feature up: it says neither that it did nor why.
#[derive(Clone, Copy, Debug)]
enum Last {
    Nothing,
    Read([i32; 3]),
    Wrote([i32; 3], mod_api::BlockState),
    Height([i32; 2]),
    GivenUp,
}

/// The chunk being made, and the lowest and highest block of its level.
/// shortcut: an origin its placement moved into the next chunk counts as that one's, ask Horizon for the chunk when it tells.
#[derive(Clone, Copy)]
struct Seen {
    chunk: [i32; 2],
    low: i32,
    high: i32,
}

impl Seen {
    fn column(self, x: i32, z: i32) -> bool {
        (x >> 4).abs_diff(self.chunk[0]) <= 1 && (z >> 4).abs_diff(self.chunk[1]) <= 1
    }

    fn has(self, [x, y, z]: [i32; 3]) -> bool {
        self.column(x, z) && (self.low..=self.high).contains(&y)
    }
}

#[cfg(test)]
#[test]
fn seen_from_a_feature() {
    let seen = Seen { chunk: [0, -1], low: 0, high: 255 };
    assert!(seen.has([31, 255, -32]) && seen.has([-16, 0, 15]));
    assert!(!seen.has([32, 5, 0]) && !seen.has([0, 5, 16]) && !seen.has([0, 256, 0]) && !seen.has([0, -1, 0]));
}

impl<'a> FeatureBlocks<'a> {
    fn new(context: &'a mut dyn mod_api::FeatureContext, origin: [i32; 3]) -> Self {
        let seen = Seen { chunk: [origin[0] >> 4, origin[2] >> 4], low: context.min_y().unwrap_or(i32::MIN), high: context.max_y().unwrap_or(i32::MAX) };
        Self(context, seen, Last::Nothing)
    }
}

impl Blocks for FeatureBlocks<'_> {
    fn get(&mut self, pos: [i32; 3]) -> Option<String> {
        let state = self.state(pos)?;
        self.name(state)
    }

    fn state(&mut self, pos: [i32; 3]) -> Option<mod_api::BlockState> {
        if !self.1.has(pos) {
            return None;
        }
        let state = self.0.block(pos);
        if state.is_some() {
            self.2 = Last::Read(pos);
        } else if !matches!(self.2, Last::GivenUp) {
            eprintln!("Copperbrew bridge: Horizon gave up a feature at chunk {:?}: {pos:?} is unreadable after {:?}", self.1.chunk, self.2);
            self.2 = Last::GivenUp;
        }
        state
    }

    fn name(&mut self, state: mod_api::BlockState) -> Option<String> {
        state_name(self.0.metadata(), state)
    }

    fn set(&mut self, pos: [i32; 3], name: &str, _flags: mod_api::BlockUpdateFlags) -> bool {
        if !self.1.has(pos) {
            return false;
        }
        let Some(state) = state_of(self.0.metadata(), name) else {
            return false;
        };
        if !matches!(self.2, Last::GivenUp) {
            self.2 = Last::Wrote(pos, state);
        }
        // Features write as vanilla's do; the only flags world generation backs.
        self.0.set_block(pos, state, mod_api::BlockUpdateFlags::NEIGHBORS | mod_api::BlockUpdateFlags::CLIENTS)
    }

    /// The whole chunk's at once: a mod asks for many of its columns, and each question alone costs a round trip.
    fn heights(&mut self, kind: &str, x: i32, z: i32) -> Option<Vec<i32>> {
        if !self.1.column(x, z) || matches!(self.2, Last::GivenUp) {
            return None;
        }
        self.2 = Last::Height([x, z]);
        let kind = heightmap(kind)?;
        let [x, z] = [x & !15, z & !15];
        (0..256).map(|i| self.0.height(kind, x + i % 16, z + i / 16)).collect()
    }

    fn height(&mut self, kind: &str, x: i32, z: i32) -> Option<i32> {
        if !self.1.column(x, z) {
            return None;
        }
        if !matches!(self.2, Last::GivenUp) {
            self.2 = Last::Height([x, z]);
        }
        self.0.height(heightmap(kind)?, x, z)
    }
}

/// A bridged block item: its block's `setPlacedBy` runs in Copperbrew.
struct Placer;

#[mod_api::horizon_part]
impl ItemPart for Placer {
    fn on_block_placed_by(&self, host: &mut dyn ServerHost, event: &mut OnBlockPlacedByEvent<'_>) {
        let item = event.stack.item().id(host);
        let state = host.block_state_string(event.state);
        let dimension = event.placer.map(|p| player_dimension(host, p)).unwrap_or_else(|| "minecraft:overworld".to_owned());
        let request = json!({
            "op": "placed",
            "dim": dimension,
            "pos": event.pos,
            "state": state,
            "item": item,
            "count": event.stack.count(),
            "player": event.placer.map(|p| player_json(host, p)),
        });
        call_in(host, &dimension, request);
    }
}

/// An item with code of its own (`item_actions` in the export): each of its actions runs in
/// Copperbrew, on the player's own copy of the held stack; what it did to the stack comes back as
/// an inventory change. Its client side is not asked: Horizon guesses as for a plain item.
struct Acting {
    id: String,
    actions: std::collections::HashSet<String>,
    duration: i32,
    animation: Option<mod_api::UseAnimation>,
}

/// The item whose use the mods' code did not begin, which Horizon must not begin either.
static NOT_BEGUN: Mutex<Option<String>> = Mutex::new(None);

fn off_hand(hand: mod_api::client::first_person::Hand) -> &'static str {
    if matches!(hand, mod_api::client::first_person::Hand::Off) { "off" } else { "main" }
}

/// Runs an action of the item `player` holds in Copperbrew.
fn act(host: &mut dyn ServerHost, player: PlayerRef, id: &str, action: &str, mut request: Value) -> Option<Value> {
    let dimension = player_dimension(host, player);
    request["op"] = json!("item");
    request["action"] = json!(action);
    request["item"] = json!(id);
    request["dim"] = json!(dimension);
    request["player"] = player_json(host, player);
    request["motion"] = json!(player.entity().velocity(host));
    request["entities"] = json!(creatures::near(host, &dimension, &[player]));
    // The item's own mods run it, whatever the dimension is of.
    let answer = call_group(host, &dimension, owner(id).unwrap_or(0), &request)?;
    creatures::apply_entity_changes(host, &answer);
    Some(answer)
}

impl Acting {
    fn does(&self, action: &str) -> bool {
        self.actions.contains(action)
    }

    fn on_block(&self, host: &mut dyn ServerHost, player: u128, action: &str, place: Value) -> Option<InteractionResult> {
        let player = host.player(player)?;
        interaction_result(&act(host, player, &self.id, action, place)?)
    }

    /// An action of an item in use, by the player using it.
    fn in_use(&self, host: mod_api::HostSide<'_>, entity: Option<i32>, action: &str, left: i32) {
        let mod_api::HostSide::Server(host) = host else { return };
        if !self.does(action) {
            return;
        }
        if let Some(player) = user(host, entity) {
            let hand = mod_api::LivingRef::new(player.entity()).used_item_hand(host).map_or("main", off_hand);
            act(host, player, &self.id, action, json!({ "left": left, "hand": hand }));
        }
    }
}

/// The player whose item use a hook tells of.
fn user(host: &dyn ServerHost, entity: Option<i32>) -> Option<PlayerRef> {
    match entity {
        Some(id) => creatures::dimensions().into_iter().find_map(|dimension| {
            host.level(dimension)?.online_players(host)?.into_iter().find(|p| i64::from(p.entity().id()) == i64::from(id))
        }),
        None => host.players().acting_player(),
    }
}

#[mod_api::horizon_part]
impl ItemPart for Acting {
    fn on_item_use_first(&self, host: &mut dyn ServerHost, event: &mut mod_api::OnItemUseFirstEvent<'_>) -> Option<InteractionResult> {
        if !self.does("use_first") {
            return None;
        }
        let click = event.click;
        self.on_block(host, click.player, "use_first", json!({
            "pos": click.pos, "hit": click.hit.point, "face": click.hit.face, "inside": click.hit.inside, "hand": off_hand(click.hand),
        }))
    }

    fn use_on(&self, host: mod_api::HostSide<'_>, event: &mut mod_api::UseOnEvent<'_>) -> Option<InteractionResult> {
        let mod_api::HostSide::Server(host) = host else { return None };
        if !self.does("use_on") {
            return None;
        }
        self.on_block(host, event.player, "use_on", json!({
            "pos": event.pos, "hit": event.hit.point, "face": event.hit.face, "inside": event.hit.inside, "hand": off_hand(event.hand),
        }))
    }

    fn use_item(&self, host: mod_api::HostSide<'_>, event: &mut mod_api::UseItemEvent<'_>) -> Option<InteractionResult> {
        let mod_api::HostSide::Server(host) = host else { return None };
        if !self.does("use") {
            return None;
        }
        let player = host.player(event.player)?;
        let answer = act(host, player, &self.id, "use", json!({ "hand": off_hand(event.hand) }))?;
        let begun = answer["using"].as_bool() == Some(true);
        if let Ok(mut not_begun) = NOT_BEGUN.lock() {
            *not_begun = (!begun).then(|| self.id.clone());
        }
        // Held in use: Horizon goes on to its own use over time, counting the ticks.
        if begun { Some(InteractionResult::Pass) } else { interaction_result(&answer) }
    }

    fn use_duration(&self, _host: &dyn mod_api::Host, event: &mut mod_api::UseDurationEvent<'_>) {
        if self.duration > 0 {
            event.duration = self.duration;
        }
    }

    fn use_animation(&self, _host: &dyn mod_api::Host, event: &mut mod_api::UseAnimationEvent<'_>) {
        if let Some(animation) = self.animation {
            *event.animation = animation;
        }
    }

    fn on_use_tick(&self, host: mod_api::HostSide<'_>, event: &mut mod_api::OnUseTickEvent<'_>) {
        self.in_use(host, event.entity, "tick", event.remaining);
    }

    fn release_using(&self, host: mod_api::HostSide<'_>, event: &mut mod_api::ReleaseUsingEvent<'_>) {
        self.in_use(host, event.entity, "release", event.time_left);
    }

    fn item_interact_mob(&self, host: mod_api::HostSide<'_>, event: &mut mod_api::ItemInteractMobEvent<'_>) -> Option<InteractionResult> {
        let mod_api::HostSide::Server(host) = host else { return None };
        if !self.does("entity") {
            return None;
        }
        let player = host.players().acting_player()?;
        let answer = item_on_entity(host, player, &self.id, event.entity, "item_entity", off_hand(event.hand))?;
        interaction_result(&answer)
    }

    fn hurt_enemy(&self, host: &mut dyn ServerHost, event: &mut mod_api::HurtEnemyEvent<'_>) {
        if !self.does("hurt") {
            return;
        }
        if let Some(player) = host.players().acting_player() {
            item_on_entity(host, player, &self.id, event.entity as i32, "item_hurt", "main");
        }
    }
}

/// The held item's own code on a creature of Horizon's or a mod's: used on it, or after hitting it.
fn item_on_entity(host: &mut dyn ServerHost, player: PlayerRef, item: &str, id: i32, kind: &str, hand: &str) -> Option<Value> {
    let dimension = player_dimension(host, player);
    let request = json!({
        "op": "click", "kind": kind, "hand": hand, "dim": dimension, "item": item,
        "player": player_json(host, player), "entity": entity_json(host, id)?,
    });
    let answer = call_group(host, &dimension, owner(item).unwrap_or(0), &request)?;
    creatures::apply_entity_changes(host, &answer);
    Some(answer)
}

/// The items with code of their own and what each does.
fn register_actions(r: &mut dyn Registrar, config: &Value) {
    for (id, told) in config["item_actions"].as_object().into_iter().flatten() {
        let actions: std::collections::HashSet<String> = told["actions"].as_array().into_iter().flatten().filter_map(Value::as_str).map(str::to_owned).collect();
        let key = r.item_key(id);
        r.item_part(key, Acting {
            id: id.clone(),
            actions,
            duration: told["duration"].as_i64().unwrap_or(0) as i32,
            animation: told["animation"].as_str().and_then(use_animation),
        });
    }
}

fn use_animation(name: &str) -> Option<mod_api::UseAnimation> {
    use mod_api::UseAnimation as A;
    Some(match name {
        "none" => A::None,
        "eat" => A::Eat,
        "drink" => A::Drink,
        "block" => A::Block,
        "bow" => A::Bow,
        "trident" => A::Trident,
        "crossbow" => A::Crossbow,
        "spyglass" => A::Spyglass,
        "toot_horn" => A::TootHorn,
        "brush" => A::Brush,
        "bundle" => A::Bundle,
        "spear" => A::Spear,
        _ => return None,
    })
}

/// Item actions by id, for the hooks that are not an item's own.
fn does(id: &str, action: &str) -> bool {
    static DO: std::sync::LazyLock<std::collections::HashSet<(String, String)>> = std::sync::LazyLock::new(|| {
        let config: Value = serde_json::from_str(&CONFIG).unwrap_or_default();
        config["item_actions"].as_object().into_iter().flatten()
            .flat_map(|(id, told)| told["actions"].as_array().into_iter().flatten().filter_map(Value::as_str)
                .map(|a| (id.clone(), a.to_owned())).collect::<Vec<_>>())
            .collect()
    });
    DO.contains(&(id.to_owned(), action.to_owned()))
}

/// A block's answer to a click, as Copperbrew named it.
fn interaction_result(answer: &Value) -> Option<InteractionResult> {
    match answer["result"].as_str() {
        Some("success") => Some(InteractionResult::Success),
        Some("success_server") => Some(InteractionResult::SuccessServer),
        Some("consume") => Some(InteractionResult::Consume),
        Some("fail") => Some(InteractionResult::Fail),
        Some("pass") => Some(InteractionResult::Pass),
        Some("try_empty_hand") => Some(InteractionResult::TryWithEmptyHand),
        _ => None,
    }
}

/// A mouse button as Minecraft 26.3 numbers them (left is 1); Horizon's events count from 0.
/// Horizon's modifier bits (GLFW's: shift 1, control 2, alt 4, super 8, caps lock 16, num lock 32)
/// as Minecraft 26.3's `InputConstants` has them (a left and a right bit each: shift 3, control 192,
/// alt 768, super 3072, num lock 4096, caps lock 8192).
fn modifiers(horizon: &Value) -> u64 {
    let bits = horizon.as_u64().unwrap_or(0);
    [(1, 1), (2, 64), (4, 256), (8, 1024), (16, 8192), (32, 4096)]
        .iter()
        .filter(|(glfw, _)| bits & glfw != 0)
        .map(|(_, minecraft)| minecraft)
        .sum()
}

/// Horizon's button (GLFW's: left 0, right 1, middle 2) as Minecraft 26.3 counts them
/// (`InputConstants`: left 1, middle 2, right 3, then 4.. for the rest).
fn button(horizon: i32) -> i32 {
    match horizon {
        0 => 1,
        1 => 3,
        2 => 2,
        n => n + 1,
    }
}

/// Input on the mods' screen, passed to it; `Flow::Cancel` when the screen is the mods'.
fn input(host: &dyn ClientHost, mut request: Value) -> Flow {
    if host.mod_screen() != Some(SCREEN) {
        return Flow::Continue;
    }
    request["op"] = json!("input");
    request["screen_group"] = json!(SCREEN_GROUP.load(Ordering::Relaxed));
    if let Ok(mut queue) = INPUT.lock() {
        queue.push_back(request);
    }
    send_input();
    Flow::Cancel
}

/// The player's input on a mod's screen not yet given to the mods: while the server side uses
/// the link (a tick, world generation), it waits here, in order, instead of being lost.
static INPUT: Mutex<std::collections::VecDeque<Value>> = Mutex::new(std::collections::VecDeque::new());

/// Gives the waiting input to the mods' screen, oldest first, as far as the link is free.
fn send_input() {
    loop {
        let Some(request) = INPUT.lock().ok().and_then(|q| q.front().cloned()) else {
            return;
        };
        let started = std::time::Instant::now();
        if call_client(request.clone()).is_none() {
            return;
        }
        slow_client_call(&request, started);
        if let Ok(mut queue) = INPUT.lock() {
            queue.pop_front();
        }
    }
}

/// Logs a call from the game window that took long enough to be seen as a stutter.
fn slow_client_call(request: &Value, started: std::time::Instant) {
    let took = started.elapsed();
    if took > std::time::Duration::from_millis(100) {
        log(&format!("slow screen call: {} {} took {} ms", request["op"].as_str().unwrap_or("?"),
            request["input"].as_str().unwrap_or(""), took.as_millis()));
    }
}

/// Client ticks since the mods' screen was last ticked: a screen ticks 20 times a second, as on
/// Java, not once a frame.
static SCREEN_TICKS: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);

/// A player's click on a block or an entity, told to every loader's mods before the game acts on
/// it, until one answers it (anything but `Pass`).
fn clicked(host: &mut dyn ServerHost, player: PlayerRef, mut request: Value) -> Option<InteractionResult> {
    let dimension = player_dimension(host, player);
    request["op"] = json!("click");
    request["dim"] = json!(dimension);
    for g in 0..group_count() {
        request["player"] = player_json(host, player);
        let Some(answer) = call_group(host, &dimension, g, &request) else { continue };
        creatures::apply_entity_changes(host, &answer);
        if let Some(result) = interaction_result(&answer).filter(|r| *r != InteractionResult::Pass) {
            return Some(result);
        }
    }
    None
}

/// [`clicked`] on an entity: Horizon's, with its saved data.
fn clicked_entity(host: &mut dyn ServerHost, player: PlayerRef, id: i32, mut request: Value) -> Option<InteractionResult> {
    request["entity"] = entity_json(host, id)?;
    clicked(host, player, request)
}

/// An entity other than a player, with its saved data.
fn entity_json(host: &mut dyn ServerHost, id: i32) -> Option<Value> {
    let entity = host.entity(u32::try_from(id).ok()?)?;
    let kind = entity.kind(host)?.id(host);
    if kind == "minecraft:player" {
        return None;
    }
    let nbt = entity.nbt(host)?;
    Some(json!({ "id": id, "type": kind, "nbt": creatures::json_of(&mod_api::Tag::Compound(nbt)) }))
}

/// An entity took this tick's click. Horizon's client cannot ask it, and goes on to use the item in hand, which Java's would not.
static ENTITY_CLICKED: AtomicBool = AtomicBool::new(false);

#[derive(Default)]
struct Mod;

#[mod_api::horizon_mod]
impl Hooks for Mod {
    fn blocks(&self, _: &RegistrationContext, event: &mut mod_api::BlocksEvent<'_>) {
        event.blocks.extend(declared::all("block", declared::block));
    }

    fn items(&self, _: &RegistrationContext, event: &mut mod_api::ItemsEvent<'_>) {
        event.items.extend(declared::all("item", declared::item));
    }

    /// The mods' versions of vanilla's own data files, as horizon_pack.py collected them.
    fn add_pack_finders(&self, _host: mod_api::HostSide<'_>, event: &mut mod_api::AddPackFindersEvent<'_>) {
        let Ok(location) = mod_api::Identifier::parse("copperbrew_bridge:data/copperbrew_bridge/datapacks/vanilla_changes") else {
            return;
        };
        let mut pack = mod_api::PackRegistration::new(location, mod_api::PackType::ServerData, mod_api::Text::literal("Mods' changes to vanilla"));
        pack.always_active = true;
        // Below the player's own packs, as Java puts mods' data.
        pack.position = mod_api::PackPosition::Bottom;
        match event.packs.add_pack_finders(pack) {
            // No pack: no mod changes a vanilla file.
            Ok(()) | Err(mod_api::PackFinderError::InvalidMetadata) => {}
            Err(e) => eprintln!("Copperbrew: the mods' changes to vanilla's files are left out: {e}"),
        }
    }

    /// The client's guess at a click on a mod's block, as a Java client makes it before the
    /// server answers: the block's own `useItemOn` (then `useWithoutItem` for the main hand) run
    /// on the mods' client side. A click it uses up ends there, so the client does not go on to
    /// the item's own use (a bucket emptying into the world after the tank took its fluid).
    fn use_item_on_block(&self, _host: mod_api::HostSide<'_>, event: &mut mod_api::UseItemOnBlockEvent<'_>) -> Flow {
        if event.phase != mod_api::UsePhase::Block || !matches!(event.click.side, mod_api::LogicalSide::Client) {
            return Flow::Continue;
        }
        let off = matches!(event.click.hand, mod_api::client::first_person::Hand::Off);
        let request = json!({
            "op": "predict_use",
            "pos": event.click.pos,
            "hit": event.click.hit.point,
            "face": event.click.hit.face,
            "inside": event.click.hit.inside,
            "hand": if off { "off" } else { "main" },
        });
        for g in 0..group_count() {
            let Some(answer) = call_client_waiting(g, request.clone(), std::time::Duration::from_millis(250)) else { continue };
            if let Some(result) = answer.get("result").and_then(|_| interaction_result(&answer)) {
                if result.consumes_action() {
                    *event.cancellation_result = result;
                    return Flow::Cancel;
                }
            }
        }
        Flow::Continue
    }

    fn get_arm_pose(&self, host: &dyn ClientHost, event: &mut mod_api::GetArmPoseEvent<'_>) -> Option<mod_api::ArmPose> {
        items::pose(host, event)
    }

    fn arm_pose_transform(&self, host: &dyn ClientHost, event: &mut mod_api::ArmPoseTransformEvent<'_>) {
        items::turn(host, event);
    }

    fn ingredient(&self, _context: &dyn mod_api::DataLoadContext, event: &mut mod_api::IngredientEvent<'_>) {
        if let Some(items) = recipes::items(event.kind, event.data) {
            event.items.extend(items.iter().cloned());
        }
    }

    fn server_tick(&self, host: &mut dyn ServerHost, event: &mut ServerTickEvent<'_>) {
        if matches!(event.phase, mod_api::ServerTickPhase::ServerTickStart { .. }) {
            return;
        }
        static IDLE_CHECK: AtomicU64 = AtomicU64::new(0);
        if now_s() >= IDLE_CHECK.load(Ordering::Relaxed) + 5 {
            IDLE_CHECK.store(now_s(), Ordering::Relaxed);
            stop_idle_helpers();
        }
        ENTITY_CLICKED.store(false, Ordering::Relaxed);
        mods_folder::server_tick(host);
        creatures::server_tick(host);
        portals::server_tick(host);
        if TICKS.load(Ordering::Relaxed) % 10 == 0 {
            kinds::first_players(host);
        }
        see_through::server_tick(host);
        crafting::server_tick(host);
        load_wanted(host);
        write_parked(host, None);
        write_inventories(host);
        let adopt = ADOPT.lock().map(|mut a| std::mem::take(&mut *a)).unwrap_or_default();
        for g in 0..group_count() {
            let mine: Vec<Value> = adopt.iter().filter(|(owner, _)| *owner == g).map(|(_, v)| v.clone()).collect();
            if !mine.is_empty() {
                call_group(host, "minecraft:overworld", g, &json!({ "op": "adopt", "block_entities": mine }));
            }
        }
        let writes = DEFERRED.lock().map(|mut w| std::mem::take(&mut *w)).unwrap_or_default();
        for (pos, name, flags) in writes {
            ServerBlocks(host, "minecraft:overworld").set(pos, &name, flags);
        }
        // A tick still in Java tells of it with its answer.
        if !creatures::ahead() && PENDING.swap(false, Ordering::Relaxed) {
            call(host, json!({ "op": "tick" }));
        } else {
            // What waits for its chunk (world generation's entities and block data).
            let waiting = UNDELIVERED.lock().map(|mut u| std::mem::take(&mut *u)).unwrap_or_default();
            if !waiting.is_empty() {
                deliver(host, &Value::Array(waiting));
            }
        }
    }

    fn level_tick_pre(&self, host: mod_api::HostSide<'_>, event: &mut mod_api::LevelTickPreEvent) {
        if let mod_api::HostSide::Server(host) = host {
            if creatures::ahead() {
                let Some(dimension) = event.level.dimension().id(host) else { return };
                creatures::level_tick_pre(host, &dimension);
            }
        }
    }

    /// Each dimension's own tick just ended, with that level in place: its creatures tick.
    fn level_tick_post(&self, host: mod_api::HostSide<'_>, event: &mut mod_api::LevelTickPostEvent) {
        if let mod_api::HostSide::Server(host) = host {
            let Some(dimension) = event.level.dimension().id(host) else { return };
            creatures::level_tick(host, &dimension);
            write_parked(host, Some(&dimension));
        }
    }

    fn register_commands(&self, _: &mut dyn ServerHost, event: &mut mod_api::RegisterCommandsEvent<'_>) {
        event.commands.extend(mods_folder::COMMANDS.map(mod_api::Command::new));
        commands::register(event);
    }

    fn run_mod_command(&self, host: &mut dyn ServerHost, event: &mut mod_api::RunModCommandEvent<'_>) -> Flow {
        match mods_folder::command(host, event) {
            Flow::Continue => commands::run(host, event),
            done => done,
        }
    }

    fn player_logged_in(&self, host: &mut dyn ServerHost, event: &mut mod_api::PlayerLoggedInEvent) {
        if let Some(player) = online_player(host, &uuid_string(event.player)) {
            kinds::mark(host, player.entity(), "minecraft:player");
        }
    }

    fn entity_join_level(&self, host: &mut dyn ServerHost, event: &mut mod_api::EntityJoinLevelEvent<'_>) -> Flow {
        if let Some(entity) = host.entity(event.entity) {
            kinds::mark(host, entity, event.kind);
        }
        creatures::joined(event.dimension, event.entity, event.kind, event.loaded_from_disk);
        Flow::Continue
    }

    fn block_changed(&self, _level: &dyn mod_api::LevelHost, event: &mut mod_api::BlockChangedEvent) {
        creatures::block_changed(&event.dimension.key().to_string(), [event.pos.x, event.pos.y, event.pos.z]);
    }

    fn chunk_unload(&self, _host: &mut dyn ServerHost, event: &mut mod_api::ChunkUnloadEvent<'_>) {
        creatures::chunk_unloaded(event.dimension, event.chunk);
    }

    fn living_equipment_change(&self, host: &mut dyn ServerHost, event: &mut mod_api::LivingEquipmentChangeEvent<'_>) {
        worn::changed(event.entity as u32, event.slot, event.to.map(|stack| stack.item().id(host).to_string()));
    }

    fn entity_leave_level(&self, _host: &mut dyn ServerHost, event: &mut mod_api::EntityLeaveLevelEvent<'_>) {
        worn::left(event.entity as u32);
        if creatures::is_creature(event.kind) {
            creatures::left(event.entity);
        }
    }

    /// The bodies of the mods' creatures: Horizon tells their ticks, so their own can be off.
    fn entity_tick_listened(&self, _host: &mut dyn ServerHost, event: &mut mod_api::EntityTickListenedEvent) {
        if creatures::any() {
            event.listened = true;
        }
    }

    fn entity_mount(&self, _host: &mut dyn ServerHost, event: &mut mod_api::EntityMountEvent<'_>) -> Flow {
        creatures::mounted(event.entity, event.vehicle, event.mounting);
        Flow::Continue
    }

    /// A creature's body does not tick by its template's code: its twin ticks in Copperbrew.
    fn entity_tick_pre(&self, _host: &mut dyn ServerHost, event: &mut mod_api::EntityTickPreEvent<'_>) -> Flow {
        if creatures::tick_instead(event.entity, event.kind) {
            Flow::Cancel
        } else {
            Flow::Continue
        }
    }

    /// A hit on a creature's body: the body shows it (its red flash) but loses no health; the twin
    /// takes the hit by its own code.
    fn living_incoming_damage(&self, _level: &mut dyn mod_api::LevelRandomHost, event: &mut mod_api::LivingIncomingDamageEvent<'_>) -> Flow {
        if creatures::is_creature(event.kind) && !creatures::dying(event.entity as u32) {
            creatures::hurt(event.entity as u32, event.source.damage_type, event.container.new_damage(), event.source.causing);
            event.container.set_new_damage(0.0);
        }
        Flow::Continue
    }

    /// A creature's body drops nothing: its twin dropped the mod's own loot. Horizon's own ask the mods.
    fn living_drops(&self, host: &mut dyn ServerHost, event: &mut mod_api::LivingDropsEvent<'_>) -> Flow {
        if creatures::is_creature(event.kind) {
            return Flow::Cancel;
        }
        creatures::died(host, event);
        Flow::Continue
    }

    fn living_experience_drop(&self, _host: &mut dyn ServerHost, event: &mut mod_api::LivingExperienceDropEvent<'_>) -> Flow {
        if creatures::is_creature(event.kind) { Flow::Cancel } else { Flow::Continue }
    }

    /// A game rule changed (`/gamerule`): the mods' code reads Horizon's value.
    fn game_rule_changed(&self, host: &mut dyn ServerHost, event: &mut mod_api::GameRuleChangedEvent<'_>) {
        let value = match event.value {
            mod_api::GameRuleValue::Bool(b) => json!(b),
            mod_api::GameRuleValue::Int(i) => json!(i),
            _ => return,
        };
        call(host, json!({ "op": "rules", "rules": { event.rule: value } }));
    }

    fn setting_changed(&self, host: &mut dyn ClientHost, event: &mut mod_api::SettingChangedEvent<'_>) {
        save_setting(host, event.key);
    }

    fn camera_pose(&self, host: &dyn ClientHost, event: &mut mod_api::CameraPoseEvent<'_>) {
        let (yaw, pitch) = (event.yaw, event.pitch);
        see_through::camera(host.dimension(), &mut event.position, yaw, pitch);
    }

    /// Horizon takes a mod's own kinds in loot tables where a mod listens for them, and refuses every world otherwise.
    /// shortcut: the mods' code is not asked yet: such a function changes nothing, such a condition never holds.
    fn loot_function(&self, _event: &mut mod_api::LootFunctionEvent<'_>) {}

    fn loot_condition(&self, _event: &mut mod_api::LootConditionEvent<'_>) {}

    fn register_render_pipelines(&self, _context: &RegistrationContext, event: &mut mod_api::RegisterRenderPipelinesEvent<'_>) {
        see_through::register(event);
    }

    fn render_level_stage(&self, host: &dyn ClientHost, event: &mut mod_api::RenderLevelStageEvent<'_>) {
        see_through::draw(host, event);
    }

    fn biome_colors(&self, _host: &dyn ClientHost, event: &mut mod_api::BiomeColorsEvent<'_>) {
        see_through::biome_colors(event.biome, &event.colors);
    }

    fn portal_spawn(&self, _host: &dyn mod_api::LevelHost, event: &mut mod_api::PortalSpawnEvent) -> Flow {
        let dimension = event.dimension.key().to_string();
        if see_through::lit(&dimension, [event.pos.x, event.pos.y, event.pos.z]) { Flow::Cancel } else { Flow::Continue }
    }

    fn client_resources_reloaded(&self, _host: &mut dyn ClientHost, _event: &mut mod_api::ClientResourcesReloadedEvent) {
        see_through::reloaded();
    }

    fn client_tick_post(&self, host: &mut dyn ClientHost, _: &mut ClientTickPostEvent) {
        static SETTLED: std::sync::Once = std::sync::Once::new();
        SETTLED.call_once(|| settle_settings(host));
        if host.mod_screen() == Some(SCREEN) {
            SCREEN_TICKS.fetch_add(1, Ordering::Relaxed);
        }
        send_input();
        see_through::client_tick(host);
        keys::client_tick(host);
        mods_folder::leave_out_refused();
        mods_folder::client_tick(host);
        browser::client_tick(host);
        drawn::client_tick(host);
        worn::client_tick(host);
        hud::client_tick(host);
        match SCREEN_WANTED.swap(0, Ordering::Relaxed) {
            SCREEN_OPEN => {
                if host.mod_screen() != Some(SCREEN) {
                    host.mod_screen_open(SCREEN);
                }
            }
            SCREEN_CLOSE => {
                if host.mod_screen() == Some(SCREEN) {
                    host.mod_screen_close(SCREEN);
                }
            }
            _ => {}
        }
    }

    fn render_gui_post(&self, host: &dyn ClientHost, event: &mut mod_api::RenderGuiPostEvent<'_>) {
        hud::draw(host, &mut *event.draw);
    }

    fn screen_render_post(&self, host: &dyn ClientHost, event: &mut ScreenRenderPostEvent<'_>) {
        if event.screen.id == "paused" {
            browser::draw_pause(&mut *event.draw, event.screen.mouse);
        }
        if browser::open(host) {
            return browser::draw(host, &mut *event.draw, event.screen.mouse);
        }
        if host.mod_screen() != Some(SCREEN) {
            return;
        }
        send_input();
        let [width, height] = event.draw.size();
        let mouse = event.screen.mouse;
        let ticks = SCREEN_TICKS.swap(0, Ordering::Relaxed);
        let request = json!({
            "op": "render",
            "size": [width as i32, height as i32],
            "mouse": [mouse[0] as i32, mouse[1] as i32],
            "delta": event.screen.partial_tick,
            "ticks": ticks,
        });
        let started = std::time::Instant::now();
        let answer = call_client(request.clone());
        if answer.is_none() {
            // Not drawn now: its ticks are for the next frame.
            SCREEN_TICKS.fetch_add(ticks, Ordering::Relaxed);
        } else {
            slow_client_call(&request, started);
        }
        let ops = match answer {
            Some(answer) => {
                let ops = answer["draw"].as_array().cloned().unwrap_or_default();
                if let Ok(mut last) = LAST_FRAME.lock() {
                    *last = ops.clone();
                }
                ops
            }
            None => LAST_FRAME.lock().map(|l| l.clone()).unwrap_or_default(),
        };
        replay(host, &mut *event.draw, &ops);
    }

    fn screen_opening(&self, _host: &dyn ClientHost, event: &mut mod_api::ScreenOpeningEvent<'_>) -> Option<mod_api::ScreenOpening> {
        (matches!(&*event.new.id, "inventory" | "creative")
            && event.current.id == "playing"
            && creatures::vehicle_inventory())
        .then_some(mod_api::ScreenOpening::Cancel)
    }

    fn screen_closing(&self, host: &dyn ClientHost, event: &mut ScreenClosingEvent<'_>) {
        // Horizon names any mod's screen "mod" as it closes (its id, not the mod's own name).
        if (event.screen.id == SCREEN || event.screen.id == "mod") && JAVA_SCREEN.load(Ordering::Relaxed) {
            let _ = host;
            if let Ok(mut queue) = INPUT.lock() {
                queue.push_back(json!({ "op": "input", "input": "close", "screen_group": SCREEN_GROUP.load(Ordering::Relaxed) }));
            }
            send_input();
        }
    }

    fn screen_mouse_button_pressed_pre(&self, host: &dyn ClientHost, event: &mut ScreenMouseButtonPressedPreEvent<'_>) -> Flow {
        let [x, y] = event.screen.mouse;
        if event.screen.id == "paused" {
            return browser::pressed_pause([x, y], event.button);
        }
        if browser::open(host) {
            return browser::pressed(host, [x, y], event.button, event.modifiers);
        }
        input(host, json!({ "input": "press", "x": x, "y": y, "button": button(event.button), "mods": modifiers(&json!(event.modifiers)) }))
    }

    fn screen_mouse_button_released_pre(&self, host: &dyn ClientHost, event: &mut ScreenMouseButtonReleasedPreEvent<'_>) -> Flow {
        let [x, y] = event.screen.mouse;
        if browser::open(host) {
            return browser::released(event.button);
        }
        input(host, json!({ "input": "release", "x": x, "y": y, "button": button(event.button), "mods": modifiers(&json!(event.modifiers)) }))
    }

    fn screen_mouse_dragged_pre(&self, host: &dyn ClientHost, event: &mut ScreenMouseDraggedPreEvent<'_>) -> Flow {
        let [x, y] = event.screen.mouse;
        if browser::open(host) {
            return browser::dragged(host, [x, y], event.button);
        }
        input(host, json!({ "input": "drag", "x": x, "y": y, "button": button(event.button), "mods": modifiers(&json!(event.modifiers)),
            "dx": event.delta[0], "dy": event.delta[1] }))
    }

    fn screen_mouse_scrolled_pre(&self, host: &dyn ClientHost, event: &mut ScreenMouseScrolledPreEvent<'_>) -> Flow {
        let [x, y] = event.screen.mouse;
        if browser::open(host) {
            return browser::scrolled(event.scroll[1] as f32);
        }
        input(host, json!({ "input": "scroll", "x": x, "y": y, "dx": event.scroll[0], "dy": event.scroll[1], "mods": modifiers(&json!(event.modifiers)) }))
    }

    fn screen_key_pressed_pre(&self, host: &dyn ClientHost, event: &mut ScreenKeyPressedPreEvent<'_>) -> Flow {
        if browser::open(host) {
            return browser::key(host, event.key, event.modifiers);
        }
        input(host, json!({ "input": "key", "name": event.key, "mods": modifiers(&json!(event.modifiers)) }))
    }

    fn screen_key_released_pre(&self, host: &dyn ClientHost, event: &mut ScreenKeyReleasedPreEvent<'_>) -> Flow {
        if browser::open(host) {
            return Flow::Continue;
        }
        input(host, json!({ "input": "key_release", "name": event.key, "mods": modifiers(&json!(event.modifiers)) }))
    }

    fn screen_char_typed_pre(&self, host: &dyn ClientHost, event: &mut ScreenCharTypedPreEvent<'_>) -> Flow {
        if browser::open(host) {
            return browser::typed(host, event.c);
        }
        input(host, json!({ "input": "char", "codepoint": event.c as u32, "mods": modifiers(&json!(event.modifiers)) }))
    }

    /// The mods' blocks' tint sources, as the export read them from Minecraft's block colour table:
    /// vanilla's kinds (grass, foliage...) and fixed colours.
    /// The mods' creatures drawn by their own models (see `models`).
    fn register_entity_renderers(&self, _: &RegistrationContext, event: &mut mod_api::RegisterEntityRenderersEvent<'_>) {
        models::register(event.renderers);
    }

    fn register_entity_layers(&self, _: &RegistrationContext, event: &mut mod_api::RegisterEntityLayersEvent<'_>) {
        drawn::register_layers(&mut *event.layers);
    }

    /// Items whose model the mods' own code decides: drawn as the Java side resolves them (see `items`).
    fn register_model_loaders(&self, _: &RegistrationContext, event: &mut mod_api::RegisterModelLoadersEvent<'_>) {
        event.loaders.push(baked::LOADER.into());
    }

    /// The mods' fluids that are Horizon's own: how each looks.
    fn register_fluid_models(&self, _: &RegistrationContext, event: &mut mod_api::RegisterFluidModelsEvent<'_>) {
        let config: Value = serde_json::from_str(&CONFIG).unwrap_or_default();
        for fluid in config["fluids"].as_array().into_iter().flatten() {
            let text = |key: &str| fluid[key].as_str().map(str::to_owned);
            let mut model = mod_api::FluidModel::default();
            model.fluid = text("fluid").unwrap_or_default();
            (model.still, model.flowing) = (text("still"), text("flowing"));
            event.models.push(model);
        }
    }

    fn bake_model_loader(&self, _: &RegistrationContext, event: &mut mod_api::BakeModelLoaderEvent<'_>) {
        baked::bake(event);
    }

    fn register_special_model_renderer(&self, _: &RegistrationContext, event: &mut mod_api::RegisterSpecialModelRendererEvent<'_>) {
        items::register(event);
    }

    /// A mod dimension whose time stands still under its mod's own timeline is drawn at the time
    /// the packer chose (`drawn_time`), as its fixed sky looks on Java; the clock is untouched.
    fn sky_environment(&self, host: &dyn mod_api::ClientHost, event: &mut mod_api::SkyEnvironmentEvent) {
        if let Some(time) = drawn_time(host.dimension()) {
            event.day_time = event.day_time.div_euclid(24000) * 24000 + time;
        }
    }

    fn register_block_tint_sources(&self, _: &RegistrationContext, event: &mut mod_api::RegisterBlockTintSourcesEvent<'_>) {
        let Ok(config) = serde_json::from_str::<Value>(&CONFIG) else {
            return;
        };
        let (Some(dir), Some(file)) = (config["dir"].as_str(), config["block_tints"].as_str()) else {
            return;
        };
        let tints: Value = match std::fs::read_to_string(std::path::Path::new(dir).join(file))
            .map_err(|e| e.to_string())
            .and_then(|text| serde_json::from_str(&text).map_err(|e| e.to_string()))
        {
            Ok(tints) => tints,
            Err(e) => {
                log(&format!("block tints not read: {e}"));
                return;
            }
        };
        let colour = |v: &Value| v.as_i64().unwrap_or(-1) as u32;
        let mut count = 0;
        for (block, layers) in tints.as_object().into_iter().flatten() {
            let layers: Vec<mod_api::TintLayer> = layers
                .as_array()
                .into_iter()
                .flatten()
                .map(|layer| {
                    use mod_api::VanillaTint as V;
                    let tint = match layer["vanilla"].as_str() {
                        Some("Grass") => V::Grass,
                        Some("GrassBlock") => V::GrassBlock,
                        Some("DoubleTallGrass") => V::DoubleTallGrass,
                        Some("SugarCane") => V::SugarCane,
                        Some("Foliage") => V::Foliage,
                        Some("DryFoliage") => V::DryFoliage,
                        Some("Water") => V::Water,
                        Some("WaterParticles") => V::WaterParticles,
                        Some("Redstone") => V::Redstone,
                        Some("Stem") => V::Stem,
                        _ => match layer["split"].as_array() {
                            Some(both) if both.len() == 2 => V::ConstantSplit { hand: colour(&both[0]), world: colour(&both[1]) },
                            _ => V::Constant(colour(&layer["constant"])),
                        },
                    };
                    tint.into()
                })
                .collect();
            event.sources.register(layers, vec![block.clone()]);
            count += 1;
        }
        log(&format!("{count} blocks' tints declared"));
    }

    /// A world opened: the mods' saved data and block entities are kept in its folder
    /// (`<world>/copperbrew/`), so they travel with the world and its backups.
    fn server_started(&self, host: &mut dyn ServerHost, _: &mut mod_api::ServerStartedEvent) {
        mods_folder::PLAYING.store(true, Ordering::Relaxed);
        see_through::forget();
        let Some(dir) = host.world_dir() else {
            portals::opened(None);
            log("no world folder: the mods' data stays in the instance's copperbrew folder");
            return;
        };
        let dir = dir.join("copperbrew");
        let _ = std::fs::create_dir_all(&dir);
        portals::opened(Some(&dir));
        let world = json!({ "op": "world", "dir": dir.to_string_lossy() });
        call(host, world.clone());
        // The mods' code reads the world's game rules, as Horizon has them.
        let rules: serde_json::Map<String, Value> = host
            .game_rules()
            .into_iter()
            .filter_map(|(id, value)| match value {
                mod_api::GameRuleValue::Bool(b) => Some((id, json!(b))),
                mod_api::GameRuleValue::Int(i) => Some((id, json!(i))),
                _ => None,
            })
            .collect();
        let rules = json!({ "op": "rules", "rules": rules });
        call(host, rules.clone());
        commands::ask(host);
        if let Ok(mut setup) = SETUP.lock() {
            setup.0 = vec![world, rules];
            setup.1 += 1;
        }
    }

    /// The world closes: the mods' data and block entities are written now.
    fn server_stopping(&self, host: &mut dyn ServerHost, _: &mut mod_api::ServerStoppingEvent) {
        mods_folder::PLAYING.store(false, Ordering::Relaxed);
        // The chunks held loaded for the mods are let go, so none stays forced in the save.
        for (dim, chunk, _) in HELD.lock().map(|mut h| std::mem::take(&mut *h)).unwrap_or_default() {
            if let Some(c) = host.level(&dim).and_then(|l| l.chunk_ref(host, chunk)) {
                c.set_forced(host, false);
            }
        }
        creatures::settle(host);
        call(host, json!({ "op": "save" }));
    }

    /// A player right-clicks any block: the mods' listeners hear it before the block or the item
    /// does anything, and may answer the click themselves.
    fn right_click_block(&self, host: mod_api::HostSide<'_>, event: &mut mod_api::RightClickBlockEvent<'_>) -> Flow {
        let mod_api::HostSide::Server(host) = host else { return Flow::Continue };
        let click = &event.click;
        let off = matches!(click.hand, mod_api::client::first_person::Hand::Off);
        let Some(player) = host.player(click.player) else { return Flow::Continue };
        let answer = clicked(host, player, json!({
            "kind": "use_block", "pos": click.pos, "hit": click.hit.point, "face": click.hit.face,
            "inside": click.hit.inside, "hand": if off { "off" } else { "main" },
        }));
        match answer {
            Some(result) => {
                *event.cancellation_result = result;
                Flow::Cancel
            }
            None => Flow::Continue,
        }
    }

    /// A player uses an item: the mods' listeners hear it before the item does anything.
    fn right_click_item(&self, host: mod_api::HostSide<'_>, event: &mut mod_api::RightClickItemEvent<'_>) -> Flow {
        let mod_api::HostSide::Server(host) = host else { return Flow::Continue };
        if ENTITY_CLICKED.load(Ordering::Relaxed) {
            return Flow::Cancel;
        }
        let Some(player) = host.player(event.click.player) else { return Flow::Continue };
        match clicked(host, player, json!({ "kind": "use_item", "hand": off_hand(event.click.hand) })) {
            Some(result) => {
                *event.cancellation_result = result;
                Flow::Cancel
            }
            None => Flow::Continue,
        }
    }

    /// The mods' code did not begin holding the item in use, so Horizon does not either.
    fn living_entity_use_item_start(&self, _host: mod_api::HostSide<'_>, event: &mut mod_api::LivingEntityUseItemStartEvent<'_>) -> Flow {
        let Ok(mut not_begun) = NOT_BEGUN.lock() else { return Flow::Continue };
        match not_begun.take() {
            Some(id) if mod_api::__private::item_key_id(event.stack.item()) == Some(&id) => Flow::Cancel,
            _ => Flow::Continue,
        }
    }

    /// An item used to its end: its own code says what becomes of it.
    fn living_entity_use_item_finish(&self, host: mod_api::HostSide<'_>, event: &mut mod_api::LivingEntityUseItemFinishEvent<'_>) {
        let mod_api::HostSide::Server(host) = host else { return };
        let id = event.stack.item().id(host);
        if does(&id, "finish") {
            if let Some(player) = user(host, event.entity) {
                act(host, player, &id, "finish", json!({ "hand": off_hand(event.hand) }));
            }
        }
    }

    fn left_click_block(&self, host: &mut dyn ServerHost, event: &mut mod_api::LeftClickBlockEvent) -> Flow {
        let Some(player) = host.players().acting_player() else { return Flow::Continue };
        match clicked(host, player, json!({ "kind": "attack_block", "pos": event.pos, "face": event.face })) {
            Some(_) => Flow::Cancel,
            None => Flow::Continue,
        }
    }

    fn attack_entity(&self, host: &mut dyn ServerHost, event: &mut mod_api::AttackEntityEvent<'_>) -> Flow {
        let Some(player) = host.players().acting_player() else { return Flow::Continue };
        match clicked_entity(host, player, event.entity, json!({ "kind": "attack_entity" })) {
            Some(_) => Flow::Cancel,
            None => Flow::Continue,
        }
    }

    fn entity_interact(&self, host: mod_api::HostSide<'_>, event: &mut mod_api::EntityInteractEvent<'_>) -> Option<InteractionResult> {
        let mod_api::HostSide::Server(host) = host else { return None };
        let player = host.players().acting_player()?;
        let off = matches!(event.hand, mod_api::client::first_person::Hand::Off);
        let result = clicked_entity(host, player, event.entity, json!({ "kind": "use_entity", "hand": if off { "off" } else { "main" } }));
        ENTITY_CLICKED.store(result.is_some_and(|r| !matches!(r, InteractionResult::Pass | InteractionResult::Fail)), Ordering::Relaxed);
        result
    }

    /// A player starts breaking a block: the mods' listeners may keep it. Then a mod's block's own `playerWillDestroy` (a double block
    /// removing its other half) runs before Horizon destroys it.
    fn break_block(&self, host: &mut dyn ServerHost, event: &mut mod_api::BreakBlockEvent<'_>) -> Flow {
        let Some(state) = host.block_state_string(event.state) else {
            return Flow::Continue;
        };
        if let Some(player) = host.players().acting_player() {
            if clicked(host, player, json!({ "kind": "break_block", "pos": event.pos })).is_some() {
                return Flow::Cancel;
            }
        }
        // The tool's own part in breaking a block (a drill's charge, a hammer's other blocks).
        if let Some(player) = host.players().acting_player() {
            let selected = player.selected_slot(host).map(|slot| slot as u32);
            let held = player.inventory_slots(host).into_iter().flatten().find(|(slot, _)| Some(*slot) == selected);
            if let Some(item) = held.map(|(_, stack)| stack.item().id(host).to_string()).filter(|item| does(item, "mine")) {
                act(host, player, &item, "mine", json!({ "pos": event.pos }));
            }
        }
        let block = state.split('[').next().unwrap_or_default();
        if !BRIDGED.get().is_some_and(|bridged| bridged.contains(block)) {
            return Flow::Continue;
        }
        let Some(player) = host.players().acting_player() else {
            return Flow::Continue;
        };
        let dimension = player_dimension(host, player);
        let request = json!({ "op": "will_destroy", "dim": dimension, "pos": event.pos, "state": state, "player": player_json(host, player) });
        call_in(host, &dimension, request);
        Flow::Continue
    }

    fn register(&self, r: &mut dyn Registrar, _: &RegistrationContext) {
        mods_folder::prepare_if_changed();
        items::register_pose(r);
        let config: Value = match serde_json::from_str(&CONFIG) {
            Ok(config) => config,
            Err(e) => {
                log(&format!("bridge_config.json is not valid JSON: {e}"));
                return;
            }
        };
        let mut placed = 0;
        for item in config["placed_by"].as_array().into_iter().flatten().filter_map(Value::as_str) {
            let key = r.item_key(item);
            r.item_part(key, Placer);
            placed += 1;
        }
        register_actions(r, &config);
        let _ = BRIDGED.set(
            config["blocks"].as_array().into_iter().flatten().filter_map(Value::as_str).map(str::to_owned).collect(),
        );
        let mut used = 0;
        for block in config["blocks"].as_array().into_iter().flatten().filter_map(Value::as_str) {
            let key = r.block_key(block);
            r.block_part(key, Clicked);
            used += 1;
        }
        let _ = TICKING_BLOCKS.set(
            config["own_behaviour"].as_array().into_iter().flatten().filter_map(Value::as_str).map(str::to_owned).collect(),
        );
        let mut behaving = 0;
        let _ = DEAF.set(["neighbour", "shape"].map(|of| {
            config["deaf"][of].as_array().into_iter().flatten().filter_map(Value::as_str).map(str::to_owned).collect()
        }));
        for block in config["own_behaviour"].as_array().into_iter().flatten().filter_map(Value::as_str) {
            let key = r.block_key(block);
            r.block_part(key, Behaving);
            behaving += 1;
        }
        for (plant, on) in listed(&config, "plant_grounds").as_ref().and_then(Value::as_object).into_iter().flatten() {
            let on: std::collections::HashSet<mod_api::BlockKey> =
                on.as_array().into_iter().flatten().filter_map(Value::as_str).map(|id| r.block_key(id)).collect();
            if on.is_empty() {
                continue; // it hangs, or floats: not a matter of the ground
            }
            let dirt = on.contains(&r.block_key("minecraft:dirt"));
            let key = r.block_key(plant);
            r.block_part(key, Rooted { on, dirt });
        }
        let portal_blocks = portals::blocks(&config);
        for block in &portal_blocks {
            let key = r.block_key(block);
            r.block_part(key, portals::InPortal);
        }
        log(&format!("{placed} block items and {used} blocks bridged; {behaving} run their own ticks and shape updates; {} portals", portal_blocks.len()));
        declare_biome_regions(r, &config);
        learn_block_names(r, &config);
        dimensions::register(r, &config);
        drawn::register(r, &config);
        keys::register(r, &config);
        register_settings(r, &config);
        creatures::register(&config);
        r.register_feature_type(
            "java",
            vec![mod_api::DatapackField::required("feature", mod_api::DatapackFieldKind::Identifier)],
            JavaFeature { placed: false },
        );
        r.register_feature_type(
            "java_placed",
            vec![mod_api::DatapackField::required("feature", mod_api::DatapackFieldKind::Identifier)],
            JavaFeature { placed: true },
        );
        start_groups(&config);
        crafting::register(r, &config);
    }
}

#[cfg(test)]
mod helper_folder {
    #[test]
    fn a_helper_gets_the_games_mods_in_its_own_folder() {
        let game = std::env::temp_dir().join(format!("copperbrew-own-folder-{}", std::process::id())).join("game");
        std::fs::create_dir_all(game.join("mods")).unwrap();
        std::fs::create_dir_all(game.join("logs")).unwrap();
        std::fs::write(game.join("mods/a.jar"), "a").unwrap();
        std::fs::write(game.join("mods/a.toml"), "x").unwrap();
        let command = serde_json::json!(["java", "--gameDir", game.to_str().unwrap()]);
        let own = std::path::PathBuf::from(super::own_folder(&command, 0)[2].as_str().unwrap());
        assert!(own.ends_with("game-helper1") && own.join("mods/a.jar").exists() && own.join("mods/a.toml").exists());
        assert!(!own.join("logs").exists());
        std::fs::rename(game.join("mods/a.jar"), game.join("mods/b.jar")).unwrap();
        super::own_folder(&command, 0);
        assert!(own.join("mods/b.jar").exists() && !own.join("mods/a.jar").exists());
        std::fs::remove_dir_all(game.parent().unwrap()).unwrap();
    }
}
