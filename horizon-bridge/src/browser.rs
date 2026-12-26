//! The mod browser: Modrinth's mods with their pictures, by category, Minecraft version and order, any number
//! ticked and downloaded at once into the mods folder. `scripts/add_mods.py` asks Modrinth and downloads; each
//! line it prints is one JSON object (`heard`). Opened with `/addmods` and from the pause menu.

use std::collections::BTreeMap;
use std::io::BufRead;
use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::sync::{LazyLock, Mutex, MutexGuard};

use mod_api::client::widgets::{Button, Outcome, TextField, WidgetId, Widgets};
use mod_api::{ClientHost, DrawContext, Flow, Identifier, Text};
use serde_json::Value;

use super::settings_screen;

const CATEGORIES: [(&str, &str); 15] = [("", "All mods"), ("adventure", "Adventure"), ("decoration", "Decoration"), ("economy", "Economy"),
    ("equipment", "Equipment"), ("food", "Food"), ("game-mechanics", "Mechanics"), ("magic", "Magic"), ("mobs", "Mobs"), ("storage", "Storage"),
    ("technology", "Technology"), ("transportation", "Transport"), ("utility", "Utility"), ("worldgen", "World"), ("library", "Libraries")];
const ORDERS: [(&str, &str); 4] = [("downloads", "Popular"), ("relevance", "Best match"), ("newest", "New"), ("updated", "Updated")];
const VERSIONS: [&str; 7] = ["", "26.3", "1.21.1", "1.20.1", "1.16.5", "1.12.2", "1.7.10"];
/// How many are asked for at a time, and at most: each has its picture in the game's memory.
const PAGE: usize = 20;
const MOST: usize = 100;
const ROW: f32 = 36.0;
/// A picture's width and height.
const SIDE: u32 = 48;

struct Found {
    slug: String,
    title: String,
    by: String,
    about: String,
    have: bool,
    pictured: bool,
}

#[derive(Default)]
struct Browser {
    widgets: Widgets,
    /// The search field, then the buttons: order, version, CurseForge, folder, download, play.
    ids: Vec<WidgetId>,
    category: usize,
    order: usize,
    version: usize,
    found: Vec<Found>,
    total: usize,
    /// Which search the answers belong to: those of an earlier one are dropped.
    asked: u32,
    asking: bool,
    /// Pictures come before the window can take them: which mod's, its pixels.
    pictures: Vec<(usize, Vec<u8>)>,
    /// The pictures' places the game has made so far.
    made: std::collections::HashSet<usize>,
    ticked: BTreeMap<String, String>,
    said: String,
    downloading: bool,
    added: bool,
    scroll: f32,
}

static STATE: LazyLock<Mutex<Browser>> = LazyLock::new(Mutex::default);
static OPEN: AtomicBool = AtomicBool::new(false);
/// Client ticks left in which to open: the chat or pause menu it was asked from closes first.
static WANTED: AtomicU8 = AtomicU8::new(0);
/// A button asked for the screen to close: the hook it is pressed in cannot.
static LEAVE: AtomicBool = AtomicBool::new(false);

fn state() -> MutexGuard<'static, Browser> {
    STATE.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
}

/// Opens the screen, on the mods' settings or on the mods to add.
pub(super) fn want(settings: bool) {
    settings_screen::SHOWN.store(settings, Ordering::Relaxed);
    WANTED.store(40, Ordering::Relaxed);
}

pub(super) fn leave() {
    LEAVE.store(true, Ordering::Relaxed);
}

/// Whether the mods' screen that is open is this one.
pub(super) fn open(host: &dyn ClientHost) -> bool {
    OPEN.load(Ordering::Relaxed) && host.mod_screen() == Some(super::SCREEN)
}

pub(super) fn client_tick(host: &mut dyn ClientHost) {
    if OPEN.load(Ordering::Relaxed) && host.mod_screen() != Some(super::SCREEN) {
        OPEN.store(false, Ordering::Relaxed);
    }
    if LEAVE.swap(false, Ordering::Relaxed) && open(host) {
        host.mod_screen_close(super::SCREEN);
    }
    let left = WANTED.load(Ordering::Relaxed);
    if left > 0 {
        WANTED.store(left - 1, Ordering::Relaxed);
        if host.mod_screen().is_some() || !host.mod_screen_open(super::SCREEN) {
            host.close_screen();
        } else {
            WANTED.store(0, Ordering::Relaxed);
            OPEN.store(true, Ordering::Relaxed);
            if settings_screen::shown() {
                return settings_screen::opened(host);
            }
            let mut b = state();
            if b.ids.is_empty() {
                b.set_up();
            }
            if b.found.is_empty() {
                b.search();
            }
            let field = b.ids[0];
            b.widgets.set_focus(host, Some(field));
        }
    }
    let mut b = state();
    for (at, pixels) in std::mem::take(&mut b.pictures) {
        let Ok(id) = Identifier::parse(&picture(at)) else { continue };
        let done = if b.made.contains(&at) { host.update_dynamic_texture(&id, SIDE, SIDE, &pixels) } else { host.create_dynamic_texture(&id, SIDE, SIDE, &pixels) };
        match done {
            Ok(()) => {
                b.made.insert(at);
                if let Some(found) = b.found.get_mut(at) {
                    found.pictured = true;
                }
            }
            Err(e) => super::log(&format!("a mod's picture was not taken: {e:?}")),
        }
    }
}

