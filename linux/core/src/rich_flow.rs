//! How an answer that is still arriving is let out: word by word at an even pace, however
//! unevenly it comes, and never far behind. Decides *what* of the text is drawn; the app draws
//! the newest of it softly. Times are milliseconds of any clock that only goes forward.

use std::collections::VecDeque;

use crate::rich;

/// The numbers of the motion, the same on the phone.
pub mod timing {
    /// A new word goes from nothing to full strength in this time, easing out.
    pub const FADE_MS: f64 = 250.0;
    /// How soft a word is when it begins to show.
    pub const BLUR_PX: f64 = 6.0;
    /// What arrives is let out over this time, so a burst becomes a flow.
    pub const SPREAD_MS: f64 = 320.0;
    /// A word whose end has not come is shown as it is after this time.
    pub const WORD_WAIT_MS: f64 = 400.0;
    /// The same for a line of code, and for a link that is not closed.
    pub const LINE_WAIT_MS: f64 = 1000.0;
    /// When the answer is complete, the rest is out in this time.
    pub const END_MS: f64 = 300.0;
    /// More than this many letters waiting are shown at once and do not move.
    pub const BACKLOG_CHARS: usize = 2000;
    /// An answer that ended is whole and still this long after its end, whatever happened to the
    /// frames that were to bring it in.
    pub const SETTLED_MS: f64 = END_MS + FADE_MS + 500.0;
    /// After this long without a frame (the window was away) nothing is played back.
    pub const AWAY_MS: f64 = 700.0;
    /// How fast the page follows a line that was added: most of the way in this time.
    pub const GLIDE_MS: f64 = 90.0;
}
use timing::*;

/// Which code block the text is in: its mark and how many of them close it.
type Code = Option<(char, usize)>;

struct Cut {
    end: usize,
    weight: f64,
    at: f64,
    code: Code,
}

/// Why the text after the last cut is not let out yet.
#[derive(Clone, Copy, PartialEq, Debug)]
enum Hold {
    /// Nothing is there.
    Empty,
    Word,
    Line,
    /// A table, a card, a formula: shown once, whole.
    Block,
}

/// What a frame brought.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Step {
    Nothing,
    /// More words; they come in softly.
    Words,
    /// A lot at once, or a text that was changed: drawn as it is.
    All,
}

#[derive(Default)]
pub struct Flow {
    text: String,
    done: bool,
    cuts: VecDeque<Cut>,
    /// How far the text is cut up, and in which code block that is.
    scanned: usize,
    code: Code,
    shown: usize,
    shown_code: Code,
    hold: Option<Hold>,
    tail_since: f64,
    credit: f64,
    last: Option<f64>,
    jump: bool,
}

impl Flow {
    /// An answer whose first `text` was there before anyone looked: it is simply there.
    pub fn opened(text: &str, done: bool, now: f64) -> Flow {
        let mut f = Flow::default();
        f.arrive(text, done, now);
        f.jump = true;
        f
    }

    /// The whole text so far. `done` when no more will come.
    pub fn arrive(&mut self, text: &str, done: bool, now: f64) {
        if self.text == text && self.done == done {
            return;
        }
        if text.get(..self.scanned).is_none_or(|t| t != &self.text[..self.scanned]) {
            // Not what was cut up: from the last word shown on, or all of it anew.
            self.cuts.clear();
            if text.get(..self.shown).is_some_and(|t| t == &self.text[..self.shown]) {
                (self.scanned, self.code) = (self.shown, self.shown_code);
            } else {
                (self.scanned, self.shown, self.code, self.shown_code) = (0, 0, None, None);
                self.jump = true;
            }
        }
        // The clock stands while nothing waits.
        if self.cuts.is_empty() {
            self.last = None;
            self.credit = 0.0;
        }
        self.text = text.to_owned();
        self.done = done;
        self.scan(now);
        if self.cuts.iter().map(|c| c.weight).sum::<f64>() > BACKLOG_CHARS as f64 {
            self.jump = true;
        }
    }

    /// Cuts up what can be cut up.
    fn scan(&mut self, now: f64) {
        let before = self.scanned;
        loop {
            match cut(&self.text, self.scanned, self.code, self.done) {
                Ok((end, weight, code)) => {
                    self.cuts.push_back(Cut { end, weight, at: now, code });
                    (self.scanned, self.code) = (end, code);
                }
                Err(hold) => {
                    if self.hold != Some(hold) || before != self.scanned {
                        self.tail_since = now;
                    }
                    self.hold = Some(hold);
                    return;
                }
            }
        }
    }

