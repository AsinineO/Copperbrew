//! The mods' own settings files (`config/`), as rows for their page in Options > Mods: every loader and
//! version keeps them as text, one setting a line, with what it is and may be in the comments above it.
//! Only the standard library, so `rustc --test settings.rs` checks it alone.

use std::path::{Path, PathBuf};

/// What a setting is, with its value now.
#[derive(Debug, PartialEq)]
pub enum Kind {
    Toggle(bool),
    /// The options, and which it is.
    Choice(Vec<String>, usize),
    /// Smallest, largest, step, value.
    Range(f64, f64, f64, f64),
}

#[derive(Debug)]
pub struct Setting {
    pub file: PathBuf,
    /// Its name in the file with the sections it is in, for finding it again.
    pub path: String,
    pub label: String,
    pub tooltip: String,
    pub kind: Kind,
}

/// One line that sets something: where its value starts and ends, and the sections around it.
struct Line<'a> {
    path: String,
    name: &'a str,
    value: std::ops::Range<usize>,
}

/// Walks a file's settings, telling `each` the line's number, what it sets and the comment above it.
fn walk<'a>(text: &'a str, json: bool, mut each: impl FnMut(usize, Line<'a>, &str)) {
    let mut sections: Vec<String> = Vec::new();
    let mut comment = String::new();
    let mut inside_list = 0;
    for (number, whole) in text.lines().enumerate() {
        let line = whole.trim();
        let start = whole.len() - whole.trim_start().len();
        if let Some(said) = line.strip_prefix('#').or_else(|| line.strip_prefix("//")).or_else(|| line.strip_prefix('*')).or_else(|| line.strip_prefix("/*")) {
            let said = said.trim().trim_end_matches("*/").trim();
            if !said.is_empty() && !said.starts_with("###") && !said.starts_with("---") {
                if !comment.is_empty() {
                    comment.push('\n');
                }
                comment.push_str(said);
            }
            continue;
        }
        if inside_list > 0 {
            if line.starts_with([']', '>']) {
                inside_list -= 1;
            }
            continue;
        }
        if line.starts_with('[') && line.ends_with(']') && !json {
            sections = vec![line.trim_matches(['[', ']']).replace('"', "")];
            comment.clear();
            continue;
        }
        if line.starts_with('}') {
            sections.pop();
            comment.clear();
            continue;
        }
        if let Some(name) = line.strip_suffix('{') {
            let name = name.trim().trim_end_matches([':', '=']).trim().trim_matches('"');
            if number > 0 || !name.is_empty() {
                sections.push(name.to_owned());
            }
            comment.clear();
            continue;
        }
        // `key = value`, `"key": value,` or 1.12.2's `B:key=value`; an opened list is skipped.
        let quoted = line.starts_with('"').then(|| line[1..].find('"').map(|i| i + 2)).flatten();
        let from = quoted.unwrap_or(0);
        let sign = if json { line[from..].find(':') } else { line[from..].find('=') }.map(|i| i + from);
        let Some(sign) = sign else {
            if line.ends_with(['[', '<']) {
                inside_list += 1;
            }
            comment.clear();
            continue;
        };
        let after = &line[sign + 1..];
        let value = after.trim().trim_end_matches(',').trim_end();
        if value.ends_with('[') || value.ends_with('<') {
            inside_list += 1;
            comment.clear();
            continue;
        }
        let at = start + sign + 1 + (after.len() - after.trim_start().len());
        let mut name = line[..sign].trim();
        if !json && name.as_bytes().get(1) == Some(&b':') {
            name = &name[2..]; // the kind of value, in 1.12.2 and older
        }
        let name = name.trim_matches('"');
        let path = sections.iter().filter(|s| !s.is_empty()).map(String::as_str).chain([name]).collect::<Vec<_>>().join(".");
        each(number, Line { path, name, value: at..at + value.len() }, &comment);
        comment.clear();
    }
}

fn is_json(file: &Path) -> bool {
    matches!(file.extension().and_then(|e| e.to_str()), Some("json" | "json5" | "jsonc"))
}