fn picture(at: usize) -> String {
    format!("{}:browser/{at}", super::SCREEN)
}

/// A picture file, given as hex digits, as `SIDE` x `SIDE` pixels of four bytes.
fn pixels(hex: &str) -> Option<Vec<u8>> {
    let file: Vec<u8> = (0..hex.len() / 2).filter_map(|i| u8::from_str_radix(hex.get(i * 2..i * 2 + 2)?, 16).ok()).collect();
    let picture = image::load_from_memory(&file).ok()?;
    Some(picture.resize_exact(SIDE, SIDE, image::imageops::FilterType::Triangle).into_rgba8().into_raw())
}

/// Runs the script beside the game and gives each line it prints to `heard`.
fn run(asked: u32, args: Vec<String>) {
    std::thread::spawn(move || {
        let ran = super::mods_folder::script(&args).and_then(|mut run| {
            let mut running = run.stdout(std::process::Stdio::piped()).spawn().ok()?;
            for line in std::io::BufReader::new(running.stdout.take()?).lines().map_while(Result::ok) {
                if let Ok(line) = serde_json::from_str::<Value>(&line) {
                    let pixels = line["file"].as_str().and_then(pixels); // before the lock: the window draws meanwhile
                    state().heard(asked, &line, pixels);
                }
            }
            running.wait().ok().filter(|end| end.success())
        });
        let mut b = state();
        if ran.is_none() {
            b.said = "That did not work.".to_owned();
        }
        if args[0] == "get" {
            b.downloading = false;
        } else if args[0] == "browse" && b.asked == asked {
            b.asking = false;
        }
    });
}

impl Browser {
    fn set_up(&mut self) {
        let mut field = TextField::new([0.0; 4], 60);
        field.message = "Search mods".to_owned();
        self.ids = vec![self.widgets.add_text_field(field)];
        for _ in 0..6 {
            let id = self.widgets.add_button(Button::new([0.0; 4], Text::literal("")));
            self.ids.push(id);
        }
    }

    fn search(&mut self) {
        self.asked += 1;
        self.found.clear();
        self.pictures.clear();
        self.scroll = 0.0;
        self.total = usize::MAX;
        self.asking = false;
        self.more();
    }

    /// Asks for the next page, if there is one.
    fn more(&mut self) {
        if self.asking || self.found.len() >= self.total.min(MOST) {
            return;
        }
        self.asking = true;
        let words = self.widgets.text_field(self.ids[0]).map(|f| f.value().to_owned()).unwrap_or_default();
        run(self.asked, vec!["browse".to_owned(), self.found.len().to_string(), CATEGORIES[self.category].0.to_owned(),
            ORDERS[self.order].0.to_owned(), VERSIONS[self.version].to_owned(), words]);
    }

    fn heard(&mut self, asked: u32, line: &Value, pixels: Option<Vec<u8>>) {
        let text = |v: &Value| v.as_str().unwrap_or_default().to_owned();
        if let Some(said) = line["said"].as_str() {
            self.said = said.to_owned();
        }
        if line["added"].as_bool() == Some(true) {
            self.added = true;
        }
        for slug in line["have"].as_array().into_iter().flatten().filter_map(Value::as_str) {
            self.ticked.remove(slug);
            self.found.iter_mut().filter(|f| f.slug == slug).for_each(|f| f.have = true);
        }
        if asked != self.asked {
            return;
        }
        if let Some(mods) = line["mods"].as_array() {
            self.total = line["total"].as_u64().unwrap_or(0) as usize;
            self.asking = false;
            self.found.extend(mods.iter().map(|m| Found {
                slug: text(&m["slug"]), title: text(&m["title"]), by: text(&m["by"]), about: text(&m["about"]),
                have: m["have"].as_bool() == Some(true), pictured: false,
            }));
        }
        if let (Some(at), Some(pixels)) = (line["picture"].as_u64(), pixels) {
            if (at as usize) < MOST {
                self.pictures.push((at as usize, pixels));
            }
        }
    }