    /// The end of the text has not come, but it has been waited for long enough.
    fn impatient(&mut self, now: f64) {
        let wait = match self.hold {
            Some(Hold::Word) => WORD_WAIT_MS,
            Some(Hold::Line) => LINE_WAIT_MS,
            _ => return,
        };
        if now - self.tail_since >= wait {
            // Not the marks at its end: they may be half of what they will be.
            let end = self.text.trim_end_matches(['*', '_', '~', '`']).len();
            if end <= self.scanned {
                return;
            }
            self.cuts.push_back(Cut { end, weight: 1.0, at: now - SPREAD_MS, code: self.code });
            self.scanned = end;
            self.hold = Some(Hold::Empty);
        }
    }

    /// A frame. Says what it brought.
    pub fn step(&mut self, now: f64) -> Step {
        self.impatient(now);
        let dt = self.last.map_or(0.0, |l| now - l);
        self.last = Some(now);
        if std::mem::take(&mut self.jump) || (dt > AWAY_MS && !self.cuts.is_empty()) {
            let was = self.shown;
            self.let_out(self.cuts.len());
            return if self.shown == was { Step::Nothing } else { Step::All };
        }
        // Fast enough that everything is out in time: each arrival has its own deadline.
        let within = if self.done { END_MS } else { SPREAD_MS };
        let (mut sum, mut rate, mut late) = (0.0, 0.0f64, 0);
        for (i, c) in self.cuts.iter().enumerate() {
            sum += c.weight;
            let left = c.at + within - now;
            if left <= 0.0 {
                late = i + 1;
            } else {
                // The last bit before a deadline is no reason to hurry all that follows.
                rate = rate.max(sum / left.max(2.0 * dt));
            }
        }
        self.credit += rate * dt;
        let (mut n, mut spent) = (0, 0.0);
        for c in &self.cuts {
            if n >= late && spent + c.weight > self.credit {
                break;
            }
            spent += c.weight;
            n += 1;
        }
        self.credit = (self.credit - spent).max(0.0);
        if n == 0 {
            return Step::Nothing;
        }
        self.let_out(n);
        Step::Words
    }

    fn let_out(&mut self, n: usize) {
        if let Some(c) = self.cuts.drain(..n).next_back() {
            (self.shown, self.shown_code) = (c.end, c.code);
        }
    }

    /// All of a text that is complete is out now, without another frame. False when it was.
    pub fn finish(&mut self) -> bool {
        if !self.done || self.is_out() {
            return false;
        }
        self.cuts.clear();
        (self.scanned, self.shown) = (self.text.len(), self.text.len());
        (self.code, self.shown_code) = (None, None);
        self.hold = Some(Hold::Empty);
        self.jump = false;
        true
    }

    /// True while frames are needed.
    pub fn is_moving(&self) -> bool {
        self.jump || !self.cuts.is_empty() || matches!(self.hold, Some(Hold::Word | Hold::Line))
    }

    /// Everything that will ever come is shown.
    pub fn is_out(&self) -> bool {
        self.done && self.shown == self.text.len()
    }

    /// The whole text that has arrived.
    pub fn arrived(&self) -> &str {
        &self.text
    }

    /// How much of the text is shown, in bytes.
    pub fn shown(&self) -> usize {
        self.shown
    }

    /// What to draw now, as Markdown. A mark that is still open is closed, so bold is bold from
    /// its first word; at the end this is the text itself.
    pub fn drawn(&self) -> String {
        if self.is_out() {
            return self.text.clone();
        }
        let shown = &self.text[..self.shown];
        if self.shown_code.is_some() {
            return shown.strip_suffix('\n').unwrap_or(shown).to_owned();
        }
        let shown = shown.trim_end();
        let line = &shown[shown.rfind('\n').map_or(0, |i| i + 1)..];
        let rest = &self.text[shown.len()..];
        let (rest, whole) = match rest.split_once('\n') {
            Some((r, _)) => (r, true),
            None => (rest, self.done),
        };
        format!("{shown}{}", closers(line, rest, whole))
    }
}

