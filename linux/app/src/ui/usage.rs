//! How full the chat is: the ring by the message box and the panel behind it; what the plan says
//! about its limits; and the `/usage` panel. The words and numbers are in `hearth_core::usage`.

use std::cell::{Cell, RefCell};
use std::rc::Rc;
use std::time::Duration;

use adw::prelude::*;
use gtk::{accessible, gdk, glib};

use hearth_core::api::effort_label;
use hearth_core::chat::{ChatView, Source};
use hearth_core::rich_ui;
use hearth_core::transcript::Block;
use hearth_core::usage::{ago, part_name, short, why, ContextUse, Full, AUTOCOMPACT};

use super::chat_pane::ChatPane;
use super::panel::{self, NewTab};
use super::rich::{column, pill, row, words, Ctx};
use super::rich_draw::{faded, set_color, Canvas, Colors, Pen};
use super::rich_layout::groups;
use super::rich_soft::moves;
use super::{files, group, icons, shell};
use crate::rt;

pub const CONTEXT: &str = "context";
pub const USAGE: &str = "usage";

/// All that the context page shows, to draw it again only when that changes.
#[derive(Clone, PartialEq)]
struct Shown {
    usage: ContextUse,
    model: String,
    effort: String,
    shrunk: Option<i64>,
    compacting: bool,
    can: bool,
    at: u8,
}

pub struct Meters {
    /// By the message box; opens the context page.
    pub ring: gtk::Button,
    state: Rc<RefCell<(ContextUse, bool)>>,
    turning: Rc<Cell<bool>>,
    /// Above the message box while the plan warns; opens the usage page.
    pub limit: gtk::Button,
    says: gtk::Label,
    looks_again: Cell<bool>,
    context: gtk::Box,
    shown: RefCell<Option<Shown>>,
    /// The chat's profile shrinks it here.
    autocompact: Cell<u8>,
    usage: gtk::Box,
    /// Counts the times the usage page was asked for: a late answer to an earlier one is dropped.
    asked: Cell<u64>,
}

/// One line that ends with dots where there is no room.
fn words_of(text: &str) -> gtk::Label {
    let l = words(text, &[]);
    l.set_wrap(false);
    l
}

fn full_color(c: &Colors, full: Full, calm: gdk::RGBA) -> gdk::RGBA {
    match full {
        Full::Unknown => c.muted,
        Full::Calm => calm,
        Full::Much => c.warning,
        Full::Nearly => c.error,
    }
}

/// An arc from the top, `part` of the way round, on its track.
fn arc(pen: &Pen, width: f64, from: f64, part: f64, color: &gdk::RGBA) {
    use std::f64::consts::{FRAC_PI_2, TAU};
    let (x, y) = (f64::from(pen.w) / 2.0, f64::from(pen.h) / 2.0);
    let r = x.min(y) - width / 2.0;
    pen.lines(|cr| {
        cr.set_line_width(width);
        cr.set_line_cap(gtk::cairo::LineCap::Round);
        set_color(cr, &pen.c.track);
        cr.arc(x, y, r, 0.0, TAU);
        let _ = cr.stroke();
        if part > 0.0 {
            set_color(cr, color);
            let start = -FRAC_PI_2 + TAU * from;
            cr.arc(x, y, r, start, start + TAU * part.min(1.0));
            let _ = cr.stroke();
        }
    });
}

fn page() -> gtk::Box {
    let p = column(16);
    p.set_margin_start(16);
    p.set_margin_end(16);
    p.set_margin_top(12);
    p.set_margin_bottom(24);
    p
}

fn clear(b: &gtk::Box) {
    while let Some(c) = b.first_child() {
        b.remove(&c);
    }
}

impl Meters {
    pub fn new() -> Meters {
        let state: Rc<RefCell<(ContextUse, bool)>> = Rc::default();
        let drawn = state.clone();
        let canvas = Canvas::new(
            "",
            (18, 18),
            |_, _| 18,
            move |pen| {
                let (usage, compacting) = &*drawn.borrow();
                if *compacting {
                    let turn = if moves() { pen.on.frame_clock().map_or(0, |c| c.frame_time()) % 1_100_000 } else { 0 };
                    return arc(pen, 2.5, turn as f64 / 1_100_000.0, 0.28, &pen.c.text2);
                }
                let part = usage.percent.map_or(0.0, |p| (p / 100.0).clamp(0.017, 1.0));
                arc(pen, 2.5, 0.0, part, &full_color(&pen.c, usage.full(), pen.c.text2));
            },
        );
        canvas.set_valign(gtk::Align::Center);
        canvas.set_halign(gtk::Align::Center);
        canvas.set_accessible_role(gtk::AccessibleRole::Presentation);
        let ring = gtk::Button::builder().child(&canvas).valign(gtk::Align::Center).visible(false).build();
        ring.add_css_class("tool");
        ring.add_css_class("round");
        let says = words("", &["small"]);
        says.set_wrap(false);
        says.set_ellipsize(gtk::pango::EllipsizeMode::End);
        let inside = row(8);
        inside.append(&gtk::Box::builder().css_classes(["dot", "warn"]).valign(gtk::Align::Center).build());
        inside.append(&says);
        inside.append(&icons::image("chevron"));
        let limit = gtk::Button::builder().child(&inside).halign(gtk::Align::Start).tooltip_text("Usage").visible(false).build();
        limit.add_css_class("aside-line");
        Meters { ring, state, turning: Rc::default(), limit, says, looks_again: Cell::default(), context: page(), shown: RefCell::default(), autocompact: Cell::new(AUTOCOMPACT), usage: page(), asked: Cell::default() }
    }

