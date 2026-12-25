//! The rows of a table on its grid: which are shown and in what order. A press on a heading sorts
//! by it, and a long table has a field over it that leaves only the rows with the words in it.

use std::cell::{Cell, RefCell};
use std::rc::Rc;

use adw::prelude::*;
use gtk::glib;
use hearth_core::rich_table;

use super::icons;
use super::rich::{column, row, words, Ctx};

/// A part of a row: where it goes in it (column, line of the row, columns wide).
pub struct Part {
    pub w: gtk::Widget,
    pub col: i32,
    pub sub: i32,
    pub wide: i32,
}

/// A heading: the column it stands for, its button and the words on that.
pub struct Head {
    pub col: usize,
    pub button: gtk::Button,
    text: String,
}

pub struct Rows {
    pub grid: gtk::Grid,
    pub heads: Vec<Head>,
    /// Each row's parts, and how many lines of the grid a row takes with the line over it.
    pub rows: Vec<Vec<Part>>,
    pub each: i32,
    pub cols: i32,
    /// What the cells say, all columns.
    pub said: Vec<Vec<String>>,
}

/// A heading that can be pressed.
pub fn head(text: &str, col: usize, right: bool) -> Head {
    let label = words(text, &[]);
    label.set_xalign(if right { 1.0 } else { 0.0 });
    // Room for the arrow of a sorted column: nothing moves when it appears.
    label.set_width_chars((text.chars().count() as i32 + 2).clamp(1, 18));
    let name = if text.trim().is_empty() { format!("Sort by column {}", col + 1) } else { format!("Sort by {text}") };
    let button = gtk::Button::builder().child(&label).tooltip_text(name).build();
    button.add_css_class("sort");
    Head { col, button, text: text.to_owned() }
}

/// Rows in the order of one column: by number when all of them are, else by letter.
fn sorted(said: &[Vec<String>], by: usize, up: bool) -> Vec<usize> {
    let cell = |r: usize| said[r].get(by).map(|c| c.trim()).unwrap_or_default();
    let mut order: Vec<usize> = (0..said.len()).collect();
    let numbers = rich_table::numbers(&order.iter().map(|r| cell(*r)).collect::<Vec<_>>());
    order.sort_by(|a, b| {
        let by = match &numbers {
            Some(n) => match (n[*a], n[*b]) {
                (Some(a), Some(b)) => a.total_cmp(&b),
                // What is not there stands last both ways.
                (a, b) => return a.is_none().cmp(&b.is_none()),
            },
            None => cell(*a).to_lowercase().cmp(&cell(*b).to_lowercase()),
        };
        if up {
            by
        } else {
            by.reverse()
        }
    });
    order
}

/// The table holds its headings, and their presses hold this: it holds only the rows, of which some
/// may be on no grid.
struct Placed {
    grid: glib::WeakRef<gtk::Grid>,
    heads: Vec<(usize, glib::WeakRef<gtk::Button>, String)>,
    rows: Vec<Vec<Part>>,
    each: i32,
    said: Vec<Vec<String>>,
    lines: Vec<gtk::Box>,
    sort: Cell<Option<(usize, bool)>>,
    typed: RefCell<String>,
}

impl Placed {
    /// Puts the rows where they go now; says how many there are.
    fn place(&self) -> usize {
        let (rows, by) = (&self.rows, self.sort.get());
        let Some(grid) = self.grid.upgrade() else { return 0 };
        let mut order = by.map_or_else(|| (0..rows.len()).collect(), |(c, up)| sorted(&self.said, c, up));
        let typed = self.typed.borrow();
        if !typed.trim().is_empty() {
            let cells: Vec<Vec<&str>> = self.said.iter().map(|r| r.iter().map(String::as_str).collect()).collect();
            let on = rich_table::matching(&cells, &typed);
            order.retain(|r| on.contains(r));
        }
        rows.iter().flatten().filter(|p| p.w.parent().is_some()).for_each(|p| grid.remove(&p.w));
        for (n, r) in order.iter().enumerate() {
            rows[*r].iter().for_each(|p| grid.attach(&p.w, p.col, n as i32 * self.each + 2 + p.sub, p.wide, 1));
        }
        self.lines.iter().enumerate().for_each(|(n, l)| l.set_visible(n < order.len()));
        for (col, b, text) in &self.heads {
            let Some(b) = b.upgrade() else { continue };
            let mark = by.filter(|x| x.0 == *col).map(|x| if x.1 { " ↑" } else { " ↓" });
            if let Some(l) = b.child().and_downcast::<gtk::Label>() {
                l.set_label(&(text.clone() + mark.unwrap_or("")));
            }
            if mark.is_some() {
                b.add_css_class("on");
            } else {
                b.remove_css_class("on");
            }
        }
        order.len()
    }
}

