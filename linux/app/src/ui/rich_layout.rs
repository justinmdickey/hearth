//! A `ui` block: a layout of the same pieces the other blocks are made of, in as many columns
//! as the window has room for.

use std::cell::Cell;
use std::rc::Rc;

use adw::prelude::*;
use gtk::glib;

use hearth_core::rich::{self, Cell as Td, Table};
use hearth_core::rich_blocks as read;
use hearth_core::rich_sheet::{self as sheet, Sheet};
use hearth_core::rich_store;
use hearth_core::rich_ui::{Level, Node, Ui};
use serde_json::Value;

use super::group::{self, Group};
use super::rich::{self as draw, column, edge, pair, pill, plate, row, words, Ctx};
use super::rich_act::Together;
use super::rich_draw::{Columns, Pen};
use super::rich_pick::Whole;
use super::rich_pieces::{self as pieces, Live};
use super::{rich_act, rich_chart, rich_media, rich_sheet};

/// What the pieces of one layout share.
#[derive(Clone)]
struct Layout {
    ctx: Rc<Ctx>,
    ui: Rc<Ui>,
    index: usize,
    at: String,
    /// The values the person sets in it, and what follows them.
    live: Rc<Live>,
    /// With more than one question they are answered together.
    together: Option<Rc<Together>>,
}

impl Layout {
    fn new(ctx: &Rc<Ctx>, ui: &Ui, index: usize, at: &str) -> Layout {
        let (ui, live) = (Rc::new(ui.clone()), Live::new(ctx, ui, index, at));
        let together = (sheet::together(&ui.root) && ctx.pane().is_some()).then(|| Together::new(ctx, &ui, &live, index));
        Layout { ctx: ctx.clone(), ui, index, at: at.to_owned(), live, together }
    }

    /// Which one `n` is among the nodes of its kind.
    fn nth(&self, n: &Node) -> usize {
        let (mut at, mut found) = (0, 0);
        self.ui.root.walk(&mut |other| {
            if other.kind == n.kind {
                if std::ptr::eq(other, n) {
                    found = at;
                }
                at += 1;
            }
        });
        found
    }
}

/// The narrowest a grid's column may be with this in it.
fn least(n: &Node) -> i32 {
    match n.kind.as_str() {
        "stat" | "meter" | "tags" | "button" | "pairs" => 160,
        "card" | "stack" | "section" => n.kids.iter().map(least).max().unwrap_or(0).max(220),
        "chart" | "table" | "form" | "weather" | "draw" | "lanes" => 300,
        "board" => 420,
        _ => 220,
    }
}

pub fn layout(ctx: &Rc<Ctx>, ui: &Ui, index: usize, at: &str) -> gtk::Widget {
    let key = rich_store::key(ui);
    let store = ctx.env.store.borrow().clone();
    // A layout that took the app down is not drawn again.
    if store.is_bad(&key) {
        return draw::failed(&Value::Object(ui.root.props.clone()).to_string());
    }
    store.drawing(&key);
    let l = Layout::new(ctx, ui, index, at);
    let out = column(8);
    if let Some(t) = &ui.title {
        out.append(&words(t, &["plate-title"]));
    }
    out.append(&node(&l, &l.ui.root));
    l.together.iter().for_each(|t| out.append(&t.send(ctx)));
    ui.missing.iter().for_each(|why| out.append(&words(why, &["small", "muted"])));
    // It has been drawn once it had a frame on the screen; one never shown did no harm either.
    let done = Rc::new(Cell::new(false));
    let once = {
        let done = done.clone();
        move || {
            if !done.replace(true) {
                store.drawn(&key);
            }
        }
    };
    let once = Rc::new(once);
    let o = once.clone();
    out.add_tick_callback(move |_, _| {
        // The first tick comes before the layout of that frame; the second one after it.
        let o = o.clone();
        glib::idle_add_local_once(move || o());
        glib::ControlFlow::Break
    });
    out.connect_unrealize(move |_| once());
    out.upcast()
}

