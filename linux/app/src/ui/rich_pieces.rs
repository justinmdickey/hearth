//! The newer parts of a layout: values the person sets and what follows them, drawings, lanes,
//! marks beside words, lists that are ticked, timers. What they mean is in
//! `hearth_core::rich_pieces`, the same rules as on the phone; this file only draws.

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::{Rc, Weak};

use adw::prelude::*;
use gtk::{gdk, glib};
use hearth_core::rich_blocks::{Chart, ChartKind};
use hearth_core::rich_pieces::{self as pieces, Obj, Vars};
use hearth_core::rich_sheet::{self as sheet, Setter, Stand};
use hearth_core::rich_time as time;
use hearth_core::rich_ui::{Node, Ui};
use serde_json::{Map, Value};

use super::rich::{self as draw, column, pair, pill, plate, row, words, Ctx, Env};
use super::rich_draw::{faded, set_color, At, Canvas, Pen};
use super::rich_rows::{self, Part, Rows};

/// The values of one layout: what the person set, what follows from it, and who redraws.
pub struct Live {
    root: Value,
    set: RefCell<Vars>,
    vars: RefCell<Vars>,
    after: RefCell<Vec<Box<dyn Fn()>>>,
    pub env: Rc<Env>,
    at: String,
    /// The answer it stands in, and which of its layouts this is.
    ctx: Weak<Ctx>,
    index: usize,
    pub setters: Vec<Setter>,
    /// What each option of a pick is worth.
    worth: HashMap<String, Vec<f64>>,
    /// What the person did here before the app was started, and what is not written down yet.
    kept: RefCell<Map<String, Value>>,
    read: Cell<bool>,
    saving: Cell<bool>,
    /// Where the setters stood when they were sent, from this computer or another device.
    sent: RefCell<HashMap<String, String>>,
}

impl Live {
    /// What was set here before is set again, also after a restart.
    pub fn new(ctx: &Rc<Ctx>, ui: &Ui, index: usize, at: &str) -> Rc<Live> {
        let setters = sheet::setters(&ui.root);
        let mut worth = HashMap::new();
        let mut acts = !setters.is_empty() || sheet::together(&ui.root);
        ui.root.walk(&mut |n| {
            acts |= n.kind == "timer" || n.kind == "list" && (n.b("check") || n.b("reveal"));
            if let (Some(name), Some(all), "pick") = (n.s("name"), n.arr("options"), n.kind.as_str()) {
                worth.insert(name, all.iter().enumerate().map(|(i, o)| pieces::option(Some(o), i)).collect());
            }
        });
        let live = Rc::new(Live {
            root: Value::Object(ui.root.props.clone()),
            set: RefCell::default(),
            vars: RefCell::default(),
            after: RefCell::default(),
            env: ctx.env.clone(),
            at: at.to_owned(),
            ctx: Rc::downgrade(ctx),
            index,
            setters,
            worth,
            kept: RefCell::default(),
            read: Cell::default(),
            saving: Cell::default(),
            sent: RefCell::default(),
        });
        live.vars.replace(pieces::vars(&live.root, &Vars::new()));
        live.stand();
        // One that is only looked at hears nothing, and there nothing is set.
        if acts && ctx.pane().is_some() {
            let me = Rc::downgrade(&live);
            ctx.watch(move |ctx| me.upgrade().map(|me| me.hear(ctx)).is_some());
        }
        live
    }

    /// The name of the layout, the same on every device; only a stored message has one that lasts.
    fn id(&self) -> Option<String> {
        self.ctx.upgrade().filter(|c| c.stored()).map(|c| c.id(self.index))
    }

    /// The answer was stored, or something was said after it.
    fn hear(self: &Rc<Self>, ctx: &Ctx) {
        let mut new = false;
        if ctx.stored() && !self.read.replace(true) {
            let was = ctx.env.store.borrow().get(&format!("ui:{}", ctx.id(self.index)));
            if let Some(Value::Object(mut was)) = was {
                // What was done while it was still being written counts more.
                let done = !self.kept.borrow().is_empty();
                was.append(&mut self.kept.borrow_mut());
                self.kept.replace(was);
                new = true;
                if done {
                    self.save_soon();
                }
            } else if !self.kept.borrow().is_empty() {
                self.save_soon();
            }
        }
        if !self.setters.is_empty() {
            let stand = sheet::find(&ctx.later(), &format!("{}/set", ctx.id(self.index))).map(|v| sheet::read_set(&self.setters, &v)).unwrap_or_default();
            let mut sent = HashMap::new();
            for (name, at) in stand {
                let v = self.worth.get(&name).and_then(|w| w.get(at as usize)).copied().unwrap_or(at);
                sent.insert(format!("v:{name}"), v.to_string());
                sent.insert(format!("i:{name}"), at.to_string());
            }
            if *self.sent.borrow() != sent {
                self.sent.replace(sent);
                new = true;
            }
        }
        if new {
            self.stand();
            self.tell();
        }
    }

    /// Reads what is set, and works out what follows from it.
    fn stand(&self) {
        let names: Vec<String> = self.vars.borrow().keys().cloned().collect();
        let set: Vars = names.into_iter().filter_map(|k| Some((k.clone(), self.recall(&format!("v:{k}"))?.parse().ok()?))).collect();
        self.vars.replace(pieces::vars(&self.root, &set));
        self.set.replace(set);
    }

    fn tell(&self) {
        self.after.borrow().iter().for_each(|f| f());
    }

    /// Written down a moment later: a slider that is drawn along says something many times a second.
    fn save_soon(self: &Rc<Self>) {
        if self.saving.replace(true) {
            return;
        }
        let me = self.clone();
        glib::timeout_add_local_once(std::time::Duration::from_millis(300), move || {
            me.saving.set(false);
            if let Some(id) = me.id() {
                me.env.store.borrow().set(&format!("ui:{id}"), &Value::Object(me.kept.borrow().clone()));
            }
        });
    }

    /// Keeps what the person did to a part; empty is as it was at first.
    pub fn put(self: &Rc<Self>, part: &str, value: &str) {
        self.env.remember(&self.key(part), value);
        self.kept.borrow_mut().insert(part.to_owned(), value.into());
        self.save_soon();
    }

    /// Where the setters stand: a slider or a switch by its value, a pick by the place of its option.
    pub fn standing(&self) -> Stand {
        let at = |s: &Setter| self.recall(&format!("{}:{}", if s.kind == "pick" { "i" } else { "v" }, s.name)).and_then(|v| v.parse().ok()).unwrap_or(s.first);
        self.setters.iter().map(|s| (s.name.clone(), at(s))).collect()
    }

    /// The place of the option a pick stands at.
    fn picked(&self, name: &str) -> usize {
        self.standing().get(name).map_or(0, |at| *at as usize)
    }

    /// Whether the layout has a value at all.
    pub fn any(&self) -> bool {
        !self.vars.borrow().is_empty()
    }

    pub fn vars(&self) -> Vars {
        self.vars.borrow().clone()
    }

    pub fn get(&self, name: &str) -> f64 {
        self.vars.borrow().get(name).copied().unwrap_or(0.0)
    }

    /// `text` with its formulas worked out.
    pub fn fill(&self, text: &str) -> String {
        pieces::fill(text, &self.vars.borrow())
    }

