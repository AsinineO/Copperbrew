//! Every mod's settings in one place: the mods with a search field, then one mod's own settings, read from and
//! written to its files (`settings`). It shares the mod browser's screen; opened from the pause menu.
//! (Horizon's own list in Options > Mods has them too, for the main menu, where a mod's screen cannot open.)

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{LazyLock, Mutex, MutexGuard, OnceLock};

use mod_api::client::widgets::{Button, Outcome, TextField, WidgetId, Widgets};
use mod_api::{ClientHost, DrawContext, Flow, Text};

use super::browser::{lines, over, size};
use super::settings::{self, Kind, Setting};

const ROW: f32 = 20.0;
/// How wide a setting's control is, at the right of its row.
const CONTROL: f32 = 130.0;

struct Mod {
    name: String,
    settings: Vec<Setting>,
}

#[derive(Default)]
struct Page {
    widgets: Widgets,
    /// The search field, then the button that goes back or closes.
    ids: Vec<WidgetId>,
    mods: Vec<Mod>,
    reading: bool,
    open: Option<usize>,
    scroll: f32,
    /// The slider the mouse holds: which of the open mod's settings.
    held: Option<usize>,
}

static STATE: LazyLock<Mutex<Page>> = LazyLock::new(Mutex::default);
pub(super) static SHOWN: AtomicBool = AtomicBool::new(false);
/// The engines' settings folders, each with its engine's name.
static FOLDERS: OnceLock<Vec<(String, PathBuf)>> = OnceLock::new();

fn state() -> MutexGuard<'static, Page> {
    STATE.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
}

pub(super) fn folders(all: Vec<(String, PathBuf)>) {
    let _ = FOLDERS.set(all);
}

pub(super) fn shown() -> bool {
    SHOWN.load(Ordering::Relaxed)
}

/// The mods with settings, by name. Read anew each time the screen opens: mods write their files too.
fn read() -> Vec<Mod> {
    let mut mods: std::collections::BTreeMap<String, Mod> = std::collections::BTreeMap::new();
    for (engine, folder) in FOLDERS.get().into_iter().flatten() {
        let mut files = Vec::new();
        settings::files(folder, &mut files);
        for file in files {
            let Some(name) = file.strip_prefix(folder).ok().and_then(|p| p.iter().next()).map(|n| std::path::Path::new(n).file_stem().unwrap_or(n)) else { continue };
            let name = name.to_string_lossy();
            let name = settings::words(name.trim_end_matches("-common").trim_end_matches("-client").trim_end_matches("-server"));
            let name = if engine.starts_with("1.") { format!("{name} ({engine})") } else { name };
            let read = settings::read(&file);
            if !read.is_empty() {
                mods.entry(name.to_lowercase()).or_insert_with(|| Mod { name, settings: Vec::new() }).settings.extend(read);
            }
        }
    }
    mods.into_values().collect()
}

pub(super) fn opened(host: &dyn ClientHost) {
    let mut p = state();
    if p.ids.is_empty() {
        let mut field = TextField::new([0.0; 4], 60);
        field.message = "Search settings".to_owned();
        let field = p.widgets.add_text_field(field);
        let back = p.widgets.add_button(Button::new([0.0; 4], Text::literal("")));
        p.ids = vec![field, back];
    }
    p.go(None);
    let field = p.ids[0];
    p.widgets.set_focus(host, Some(field));
    if !p.reading {
        p.reading = true;
        std::thread::spawn(|| {
            let mods = read();
            super::log(&format!("{} settings of {} mods' files", mods.iter().map(|m| m.settings.len()).sum::<usize>(), mods.len()));
            let mut p = state();
            (p.mods, p.reading) = (mods, false);
        });
    }
}

/// Whether every word of `words` is somewhere in `text`.
fn has(text: &str, words: &str) -> bool {
    let text = text.to_lowercase();
    words.to_lowercase().split_whitespace().all(|w| text.contains(w))
}

/// A setting's value as its file writes it.
fn value(kind: &Kind) -> String {
    match kind {
        Kind::Toggle(on) => on.to_string(),
        Kind::Choice(options, at) => options.get(*at).cloned().unwrap_or_default(),
        Kind::Range(_, _, step, n) if *step >= 1.0 => format!("{n:.0}"),
        Kind::Range(_, _, _, n) => format!("{:?}", (n * 1e6).round() / 1e6),
    }
}

/// `part` (0 to 1) of the way along a range, on one of its steps.
fn along(min: f64, max: f64, step: f64, part: f64) -> f64 {
    (min + ((max - min) * part.clamp(0.0, 1.0) / step).round() * step).clamp(min, max)
}

#[cfg(test)]
#[test]
fn finds_and_steps() {
    assert!(has("Iron chests (1.16.5)", "chest 1.16"));
    assert!(!has("Iron chests", "gold"));
    assert_eq!(along(1.0, 64.0, 1.0, 0.5), 33.0);
    assert_eq!(along(0.0, 1.0, 0.25, 2.0), 1.0);
}