/// A panel's layout: each section is a group with lines between its parts, as on the app's own
/// pages. One without sections is drawn like any other.
pub fn groups(ctx: &Rc<Ctx>, ui: &Ui, at: &str) -> gtk::Widget {
    let kids = &ui.root.kids;
    if ui.root.kind != "stack" || !kids.iter().any(|k| k.kind == "section") {
        return layout(ctx, ui, 0, at);
    }
    let l = Layout::new(ctx, ui, 0, at);
    let out = column(16);
    for k in &l.ui.root.kids {
        if k.kind != "section" {
            out.append(&node(&l, k));
            continue;
        }
        let g = Group::new(&k.s("title").unwrap_or_default());
        for inner in &k.kids {
            if inner.kind == "pairs" {
                for (label, value, _) in inner.pairs() {
                    let line = pair(&label, &value, &[], &["dim", "nums"]);
                    line.add_css_class("setting");
                    g.body.append(&line);
                }
            } else {
                let p = group::part();
                p.append(&node(&l, inner));
                g.body.append(&p);
            }
        }
        out.append(&g.root);
    }
    ui.missing.iter().for_each(|why| out.append(&words(why, &["small", "muted"])));
    out.upcast()
}

fn tone(level: Option<Level>) -> &'static str {
    match level {
        Some(Level::Success) => "good-text",
        Some(Level::Warning) => "warning-text",
        Some(Level::Error) => "error-text",
        Some(Level::Info) => "info-text",
        None => "text",
    }
}

fn kids(l: &Layout, all: &[Node], into: &gtk::Box) {
    all.iter().for_each(|k| into.append(&node(l, k)));
}

/// A part; one whose words or numbers follow a value is drawn again when the value changes.
fn node(l: &Layout, n: &Node) -> gtk::Widget {
    const FOLLOW: [&str; 10] = ["text", "stat", "meter", "notice", "list", "pairs", "chart", "table", "draw", "lanes"];
    if !l.live.any() || !FOLLOW.contains(&n.kind.as_str()) || !pieces::follows(n) {
        return part(l, n);
    }
    // The part fills its holder, so that a figure which follows a value is as high as the ones beside it.
    let holder = column(0);
    holder.set_vexpand(false);
    let fill = |w: gtk::Widget| {
        w.set_vexpand(true);
        w
    };
    holder.append(&fill(part(l, n)));
    let mut all = Vec::new();
    l.ui.root.walk(&mut |other| all.push(std::ptr::eq(other, n)));
    let Some(which) = all.iter().position(|me| *me) else { return holder.upcast() };
    // The values keep no part alive, and a part keeps its values.
    let (weak, live, ctx, ui, index, at, together) = (holder.downgrade(), Rc::downgrade(&l.live), l.ctx.clone(), l.ui.clone(), l.index, l.at.clone(), l.together.clone());
    l.live.follow(move || {
        let (Some(holder), Some(live)) = (weak.upgrade(), live.upgrade()) else { return };
        let l = Layout { ctx: ctx.clone(), ui: ui.clone(), index, at: at.clone(), live, together: together.clone() };
        let mut all = Vec::new();
        l.ui.root.walk(&mut |other| all.push(other));
        let Some(n) = all.get(which) else { return };
        while let Some(c) = holder.first_child() {
            holder.remove(&c);
        }
        holder.append(&fill(part(&l, n)));
    });
    holder.upcast()
}