    fn press(&mut self, outcome: Outcome) -> Flow {
        let at = match outcome {
            Outcome::Ignored => return Flow::Continue,
            Outcome::Submitted(id) if id == self.ids[0] => {
                if self.order == 0 {
                    self.order = 1; // words were given: what fits them best comes first
                }
                self.search();
                return Flow::Cancel;
            }
            Outcome::Pressed(id) => self.ids.iter().position(|i| *i == id),
            _ => None,
        };
        match at {
            Some(1) => {
                self.order = (self.order + 1) % ORDERS.len();
                self.search();
            }
            Some(2) => {
                self.version = (self.version + 1) % VERSIONS.len();
                self.search();
            }
            Some(3) => {
                let words = self.widgets.text_field(self.ids[0]).map(|f| f.value().to_owned()).unwrap_or_default();
                run(self.asked, vec!["curseforge".to_owned(), words]);
            }
            Some(4) => run(self.asked, vec!["folder".to_owned()]),
            Some(5) => {
                self.downloading = true;
                let mut args = vec!["get".to_owned(), VERSIONS[self.version].to_owned()];
                args.extend(self.ticked.keys().cloned());
                run(self.asked, args);
            }
            Some(6) => super::mods_folder::play_again(),
            _ => {}
        }
        Flow::Cancel
    }
}

/// Where the list of mods is, and the categories beside it: `[x, y, width, height]`.
fn places([width, height]: [f32; 2]) -> ([f32; 4], [f32; 4]) {
    let bottom = height - 46.0;
    ([84.0, 30.0, width - 90.0, bottom - 30.0], [6.0, 30.0, 74.0, bottom - 30.0])
}

pub(super) fn over([x, y, w, h]: [f32; 4], [mx, my]: [f32; 2]) -> bool {
    mx >= x && my >= y && mx < x + w && my < y + h
}

/// The screen's size when it was last drawn: the input hooks are not told it.
static SIZE: Mutex<[f32; 2]> = Mutex::new([427.0, 240.0]);

pub(super) fn size() -> [f32; 2] {
    SIZE.lock().map(|s| *s).unwrap_or([427.0, 240.0])
}

/// `text` in lines no wider than `width`; what is past `most` lines is cut off with dots.
pub(super) fn lines(text: &str, width: f32, most: usize, wide: impl Fn(&str) -> f32) -> Vec<String> {
    let mut out = vec![String::new()];
    for word in text.split_whitespace() {
        let count = out.len();
        let last = out.last_mut().expect("never empty");
        let longer = if last.is_empty() { word.to_owned() } else { format!("{last} {word}") };
        if wide(&longer) <= width || last.is_empty() {
            *last = longer;
        } else if count < most {
            out.push(word.to_owned());
        } else {
            last.push_str("...");
            break;
        }
    }
    for line in &mut out {
        while wide(line) > width && line.pop().is_some() {}
    }
    out
}

#[cfg(test)]
#[test]
fn breaks_lines() {
    let wide = |s: &str| s.len() as f32;
    assert_eq!(lines("one two three four", 9.0, 2, wide), ["one two", "three..."]);
    assert_eq!(lines("one two", 9.0, 2, wide), ["one two"]);
    assert_eq!(lines("incomprehensible", 5.0, 1, wide), ["incom"]);
}

