//! Version comparison and requirement matching for the formats mod jars use: Fabric's
//! predicates (`>=0.15 <1.0`, `~1.2`, `^1.2`, `1.21.x`, `*`) and Maven ranges (`[1.0,2.0)`).

use std::cmp::Ordering;

#[derive(Debug, PartialEq, Eq, PartialOrd, Ord)]
enum Part {
    // Text sorts before numbers so that `1.0-beta` < `1.0.0`; good enough for mod versions.
    Text(String),
    Num(u64),
}

fn parts(v: &str) -> Vec<Part> {
    // Build metadata after `+` does not affect ordering (semver); `0.156.3+26.3` is `0.156.3`.
    let v = v.split('+').next().unwrap_or(v).trim().trim_end_matches('-');
    let v = v.strip_prefix('v').unwrap_or(v);
    v.split(|c: char| c == '.' || c == '-' || c == '_')
        .filter(|s| !s.is_empty())
        .map(|s| s.parse::<u64>().map(Part::Num).unwrap_or_else(|_| Part::Text(s.to_ascii_lowercase())))
        .collect()
}

/// Whether a part one version has more of makes it earlier: `1.0-beta` comes before `1.0`, `1.0.build5` after it.
fn earlier(p: &Part) -> bool {
    matches!(p, Part::Text(t) if ["alpha", "beta", "milestone", "rc", "cr", "snapshot", "pre", "dev"].iter().any(|w| t.starts_with(w)) || t == "a" || t == "b")
}

/// Compares two versions part by part; missing trailing parts count as zero.
pub fn compare(a: &str, b: &str) -> Ordering {
    let (a, b) = (parts(a), parts(b));
    for i in 0..a.len().max(b.len()) {
        match (a.get(i), b.get(i)) {
            (Some(p @ Part::Text(_)), None) if !earlier(p) => return Ordering::Greater,
            (None, Some(p @ Part::Text(_))) if !earlier(p) => return Ordering::Less,
            _ => {}
        }
        let x = a.get(i).unwrap_or(&Part::Num(0));
        let y = b.get(i).unwrap_or(&Part::Num(0));
        match x.cmp(y) {
            Ordering::Equal => continue,
            o => return o,
        }
    }
    Ordering::Equal
}

/// The first `n` numeric parts, with the last one incremented: the upper bound of `~` and `^`.
fn bump(v: &str, keep: usize) -> String {
    let nums: Vec<u64> = parts(v).into_iter().map_while(|p| if let Part::Num(n) = p { Some(n) } else { None }).collect();
    let keep = keep.min(nums.len()).max(1);
    let mut out: Vec<u64> = nums.into_iter().take(keep).collect();
    if out.is_empty() {
        out.push(0);
    }
    *out.last_mut().unwrap() += 1;
    out.iter().map(u64::to_string).collect::<Vec<_>>().join(".")
}

fn fabric_term(term: &str, have: &str) -> bool {
    let term = term.trim();
    if term.is_empty() || term == "*" {
        return true;
    }
    for (op, f) in [
        (">=", (|o| o != Ordering::Less) as fn(Ordering) -> bool),
        ("<=", |o| o != Ordering::Greater),
        (">", |o| o == Ordering::Greater),
        ("<", |o| o == Ordering::Less),
        ("=", |o| o == Ordering::Equal),
    ] {
        if let Some(v) = term.strip_prefix(op) {
            return f(compare(have, v.trim()));
        }
    }
    if let Some(v) = term.strip_prefix('~') {
        return compare(have, v) != Ordering::Less && compare(have, &bump(v, 2)) == Ordering::Less;
    }
    if let Some(v) = term.strip_prefix('^') {
        return compare(have, v) != Ordering::Less && compare(have, &bump(v, 1)) == Ordering::Less;
    }
    if term.ends_with(".x") || term.ends_with(".X") || term.ends_with(".*") {
        let prefix = &term[..term.len() - 2];
        let n = parts(prefix).len();
        return compare(have, prefix) != Ordering::Less && compare(have, &bump(prefix, n)) == Ordering::Less;
    }
    compare(have, term) == Ordering::Equal
}