fn part(l: &Layout, n: &Node) -> gtk::Widget {
    let ctx = &l.ctx;
    let env = &ctx.env;
    let s = |k: &str| n.s(k).unwrap_or_default();
    let place = |what: &str| format!("{}/{what}{}", l.at, l.nth(n));
    // What cannot be read was left out by the parser; this is only a last resort.
    let nothing = || gtk::Box::new(gtk::Orientation::Vertical, 0).upcast::<gtk::Widget>();
    // What the reply asks to have put in order or changed, where there is somebody to do it.
    if ["list", "pairs", "table"].contains(&n.kind.as_str()) && ctx.pane().is_some() {
        if let Some(sheet) = Sheet::of(n, &l.live.vars(), None) {
            return rich_sheet::view(ctx, &l.live, n, sheet, l.index, &sheet::part_name(n, l.nth(n)));
        }
    }
    match n.kind.as_str() {
        // Cards and numbers fill their row; signs and buttons are as wide as they are.
        "stack" if n.b("row") && !n.kids.iter().all(|k| ["tags", "button", "text"].contains(&k.kind.as_str())) => {
            let all = Columns::new(n.kids.iter().map(least).max().unwrap_or(160), 6);
            n.kids.iter().for_each(|k| all.append(&node(l, k)));
            all.upcast()
        }
        "stack" if n.b("row") => {
            let wrap = adw::WrapBox::builder().child_spacing(8).line_spacing(8).build();
            n.kids.iter().for_each(|k| wrap.append(&node(l, k)));
            wrap.upcast()
        }
        "stack" => {
            let col = column(8);
            col.add_css_class("c-blocks");
            kids(l, &n.kids, &col);
            col.upcast()
        }
        "grid" => {
            let grid = Columns::new(n.kids.iter().map(least).max().unwrap_or(160), 4);
            n.kids.iter().for_each(|k| grid.append(&node(l, k)));
            grid.upcast()
        }
        "card" => {
            let p = plate(12);
            if let Some(t) = n.s("title") {
                p.append(&words(&t, &["plate-title", tone(n.level())]));
            }
            kids(l, &n.kids, &p);
            p.upcast()
        }
        "section" => {
            // Its content is made when it opens, from the layout itself.
            let (l2, want) = (l.clone(), l.nth(n));
            draw::fold(ctx, &place("section"), &s("title"), !n.b("collapsed"), move || {
                let col = column(8);
                let mut at = 0;
                l2.ui.root.walk(&mut |other| {
                    if other.kind == "section" {
                        if at == want {
                            kids(&l2, &other.kids, &col);
                        }
                        at += 1;
                    }
                });
                col.upcast()
            })
        }
        "tabs" => tabs(l, n, place("tabs")),
        "text" => {
            let col = column(8);
            col.add_css_class("c-blocks");
            for (i, b) in rich::parse(&l.live.fill(&s("text"))).iter().enumerate() {
                col.append(&draw::inner_block(ctx, b, &format!("{}-{i}", place("text"))));
            }
            col.upcast()
        }
        "stat" => pieces::stat(&l.live, n, tone(n.level())),
        "meter" => meter(l, n),
        "slider" => pieces::slider(&l.live, n),
        "pick" => pieces::pick(&l.live, n),
        "toggle" => pieces::toggle(&l.live, n),
        "timer" => pieces::timer(&l.live, n, l.nth(n)),
        "draw" => pieces::drawing(&l.live, n),
        "lanes" => pieces::lanes(&l.live, n),
        "notice" => {
            let (class, head) = match n.level() {
                Some(Level::Success) => ("success", Some("Success")),
                Some(Level::Warning) => ("warning", Some("Warning")),
                Some(Level::Error) => ("error", Some("Error")),
                // A plain note is no state: without a title it is only its words.
                _ => ("info", None),
            };
            let out = edge(class);
            let title = n.s("title");
            let head = title.as_deref().or(head);
            head.iter().for_each(|h| out.append(&words(h, &["name"])));
            out.append(&draw::text(&l.live.fill(&s("text")), if head.is_some() { &["dim"] } else { &[] }));
            out.upcast()
        }
        "tags" => {
            let wrap = adw::WrapBox::builder().child_spacing(8).line_spacing(8).build();
            wrap.add_css_class("c-comma");
            n.words("items").iter().for_each(|t| wrap.append(&words(t, &["tag"])));
            wrap.upcast()
        }
        "pairs" => pieces::pairs(&l.live, n),
        "list" if pieces::list_is_new(n) => pieces::list(&l.live, n, l.nth(n)),
        "list" => list(l, n),
        "sources" => n.sources().map_or_else(nothing, |x| draw::sources(env, &x)),
        "image" => rich_media::picture(env, &s("alt"), read::safe_path(&s("src")).unwrap_or_default()),
        "chart" => n.chart_live(&l.live.vars()).map_or_else(nothing, |x| {
            let chart = if pieces::is_share(&x) { pieces::share_bar(&x) } else { rich_chart::chart(env, &x, &place("chart")) };
            let Some(title) = n.s("title") else { return chart };
            let col = column(8);
            col.append(&words(&l.live.fill(&title), &["plate-title"]));
            col.append(&chart);
            col.upcast()
        }),
        "table" if n.table_live(&l.live.vars()).is_some() => {
            // Built for the width it has: a column of long words goes under its rows where the table would not fit.
            let (l2, which, key) = (l.clone(), l.nth(n), place("table"));
            pieces::by_width(move |width| {
                let mut all = Vec::new();
                l2.ui.root.walk(&mut |other| {
                    if other.kind == "table" {
                        all.push(other);
                    }
                });
                let Some(n) = all.get(which) else { return column(0).upcast() };
                let vars = l2.live.vars();
                pieces::table(&l2.ctx, &l2.live, n, width, &key)
                    .or_else(|| {
                        let g = n.table_live(&vars)?;
                        let cells = |r: &[String]| r.iter().map(|c| Td::plain(c)).collect::<Vec<_>>();
                        Some(draw::table(&l2.ctx, &Table { head: cells(&g.columns), rows: g.rows.iter().map(|r| cells(r)).collect(), right: g.right }, &key, false))
                    })
                    .unwrap_or_else(|| column(0).upcast())
            })
        }
        "table" => nothing(),
        "timeline" => n.timeline().map_or_else(nothing, |x| draw::timeline(&x)),
        "board" => n.board().map_or_else(nothing, |x| draw::board(ctx, &x)),
        "map" => n.map().map_or_else(nothing, |x| rich_media::map(env, &x)),
        "weather" => n.weather().map_or_else(nothing, |x| draw::weather(&x)),
        "audio" => n.audio().map_or_else(nothing, |x| rich_media::audio(env, &x)),
        "device" => n.device().map_or_else(nothing, |x| rich_media::device(env, &x)),
        "form" => n.form().map_or_else(nothing, |x| rich_act::form(ctx, &x, l.index, l.nth(n))),
        "choices" => n.choices().map_or_else(nothing, |x| {
            let name = n.s("id").unwrap_or_else(|| format!("c{}", l.nth(n)));
            if let Some(t) = &l.together {
                return t.question(ctx, &x, n.b("multi"), &sheet::question_name(l.nth(n), n));
            }
            rich_act::layout_choices(ctx, &x, n.b("multi"), l.index, &name)
        }),
        "button" => {
            // One that only submits a form is drawn by the form.
            if n.s("send").is_none() && n.s("submit").is_some() {
                return nothing();
            }
            // The values that were set in this layout go with it, and its words may name them.
            let label = s("label");
            let b = pill(&label, true);
            let send = n.s("send").unwrap_or_else(|| label.clone());
            let show = {
                let (b, live, label, send) = (b.downgrade(), Rc::downgrade(&l.live), label.clone(), send.clone());
                move || {
                    let (Some(b), Some(live)) = (b.upgrade(), live.upgrade()) else { return };
                    let (stand, vars) = (live.standing(), live.vars());
                    b.set_label(&sheet::filled(&label, &live.setters, &stand, &vars));
                    b.set_tooltip_text((send != label).then(|| sheet::filled(&send, &live.setters, &stand, &vars)).as_deref());
                }
            };
            show();
            l.live.follow(show);
            let (live, index, plain) = (l.live.clone(), l.index, l.live.setters.is_empty());
            rich_act::sends(ctx, &b, plain, move |ctx| {
                let (stand, vars) = (live.standing(), live.vars());
                sheet::pressed(&send, &format!("{}/set", ctx.id(index)), &sheet::filled(&label, &live.setters, &stand, &vars), &live.setters, &stand, &vars)
            });
            b.upcast()
        }
        _ => nothing(),
    }
}