fn save(setting: &Setting) {
    let value = value(&setting.kind);
    match settings::write(setting, &value) {
        Ok(()) => super::log(&format!("{} set to {value} in {}", setting.path, setting.file.display())),
        Err(e) => super::log(&format!("{} not saved: {e}", setting.path)),
    }
}

impl Page {
    fn words(&self) -> String {
        self.ids.first().and_then(|id| self.widgets.text_field(*id)).map(|f| f.value().to_owned()).unwrap_or_default()
    }

    /// Shows a mod's settings, or the mods.
    fn go(&mut self, to: Option<usize>) {
        // Words that led to the mod by one of its settings go on showing that setting.
        let keep = to.and_then(|at| self.mods.get(at)).is_some_and(|m| !has(&m.name, &self.words()));
        (self.open, self.scroll, self.held) = (to, 0.0, None);
        if let (false, Some(id)) = (keep, self.ids.first().copied()) {
            if let Some(field) = self.widgets.text_field_mut(id) {
                field.set_value("");
            }
        }
    }

    /// What the list shows now: which of the mods, or of the open mod's settings.
    fn listed(&self) -> Vec<usize> {
        let words = self.words();
        match self.open.and_then(|at| self.mods.get(at)) {
            Some(open) => (0..open.settings.len()).filter(|i| has(&format!("{} {}", open.settings[*i].label, open.settings[*i].path), &words)).collect(),
            None => (0..self.mods.len()).filter(|i| has(&self.mods[*i].name, &words) || words.trim().len() > 2 && self.mods[*i].settings.iter().any(|s| has(&s.label, &words))).collect(),
        }
    }

    fn end(&self) -> f32 {
        (self.listed().len() as f32 * ROW - list()[3]).max(0.0)
    }

    fn press(&mut self, outcome: Outcome) -> Flow {
        match outcome {
            Outcome::Ignored => return Flow::Continue,
            Outcome::Pressed(id) if self.ids.get(1) == Some(&id) => match self.open {
                Some(_) => self.go(None),
                None => super::browser::leave(),
            },
            _ => self.scroll = self.scroll.min(self.end()),
        }
        Flow::Cancel
    }

    /// Puts the held slider where the mouse is.
    fn slide(&mut self, x: f32) {
        let bar = control(0.0);
        if let Some(Setting { kind: Kind::Range(min, max, step, now), .. }) = self.held.and_then(|i| self.mods.get_mut(self.open?)?.settings.get_mut(i)) {
            *now = along(*min, *max, *step, f64::from((x - bar[0] - 2.0) / (bar[2] - 4.0)));
        }
    }
}

fn list() -> [f32; 4] {
    let [width, height] = size();
    [6.0, 30.0, width - 12.0, height - 76.0]
}

fn control(y: f32) -> [f32; 4] {
    let list = list();
    [list[0] + list[2] - CONTROL - 6.0, y + 2.0, CONTROL, ROW - 4.0]
}