    pub fn wire(&self, pane: &Rc<ChatPane>) {
        let weak = Rc::downgrade(pane);
        self.ring.connect_clicked(move |_| {
            let Some(pane) = weak.upgrade() else { return };
            match panel::get().filter(|p| p.is_open() && p.shown().as_deref() == Some(CONTEXT)) {
                Some(p) => p.close(CONTEXT),
                None => pane.meters.open_context(&pane),
            }
        });
        let weak = Rc::downgrade(pane);
        self.limit.connect_clicked(move |_| weak.upgrade().iter().for_each(|p| p.meters.open_usage(p)));
    }

    /// The chat changed: the ring, the line of the plan, and the page if it is open.
    pub fn draw(&self, pane: &Rc<ChatPane>) {
        let Some(view) = pane.latest() else {
            self.ring.set_visible(false);
            self.limit.set_visible(false);
            return;
        };
        self.ring.set_visible(true);
        let now = (view.context.clone().unwrap_or_default(), view.compacting);
        if *self.state.borrow() != now {
            let says = if now.1 { "Context, compacting".to_owned() } else { format!("Context: {}", now.0.spoken()) };
            self.ring.set_tooltip_text(Some(&says));
            self.ring.update_property(&[accessible::Property::Label(&says)]);
            self.state.replace(now);
            self.turn();
            self.ring.child().iter().for_each(|c| c.queue_draw());
        }
        self.draw_limit(pane, &view);
        if panel::get().is_some_and(|p| p.has(CONTEXT)) {
            self.draw_context(pane, &view);
        }
    }

    /// The ring turns while the chat is shrunk.
    fn turn(&self) {
        let Some(canvas) = self.ring.child().filter(|_| self.state.borrow().1 && moves() && !self.turning.replace(true)) else { return };
        let (state, turning) = (self.state.clone(), self.turning.clone());
        canvas.add_tick_callback(move |c, _| {
            c.queue_draw();
            // The next time begins anew.
            turning.set(state.borrow().1);
            if turning.get() {
                glib::ControlFlow::Continue
            } else {
                glib::ControlFlow::Break
            }
        });
    }

    fn draw_limit(&self, pane: &Rc<ChatPane>, view: &ChatView) {
        let line = view.limit.as_ref().and_then(|l| l.line(shell::clock().0, &files::offset_at));
        self.limit.set_visible(line.is_some());
        let Some(line) = line else { return };
        self.says.set_label(&line);
        self.limit.update_property(&[accessible::Property::Label(&line)]);
        // It goes by itself once the limit is reset.
        if !self.looks_again.replace(true) {
            let weak = Rc::downgrade(pane);
            glib::timeout_add_seconds_local_once(60, move || {
                let Some(pane) = weak.upgrade() else { return };
                pane.meters.looks_again.set(false);
                pane.latest().iter().for_each(|v| pane.meters.draw_limit(&pane, v));
            });
        }
    }