/// Sets the rows on their grid and lets the person sort and filter them. `key` names the table for
/// what is remembered while the app runs. What comes back goes over the table: the field.
pub fn arrange(ctx: &Rc<Ctx>, rows: Rows, key: &str) -> Option<gtk::Widget> {
    let all = rows.rows.len();
    let lines = (0..all).map(|n| {
        let line = gtk::Box::new(gtk::Orientation::Horizontal, 0);
        line.add_css_class("cell-line");
        rows.grid.attach(&line, 0, n as i32 * rows.each + 1, rows.cols, 1);
        line
    });
    let lines: Vec<gtk::Box> = lines.collect();
    let env = &ctx.env;
    let (by, filter) = (format!("{key}#sort"), format!("{key}#filter"));
    let kept = env.recall(&by).and_then(|v| v.split_once(':').and_then(|(c, up)| Some((c.parse().ok()?, up == "up"))));
    let sort = Cell::new(kept.filter(|k: &(usize, bool)| rows.heads.iter().any(|h| h.col == k.0)));
    let long = all >= rich_table::FILTER_FROM && ctx.pane().is_some();
    let typed = RefCell::new(env.recall(&filter).filter(|_| long).unwrap_or_default());
    let presses: Vec<gtk::Button> = rows.heads.iter().map(|h| h.button.clone()).collect();
    let heads = rows.heads.iter().map(|h| (h.col, h.button.downgrade(), h.text.clone())).collect();
    let me = Rc::new(Placed { grid: rows.grid.downgrade(), heads, rows: rows.rows, each: rows.each, said: rows.said, lines, sort, typed });
    let shown = me.place();
    for (b, c) in presses.iter().zip(rows.heads.iter().map(|h| h.col)) {
        let (me, env, by) = (me.clone(), env.clone(), by.clone());
        b.connect_clicked(move |_| {
            me.sort.set(match me.sort.get() {
                Some((x, true)) if x == c => Some((c, false)),
                Some((x, false)) if x == c => None,
                _ => Some((c, true)),
            });
            env.remember(&by, me.sort.get().map(|(c, up)| format!("{c}:{}", if up { "up" } else { "down" })).unwrap_or_default());
            me.place();
        });
    }
    if !long {
        return None;
    }
    let bar = row(12);
    let field = gtk::Entry::builder().placeholder_text("Filter").text(me.typed.borrow().as_str()).hexpand(true).build();
    field.add_css_class("field");
    field.add_css_class("filter");
    field.update_property(&[gtk::accessible::Property::Label("Filter the table")]);
    let clear = icons::button("close", "Clear the filter");
    let count = words("", &["small", "dim", "nums"]);
    count.set_wrap(false);
    count.set_xalign(1.0);
    count.set_width_chars(format!("{all} of {all}").len() as i32);
    bar.append(&field);
    bar.append(&clear);
    bar.append(&count);
    let none = words("No row has that", &["dim"]);
    let say = {
        let (count, clear, none) = (count.downgrade(), clear.downgrade(), none.downgrade());
        move |typed: &str, n: usize| {
            let on = !typed.trim().is_empty();
            count.upgrade().iter().for_each(|c| c.set_label(&if on { format!("{n} of {all}") } else { format!("{all} rows") }));
            // It keeps its room, so the field is as wide with it as without.
            clear.upgrade().iter().for_each(|c| {
                c.set_opacity(if typed.is_empty() { 0.0 } else { 1.0 });
                c.set_sensitive(!typed.is_empty());
            });
            none.upgrade().iter().for_each(|l| l.set_visible(n == 0));
        }
    };
    say(&me.typed.borrow(), shown);
    let env = env.clone();
    field.connect_changed(move |f| {
        let typed = f.text().to_string();
        env.remember(&filter, typed.clone());
        me.typed.replace(typed.clone());
        say(&typed, me.place());
    });
    let weak = field.downgrade();
    clear.connect_clicked(move |_| {
        if let Some(f) = weak.upgrade() {
            f.set_text("");
            f.grab_focus();
        }
    });
    let out = column(8);
    out.append(&bar);
    out.append(&none);
    Some(out.upcast())
}

#[cfg(test)]
mod tests {
    use super::sorted;

    #[test]
    fn numbers_sort_as_numbers_and_what_is_missing_stands_last() {
        let rows = |all: &[&str]| all.iter().map(|c| vec![(*c).to_owned()]).collect::<Vec<_>>();
        assert_eq!(sorted(&rows(&["$90", "$1,200", "", "$15"]), 0, true), [3, 0, 1, 2]);
        assert_eq!(sorted(&rows(&["$90", "$1,200", "", "$15"]), 0, false), [1, 0, 3, 2]);
        assert_eq!(sorted(&rows(&["b", "A", "10"]), 0, true), [2, 1, 0]);
        assert_eq!(sorted(&rows(&["b", "A", "10"]), 0, false), [0, 1, 2]);
        assert_eq!(sorted(&rows(&["x"]), 3, true), [0], "a short row does no harm");
    }
}