fn tabs(l: &Layout, n: &Node, key: String) -> gtk::Widget {
    let out = column(8);
    let wrap = adw::WrapBox::builder().child_spacing(8).line_spacing(8).accessible_role(gtk::AccessibleRole::Group).build();
    let stack = gtk::Stack::builder().vhomogeneous(false).hhomogeneous(false).build();
    let mut buttons = Vec::new();
    for (i, (title, all)) in n.tabs.iter().enumerate() {
        let col = column(8);
        kids(l, all, &col);
        stack.add_named(&col, Some(&i.to_string()));
        let b = gtk::Button::with_label(title);
        b.add_css_class("tab");
        wrap.append(&b);
        buttons.push(b);
    }
    let names: Rc<Vec<glib::WeakRef<gtk::Button>>> = Rc::new(buttons.iter().map(|b| b.downgrade()).collect());
    let show = {
        let (stack, names) = (stack.downgrade(), names.clone());
        Rc::new(move |at: usize| {
            if let Some(stack) = stack.upgrade() {
                stack.set_visible_child_name(&at.to_string());
            }
            for (i, b) in names.iter().enumerate() {
                let Some(b) = b.upgrade() else { continue };
                if i == at {
                    b.add_css_class("on");
                } else {
                    b.remove_css_class("on");
                }
                b.update_state(&[gtk::accessible::State::Selected(Some(i == at))]);
            }
        })
    };
    show(l.ctx.env.recall(&key).and_then(|v| v.parse().ok()).filter(|i| *i < n.tabs.len()).unwrap_or(0));
    for (i, b) in buttons.iter().enumerate() {
        let (show, env, key) = (show.clone(), l.ctx.env.clone(), key.clone());
        b.connect_clicked(move |_| {
            env.remember(&key, i.to_string());
            show(i);
        });
    }
    out.append(&wrap);
    out.append(&stack);
    out.upcast()
}