pub(super) fn draw(host: &dyn ClientHost, draw: &mut dyn DrawContext, mouse: [f32; 2]) {
    let [width, height] = draw.size();
    let list = list();
    let p = &mut *state();
    draw.fill([0.0, 0.0, width, height], 0xC010_1010);
    let title = p.open.and_then(|at| p.mods.get(at)).map(|m| m.name.clone());
    if let Some(field) = p.ids.first().and_then(|id| p.widgets.text_field_mut(*id)) {
        field.rect = [6.0, 6.0, width - 12.0, 20.0];
        field.suggestion = field.value().is_empty().then(|| title.as_ref().map_or("Search every mod's settings".to_owned(), |t| format!("Search {t}")));
    }
    if let Some(button) = p.ids.get(1).and_then(|id| p.widgets.button_mut(*id)) {
        (button.rect, button.label) = ([width / 2.0 - 60.0, height - 26.0, 120.0, 20.0], Text::literal(if title.is_some() { "Back to the mods" } else { "Done" }));
    }
    draw.fill(list, 0x6000_0000);
    let rows = p.listed();
    let mut told = None;
    if draw.push_clip(list).is_ok() {
        for (n, &i) in rows.iter().enumerate() {
            let y = list[1] + ROW * n as f32 - p.scroll;
            if y + ROW < list[1] || y > list[1] + list[3] {
                continue;
            }
            let hovered = over([list[0], y, list[2], ROW], mouse) && over(list, mouse);
            if hovered {
                draw.fill([list[0], y, list[2], ROW - 1.0], 0x30FF_FFFF);
            }
            let Some(setting) = p.open.map(|at| &p.mods[at].settings[i]) else {
                draw.text(&p.mods[i].name, [list[0] + 6.0, y + 6.0], 0xFFFF_FFFF, true);
                let count = p.mods[i].settings.len().to_string();
                let x = list[0] + list[2] - 10.0 - draw.text_width(&count);
                draw.text(&count, [x, y + 6.0], 0xFF90_9090, false);
                continue;
            };
            let bar = control(y);
            let label = lines(&setting.label, bar[0] - list[0] - 12.0, 1, |t| draw.text_width(t)).remove(0);
            draw.text(&label, [list[0] + 6.0, y + 6.0], 0xFFE8_E8E8, true);
            let shown = match &setting.kind {
                Kind::Toggle(on) => (if *on { "On" } else { "Off" }).to_owned(),
                kind => value(kind),
            };
            if let Kind::Range(min, max, _, now) = setting.kind {
                draw.fill(bar, 0xFF30_3030);
                draw.fill([bar[0], bar[1], 2.0 + (bar[2] - 4.0) * ((now - min) / (max - min)) as f32, bar[3]], 0xFF50_7050);
            } else {
                draw.fill(bar, if matches!(setting.kind, Kind::Toggle(true)) { 0xFF40_7040 } else { 0xFF48_4848 });
            }
            let shown = lines(&shown, bar[2] - 6.0, 1, |t| draw.text_width(t)).remove(0);
            let x = bar[0] + (bar[2] - draw.text_width(&shown)) / 2.0;
            draw.text(&shown, [x, bar[1] + 4.0], 0xFFFF_FFFF, true);
            if hovered && mouse[0] < bar[0] && !setting.tooltip.is_empty() {
                told = Some(setting.tooltip.lines().take(12).flat_map(|l| lines(l, 240.0, 3, |t| draw.text_width(t))).collect::<Vec<_>>());
            }
        }
        let _ = draw.pop_clip();
    }
    let all = rows.len() as f32 * ROW;
    if all > list[3] {
        let bar = (list[3] * list[3] / all).max(12.0);
        draw.fill([list[0] + list[2] - 2.0, list[1] + (list[3] - bar) * p.scroll / (all - list[3]), 2.0, bar], 0xFFC0_C0C0);
    }
    if rows.is_empty() {
        draw.text(if p.reading { "Reading..." } else { "Nothing found." }, [list[0] + 8.0, list[1] + 8.0], 0xFFC0_C0C0, true);
    }
    let said = title.unwrap_or_else(|| "Click a mod to see its settings.".to_owned()) + if p.open.is_some() { ": changes may need a restart." } else { "" };
    let said = lines(&said, width - 12.0, 1, |t| draw.text_width(t)).remove(0);
    draw.text(&said, [6.0, height - 40.0], 0xFFFF_FFA0, true);
    let _ = p.widgets.draw(draw, host, mouse);
    if let Some(told) = told {
        let wide = told.iter().map(|t| draw.text_width(t)).fold(0.0, f32::max);
        let at = [mouse[0].min(width - wide - 18.0), mouse[1]];
        let _ = draw.gui_tooltip(&told.into_iter().map(Text::literal).collect::<Vec<_>>(), at);
    }
}

pub(super) fn pressed(host: &dyn ClientHost, at: [f32; 2], button: i32, modifiers: u32) -> Flow {
    let list = list();
    let mut p = state();
    let outcome = p.widgets.mouse_pressed(host, at, button, modifiers);
    if outcome != Outcome::Ignored {
        return p.press(outcome);
    }
    let row = ((at[1] - list[1] + p.scroll) / ROW) as usize;
    let Some(i) = over(list, at).then(|| p.listed().get(row).copied()).flatten() else { return Flow::Cancel };
    let Some(open) = p.open else {
        p.go(Some(i));
        return Flow::Cancel;
    };
    if !over(control(list[1] + ROW * row as f32 - p.scroll), at) {
        return Flow::Cancel;
    }
    let setting = &mut p.mods[open].settings[i];
    match &mut setting.kind {
        Kind::Toggle(on) => *on = !*on,
        // The other mouse button goes back.
        Kind::Choice(options, now) => *now = (*now + if button == 0 { 1 } else { options.len() - 1 }) % options.len(),
        Kind::Range(..) => {
            p.held = Some(i);
            p.slide(at[0]);
            return Flow::Cancel; // saved when let go
        }
    }
    save(setting);
    Flow::Cancel
}

pub(super) fn released(button: i32) -> Flow {
    let mut p = state();
    p.widgets.mouse_released(button);
    if let (Some(i), Some(open)) = (p.held.take(), p.open) {
        save(&p.mods[open].settings[i]);
    }
    Flow::Cancel
}

pub(super) fn dragged(host: &dyn ClientHost, at: [f32; 2], button: i32) -> Flow {
    let mut p = state();
    if p.held.is_some() {
        p.slide(at[0]);
    } else {
        p.widgets.mouse_dragged(host, at, button);
    }
    Flow::Cancel
}

pub(super) fn scrolled(by: f32) -> Flow {
    let mut p = state();
    p.scroll = (p.scroll - by * ROW * 1.5).clamp(0.0, p.end());
    Flow::Cancel
}

pub(super) fn key(host: &dyn ClientHost, key: &str, modifiers: u32) -> Flow {
    let mut p = state();
    let outcome = p.widgets.key_pressed(host, key, modifiers);
    p.press(outcome)
}

pub(super) fn typed(host: &dyn ClientHost, c: char) -> Flow {
    let mut p = state();
    if p.widgets.focused() != Some(p.ids[0]) {
        let field = p.ids[0];
        p.widgets.set_focus(host, Some(field));
    }
    p.widgets.char_typed(host, c);
    p.scroll = 0.0;
    Flow::Cancel
}
