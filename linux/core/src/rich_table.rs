//! What a table can work out by itself: rows that do not have as many cells as the heading, which
//! columns stand right, and which one column gets quiet bars beside its numbers. The phone's is
//! `TableLogic.kt`; both are tested against `table-columns.json`.

use crate::rich_blocks::number;

/// The most columns a row with too many cells can make.
const MOST: usize = 8;

/// The cells of one line. `code`: a `|` between two backticks is a character, not an edge.
fn split(line: &str, code: bool) -> Vec<String> {
    let s = line.trim();
    let s = s.strip_prefix('|').unwrap_or(s);
    let s = if s.ends_with("\\|") { s } else { s.strip_suffix('|').unwrap_or(s) };
    let (mut out, mut cur, mut shut) = (Vec::new(), String::new(), 0);
    let mut chars = s.char_indices().peekable();
    while let Some((i, ch)) = chars.next() {
        if ch == '\\' && chars.peek().is_some_and(|n| n.1 == '|') {
            chars.next();
            cur.push('|');
            continue;
        }
        if code && ch == '`' && i >= shut {
            shut = s[i + 1..].find('`').map_or(shut, |n| i + n + 2);
        }
        if ch == '|' && i >= shut {
            out.push(std::mem::take(&mut cur).trim().to_owned());
        } else {
            cur.push(ch);
        }
    }
    out.push(cur.trim().to_owned());
    out
}

pub(crate) fn split_plain(line: &str) -> Vec<String> {
    split(line, false)
}

/// The cells of a row under `n` headings: with more than that, a `|` inside code may be why.
pub(crate) fn cells(line: &str, n: usize) -> Vec<String> {
    let all = split(line, false);
    if all.len() <= n {
        return all;
    }
    let code = split(line, true);
    if code.len() < all.len() && code.len() >= n {
        code
    } else {
        all
    }
}

/// Every row as wide as the table, and nothing lost: a missing cell is empty, one too many gets a
/// column without a heading, and what is over [`MOST`] columns stands together in the last. Gives
/// how many columns there are.
pub(crate) fn fit(rows: &mut [Vec<String>], n: usize) -> usize {
    for r in rows.iter_mut() {
        let said = r.iter().rposition(|c| !c.is_empty()).map_or(0, |i| i + 1);
        r.truncate(said.max(n));
    }
    let wide = rows.iter().map(Vec::len).max().unwrap_or(0).min(MOST.max(n)).max(n);
    for r in rows.iter_mut() {
        if r.len() > wide {
            let over: Vec<String> = r.drain(wide - 1..).filter(|c| !c.is_empty()).collect();
            r.push(over.join(" · "));
        }
        r.resize(wide, String::new());
    }
    wide
}

// ---- numbers ----

/// Units whose amounts can be compared by length: twice the number is twice as much. Degrees,
/// scores and years are not. The first name stands for all.
const UNITS: &[&str] = &[
    "%",
    "$",
    "€",
    "£",
    "mm",
    "cm",
    "m",
    "km",
    "in",
    "ft",
    "yd",
    "mi mile miles",
    "mg",
    "g",
    "kg",
    "t",
    "lb lbs",
    "oz",
    "ml mL",
    "cl",
    "dl",
    "l L",
    "B",
    "KB kB",
    "MB",
    "GB",
    "TB",
    "KiB",
    "MiB",
    "GiB",
    "TiB",
    "ms",
    "s sec secs second seconds",
    "min mins minute minutes",
    "h hr hrs hour hours",
    "day days",
    "week weeks",
    "month months",
    "year years",
    "W",
    "kW",
    "MW",
    "Wh",
    "kWh",
    "MWh",
    "kcal",
    "cal",
    "mAh",
    "km/h",
    "mph",
    "Mbps",
    "Gbps",
    "MB/s",
    "GB/s",
];

fn unit(name: &str) -> Option<&'static str> {
    UNITS.iter().find(|l| !name.is_empty() && l.split(' ').any(|n| n == name)).and_then(|l| l.split(' ').next())
}

/// "12.5 kg" is 12.5 of "kg", "$1,310" is 1310 of "$", "-$20" is -20 of "$", "$12/mo" is 12 of
/// "$/mo", "4" is 4 of "". `None`: not an amount.
pub(crate) fn amount(cell: &str) -> Option<(f64, String)> {
    let t = cell.trim();
    // A plus or a minus stands before the money, not behind it.
    let Some(rest) = t.strip_prefix(['+', '-', '−']).filter(|r| r.starts_with(|c| ".0123456789$€£".contains(c))) else { return unsigned(t) };
    unsigned(rest).map(|(v, u)| (if t.starts_with('+') { v } else { 0.0 - v }, u))
}

fn unsigned(t: &str) -> Option<(f64, String)> {
    let sign = ["$", "€", "£"].into_iter().find(|s| t.starts_with(s)).unwrap_or("");
    if let Some(v) = number(t) {
        return Some((v, if t.ends_with('%') { "%" } else { sign }.to_owned()));
    }
    if !sign.is_empty() {
        let (v, per) = t.split_once('/')?;
        let per = per.trim();
        let word = (1..=8).contains(&per.len()) && per.bytes().all(|b| b.is_ascii_alphabetic());
        return number(v).filter(|_| word).map(|v| (v, format!("{sign}/{}", per.to_lowercase())));
    }
    let end = t.find(|c: char| !"-.,0123456789".contains(c))?;
    let u = unit(t[end..].trim())?;
    number(&t[..end]).map(|v| (v, u.to_owned()))
}