    /// A figure with its formulas worked out, or a dash.
    pub fn figure(&self, text: &str) -> String {
        pieces::figure(text, &self.vars.borrow())
    }

    pub fn set(self: &Rc<Self>, name: &str, v: f64) {
        // Two options of a pick can be worth the same: what is written on a button may still change.
        if self.set.borrow().get(name) == Some(&v) {
            return self.tell();
        }
        self.set.borrow_mut().insert(name.to_owned(), v);
        self.put(&format!("v:{name}"), &v.to_string());
        let now = pieces::vars(&self.root, &self.set.borrow());
        self.vars.replace(now);
        self.tell();
    }

    /// `f` runs after every change of a value.
    pub fn follow(&self, f: impl Fn() + 'static) {
        self.after.borrow_mut().push(Box::new(f));
    }

    fn key(&self, what: &str) -> String {
        format!("{}/{what}", self.at)
    }

    /// What the person did to a part: in this run, before it, or as it was sent.
    pub fn recall(&self, what: &str) -> Option<String> {
        let kept = || self.kept.borrow().get(what).and_then(Value::as_str).map(str::to_owned);
        self.env.recall(&self.key(what)).or_else(kept).or_else(|| self.sent.borrow().get(what).cloned()).filter(|v| !v.is_empty())
    }
}

/// Whether a part has words or numbers that follow a value.
pub fn follows(n: &Node) -> bool {
    fn any(v: &Value) -> bool {
        match v {
            Value::String(s) => pieces::has_formula(s),
            Value::Array(a) => a.iter().any(any),
            Value::Object(o) => o.values().any(any),
            _ => false,
        }
    }
    n.props.iter().any(|(k, v)| k != "children" && k != "tabs" && any(v))
}

fn s(o: &Obj, k: &str) -> Option<String> {
    pieces::text_of(pieces::at(o, k)).map(str::to_owned)
}

fn tone(pen: &Pen, tone: &str, plain: gdk::RGBA) -> gdk::RGBA {
    match tone {
        "good" => pen.c.success,
        "warn" => pen.c.warning,
        "bad" => pen.c.error,
        "info" => pen.c.info,
        "accent" => pen.c.accent,
        "muted" => pen.c.muted,
        _ => plain,
    }
}

/// Black or white, whichever is read on `c`.
fn on(c: &gdk::RGBA) -> gdk::RGBA {
    if 0.299 * c.red() + 0.587 * c.green() + 0.114 * c.blue() > 0.55 {
        gdk::RGBA::BLACK
    } else {
        gdk::RGBA::WHITE
    }
}

// ---------- marks beside words ----------

fn icon(cr: &gtk::cairo::Context, name: &str, x: f64, y: f64, size: f64) {
    let k = size / 24.0;
    cr.set_line_width(1.8 * k.max(0.8));
    cr.set_line_cap(gtk::cairo::LineCap::Round);
    cr.set_line_join(gtk::cairo::LineJoin::Round);
    for st in pieces::strokes(name) {
        let p = |i: usize| (x + st.n[i] * k, y + st.n[i + 1] * k);
        match st.op {
            'M' => cr.move_to(p(0).0, p(0).1),
            'L' => cr.line_to(p(0).0, p(0).1),
            'Q' => {
                // A curve with one handle, as one with two.
                let (from, c, to) = (cr.current_point().unwrap_or(p(0)), p(0), p(2));
                cr.curve_to(from.0 + 2.0 / 3.0 * (c.0 - from.0), from.1 + 2.0 / 3.0 * (c.1 - from.1), to.0 + 2.0 / 3.0 * (c.0 - to.0), to.1 + 2.0 / 3.0 * (c.1 - to.1), to.0, to.1);
            }
            'Z' => cr.close_path(),
            'O' => {
                cr.new_sub_path();
                cr.arc(p(0).0, p(0).1, st.n[2] * k, 0.0, std::f64::consts::TAU);
            }
            _ => {}
        }
    }
    let _ = cr.stroke();
}

/// The course of a value as a thin line that ends in a dot: the newest number, which stands beside it in words.
fn spark_line(said: &str, line: Vec<Option<f64>>, width: (i32, i32), height: i32, color: impl Fn(&Pen) -> gdk::RGBA + 'static) -> Canvas {
    let runs = pieces::spark_runs(&line);
    Canvas::new(
        said,
        width,
        move |_, _| height,
        move |pen| {
            const DOT: f64 = 2.5;
            let (w, h) = (f64::from(pen.w) - 2.0 * DOT, f64::from(height) - 2.0 * DOT);
            pen.lines(|cr| {
                cr.set_line_width(1.75);
                cr.set_line_cap(gtk::cairo::LineCap::Round);
                cr.set_line_join(gtk::cairo::LineJoin::Round);
                set_color(cr, &color(pen));
                for run in &runs {
                    // A number alone between two gaps is a dot: a line to itself with round ends.
                    cr.move_to(DOT + run[0].0 * w, DOT + run[0].1 * h);
                    run.iter().for_each(|(x, y)| cr.line_to(DOT + x * w, DOT + y * h));
                    let _ = cr.stroke();
                }
                if let Some((x, y)) = runs.last().and_then(|r| r.last()) {
                    cr.arc(DOT + x * w, DOT + y * h, DOT, 0.0, std::f64::consts::TAU);
                    let _ = cr.fill();
                }
            });
        },
    )
}

/// The mark of an item or a cell: a small bar, a ring, dots or an icon. `None` when it has none.
pub fn mark(m: &Obj, vars: &Vars) -> Option<gtk::Widget> {
    let said = pieces::mark_words(m, vars)?;
    let t = s(m, "tone").unwrap_or_default();
    let value = |k: &str, of: f64| pieces::value(pieces::at(m, k), vars).map(|v| (v, pieces::num(pieces::at(m, "of")).filter(|o| *o > 0.0).unwrap_or(of)));
    let c: Canvas = if let Some((v, of)) = value("bar", 100.0) {
        Canvas::new(
            &said,
            (72, 72),
            |_, _| 16,
            move |pen| {
                pen.rect(0.0, 4.0, pen.w, 8.0, 4.0, &pen.c.track);
                let part = (v / of).clamp(0.0, 1.0) as f32;
                if part > 0.0 {
                    pen.rect(0.0, 4.0, (pen.w * part).max(8.0), 8.0, 4.0, &tone(pen, &t, pen.c.accent));
                }
            },
        )
    } else if let Some((v, of)) = value("ring", 100.0) {
        Canvas::new(
            &said,
            (28, 28),
            |_, _| 28,
            move |pen| {
                pen.lines(|cr| {
                    use std::f64::consts::{FRAC_PI_2, TAU};
                    cr.set_line_width(4.0);
                    cr.set_line_cap(gtk::cairo::LineCap::Round);
                    set_color(cr, &pen.c.track);
                    cr.arc(14.0, 14.0, 11.0, 0.0, TAU);
                    let _ = cr.stroke();
                    let part = (v / of).clamp(0.0, 1.0);
                    if part > 0.0 {
                        set_color(cr, &tone(pen, &t, pen.c.accent));
                        cr.arc(14.0, 14.0, 11.0, -FRAC_PI_2, -FRAC_PI_2 + TAU * part);
                        let _ = cr.stroke();
                    }
                });
            },
        )
    } else if let Some((v, of)) = value("dots", 5.0) {
        let of = of.clamp(1.0, 10.0) as i32;
        let w = 8 + 11 * of;
        Canvas::new(
            &said,
            (w, w),
            |_, _| 16,
            move |pen| {
                pen.lines(|cr| {
                    for i in 0..of {
                        set_color(cr, &if f64::from(i) < v.round() { tone(pen, &t, pen.c.accent) } else { pen.c.track });
                        cr.arc(8.0 + 11.0 * f64::from(i), 8.0, 4.0, 0.0, std::f64::consts::TAU);
                        let _ = cr.fill();
                    }
                });
            },
        )
    } else if let Some(line) = pieces::spark(m) {
        spark_line(&said, line, (64, 64), 20, move |pen| tone(pen, &t, pen.c.accent))
    } else {
        let name = s(m, "icon")?;
        Canvas::new(
            &said,
            (22, 22),
            |_, _| 22,
            move |pen| {
                pen.lines(|cr| {
                    set_color(cr, &tone(pen, &t, pen.c.text2));
                    icon(cr, &name, 1.0, 1.0, 20.0);
                });
            },
        )
    };
    c.set_valign(gtk::Align::Center);
    c.set_halign(gtk::Align::Start);
    Some(c.upcast())
}