pub(super) fn draw(host: &dyn ClientHost, draw: &mut dyn DrawContext, mouse: [f32; 2]) {
    let [width, height] = draw.size();
    if let Ok(mut size) = SIZE.lock() {
        *size = [width, height];
    }
    if settings_screen::shown() {
        return settings_screen::draw(host, draw, mouse);
    }
    let (list, side) = places([width, height]);
    let b = &mut *state();
    draw.fill([0.0, 0.0, width, height], 0xC010_1010);

    let quarter = (width - 12.0 - 12.0) / 4.0;
    let ticked = b.ticked.len();
    let labels = [
        ([width - 176.0, 6.0, 84.0, 20.0], ORDERS[b.order].1.to_owned(), true),
        ([width - 90.0, 6.0, 84.0, 20.0], if b.version == 0 { "Any version".to_owned() } else { VERSIONS[b.version].to_owned() }, true),
        ([6.0, height - 26.0, quarter, 20.0], "CurseForge".to_owned(), true),
        ([10.0 + quarter, height - 26.0, quarter, 20.0], "Mods folder".to_owned(), true),
        ([14.0 + quarter * 2.0, height - 26.0, quarter, 20.0], if ticked == 0 { "Download".to_owned() } else { format!("Download {ticked}") }, ticked > 0 && !b.downloading),
        ([18.0 + quarter * 3.0, height - 26.0, quarter, 20.0], "Play with them".to_owned(), b.added && !b.downloading),
    ];
    if let Some(field) = b.ids.first().and_then(|id| b.widgets.text_field_mut(*id)) {
        field.rect = [6.0, 6.0, width - 186.0, 20.0];
        field.suggestion = field.value().is_empty().then(|| "Search Modrinth".to_owned());
    }
    for (i, (rect, label, active)) in labels.into_iter().enumerate() {
        if let Some(button) = b.ids.get(i + 1).and_then(|id| b.widgets.button_mut(*id)) {
            (button.rect, button.label, button.active) = (rect, Text::literal(label), active);
        }
    }

    let step = side[3] / CATEGORIES.len() as f32;
    for (i, (_, name)) in CATEGORIES.iter().enumerate() {
        let row = [side[0], side[1] + step * i as f32, side[2], step];
        if i == b.category || over(row, mouse) {
            draw.fill(row, if i == b.category { 0x60FF_FFFF } else { 0x30FF_FFFF });
        }
        draw.text(name, [row[0] + 3.0, row[1] + (step - 8.0) / 2.0], 0xFFE0_E0E0, true);
    }

    draw.fill(list, 0x6000_0000);
    let mut told = None;
    if draw.push_clip(list).is_ok() {
        for (i, found) in b.found.iter().enumerate() {
            let row = [list[0], list[1] + ROW * i as f32 - b.scroll, list[2], ROW];
            if row[1] + ROW < list[1] || row[1] > list[1] + list[3] {
                continue;
            }
            let hovered = over(row, mouse) && over(list, mouse);
            let ticked = b.ticked.contains_key(&found.slug);
            if hovered || ticked {
                draw.fill([row[0], row[1], row[2], ROW - 1.0], if ticked { 0x5040_A040 } else { 0x30FF_FFFF });
            }
            let icon = [row[0] + 2.0, row[1] + 1.0, 32.0, 32.0];
            if !(found.pictured && draw.sprite(&picture(i), [0.0, 0.0, 48.0, 48.0], icon, None)) {
                draw.fill(icon, 0xFF40_4040);
                let first: String = found.title.chars().take(1).collect();
                draw.text(&first, [icon[0] + 13.0, icon[1] + 12.0], 0xFFC0_C0C0, false);
            }
            let (x, room) = (row[0] + 38.0, row[2] - 38.0 - 22.0);
            let title = lines(&found.title, room, 1, |t| draw.text_width(t)).remove(0);
            draw.text(&title, [x, row[1] + 2.0], 0xFFFF_FFFF, true);
            let after = x + draw.text_width(&title) + 5.0;
            if after + draw.text_width(&found.by) < row[0] + row[2] - 22.0 {
                draw.text(&found.by, [after, row[1] + 2.0], 0xFF90_9090, false);
            }
            let about = lines(&found.about, room, 2, |t| draw.text_width(t));
            for (n, line) in about.iter().enumerate() {
                draw.text(line, [x, row[1] + 13.0 + 10.0 * n as f32], 0xFFB8_B8B8, false);
            }
            if hovered && about.last().is_some_and(|l| l.ends_with("...")) {
                told = Some(lines(&found.about, 220.0, 8, |t| draw.text_width(t)));
            }
            let tick = [row[0] + row[2] - 18.0, row[1] + 11.0, 12.0, 12.0];
            if found.have {
                draw.text("✔", [tick[0] + 2.0, tick[1] + 2.0], 0xFF60_E060, true);
            } else {
                draw.fill(tick, 0xFFA0_A0A0);
                draw.fill([tick[0] + 1.0, tick[1] + 1.0, 10.0, 10.0], 0xFF20_2020);
                if ticked {
                    draw.fill([tick[0] + 3.0, tick[1] + 3.0, 6.0, 6.0], 0xFF60_E060);
                }
            }
        }
        let _ = draw.pop_clip();
    }
    let all = b.found.len() as f32 * ROW;
    if all > list[3] {
        let bar = (list[3] * list[3] / all).max(12.0);
        draw.fill([list[0] + list[2] - 2.0, list[1] + (list[3] - bar) * b.scroll / (all - list[3]), 2.0, bar], 0xFFC0_C0C0);
    }
    if b.found.is_empty() {
        draw.text(if b.asking { "Looking..." } else { "Nothing found." }, [list[0] + 8.0, list[1] + 8.0], 0xFFC0_C0C0, true);
    }
    let said = if b.said.is_empty() { "Tick the mods you want, then press Download." } else { &b.said };
    for (n, line) in lines(said, width - 12.0, 2, |t| draw.text_width(t)).iter().enumerate() {
        draw.text(line, [6.0, height - 44.0 + 9.0 * n as f32], 0xFFFF_FFA0, true);
    }
    let _ = b.widgets.draw(draw, host, mouse);
    if let Some(told) = told {
        let wide = told.iter().map(|t| draw.text_width(t)).fold(0.0, f32::max);
        let at = [mouse[0].min(width - wide - 18.0), mouse[1]];
        let _ = draw.gui_tooltip(&told.into_iter().map(Text::literal).collect::<Vec<_>>(), at);
    }
}