fn maven_range(range: &str, have: &str) -> bool {
    let range = range.trim();
    let (lo_inc, hi_inc) = (range.starts_with('['), range.ends_with(']'));
    let inner = &range[1..range.len() - 1];
    match inner.split_once(',') {
        None => compare(have, inner.trim()) == Ordering::Equal,
        Some((lo, hi)) => {
            let (lo, hi) = (lo.trim(), hi.trim());
            let lo_ok = lo.is_empty() || {
                let o = compare(have, lo);
                o == Ordering::Greater || (lo_inc && o == Ordering::Equal)
            };
            let hi_ok = hi.is_empty() || {
                let o = compare(have, hi);
                o == Ordering::Less || (hi_inc && o == Ordering::Equal)
            };
            lo_ok && hi_ok
        }
    }
}

/// Whether version `have` meets `requirement`, in either format. Alternatives joined with
/// `||` (written by this crate for Fabric's arrays) are ORed; space-separated Fabric terms
/// are ANDed. A bare Maven version such as `1.2` is a minimum, as Forge treats it.
pub fn satisfies(have: &str, requirement: &str) -> bool {
    requirement.split("||").any(|alt| {
        let alt = alt.trim();
        if alt.is_empty() || alt == "*" {
            return true;
        }
        if (alt.starts_with('[') || alt.starts_with('(')) && (alt.ends_with(']') || alt.ends_with(')')) {
            // Maven allows several ranges joined by commas: [1,2),[3,4)
            let mut ranges = vec![];
            let mut depth = 0;
            let mut start = 0;
            for (i, c) in alt.char_indices() {
                match c {
                    '[' | '(' => {
                        if depth == 0 {
                            start = i;
                        }
                        depth += 1
                    }
                    ']' | ')' => {
                        depth -= 1;
                        if depth == 0 {
                            ranges.push(&alt[start..=i]);
                        }
                    }
                    _ => {}
                }
            }
            return ranges.iter().any(|r| maven_range(r, have));
        }
        if alt.chars().next().is_some_and(|c| c.is_ascii_digit()) && !alt.contains(' ') && !alt.ends_with(".x") {
            // Fabric reads a bare version as exact; Forge as a minimum. The loader decides.
            return fabric_term(alt, have);
        }
        alt.split_whitespace().all(|t| fabric_term(t, have))
    })
}

/// Forge's reading of a bare version: a minimum.
pub fn satisfies_forge(have: &str, requirement: &str) -> bool {
    let r = requirement.trim();
    if r.chars().next().is_some_and(|c| c.is_ascii_digit()) {
        return compare(have, r) != Ordering::Less;
    }
    satisfies(have, r)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn words_at_the_end() {
        assert!(satisfies("1.7.10-0.3.2.jenkins191", "[1.7.10-0.3.2,)"));
        assert!(!satisfies("1.0-beta", "[1.0,)"));
    }

    #[test]
    fn comparisons() {
        assert_eq!(compare("1.21.1", "1.21"), Ordering::Greater);
        assert_eq!(compare("0.156.3+26.3", "0.156.3"), Ordering::Equal);
        assert_eq!(compare("26.1.2-Fabric-6.1.3", "1.21.1-Fabric-5.1.9"), Ordering::Greater);
        assert_eq!(compare("1.0-beta", "1.0.0"), Ordering::Less);
    }

    #[test]
    fn fabric_predicates() {
        assert!(satisfies("26.1.2-Fabric-6.1.3", ">=26.1.2-Fabric-6.1.3"));
        assert!(!satisfies("1.21.1-Fabric-5.1.9", ">=26.1.2-Fabric-6.1.3"));
        assert!(satisfies("0.7.4", ">=0.6.10 <1.0.0"));
        assert!(!satisfies("1.0.0", ">=0.6.10 <1.0.0"));
        assert!(satisfies("26.3", "26.3"));
        assert!(!satisfies("26.3", "26.4"));
        assert!(satisfies("26.1.2", ">=26.1-"));
        assert!(satisfies("1.21.4", "1.21.x"));
        assert!(!satisfies("1.22", "1.21.x"));
        assert!(satisfies("1.2.9", "~1.2"));
        assert!(!satisfies("1.3", "~1.2"));
        assert!(satisfies("1.9", "^1.2"));
        assert!(satisfies("1.21.1", ">=1.21 || 1.20.x"));
    }

    #[test]
    fn maven_ranges() {
        assert!(satisfies("1.20.1", "[1.19.3,1.21)"));
        assert!(!satisfies("1.21", "[1.19.3,1.21)"));
        assert!(satisfies("4.13.0", "[4.13.0,)"));
        assert!(satisfies("1.0.1.10", "[1.0.1.10]"));
        assert!(satisfies("5", "[1,2),[4,6)"));
        assert!(satisfies_forge("4.2", "4.1"));
    }
}