/// The color of words said in a tone; plain words keep their own.
fn tone_class(tone: &str) -> Option<&'static str> {
    Some(match tone {
        "muted" => "muted",
        "accent" => "accent-text",
        "good" => "good-text",
        "warn" => "warning-text",
        "bad" => "error-text",
        "info" => "info-text",
        _ => return None,
    })
}

fn has_mark(m: &Obj) -> bool {
    pieces::MARKS.iter().any(|k| m.contains_key(*k))
}

fn only_icon(m: &Obj) -> bool {
    m.contains_key("icon") && !["bar", "ring", "dots", "spark"].iter().any(|k| m.contains_key(*k))
}

// ---------- what the person sets ----------

fn shown(v: f64, unit: &str) -> String {
    pieces::with_unit(&pieces::number(v), unit)
}

pub fn slider(live: &Rc<Live>, n: &Node) -> gtk::Widget {
    let name = n.s("name").unwrap_or_default();
    let unit = n.s("unit").unwrap_or_default();
    let (lo, hi, step) = (n.n("min").unwrap_or(0.0), n.n("max").unwrap_or(100.0), n.n("step").filter(|s| *s > 0.0));
    let out = plate(4);
    let head = pair(&n.s("label").unwrap_or_else(|| name.clone()), &shown(live.get(&name), &unit), &["dim"], &["name", "nums"]);
    let value = head.last_child().and_downcast::<gtk::Label>();
    out.append(&head);
    let scale = gtk::Scale::with_range(gtk::Orientation::Horizontal, lo, hi, step.unwrap_or((hi - lo) / 100.0));
    scale.set_draw_value(false);
    scale.set_value(live.get(&name));
    scale.update_property(&[gtk::accessible::Property::Label(&n.s("label").unwrap_or_else(|| name.clone()))]);
    let (l, weak, n2) = (Rc::downgrade(live), scale.downgrade(), name.clone());
    live.follow(move || {
        if let (Some(live), Some(scale)) = (l.upgrade(), weak.upgrade()) {
            let v = live.get(&n2);
            if pieces::snap(scale.value(), lo, hi, step) != v {
                scale.set_value(v);
            }
        }
    });
    let live = live.clone();
    scale.connect_value_changed(move |sc| {
        let v = pieces::snap(sc.value(), lo, hi, step);
        if let Some(l) = &value {
            l.set_label(&shown(v, &unit));
        }
        if live.get(&name) != v {
            live.set(&name, v);
        }
    });
    out.append(&scale);
    out.upcast()
}

pub fn pick(live: &Rc<Live>, n: &Node) -> gtk::Widget {
    let name = n.s("name").unwrap_or_default();
    let unit = n.s("unit").unwrap_or_default();
    let options: Vec<Value> = n.arr("options").cloned().unwrap_or_default();
    let out = column(6);
    if let Some(l) = n.s("label") {
        out.append(&words(&l, &["dim"]));
    }
    let wrap = adw::WrapBox::builder().child_spacing(8).line_spacing(8).accessible_role(gtk::AccessibleRole::Group).build();
    let buttons: Vec<gtk::Button> = options
        .iter()
        .map(|o| {
            let b = gtk::Button::with_label(&pieces::num(Some(o)).map(|v| shown(v, &unit)).or_else(|| pieces::text_of(Some(o)).map(str::to_owned)).unwrap_or_default());
            b.add_css_class("tab");
            wrap.append(&b);
            b
        })
        .collect();
    let weak: Rc<Vec<glib::WeakRef<gtk::Button>>> = Rc::new(buttons.iter().map(|b| b.downgrade()).collect());
    let show = move |at: usize| {
        for (i, b) in weak.iter().enumerate() {
            let Some(b) = b.upgrade() else { continue };
            if i == at {
                b.add_css_class("on");
            } else {
                b.remove_css_class("on");
            }
            b.update_state(&[gtk::accessible::State::Selected(Some(i == at))]);
        }
    };
    show(live.picked(&name));
    let show = Rc::new(show);
    let (l, s, n2) = (Rc::downgrade(live), show.clone(), name.clone());
    live.follow(move || l.upgrade().iter().for_each(|live| s(live.picked(&n2))));
    for (i, b) in buttons.iter().enumerate() {
        let (live, name, show, v) = (live.clone(), name.clone(), show.clone(), pieces::option(options.get(i), i));
        b.connect_clicked(move |_| {
            live.put(&format!("i:{name}"), &i.to_string());
            show(i);
            live.set(&name, v);
        });
    }
    out.append(&wrap);
    out.upcast()
}

pub fn toggle(live: &Rc<Live>, n: &Node) -> gtk::Widget {
    let name = n.s("name").unwrap_or_default();
    let label = n.s("label").unwrap_or_else(|| name.clone());
    let out = plate(0);
    let line = row(12);
    let l = words(&label, &["name"]);
    l.set_hexpand(true);
    line.append(&l);
    let sw = gtk::Switch::builder().active(live.get(&name) != 0.0).valign(gtk::Align::Center).build();
    sw.update_property(&[gtk::accessible::Property::Label(&label)]);
    let (l, weak, n2) = (Rc::downgrade(live), sw.downgrade(), name.clone());
    live.follow(move || {
        if let (Some(live), Some(sw)) = (l.upgrade(), weak.upgrade()) {
            sw.set_active(live.get(&n2) != 0.0);
        }
    });
    let live = live.clone();
    sw.connect_active_notify(move |sw| {
        let v = if sw.is_active() { 1.0 } else { 0.0 };
        if live.get(&name) != v {
            live.set(&name, v);
        }
    });
    line.append(&sw);
    out.append(&line);
    out.upcast()
}

fn now() -> i64 {
    glib::real_time() / 1000
}