/// The marks that close what `line` leaves open, as `markdown::inline` reads it. `rest` is what
/// has arrived of the same line; with a `whole` line a mark that never closes is only a letter.
fn closers(line: &str, rest: &str, whole: bool) -> String {
    let c: Vec<char> = line.chars().collect();
    let will = |m: &str| !whole || rest.contains(m);
    let mut open: Vec<&str> = Vec::new();
    let mut i = 0;
    let list = line.trim_start().starts_with("* ");
    while i < c.len() {
        let next = c.get(i + 1).copied();
        if c[i] == '\\' && next.is_some_and(|n| n.is_ascii_punctuation()) {
            i += 2;
            continue;
        }
        if c[i] == '`' {
            match (i + 1..c.len()).find(|&j| c[j] == '`') {
                Some(end) => {
                    i = end + 1;
                    continue;
                }
                None if i + 1 < c.len() && will("`") => {
                    open.push("`");
                    break;
                }
                None => {}
            }
        }
        let starts = i == 0 || !c[i - 1].is_alphanumeric();
        let m = match (c[i], next) {
            ('*', Some('*')) => "**",
            ('~', Some('~')) => "~~",
            ('*', _) => "*",
            ('_', n) if starts || !n.is_some_and(char::is_alphanumeric) => "_",
            _ => {
                i += 1;
                continue;
            }
        };
        if open.last() == Some(&m) {
            open.pop();
            i += m.len();
            continue;
        }
        let text = c.get(i + m.len()).is_some_and(|n| !n.is_whitespace());
        if text && starts && !(list && i < 2) && !open.contains(&m) && (will(m) || c[i + m.len()..].windows(m.len()).any(|w| w.iter().collect::<String>() == m)) {
            open.push(m);
            i += m.len();
            continue;
        }
        i += 1;
    }
    open.iter().rev().copied().collect()
}

/// The first line of `t`, where the next one starts, and whether its end has arrived.
fn line_of(t: &str, done: bool) -> (&str, usize, bool) {
    match t.find('\n') {
        Some(i) => (&t[..i], i + 1, true),
        None => (t, t.len(), done),
    }
}

/// The next piece of `text` after `p` that can be shown as a whole.
fn cut(text: &str, p: usize, code: Code, done: bool) -> Result<(usize, f64, Code), Hold> {
    let t = &text[p..];
    if t.is_empty() {
        return Err(Hold::Empty);
    }
    let (line, after, whole) = line_of(t, done);
    if let Some((mark, len)) = code {
        // Code comes line by line.
        let closes = line.trim().len() >= len && line.trim().chars().all(|c| c == mark);
        return match whole || closes {
            true => Ok((p + after, 20.0, (!closes).then_some((mark, len)))),
            false => Err(Hold::Line),
        };
    }
    let begins = text[..p].rfind('\n').map_or(0, |i| i + 1);
    if text[begins..p].trim().is_empty() {
        if let Some(found) = block(t, done) {
            return found.map(|(end, weight, code)| (p + end, weight, code));
        }
    }
    word(t, done).map(|end| (p + end, t[..end].chars().count() as f64, None))
}

type Found = Result<(usize, f64, Code), Hold>;