/// The numbers of a column (`None`: a gap) and their one unit. `None` when a cell is something
/// else, the units differ, or it is mostly gaps.
fn column(cells: &[&str]) -> Option<(Vec<Option<f64>>, String)> {
    let mut all = Vec::with_capacity(cells.len());
    let mut unit: Option<String> = None;
    for c in cells {
        if matches!(c.trim(), "" | "-" | "–" | "—") {
            all.push(None);
            continue;
        }
        let (v, u) = amount(c)?;
        if *unit.get_or_insert_with(|| u.clone()) != u {
            return None;
        }
        all.push(Some(v));
    }
    let said = all.iter().flatten().count();
    let gaps = all.len() - said;
    if gaps > 0 && (said < 2 || said <= gaps) {
        return None;
    }
    unit.map(|u| (all, u))
}

/// What a column is sorted by when it holds numbers; `None`: by its words.
pub fn numbers(cells: &[&str]) -> Option<Vec<Option<f64>>> {
    let plain: Option<Vec<f64>> = cells.iter().map(|c| number(c)).collect();
    match plain.filter(|p| !p.is_empty()) {
        Some(p) => Some(p.into_iter().map(Some).collect()),
        None => column(cells).map(|c| c.0),
    }
}

fn of<'a>(rows: &'a [Vec<&'a str>], c: usize) -> Vec<&'a str> {
    rows.iter().map(|r| r.get(c).copied().unwrap_or("")).collect()
}

/// Which columns stand right, heading and all: what is `marked` so, and every column of numbers
/// but the first, which names the rows.
pub fn rights(rows: &[Vec<&str>], n: usize, marked: &[bool]) -> Vec<bool> {
    (0..n).map(|c| marked.get(c).copied().unwrap_or(false) || c > 0 && numbers(&of(rows, c)).is_some()).collect()
}

// ---- finding a row ----

/// From this many rows on a table has a field to filter it with.
pub const FILTER_FROM: usize = 12;

/// The rows that have every word of `typed` somewhere in them, whatever its case; all of them when
/// nothing is typed.
pub fn matching(rows: &[Vec<&str>], typed: &str) -> Vec<usize> {
    let words: Vec<String> = typed.to_lowercase().split_whitespace().map(str::to_owned).collect();
    let has = |r: &Vec<&str>| words.iter().all(|w| r.iter().any(|c| c.to_lowercase().contains(w)));
    rows.iter().enumerate().filter(|(_, r)| has(r)).map(|(i, _)| i).collect()
}

// ---- bars ----

/// The column with bars, and how long each row's is, from 0 to 1; `None`: that row has none.
#[derive(Clone, Debug, PartialEq)]
pub struct Bars {
    pub col: usize,
    pub parts: Vec<Option<f64>>,
}

const SUMS: &[&str] = &["total", "sum", "subtotal", "average", "avg", "mean", "median", "overall", "all"];

/// The one column whose amounts are worth seeing as lengths, or `None`, which is what most tables
/// get: at least three amounts of one unit, told by the cells or by the heading ("Weight (kg)"),
/// none under zero, and different enough to see. Bare numbers may be years, ranks or ids and never
/// get any. With several such columns only a single one of percentages does. A row that sums up the
/// others has no bar.
pub fn bars(head: &[&str], rows: &[Vec<&str>]) -> Option<Bars> {
    let mut found: Vec<(Bars, String)> = (1..head.len()).filter_map(|c| bar(head, rows, c)).collect();
    if found.len() > 1 {
        found.retain(|f| f.1 == "%");
    }
    if found.len() == 1 {
        found.pop().map(|f| f.0)
    } else {
        None
    }
}

fn bar(head: &[&str], rows: &[Vec<&str>], c: usize) -> Option<(Bars, String)> {
    let (all, own) = column(&of(rows, c))?;
    let h = head[c].trim();
    let named = if h.ends_with('%') { "%" } else { h.strip_suffix(')').and_then(|h| h.rsplit_once('(')).map_or("", |h| h.1.trim()) };
    let unit = if own.is_empty() { unit(named)?.to_owned() } else { own };
    let (last, others) = all.split_last()?;
    let others: Vec<f64> = others.iter().flatten().copied().collect();
    let sums_up = last.is_some_and(|l| l > 0.0 && others.len() >= 3 && (others.iter().sum::<f64>() - l).abs() <= l * 0.005);
    let shown: Vec<Option<f64>> = all
        .iter()
        .enumerate()
        .map(|(r, v)| {
            let name: String = rows[r].first().copied().unwrap_or("").to_lowercase().chars().take_while(char::is_ascii_lowercase).collect();
            v.filter(|_| !(SUMS.contains(&name.as_str()) || sums_up && r + 1 == all.len()))
        })
        .collect();
    let said = || shown.iter().flatten().copied();
    let (low, top) = said().fold((f64::MAX, 0f64), |(l, t), v| (l.min(v), t.max(v)));
    if said().count() < 3 || low < 0.0 || top <= 0.0 || low > top * 0.7 {
        return None;
    }
    Some((Bars { col: c, parts: shown.iter().map(|v| v.map(|v| v / top)).collect() }, unit))
}