/// A countdown. What is kept is when it ends, not a count: it goes on while it is off the screen.
pub fn timer(live: &Rc<Live>, n: &Node, nth: usize) -> gtk::Widget {
    let total = n.n("seconds").unwrap_or(0.0) as i64;
    let key = format!("t:{nth}");
    let out = plate(0);
    let line = row(12);
    let col = column(2);
    col.set_hexpand(true);
    if let Some(l) = n.s("label") {
        col.append(&words(&l, &["dim"]));
    }
    let clock = words("", &["timer", "nums"]);
    let done = words("Done", &["small", "muted"]);
    col.append(&clock);
    col.append(&done);
    line.append(&col);
    let start = pill("Start", true);
    let reset = pill("Reset", false);
    start.set_valign(gtk::Align::Center);
    reset.set_valign(gtk::Align::Center);
    line.append(&start);
    line.append(&reset);
    out.append(&line);

    let show = {
        let (live, key, clock, done, start, reset) = (live.clone(), key.clone(), clock.downgrade(), done.downgrade(), start.downgrade(), reset.downgrade());
        // True while it runs.
        Rc::new(move || {
            let state = live.recall(&key);
            let (left, runs) = (pieces::timer_left(state.as_deref(), total, now()), pieces::timer_runs(state.as_deref(), total, now()));
            let (Some(clock), Some(done), Some(start), Some(reset)) = (clock.upgrade(), done.upgrade(), start.upgrade(), reset.upgrade()) else { return false };
            clock.set_label(&pieces::clock(left));
            done.set_visible(left == 0);
            start.set_label(if runs { "Pause" } else { "Start" });
            reset.set_sensitive(state.is_some());
            runs
        })
    };
    let ticking = Rc::new(Cell::new(false));
    let tick = {
        let (show, ticking) = (show.clone(), ticking.clone());
        Rc::new(move || {
            if !show() || ticking.replace(true) {
                return;
            }
            let (show, ticking) = (show.clone(), ticking.clone());
            glib::timeout_add_local(std::time::Duration::from_millis(250), move || {
                if show() {
                    glib::ControlFlow::Continue
                } else {
                    ticking.set(false);
                    glib::ControlFlow::Break
                }
            });
        })
    };
    tick();
    {
        let (live, key, tick) = (live.clone(), key.clone(), tick.clone());
        start.connect_clicked(move |_| {
            live.put(&key, &pieces::timer_tap(live.recall(&key).as_deref(), total, now()));
            tick();
        });
    }
    {
        let (live, show) = (live.clone(), show.clone());
        reset.connect_clicked(move |_| {
            live.put(&key, "");
            show();
        });
    }
    out.upcast()
}

// ---------- a figure ----------

/// A moment in milliseconds. Without an offset it is the time of this computer.
fn moment(until: &str) -> Option<(i64, bool)> {
    let m = time::read(until)?;
    let here = || glib::DateTime::from_local(m.year, m.month, m.day, m.hour, m.minute, f64::from(m.second)).ok().map(|t| t.to_unix() * 1000);
    Some((m.millis().or_else(here)?, m.whole_day))
}

/// Whether `w` is where the person can see it: on a page that is open, and not scrolled away.
fn in_sight(w: &gtk::Widget) -> bool {
    let window = w.root().and_downcast::<gtk::Window>();
    if !w.is_mapped() || window.is_some_and(|w| w.is_suspended()) {
        return false;
    }
    let Some(page) = w.ancestor(gtk::ScrolledWindow::static_type()) else { return true };
    w.compute_bounds(&page).is_none_or(|b| b.y() + b.height() > 0.0 && b.y() < page.height() as f32)
}

/// Keeps `shown` at the words of a countdown. They are worked out again only when they change (at
/// most a minute apart, so that a changed clock is noticed), and only while `shown` is in sight.
fn count_down(shown: &gtk::Label, until: &str) {
    let Some((at, day)) = moment(until) else { return };
    let waits: Rc<RefCell<Option<glib::SourceId>>> = Rc::default();
    let weak = shown.downgrade();
    let say = move || {
        let label = weak.upgrade()?;
        let still = !label.settings().is_gtk_enable_animations();
        let ahead = |t: i64| glib::DateTime::from_unix_local(t.div_euclid(1000)).map_or(0, |t| t.utc_offset().as_milliseconds());
        let left = time::left(at, now(), day, ahead);
        let (text, next) = time::countdown(left, still, day);
        // Read out in words, not as a clock that is old when it has been said.
        label.update_property(&[gtk::accessible::Property::Label(&time::countdown(left, true, day).0)]);
        if at <= now() && text != "Today" {
            label.add_css_class("dim");
        }
        if label.text() != text {
            label.set_label(&text);
        }
        in_sight(label.upcast_ref()).then(|| next.clamp(20, 60_000) as u64)
    };
    fn wait(say: Rc<dyn Fn() -> Option<u64>>, waits: Rc<RefCell<Option<glib::SourceId>>>) {
        if waits.borrow().is_some() {
            return;
        }
        let Some(next) = say() else { return };
        let again = waits.clone();
        let id = glib::timeout_add_local_once(std::time::Duration::from_millis(next), move || {
            again.take();
            wait(say, again);
        });
        waits.replace(Some(id));
    }
    let say: Rc<dyn Fn() -> Option<u64>> = Rc::new(say);
    say();
    let pending = waits.clone();
    // Where it is after a scroll is known only once the page has been laid out again: a moment later.
    let soon = Rc::new(Cell::new(false));
    let look = Rc::new(move || {
        if soon.replace(true) {
            return;
        }
        let (say, waits, soon) = (say.clone(), waits.clone(), soon.clone());
        glib::timeout_add_local_once(std::time::Duration::from_millis(100), move || {
            soon.set(false);
            wait(say, waits);
        });
    });
    // What brings it back into sight: its page opens, is scrolled, or the window is shown again.
    let heard: Rc<RefCell<Vec<(glib::Object, glib::SignalHandlerId)>>> = Rc::default();
    let (kept, hears) = (heard.clone(), look);
    shown.connect_map(move |w| {
        let mut all = Vec::new();
        if let Some(page) = w.ancestor(gtk::ScrolledWindow::static_type()).and_downcast::<gtk::ScrolledWindow>() {
            let (bar, look) = (page.vadjustment(), hears.clone());
            let id = bar.connect_value_changed(move |_| look());
            all.push((bar.upcast(), id));
        }
        if let Some(window) = w.root().and_downcast::<gtk::Window>() {
            let look = hears.clone();
            let id = window.connect_suspended_notify(move |_| look());
            all.push((window.upcast(), id));
        }
        kept.replace(all).into_iter().for_each(|(o, id)| o.disconnect(id));
        hears();
    });
    shown.connect_unmap(move |_| {
        heard.take().into_iter().for_each(|(o, id)| o.disconnect(id));
        pending.take().into_iter().for_each(glib::SourceId::remove);
    });
}