/// What starts at the beginning of a line and is not words.
fn block(t: &str, done: bool) -> Option<Found> {
    let (line, after, whole) = line_of(t, done);
    let l = line.trim();
    const BLOCK: f64 = 10.0;
    if !whole {
        // It may yet become a fence, a formula, a table, a picture or a line across.
        let same = |c: char| !l.is_empty() && l.chars().all(|x| x == c);
        let begins = l.starts_with("```") || l.starts_with("~~~") || same('`') || same('~') || l.starts_with("$$") || l == "$" || l.starts_with('|') || l == "!" || same('-') || same('*') || same('_');
        if begins {
            // A lone mark is a word unless more of it comes.
            return Some(Err(if l.len() < 3 && !l.starts_with(['|', '`', '$']) { Hold::Line } else { Hold::Block }));
        }
        return None;
    }
    if l.is_empty() {
        return Some(Ok((after, 1.0, None)));
    }
    if let Some(f) = rich::fence(l) {
        let mut at = after;
        if !f.is_ours() {
            // The first line comes with the frame around it.
            let (first, len, whole) = line_of(&t[at..], done);
            if !whole {
                return Some(Err(Hold::Line));
            }
            let closed = f.closes(first);
            return Some(Ok((at + len, BLOCK, (!closed && at + len <= t.len()).then_some((f.mark, f.len)))));
        }
        while at < t.len() {
            let (l, len, _) = line_of(&t[at..], done);
            at += len;
            if f.closes(l) {
                return Some(Ok((at, BLOCK, None)));
            }
        }
        return Some(if done { Ok((t.len(), BLOCK, None)) } else { Err(Hold::Block) });
    }
    if let Some(first) = l.strip_prefix("$$") {
        if first.ends_with("$$") {
            return Some(Ok((after, BLOCK, None)));
        }
        let mut at = after;
        for _ in 0..39 {
            if at >= t.len() {
                return if done { None } else { Some(Err(Hold::Block)) };
            }
            let (l, len, _) = line_of(&t[at..], done);
            at += len;
            if l.trim().ends_with("$$") {
                return Some(Ok((at, BLOCK, None)));
            }
        }
        return None;
    }
    if l.contains('|') {
        let (second, _, second_whole) = line_of(&t[after..], done);
        if !second_whole && (l.starts_with('|') || second.trim_start().starts_with(['|', '-', ':'])) {
            return Some(Err(Hold::Block));
        }
        if rich::is_table(&[line, second], 0) {
            let mut at = after;
            while at < t.len() {
                let (l, len, whole) = line_of(&t[at..], done);
                if !l.contains('|') && whole {
                    return Some(Ok((at, BLOCK, None)));
                }
                at += len;
            }
            return Some(if done { Ok((t.len(), BLOCK, None)) } else { Err(Hold::Block) });
        }
        return None;
    }
    if rich::standalone(l).is_some() || (l.len() >= 3 && ["-", "*", "_"].iter().any(|m| l.replace(m, "").is_empty())) {
        return Some(Ok((after, BLOCK, None)));
    }
    None
}

/// A mark at the start of a line that says what the words after it are.
fn is_mark(w: &str) -> bool {
    let number = w.strip_suffix(['.', ')']).is_some_and(|n| !n.is_empty() && n.bytes().all(|b| b.is_ascii_digit()));
    number || matches!(w, "-" | "*" | "+" | ">" | "[" | "]" | "[x]" | "[X]") || w.bytes().all(|b| b == b'#') || (w.starts_with("[!") && w.ends_with(']'))
}

/// The end of the next word, with the marks before it and the space after it.
fn word(t: &str, done: bool) -> Result<usize, Hold> {
    let mut at = 0;
    loop {
        let from = at + (t[at..].len() - t[at..].trim_start().len());
        if from == t.len() {
            // Only marks so far: more must come, or that is all there is.
            return if done || t.trim().is_empty() { Ok(t.len()) } else { Err(Hold::Word) };
        }
        let end = one_word(&t[from..], done)? + from;
        let space = end + (t[end..].len() - t[end..].trim_start().len());
        if is_mark(&t[from..end]) {
            at = space;
            continue;
        }
        return Ok(space);
    }
}

/// The end of a word; a link and a formula in the line are one word.
fn one_word(t: &str, done: bool) -> Result<usize, Hold> {
    let (line, _, whole) = line_of(t, done);
    let mut at = 0;
    while let Some(c) = line[at..].chars().next() {
        let rest = &line[at..];
        if c.is_whitespace() {
            return Ok(at);
        }
        let far = |close: &str| rest[1..].find(close).map(|i| i + 1 + close.len());
        let until = match c {
            '[' if !rest[1..].starts_with([' ', 'x', 'X', '!']) => match far("]") {
                Some(n) if rest[n..].starts_with('(') => match rest[n..].find(')') {
                    None if !whole => return Err(Hold::Block),
                    end => end.map(|i| Some(n + i + 1)),
                },
                Some(n) if rest[n..].is_empty() => Some(None),
                Some(_) => None,
                None => Some(None),
            },
            '\\' if rest.starts_with("\\(") => Some(far("\\)")),
            '$' if rest[1..].starts_with(|c: char| c.is_alphabetic() || c == '\\') => Some(far("$")),
            _ => None,
        };
        match until {
            Some(Some(n)) => {
                at += n;
                continue;
            }
            Some(None) if !whole => return Err(Hold::Line),
            _ => {}
        }
        at += c.len_utf8();
    }
    if whole {
        Ok(at)
    } else {
        Err(Hold::Word)
    }
}