/// The number after `mark` in `text`, and what follows it.
fn number_after<'a>(text: &'a str, mark: &str) -> Option<(f64, &'a str)> {
    let rest = text[text.find(mark)? + mark.len()..].trim_start_matches([' ', ':', '\t']);
    let end = rest.find(|c: char| !(c.is_ascii_digit() || matches!(c, '-' | '.' | 'E' | 'e' | '+'))).unwrap_or(rest.len());
    rest[..end].trim_end_matches('.').parse().ok().map(|n| (n, &rest[end..]))
}

/// The smallest and largest value a comment documents ("Range: 0 ~ 64", "[range: 0.0 ~ 1.0, ...]", "Range: > 0").
fn range(comment: &str) -> (Option<f64>, Option<f64>) {
    let low = comment.to_ascii_lowercase();
    if let Some((min, rest)) = number_after(&low, "range") {
        let max = rest.trim_start().strip_prefix(['~', '-']).and_then(|_| number_after(rest, if rest.trim_start().starts_with('~') { "~" } else { "-" }));
        return (Some(min), max.map(|m| m.0));
    }
    (number_after(&low, "range: >").or_else(|| number_after(&low, "min")).map(|n| n.0), number_after(&low, "range: <").or_else(|| number_after(&low, "max")).map(|n| n.0))
}

fn kind(value: &str, comment: &str) -> Option<Kind> {
    if let Ok(on) = value.to_ascii_lowercase().parse() {
        return Some(Kind::Toggle(on));
    }
    if let Ok(now) = value.trim_end_matches(['d', 'f', 'D', 'F']).parse::<f64>() {
        if !now.is_finite() || value.is_empty() {
            return None;
        }
        let whole = !value.contains(['.', 'e', 'E']);
        let (min, max) = range(comment);
        // shortcut: a slider needs ends; where the mod names none, or billions, ten times the value either way.
        let far = (now.abs() * 10.0).max(if whole { 10.0 } else { 1.0 });
        let sane = |n: f64| n.abs() <= 1_000_000.0;
        let min = min.filter(|n| sane(*n)).unwrap_or(if now < 0.0 { -far } else { 0.0 }).min(now);
        let max = max.filter(|n| sane(*n)).unwrap_or(far).max(now);
        if min >= max {
            return None;
        }
        let step = if whole { 1.0 } else if max - min > 100.0 { 0.1 } else { 0.01_f64.min((max - min) / 100.0) };
        return Some(Kind::Range(min, max, step, now));
    }
    let now = value.trim_matches('"');
    let allowed = ["Allowed Values:", "Valid values:", "valid: ["].iter().find_map(|mark| {
        let rest = comment[comment.find(mark)? + mark.len()..].lines().next()?;
        Some(rest.split(']').next()?.trim_matches(['[', ' ']).split(',').map(|o| o.trim().trim_matches('"').to_owned()).filter(|o| !o.is_empty()).collect::<Vec<_>>())
    })?;
    let at = allowed.iter().position(|o| o.eq_ignore_ascii_case(now))?;
    (allowed.len() > 1).then_some(Kind::Choice(allowed, at))
}

/// "enableFancy_stuff" as "Enable fancy stuff".
pub fn words(name: &str) -> String {
    let mut out = String::new();
    let mut before = ' ';
    for c in name.chars() {
        if matches!(c, '_' | '-' | '.' | ' ') {
            if !out.ends_with(' ') {
                out.push(' ');
            }
        } else if c.is_uppercase() && before.is_lowercase() {
            out.push(' ');
            out.extend(c.to_lowercase());
        } else {
            out.push(c);
        }
        before = c;
    }
    let mut letters = out.trim().chars();
    letters.next().map(|c| c.to_uppercase().chain(letters).collect()).unwrap_or_default()
}

/// The settings of one file.
pub fn read(file: &Path) -> Vec<Setting> {
    let Ok(text) = std::fs::read_to_string(file) else { return Vec::new() };
    let mut all = Vec::new();
    walk(&text, is_json(file), |number, line, comment| {
        let value = &text.lines().nth(number).unwrap_or_default()[line.value.clone()];
        if let Some(kind) = kind(value, comment).filter(|_| !line.name.starts_with('_') && !line.name.to_ascii_lowercase().contains("version")) {
            all.push(Setting { file: file.to_owned(), label: words(line.name), tooltip: comment.to_owned(), path: line.path, kind });
        }
    });
    all
}