pub fn stat(live: &Live, n: &Node, level: &'static str) -> gtk::Widget {
    let p = plate(0);
    p.append(&words(&n.s("label").unwrap_or_default(), &["dim"]));
    let line = row(5);
    let (unit, value) = (n.s("unit").unwrap_or_default(), live.figure(&n.s("value").unwrap_or_default()));
    // A money sign is written in front of the figure; any other unit follows it, quieter.
    let (figure, unit) = pieces::stat_parts(&value, &unit);
    // A figure is never broken inside: its unit moves down first.
    let shown = draw::text(&figure, &[if n.b("big") { "big" } else { "stat-value" }, "nums", level]);
    shown.set_wrap_mode(gtk::pango::WrapMode::Word);
    if let Some(until) = n.s("until") {
        shown.set_label("");
        count_down(&shown, &until);
    }
    line.append(&shown);
    if let Some(u) = unit.as_ref().filter(|u| !pieces::unit_under(u)) {
        let u = words(u, &["dim"]);
        u.set_wrap(false);
        u.set_valign(gtk::Align::Baseline);
        line.append(&u);
    }
    p.append(&line);
    // A unit that is a note goes under the figure, never beside it.
    if let Some(u) = unit.as_ref().filter(|u| pieces::unit_under(u)) {
        p.append(&words(u, &["dim"]));
    }
    if let Some(line) = pieces::spark(&n.props) {
        let said = pieces::spark_words(&line).unwrap_or_default();
        let t = match n.s("level").as_deref() {
            Some("success") => "good",
            Some("warning") => "warn",
            Some("error") => "bad",
            Some("info") => "info",
            _ => "",
        };
        let c = spark_line(&said, line, (80, 200), 28, move |pen| tone(pen, t, pen.c.accent));
        c.set_hexpand(true);
        c.set_margin_top(4);
        c.set_margin_bottom(4);
        p.append(&c);
    }
    if let Some(d) = n.s("delta") {
        let arrow = match n.s("trend").as_deref() {
            Some("up") => "↑ ",
            Some("down") => "↓ ",
            _ => "",
        };
        p.append(&words(&format!("{arrow}{d}"), &["small", "muted"]));
    }
    p.upcast()
}

// ---------- lists that are ticked or opened ----------

/// Whether a list is more than bullets and words.
pub fn list_is_new(n: &Node) -> bool {
    n.b("check") || n.b("reveal") || pieces::list_bare(n.b("ordered"), n.arr("items").map(Vec::as_slice).unwrap_or_default()) || n.marks().iter().flatten().any(|m| pieces::MARKS.iter().any(|k| m.contains_key(*k)))
}

pub fn list(live: &Rc<Live>, n: &Node, nth: usize) -> gtk::Widget {
    let items = n.arr("items").map(Vec::as_slice).unwrap_or_default();
    // Rows with a second line stand further apart than the two lines of a row.
    let out = column(if items.iter().any(|i| i.get("detail").is_some_and(|d| !d.is_null())) { 10 } else { 6 });
    let vars = live.vars();
    let (check, reveal) = (n.b("check"), n.b("reveal"));
    let bare = pieces::list_bare(n.b("ordered"), items);
    let icons = !n.b("ordered") && pieces::list_icons(items);
    let word = |v: &Value| v.as_str().map(str::to_owned).unwrap_or_else(|| if v.is_null() { String::new() } else { v.to_string() });
    for (i, item) in n.arr("items").into_iter().flatten().enumerate() {
        let o = item.as_object();
        let text = live.fill(&o.map_or_else(|| word(item), |o| pieces::at(o, "text").map(word).unwrap_or_default()));
        let detail = o.and_then(|o| pieces::at(o, "detail").filter(|d| !d.is_null()).map(word)).map(|d| live.fill(&d));
        let key = format!("l{nth}:{i}");
        let is_on = live.recall(&key).is_some();
        let line = row(8);
        let body = column(0);
        body.set_hexpand(true);
        let main = draw::text(&text, &[]);
        body.append(&main);
        let icon_first = o.is_some_and(only_icon);
        if check {
            let b = gtk::CheckButton::builder().active(is_on).valign(gtk::Align::Center).build();
            body.set_valign(gtk::Align::Center);
            b.update_property(&[gtk::accessible::Property::Label(&text)]);
            if is_on {
                main.add_css_class("dim");
            }
            let (live, key, main) = (live.clone(), key.clone(), main.downgrade());
            b.connect_toggled(move |b| {
                live.put(&key, if b.is_active() { "1" } else { "" });
                if let Some(main) = main.upgrade() {
                    if b.is_active() {
                        main.add_css_class("dim");
                    } else {
                        main.remove_css_class("dim");
                    }
                }
            });
            line.append(&b);
        } else if let Some(m) = o.filter(|_| icon_first).and_then(|o| mark(o, &vars)) {
            m.set_valign(gtk::Align::Start);
            line.append(&m);
        } else if !bare || icons {
            let bullet = words(&if n.b("ordered") { format!("{}.", i + 1) } else { "•".to_owned() }, &["dim", "list-mark"]);
            bullet.set_valign(gtk::Align::Start);
            bullet.set_width_chars(2);
            // One row with an icon in front, and every row keeps that place: the words stand under each other.
            if icons {
                bullet.set_width_chars(-1);
                bullet.set_xalign(0.5);
                bullet.set_size_request(22, -1);
            }
            line.append(&bullet);
        }
        if let Some(d) = detail {
            let d = draw::text(&d, &["dim"]);
            body.append(&d);
            // What is to be recalled first stays covered until it is asked for.
            if reveal && !check {
                let open = draw::action("Show");
                open.add_css_class("lead");
                open.set_halign(gtk::Align::Start);
                d.set_visible(is_on);
                open.set_visible(!is_on);
                let (live, key, d) = (live.clone(), key.clone(), d.downgrade());
                open.connect_clicked(move |b| {
                    live.put(&key, "1");
                    b.set_visible(false);
                    if let Some(d) = d.upgrade() {
                        d.set_visible(true);
                    }
                });
                body.append(&open);
            }
        }
        line.append(&body);
        if let Some(m) = o.filter(|_| !icon_first).and_then(|o| mark(o, &vars)) {
            line.append(&m);
        }
        out.append(&line);
    }
    out.upcast()
}

/// Label and value lines, each with its mark at the end.
pub fn pairs(live: &Live, n: &Node) -> gtk::Widget {
    let col = column(8);
    let (vars, marks) = (live.vars(), n.marks());
    for (i, (label, value, total)) in n.pairs().into_iter().enumerate() {
        if total {
            let line = gtk::Box::new(gtk::Orientation::Horizontal, 0);
            line.add_css_class("cell-line");
            col.append(&line);
        }
        let class: &[&str] = if total { &["name"] } else { &["dim"] };
        let line = pair(&label, &live.figure(&value), class, if total { &["name", "nums"] } else { &["nums"] });
        if let Some(m) = marks.get(i).and_then(Option::as_ref).filter(|_| !total).and_then(|m| mark(m, &vars)) {
            line.append(&m);
        }
        col.append(&line);
    }
    col.upcast()
}

// ---------- by the width there is ----------

thread_local! {
    /// The width the last part was drawn at: a new one starts with it. The first starts narrow, which
    /// fits every window; a wider one is built once the real width is known.
    static WIDTH: Cell<i32> = const { Cell::new(300) };
}