    fn present(&self, key: &str, title: &str, page: &gtk::Box) {
        let Some(panel) = panel::get() else { return };
        if panel.has(key) {
            return panel.show(key);
        }
        if let Some(old) = page.parent() {
            old.downcast_ref::<gtk::Viewport>().iter().for_each(|v| v.set_child(None::<&gtk::Widget>));
        }
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).child(page).build();
        panel.open(NewTab { key: key.to_owned(), title: title.to_owned(), child: scroller.upcast(), closed: Box::new(|| {}) });
    }

    // ---- context ----

    pub fn open_context(&self, pane: &Rc<ChatPane>) {
        let Some(view) = pane.latest() else { return };
        let at = pane.slash.place().and_then(|(app, _, _, profile)| {
            let s = app.session.borrow();
            s.as_ref()?.profiles.iter().find(|p| p.id == profile)?.autocompact
        });
        self.autocompact.set(at.unwrap_or(AUTOCOMPACT));
        self.shown.replace(None);
        self.draw_context(pane, &view);
        self.present(CONTEXT, "Context", &self.context);
    }

    fn draw_context(&self, pane: &Rc<ChatPane>, view: &ChatView) {
        let shrunk = view.items.iter().rev().find_map(|i| if let Block::Compacted { at, .. } = &i.block { Some(*at) } else { None });
        let (model, _) = pane.picker_labels();
        let next = Shown {
            usage: view.context.clone().unwrap_or_default(),
            model,
            effort: effort_label(&view.effort),
            shrunk: shrunk.filter(|at| *at > 0),
            compacting: view.compacting,
            can: view.source == Source::Server && !view.running && !view.compacting && !view.items.is_empty(),
            at: self.autocompact.get(),
        };
        if self.shown.borrow().as_ref() == Some(&next) {
            return;
        }
        let keyboard = self.context.root().and_then(|r| r.focus()).is_some_and(|f| f.is_ancestor(&self.context));
        clear(&self.context);
        let rows = group::plain();
        for (name, value, what) in [("Model", &next.model, "Change model"), ("Effort", &next.effort, "Change effort")] {
            if value.is_empty() || (name == "Effort" && pane.picker_labels().1.is_empty()) {
                continue;
            }
            let b = gtk::Button::builder().child(&group::value_line(name, "", &words_of(value), false)).tooltip_text(what).css_classes(["row", "lined"]).build();
            b.update_property(&[accessible::Property::Label(&format!("{name}: {value}"))]);
            let weak = Rc::downgrade(pane);
            b.connect_clicked(move |_| {
                let Some(pane) = weak.upgrade() else { return };
                // Where the page lies over the message box it makes room.
                if pane.slash.place().is_some_and(|p| !p.0.shell.wide.get()) {
                    panel::get().iter().for_each(|p| p.close(CONTEXT));
                }
                pane.open_picker();
            });
            rows.append(&b);
        }
        if rows.first_child().is_some() {
            self.context.append(&rows);
        }
        let fills = group::plain();
        let part = group::part();
        part.append(&how_full(&next.usage, next.at));
        if !next.usage.parts.is_empty() {
            part.append(&what_fills(&next.usage, next.at));
        }
        fills.append(&part);
        self.context.append(&fills);
        let when = next.shrunk.map_or_else(|| "Never".to_owned(), |at| ago(shell::clock().0 - at));
        let line = row(12);
        line.add_css_class("setting");
        let says = column(2);
        says.set_hexpand(true);
        says.set_valign(gtk::Align::Center);
        says.append(&words("Last compacted", &[]));
        says.append(&words(&when, &["small", "muted"]));
        line.append(&says);
        let b = pill(if next.compacting { "Compacting" } else { "Compact now" }, false);
        b.set_valign(gtk::Align::Center);
        line.append(&b);
        let last = group::plain();
        last.append(&line);
        b.set_sensitive(next.can);
        let weak = Rc::downgrade(pane);
        b.connect_clicked(move |b| {
            b.set_sensitive(false);
            weak.upgrade().iter().for_each(|p| {
                p.clear_notice();
                p.compact("");
            });
        });
        self.context.append(&last);
        if keyboard {
            self.context.child_focus(gtk::DirectionType::TabForward);
        }
        self.shown.replace(Some(next));
    }

    // ---- usage ----

    pub fn open_usage(&self, pane: &Rc<ChatPane>) {
        let Some((_, api, chat, profile)) = pane.slash.place() else { return };
        let turn = self.asked.get() + 1;
        self.asked.set(turn);
        if !panel::get().is_some_and(|p| p.has(USAGE)) {
            clear(&self.usage);
        }
        self.present(USAGE, "Usage", &self.usage);
        // Nothing for a short wait, then a sign that it goes on.
        let weak = Rc::downgrade(pane);
        glib::timeout_add_local_once(Duration::from_millis(400), move || {
            let Some(pane) = weak.upgrade() else { return };
            let m = &pane.meters;
            if m.asked.get() == turn && m.usage.first_child().is_none() {
                m.usage.append(&adw::Spinner::builder().width_request(20).height_request(20).halign(gtk::Align::Start).build());
            }
        });
        let weak = Rc::downgrade(pane);
        glib::spawn_future_local(async move {
            let zone = glib::TimeZone::local().identifier().to_string();
            let at = chat.clone();
            let got = rt::net(async move { api.usage_panel(&profile, &at, &zone).await }).await;
            let Some(pane) = weak.upgrade() else { return };
            let m = &pane.meters;
            // Closed meanwhile, asked again, or another chat: dropped.
            if m.asked.get() != turn || !panel::get().is_some_and(|p| p.has(USAGE)) || pane.slash.place().is_none_or(|p| p.2 != chat) {
                return;
            }
            clear(&m.usage);
            m.asked.set(turn + 1);
            match got {
                Err(e) => m.usage.append(&words(&why(&e), &["error-text"])),
                Ok(p) => match p.ui.as_deref().and_then(|ui| rich_ui::parse("", ui)) {
                    Some(ui) => m.usage.append(&groups(&Ctx::still(&pane.rich.still(), USAGE), &ui, USAGE)),
                    None => m.usage.append(&words(&p.text, &["dim"])),
                },
            }
        });
    }
}