/// Writes `value` as what `setting` is set to, everything else in its file left as it is.
pub fn write(setting: &Setting, value: &str) -> std::io::Result<()> {
    let text = std::fs::read_to_string(&setting.file)?;
    let mut place = None;
    walk(&text, is_json(&setting.file), |number, line, _| {
        if line.path == setting.path && place.is_none() {
            place = Some((number, line.value));
        }
    });
    let (number, value_at) = place.ok_or_else(|| std::io::Error::other("the setting is not in its file any more"))?;
    let start = text.split_inclusive('\n').take(number).map(str::len).sum::<usize>();
    let (from, to) = (start + value_at.start, start + value_at.end);
    let old = &text[from..to];
    let value = match (&setting.kind, old.starts_with('"')) {
        (Kind::Choice(..), true) => format!("\"{value}\""),
        (Kind::Range(..), _) if old.contains('.') && !value.contains('.') => format!("{value}.0"),
        _ => value.to_owned(),
    };
    std::fs::write(&setting.file, format!("{}{value}{}", &text[..from], &text[to..]))
}

/// Every settings file under `folder`, but not copies kept beside them.
pub fn files(folder: &Path, into: &mut Vec<PathBuf>) {
    let Ok(entries) = std::fs::read_dir(folder) else { return };
    let mut paths: Vec<PathBuf> = entries.flatten().map(|e| e.path()).collect();
    paths.sort();
    for path in paths {
        if path.is_dir() {
            files(&path, into);
        } else if matches!(path.extension().and_then(|e| e.to_str()), Some("toml" | "cfg" | "json" | "json5" | "jsonc" | "properties")) {
            into.push(path);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn reads(name: &str, text: &str, set: &str, to: &str) -> (Vec<(String, Kind)>, String) {
        let file = std::env::temp_dir().join(format!("copperbrew-{}-{name}", std::process::id()));
        std::fs::write(&file, text).unwrap();
        let all = read(&file);
        if let Some(setting) = all.iter().find(|s| s.path == set) {
            write(setting, to).unwrap();
        }
        let after = std::fs::read_to_string(&file).unwrap();
        std::fs::remove_file(&file).unwrap();
        (all.into_iter().map(|s| (s.path, s.kind)).collect(), after)
    }

    #[test]
    fn toml() {
        let text = "[client]\r\n\t#How far.\r\n\t#Range: 1 ~ 64\r\n\tfar = 8\r\n\t#Allowed Values: LEFT, RIGHT\r\n\tside = \"LEFT\"\r\n\tnames = [\"a = b\"]\r\n";
        let (all, after) = reads("a.toml", text, "client.side", "RIGHT");
        assert_eq!(all[0], ("client.far".into(), Kind::Range(1.0, 64.0, 1.0, 8.0)));
        assert_eq!(all[1], ("client.side".into(), Kind::Choice(vec!["LEFT".into(), "RIGHT".into()], 0)));
        assert_eq!(after, text.replace("side = \"LEFT\"", "side = \"RIGHT\""));
    }

    #[test]
    fn old_forge() {
        let text = "# Configuration file\n\ngeneral {\n    # Fast? [default: true]\n    B:fastMode=true\n    # Speed [range: 0.5 ~ 2.0, default: 1.0]\n    D:\"the speed\"=1.0\n    S:list <\n        a=1\n     >\n}\n";
        let (all, after) = reads("b.cfg", text, "general.the speed", "2");
        assert_eq!(all.len(), 2);
        assert_eq!(all[0], ("general.fastMode".into(), Kind::Toggle(true)));
        assert!(after.contains("\"the speed\"=2.0\n"));
    }

    #[test]
    fn json() {
        let text = "{\n  // Shown\n  \"hud\": {\n    \"shown\": false,\n    \"size\": 3\n  },\n  \"config_version\": 2,\n  \"last\": true\n}\n";
        let (all, after) = reads("c.json5", text, "hud.shown", "true");
        assert_eq!(all.iter().map(|a| a.0.as_str()).collect::<Vec<_>>(), ["hud.shown", "hud.size", "last"]);
        assert_eq!(after, text.replace("false", "true"));
    }

    #[test]
    fn names() {
        assert_eq!(words("enableFancy_stuff"), "Enable fancy stuff");
    }
}