/// A part that is built for its width, and built again when that changes by a step of 40.
pub fn by_width(build: impl Fn(i32) -> gtk::Widget + 'static) -> gtk::Widget {
    let out = column(0);
    let holder = column(0);
    let step = |w: i32| w / 40;
    let at = Rc::new(Cell::new(WIDTH.get()));
    holder.append(&build(at.get()));
    let (weak, build) = (holder.downgrade(), Rc::new(build));
    let ruler = Canvas::new(
        "",
        (0, 0),
        |_, _| 1,
        move |pen| {
            let w = pen.w as i32;
            WIDTH.set(w);
            if step(w) == step(at.get()) {
                return;
            }
            at.set(w);
            let (weak, build) = (weak.clone(), build.clone());
            glib::idle_add_local_once(move || {
                let Some(holder) = weak.upgrade() else { return };
                while let Some(c) = holder.first_child() {
                    holder.remove(&c);
                }
                holder.append(&build(w));
            });
        },
    );
    ruler.set_accessible_role(gtk::AccessibleRole::Presentation);
    ruler.set_hexpand(true);
    out.append(&ruler);
    out.append(&holder);
    out.upcast()
}

// ---------- a table that is never cut off ----------

/// The table of a layout when it has marks in its cells or a column of long words: the long
/// column is written under each row with its heading in front. `None`: draw it as tables always were.
pub fn table(ctx: &Rc<Ctx>, live: &Live, n: &Node, width: i32, key: &str) -> Option<gtk::Widget> {
    let vars = live.vars();
    let g = n.table_live(&vars)?;
    let marks = n.cells();
    let cols = g.columns.len();
    let len = |t: &str| t.chars().count();
    let heads: Vec<usize> = g.columns.iter().map(|h| len(h)).collect();
    let lens: Vec<usize> = (0..cols).map(|c| g.rows.iter().filter_map(|r| r.get(c)).map(|t| len(t)).max().unwrap_or(0)).collect();
    // The frame and the rounding of the estimate take a little of it.
    let width = f64::from(width) - 12.0;
    let first = pieces::table_under(&lens, &heads, width, 8.0);
    if marks.is_none() && (first.is_empty() || !pieces::table_fits(&lens, &heads, &first, width, 8.0)) {
        return None;
    }
    let mark_at = |r: usize, c: usize| marks.as_ref().and_then(|m| m.get(r)).and_then(|m| m.get(c)).and_then(Option::as_ref);
    let most = if pieces::table_roomy(cols, width, 8.0) { 18 } else { 28 };
    let wide: Vec<f64> = (0..cols).map(|c| g.rows.iter().enumerate().map(|(r, row)| row.get(c).map_or(0, |t| len(t).min(most)) as f64 * 8.0 + pieces::mark_room(mark_at(r, c))).fold(heads[c] as f64 * 8.0, f64::max) + 24.0).collect();
    let marked: Vec<bool> = (0..cols).map(|c| (0..g.rows.len()).any(|r| mark_at(r, c).is_some_and(has_mark))).collect();
    let named: Vec<bool> = g.columns.iter().map(|h| !h.trim().is_empty()).collect();
    let under = pieces::table_alone(&pieces::table_room(&first, &wide, &marked, width, 96.0), &named, &marked);
    let shown: Vec<usize> = (0..cols).filter(|c| !under.contains(c)).collect();
    let grid = gtk::Grid::new();
    let right = |c: usize| c > 0 && g.right.get(c).copied().unwrap_or(false) && !marked[c];
    // A grid of one column has no heading row: its other columns stand under each row behind their headings.
    let mut heads = Vec::new();
    for (k, c) in shown.iter().enumerate().filter(|_| shown.len() > 1) {
        let h = rich_rows::head(&g.columns[*c], *c, right(*c));
        grid.attach(&h.button, k as i32, 0, 1, 1);
        heads.push(h);
    }
    let names = g.rows.iter().filter_map(|r| r.first()).flat_map(|t| t.split(' ')).map(len).max().unwrap_or(1).clamp(1, 14);
    let mut rows = Vec::new();
    for (r, cells) in g.rows.iter().enumerate() {
        let mut parts = Vec::new();
        for (k, c) in shown.iter().enumerate() {
            let text = cells.get(*c).cloned().unwrap_or_default();
            let m = mark_at(r, *c).and_then(|m| mark(m, &vars));
            let cell = row(8);
            cell.add_css_class("cell");
            cell.set_hexpand(k == 0);
            if !text.is_empty() || m.is_none() {
                let l = draw::text(if text.is_empty() { "–" } else { &text }, if text.is_empty() { &["muted"] } else { &[] });
                // The first column takes what the others leave and wraps; a short one is never broken.
                if k == 0 {
                    l.set_width_chars(names as i32);
                } else {
                    l.set_width_chars(len(&text).clamp(1, 18) as i32);
                    l.set_max_width_chars(28);
                    l.set_wrap(len(&text) > 18);
                }
                if right(*c) {
                    l.set_xalign(1.0);
                    l.set_hexpand(true);
                    l.add_css_class("nums");
                }
                l.set_valign(gtk::Align::Center);
                // A tone without a mark of its own is the color of the words.
                if let Some(class) = mark_at(r, *c).filter(|m| !has_mark(m)).and_then(|m| tone_class(&s(m, "tone")?)) {
                    l.add_css_class(class);
                }
                cell.append(&l);
            }
            if let Some(m) = m {
                cell.append(&m);
            }
            parts.push(Part { w: cell.upcast(), col: k as i32, sub: 0, wide: 1 });
        }
        let below: Vec<(String, Option<gtk::Widget>)> =
            under.iter().filter_map(|c| cells.get(*c).filter(|t| !t.is_empty()).map(|t| (if g.columns[*c].trim().is_empty() { t.clone() } else { format!("{}: {t}", g.columns[*c]) }, mark_at(r, *c).and_then(|m| mark(m, &vars))))).collect();
        if !below.is_empty() {
            let col = column(2);
            col.add_css_class("cell-under");
            for (t, m) in below {
                let words = draw::text(&t, &["dim"]);
                let Some(m) = m else {
                    col.append(&words);
                    continue;
                };
                // The mark goes with its words.
                let line = row(8);
                line.append(&words);
                line.append(&m);
                col.append(&line);
            }
            parts.push(Part { w: col.upcast(), col: 0, sub: 1, wide: shown.len() as i32 });
        }
        rows.push(parts);
    }
    let cols = shown.len() as i32;
    let over = rich_rows::arrange(ctx, Rows { grid: grid.clone(), heads, rows, each: 3, cols, said: g.rows }, key);
    let frame = gtk::Box::builder().orientation(gtk::Orientation::Vertical).overflow(gtk::Overflow::Hidden).build();
    frame.add_css_class("grid-table");
    // Should it be wider than it was built for after all, it moves sideways and the page stays as wide as it is.
    frame.append(&super::rich_draw::Sideways::new(&grid));
    Some(draw::under(over, frame.upcast()))
}

// ---------- one whole and its parts ----------

/// Whether a chart is the split of one whole: stacked bars with a single label.
pub fn is_share(c: &Chart) -> bool {
    c.kind == ChartKind::Bar && c.stacked && c.labels.len() == 1 && c.series.len() > 1
}

fn share_color(pen: &Pen, k: usize) -> gdk::RGBA {
    [pen.c.accent, pen.c.info, pen.c.success, pen.c.warning, pen.c.text2, pen.c.error, pen.c.muted][k % 7]
}