/// The large ring with the percentage, a mark where the chat shrinks itself, and the numbers.
fn how_full(u: &ContextUse, at: u8) -> gtk::Widget {
    let (full, part, share) = (u.full(), u.percent.map_or(0.0, |p| (p / 100.0).clamp(0.0, 1.0)), u.share());
    let line = row(16);
    let ring = Canvas::new(
        &format!("Context {share}"),
        (96, 96),
        |_, _| 96,
        move |pen| {
            use std::f64::consts::{FRAC_PI_2, TAU};
            arc(pen, 10.0, 0.0, part, &full_color(&pen.c, full, pen.c.accent));
            let (x, y) = (f64::from(pen.w) / 2.0, f64::from(pen.h) / 2.0);
            let (r, a) = (x.min(y) - 5.0, -FRAC_PI_2 + TAU * f64::from(at) / 100.0);
            pen.lines(|cr| {
                set_color(cr, &pen.c.text);
                cr.set_line_width(2.0);
                cr.move_to(x + (r - 7.0) * a.cos(), y + (r - 7.0) * a.sin());
                cr.line_to(x + (r + 5.0) * a.cos(), y + (r + 5.0) * a.sin());
                let _ = cr.stroke();
            });
            pen.text(&share, pen.w / 2.0, pen.h / 2.0, 20.0, true, super::rich_draw::At::Middle, None, &pen.c.text);
        },
    );
    ring.set_valign(gtk::Align::Center);
    line.append(&ring);
    let says = column(4);
    says.set_valign(gtk::Align::Center);
    says.append(&words(&u.line(), &["plate-title", "nums"]));
    says.append(&words(&format!("auto-compacts at {at}%"), &["small", "muted", "nums"]));
    line.append(&says);
    line.upcast()
}

fn part_color(c: &Colors, kind: &str) -> gdk::RGBA {
    match kind {
        "tools" => c.text2,
        "summary" => c.info,
        "messages" => c.muted,
        "toolResults" => faded(c.accent, 0.5),
        "images" => faded(c.info, 0.5),
        _ => c.accent,
    }
}

/// The bar of what fills the window, and what each colour is.
fn what_fills(u: &ContextUse, at: u8) -> gtk::Widget {
    let (parts, free) = u.bar();
    let all = column(8);
    let (drawn, marked) = (parts.clone(), free.is_some());
    all.append(&Canvas::new(
        "What fills it",
        (60, 200),
        |_, _| 10,
        move |pen| {
            pen.rect(0.0, 0.0, pen.w, pen.h, 5.0, &pen.c.track);
            let mut x = 0.0;
            for (kind, share) in &drawn {
                let w = pen.w * *share as f32;
                // A thin gap between two parts, and never less than can be seen.
                pen.rect(x, 0.0, (w - 2.0).max(2.0), pen.h, 2.0, &part_color(&pen.c, kind));
                x += w.max(4.0);
            }
            if marked {
                pen.rect(pen.w * f32::from(at) / 100.0 - 1.0, 0.0, 2.0, pen.h, 0.0, &pen.c.text);
            }
        },
    ));
    let legend = adw::WrapBox::builder().child_spacing(14).line_spacing(4).build();
    let named = u.parts.iter().map(|(k, n)| (Some(k.clone()), format!("{} {}", part_name(k), short(*n)))).chain(free.map(|n| (None, format!("Free {}", short(n)))));
    for (kind, says) in named {
        let one = row(6);
        let dot = Canvas::new(
            "",
            (8, 8),
            |_, _| 8,
            move |pen| {
                let color = kind.as_ref().map_or(pen.c.track, |k| part_color(&pen.c, k));
                pen.rect(0.0, 0.0, 8.0, 8.0, 4.0, &color);
            },
        );
        dot.set_valign(gtk::Align::Center);
        dot.set_accessible_role(gtk::AccessibleRole::Presentation);
        one.append(&dot);
        let l = words(&says, &["small", "dim", "nums"]);
        l.set_wrap(false);
        one.append(&l);
        legend.append(&one);
    }
    all.append(&legend);
    all.upcast()
}