pub(super) fn pressed(host: &dyn ClientHost, at: [f32; 2], button: i32, modifiers: u32) -> Flow {
    if settings_screen::shown() {
        return settings_screen::pressed(host, at, button, modifiers);
    }
    let (list, side) = places(size());
    let mut b = state();
    let outcome = b.widgets.mouse_pressed(host, at, button, modifiers);
    if outcome != Outcome::Ignored {
        return b.press(outcome);
    }
    if over(side, at) {
        b.category = (((at[1] - side[1]) / side[3] * CATEGORIES.len() as f32) as usize).min(CATEGORIES.len() - 1);
        let field = b.ids[0];
        if let Some(field) = b.widgets.text_field_mut(field) {
            field.set_value("");
        }
        b.search();
    } else if over(list, at) {
        let row = ((at[1] - list[1] + b.scroll) / ROW) as usize;
        if let Some((slug, title)) = b.found.get(row).filter(|f| !f.have).map(|f| (f.slug.clone(), f.title.clone())) {
            if b.ticked.remove(&slug).is_none() {
                b.ticked.insert(slug, title);
            }
        }
    }
    Flow::Cancel
}

pub(super) fn released(button: i32) -> Flow {
    if settings_screen::shown() {
        return settings_screen::released(button);
    }
    state().widgets.mouse_released(button);
    Flow::Cancel
}

pub(super) fn dragged(host: &dyn ClientHost, at: [f32; 2], button: i32) -> Flow {
    if settings_screen::shown() {
        return settings_screen::dragged(host, at, button);
    }
    state().widgets.mouse_dragged(host, at, button);
    Flow::Cancel
}

pub(super) fn scrolled(by: f32) -> Flow {
    if settings_screen::shown() {
        return settings_screen::scrolled(by);
    }
    let (list, _) = places(size());
    let mut b = state();
    let end = (b.found.len() as f32 * ROW - list[3]).max(0.0);
    b.scroll = (b.scroll - by * ROW / 2.0).clamp(0.0, end);
    if b.scroll > end - ROW * 4.0 {
        b.more();
    }
    Flow::Cancel
}

pub(super) fn key(host: &dyn ClientHost, key: &str, modifiers: u32) -> Flow {
    if settings_screen::shown() {
        return settings_screen::key(host, key, modifiers);
    }
    let mut b = state();
    let outcome = b.widgets.key_pressed(host, key, modifiers);
    b.press(outcome)
}

pub(super) fn typed(host: &dyn ClientHost, c: char) -> Flow {
    if settings_screen::shown() {
        return settings_screen::typed(host, c);
    }
    let mut b = state();
    if b.widgets.focused() != Some(b.ids[0]) {
        let field = b.ids[0];
        b.widgets.set_focus(host, Some(field));
    }
    b.widgets.char_typed(host, c);
    Flow::Cancel
}

/// The pause menu's own buttons for the two screens, in the corner no other button uses.
const PAUSE: [(&str, [f32; 4]); 2] = [("Add mods", [6.0, 6.0, 90.0, 20.0]), ("Mod settings", [6.0, 30.0, 90.0, 20.0])];

pub(super) fn draw_pause(draw: &mut dyn DrawContext, mouse: [f32; 2]) {
    for (name, place) in PAUSE {
        let _ = draw.widget_button(place, &Text::literal(name), true, over(place, mouse));
    }
}

pub(super) fn pressed_pause(at: [f32; 2], button: i32) -> Flow {
    let Some(which) = PAUSE.iter().position(|(_, place)| button == 0 && over(*place, at)) else { return Flow::Continue };
    want(which == 1);
    Flow::Cancel
}