/// One full-width bar, and each part named once with its value and its share.
pub fn share_bar(c: &Chart) -> gtk::Widget {
    let parts: Vec<(String, f64)> = c.series.iter().map(|s| (s.name.clone(), s.values.first().copied().flatten().filter(|v| v.is_finite() && *v > 0.0).unwrap_or(0.0))).collect();
    let total: f64 = parts.iter().map(|p| p.1).sum();
    let sum = if total > 0.0 { total } else { 1.0 };
    let out = column(8);
    let line = |p: &(String, f64)| format!("{} · {}", shown(p.1, &c.unit), pieces::share(p.1, sum));
    let said = parts.iter().map(|p| format!("{} {}", p.0, line(p))).collect::<Vec<_>>().join(", ");
    let values: Vec<f64> = parts.iter().map(|p| p.1).collect();
    out.append(&Canvas::new(
        &said,
        (120, 640),
        |_, _| 16,
        move |pen| {
            let live = values.iter().filter(|v| **v > 0.0).count();
            let room = pen.w - 2.0 * (live.max(1) - 1) as f32;
            let mut x = 0.0;
            pen.snapshot.push_rounded_clip(&gtk::gsk::RoundedRect::from_rect(gtk::graphene::Rect::new(0.0, 0.0, pen.w, 16.0), 8.0));
            for (k, v) in values.iter().enumerate().filter(|(_, v)| **v > 0.0) {
                let w = room * (*v / sum) as f32;
                pen.rect(x, 0.0, w.max(1.0), 16.0, 0.0, &share_color(pen, k));
                x += w + 2.0;
            }
            pen.snapshot.pop();
        },
    ));
    for (k, p) in parts.iter().enumerate() {
        let l = row(8);
        let dot = Canvas::new("", (9, 9), |_, _| 9, move |pen| pen.rect(0.0, 0.0, 9.0, 9.0, 4.5, &share_color(pen, k)));
        dot.set_valign(gtk::Align::Center);
        dot.set_accessible_role(gtk::AccessibleRole::Presentation);
        l.append(&dot);
        let words = pair(&p.0, &line(p), &["dim"], &["nums"]);
        words.set_hexpand(true);
        l.append(&words);
        out.append(&l);
    }
    out.append(&words(&format!("Total {}", shown(sum, &c.unit)), &["small", "muted"]));
    out.upcast()
}

// ---------- lanes ----------

const SIDE_MOST: f32 = 110.0;
const LANE: f32 = 30.0;
const HEAD: f32 = 18.0;

/// Rows over one shared scale: a week of days, a day of hours, the beds of a garden over the months.
pub fn lanes(live: &Live, n: &Node) -> gtk::Widget {
    let out = plate(6);
    if let Some(t) = n.s("title") {
        out.append(&words(&live.fill(&t), &["plate-title"]));
    }
    let labels: Vec<String> = n.words("labels");
    struct Bar {
        from: f64,
        to: f64,
        label: Option<String>,
        tone: String,
    }
    let rows: Vec<(String, Vec<Bar>)> = n
        .arr("rows")
        .into_iter()
        .flatten()
        .filter_map(Value::as_object)
        .map(|r| {
            let bars = pieces::at(r, "items").and_then(Value::as_array).into_iter().flatten().filter_map(Value::as_object);
            let bars = bars.filter_map(|b| {
                let from = pieces::num(pieces::at(b, "from"))?;
                Some(Bar { from, to: pieces::num(pieces::at(b, "to")).unwrap_or(from + 1.0), label: s(b, "label").map(|l| live.fill(&l)), tone: s(b, "tone").filter(|t| t != "plain").unwrap_or_else(|| "accent".to_owned()) })
            });
            (s(r, "label").unwrap_or_default(), bars.collect())
        })
        .collect();
    let said =
        rows.iter().map(|(l, bars)| format!("{l}: {}", bars.iter().filter_map(|b| Some(format!("{} {}", labels.get(b.from as usize)?, b.label.clone().unwrap_or_default()))).collect::<Vec<_>>().join(", "))).collect::<Vec<_>>().join(". ");
    let rest = words("", &["small", "dim"]);
    rest.set_visible(false);
    let (weak, count) = (rest.downgrade(), rows.len());
    let canvas = Canvas::new(
        &said,
        (180, 640),
        move |_, _| (HEAD + count as f32 * (LANE + 4.0)) as i32,
        move |pen| {
            let side = rows.iter().map(|r| pen.on.width_of(&r.0, 12.0)).fold(40.0, f32::max).min(SIDE_MOST).ceil();
            let (x0, track) = (side + 8.0, pen.w - side - 8.0);
            let cell = track / labels.len().max(1) as f32;
            // Scale labels that would run into each other are thinned out evenly; the first is always written.
            let widest = labels.iter().map(|l| pen.on.width_of(l, 11.0)).fold(0.0, f32::max);
            let step = pieces::lane_step(labels.len(), f64::from(widest) + 4.0, f64::from(track));
            for (i, l) in labels.iter().enumerate().filter(|(i, _)| i % step == 0) {
                if step == 1 {
                    pen.text(l, x0 + cell * (i as f32 + 0.5), HEAD / 2.0, 11.0, false, At::Middle, None, &pen.c.muted);
                } else {
                    pen.text(l, x0 + cell * i as f32, HEAD / 2.0, 11.0, false, At::Left, None, &pen.c.muted);
                }
            }
            let mut out = Vec::new();
            for (r, (name, bars)) in rows.iter().enumerate() {
                let mut bare = Vec::new();
                let y = HEAD + r as f32 * (LANE + 4.0);
                pen.text(name, 0.0, y + LANE / 2.0, 12.0, false, At::Left, Some(side), &pen.c.text2);
                pen.rect(x0, y, track, LANE, 6.0, &pen.c.raised);
                pen.lines(|cr| {
                    set_color(cr, &pen.c.hairline);
                    cr.set_line_width(1.0);
                    for i in 1..labels.len() {
                        let x = f64::from(x0 + cell * i as f32).round() + 0.5;
                        cr.move_to(x, f64::from(y));
                        cr.line_to(x, f64::from(y + LANE));
                    }
                    let _ = cr.stroke();
                });
                for b in bars {
                    let w = (cell * (b.to - b.from) as f32 - 3.0).max(2.0);
                    let color = if b.tone == "muted" { pen.c.track } else { tone(pen, &b.tone, pen.c.accent) };
                    pen.rect(x0 + cell * b.from as f32, y + 3.0, w, LANE - 6.0, 5.0, &color);
                    let Some(label) = &b.label else { continue };
                    if pen.on.words(label, 11.0, true).pixel_size().0 as f32 + 8.0 <= w {
                        let ink = if b.tone == "muted" { pen.c.text2 } else { on(&color) };
                        pen.text(label, x0 + cell * b.from as f32 + w / 2.0, y + LANE / 2.0, 11.0, true, At::Middle, None, &ink);
                    } else {
                        // A label too long for its bar is not cut: it is written under the lanes, a line a lane.
                        bare.push((labels.get(b.from as usize).cloned().unwrap_or_default(), label.clone()));
                    }
                }
                out.push((name.clone(), bare));
            }
            let text = pieces::lane_notes(&out).join("\n");
            if let Some(rest) = weak.upgrade().filter(|l| l.label() != text) {
                glib::idle_add_local_once(move || {
                    rest.set_label(&text);
                    rest.set_visible(!text.is_empty());
                });
            }
        },
    );
    out.append(&canvas);
    out.append(&rest);
    out.upcast()
}

// ---------- a drawing ----------

const DRAW_MOST: f64 = 520.0;