fn meter(l: &Layout, n: &Node) -> gtk::Widget {
    // A value that is worked out is rounded as every other one.
    let worked = if n.n("value").is_none() { hearth_core::rich_pieces::value(n.props.get("value"), &l.live.vars()) } else { None };
    let (lo, hi, v) = (n.n("min").unwrap_or(0.0), n.n("max").unwrap_or(100.0), n.n("value").or(worked).unwrap_or(0.0));
    let part = if hi > lo { ((v - lo) / (hi - lo)).clamp(0.0, 1.0) } else { 0.0 };
    let level = n.level();
    let color = move |pen: &Pen| match level {
        Some(Level::Success) => pen.c.success,
        Some(Level::Warning) => pen.c.warning,
        Some(Level::Error) => pen.c.error,
        Some(Level::Info) => pen.c.info,
        None => pen.c.accent,
    };
    let (unit, figure) = (n.s("unit").unwrap_or_default(), if worked.is_some() { hearth_core::rich_pieces::number(v) } else { read::plain(v) });
    let (label, value) = (n.s("label").unwrap_or_default(), if hearth_core::rich_pieces::money(&unit) { hearth_core::rich_pieces::with_unit(&figure, &unit) } else { figure + &unit });
    let p = plate(8);
    if n.s("shape").as_deref() == Some("ring") {
        let line = row(14);
        line.append(&Whole::new(&rich_chart::ring(part, &value, color), value.clone()));
        // Without this a box gives words the narrowest shape that is as high as the ring.
        let l = words(&label, &["plate-title"]);
        l.set_wrap_mode(gtk::pango::WrapMode::Word);
        l.set_hexpand(true);
        line.append(&l);
        p.append(&line);
    } else {
        p.append(&pair(&label, &value, &["name"], &["dim", "nums"]));
        p.append(&rich_chart::bar(&format!("{label} {value}"), part, None, color));
    }
    p.upcast()
}

fn list(l: &Layout, n: &Node) -> gtk::Widget {
    let out = column(6);
    let word = |v: &Value| v.as_str().map(str::to_owned).unwrap_or_else(|| if v.is_null() { String::new() } else { v.to_string() });
    for (i, item) in n.props.get("items").and_then(|v| v.as_array()).into_iter().flatten().enumerate() {
        let (text, detail) = match item {
            Value::Object(o) => (o.get("text").map(word).unwrap_or_default(), o.get("detail").filter(|d| !d.is_null()).map(word)),
            v => (word(v), None),
        };
        let line = row(8);
        let mark = words(&if n.b("ordered") { format!("{}.", i + 1) } else { "•".to_owned() }, &["dim", "list-mark"]);
        mark.set_valign(gtk::Align::Start);
        mark.set_width_chars(2);
        line.append(&mark);
        let col = column(0);
        col.set_hexpand(true);
        col.append(&draw::text(&l.live.fill(&text), &[]));
        if let Some(d) = detail {
            col.append(&draw::text(&l.live.fill(&d), &["dim"]));
        }
        line.append(&col);
        out.append(&line);
    }
    out.upcast()
}