fn rounded(cr: &gtk::cairo::Context, x: f64, y: f64, w: f64, h: f64, r: f64) {
    use std::f64::consts::FRAC_PI_2;
    let r = r.min(w / 2.0).min(h / 2.0).max(0.0);
    cr.new_sub_path();
    cr.arc(x + w - r, y + r, r, -FRAC_PI_2, 0.0);
    cr.arc(x + w - r, y + h - r, r, 0.0, FRAC_PI_2);
    cr.arc(x + r, y + h - r, r, FRAC_PI_2, 2.0 * FRAC_PI_2);
    cr.arc(x + r, y + r, r, 2.0 * FRAC_PI_2, 3.0 * FRAC_PI_2);
    cr.close_path();
}

fn shape(cr: &gtk::cairo::Context, pen: &Pen, sh: &pieces::Shape, k: f64, dx: f64) {
    use std::f64::consts::{PI, TAU};
    let line = tone(pen, &sh.tone, pen.c.text2);
    let soft = if sh.tone == "plain" { pen.c.track } else { faded(line, 0.28) };
    let x = |v: f64| v * k + dx;
    let y = |v: f64| v * k;
    cr.set_line_width(1.5);
    cr.set_line_cap(gtk::cairo::LineCap::Round);
    cr.set_line_join(gtk::cairo::LineJoin::Round);
    let outline = |cr: &gtk::cairo::Context| match sh.kind {
        "rect" => rounded(cr, x(sh.x), y(sh.y), sh.w * k, sh.h * k, 4.0),
        _ => {
            cr.new_sub_path();
            cr.arc(x(sh.x), y(sh.y), sh.r * k, 0.0, TAU);
        }
    };
    match sh.kind {
        "rect" | "circle" => {
            if sh.share.is_some() {
                // A share is the shape itself, cut straight from one side.
                let cut = pieces::share_box(sh).1;
                let _ = cr.save();
                cr.rectangle(x(cut[0]), y(cut[1]), cut[2] * k, cut[3] * k);
                cr.clip();
                outline(cr);
                set_color(cr, &line);
                let _ = cr.fill();
                let _ = cr.restore();
            } else if sh.fill {
                outline(cr);
                set_color(cr, &soft);
                let _ = cr.fill();
            }
            outline(cr);
            set_color(cr, &line);
            let _ = cr.stroke();
        }
        "arc" => {
            let sweep = ((sh.to - sh.from) % 360.0 + 360.0) % 360.0;
            let (a, b) = ((sh.from - 90.0) * PI / 180.0, (sh.from - 90.0 + sweep) * PI / 180.0);
            if sh.fill {
                cr.move_to(x(sh.x), y(sh.y));
                cr.arc(x(sh.x), y(sh.y), sh.r * k, a, b);
                cr.close_path();
                set_color(cr, &soft);
                let _ = cr.fill_preserve();
            } else {
                cr.new_sub_path();
                cr.arc(x(sh.x), y(sh.y), sh.r * k, a, b);
            }
            set_color(cr, &line);
            let _ = cr.stroke();
        }
        "line" => {
            set_color(cr, &line);
            cr.move_to(x(sh.x), y(sh.y));
            cr.line_to(x(sh.x2), y(sh.y2));
            let _ = cr.stroke();
            if sh.arrow {
                let (an, len) = ((sh.y2 - sh.y).atan2(sh.x2 - sh.x), 7.0);
                cr.move_to(x(sh.x2), y(sh.y2));
                cr.line_to(x(sh.x2) - len * (an + 0.45).cos(), y(sh.y2) - len * (an + 0.45).sin());
                cr.line_to(x(sh.x2) - len * (an - 0.45).cos(), y(sh.y2) - len * (an - 0.45).sin());
                cr.close_path();
                let _ = cr.fill();
            }
        }
        "path" if !sh.points.is_empty() => {
            cr.move_to(x(sh.points[0].0), y(sh.points[0].1));
            if sh.smooth && sh.points.len() > 2 {
                for q in pieces::curve(&sh.points, sh.closed) {
                    cr.curve_to(x(q[0]), y(q[1]), x(q[2]), y(q[3]), x(q[4]), y(q[5]));
                }
            } else {
                sh.points.iter().skip(1).for_each(|q| cr.line_to(x(q.0), y(q.1)));
            }
            if sh.closed {
                cr.close_path();
            }
            if sh.fill && sh.closed {
                set_color(cr, &soft);
                let _ = cr.fill_preserve();
            }
            set_color(cr, &line);
            let _ = cr.stroke();
        }
        _ => {}
    }
}

pub fn drawing(live: &Live, n: &Node) -> gtk::Widget {
    let vars = live.vars();
    let shapes = pieces::shapes(&n.props, &vars);
    let (caption, alt) = (n.s("caption").map(|c| live.fill(&c)), n.s("alt").map(|c| live.fill(&c)));
    let out = plate(6);
    // Nothing left to draw: its words, never an empty frame.
    if shapes.is_empty() {
        out.append(&words(caption.or(alt).as_deref().unwrap_or("This drawing could not be drawn"), &["dim"]));
        return out.upcast();
    }
    let w = n.n("width").unwrap_or(100.0);
    // A drawing beside controls keeps its frame, so it does not jump as he moves them.
    let (full, still) = (n.n("height").unwrap_or(60.0), vars.is_empty());
    let cut = move |shapes: &[pieces::Shape], avail: f64| if still { pieces::crop(shapes.to_vec(), w, full, avail) } else { (shapes.to_vec(), full) };
    let all = shapes.clone();
    let key = words("", &["small", "dim"]);
    key.set_visible(false);
    let weak = key.downgrade();
    let height = move |_: &Canvas, width: i32| {
        let avail = f64::from(width).min(DRAW_MOST);
        pieces::fit(w, cut(&all, avail).1, avail)[2].ceil() as i32
    };
    let name = alt.clone().or_else(|| caption.clone()).unwrap_or_else(|| "Drawing".to_owned());
    let canvas = Canvas::new(&name, (160, DRAW_MOST as i32), height, move |pen| {
        let avail = f64::from(pen.w).min(DRAW_MOST);
        let (shapes, h) = cut(&shapes, avail);
        let f = pieces::fit(w, h, avail);
        let dx = ((f64::from(pen.w) - f[1]) / 2.0).max(0.0);
        pen.lines(|cr| shapes.iter().for_each(|sh| shape(cr, pen, sh, f[0], dx)));
        let labels = pieces::place(&pieces::wants(&shapes, f[0], w, h), f[1], f[2], 1.0, &|t, size| f64::from(pen.on.width_of(t, f64::from(size))));
        for l in &labels.placed {
            pen.text(&l.text, (l.x + dx) as f32, l.y as f32, f64::from(l.size), false, At::Middle, None, &tone(pen, &l.tone, pen.c.text));
        }
        // What had no room in the drawing is numbered there and written out under it.
        let text = labels.key.join(" · ");
        if let Some(key) = weak.upgrade().filter(|l| l.label() != text) {
            glib::idle_add_local_once(move || {
                key.set_label(&text);
                key.set_visible(!text.is_empty());
            });
        }
    });
    out.append(&canvas);
    out.append(&key);
    if let Some(c) = caption {
        out.append(&words(&c, &["small", "dim"]));
    }
    out.upcast()
}
