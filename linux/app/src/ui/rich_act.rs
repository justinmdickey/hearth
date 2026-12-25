//! What a person answers or moves in a reply: choices, forms, steps, a calculator. An answer
//! goes out as the person's own message, once, and is read back from the conversation, so it
//! shows as answered on every device and after a restart.

use std::cell::{Cell, RefCell};
use std::rc::Rc;

use adw::prelude::*;
use gtk::glib;
use serde_json::{json, Value};

use hearth_core::rich_blocks::{self as read, Calc, ChoiceState, Choices, Field, FieldKind, Form, Steps, Values};
use hearth_core::rich_sheet::{self as sheet, Picks};
use hearth_core::rich_ui::Ui;

use super::rich::{action, clock, column, pair, pill, plate, row, words, Ctx};
use super::rich_pieces::Live;
use super::scale;

type Paint = Box<dyn Fn()>;

/// Pressing `button` sends `text`, while the message can be answered. One with values in it waits
/// until the message is stored (`plain` is false): its answer names the layout.
pub fn sends(ctx: &Rc<Ctx>, button: &gtk::Button, plain: bool, text: impl Fn(&Ctx) -> String + 'static) {
    let weak = Rc::downgrade(ctx);
    let ready = move |c: &Ctx| c.open() && (plain || c.stored());
    button.connect_clicked(move |_| {
        if let Some(ctx) = weak.upgrade().filter(|c| ready(c)) {
            ctx.send(&text(&ctx));
        }
    });
    let b = button.downgrade();
    ctx.watch(move |ctx| b.upgrade().map(|b| b.set_sensitive(ready(ctx))).is_some());
}

/// The rows of a question. `paint` shows which are picked and whether they can be pressed.
#[derive(Clone)]
struct Options(Vec<(glib::WeakRef<gtk::Button>, gtk::Label)>);

impl Options {
    fn new(into: &gtk::Box, options: &[String], press: impl Fn(usize) + Clone + 'static) -> Options {
        let made = options.iter().enumerate().map(|(i, o)| {
            let line = row(12);
            let name = words(o, &[]);
            name.set_hexpand(true);
            let sign = words("✓", &["accent-text", "sign"]);
            line.append(&name);
            line.append(&sign);
            let b = gtk::Button::builder().child(&line).build();
            b.add_css_class("option");
            b.update_property(&[gtk::accessible::Property::Label(o)]);
            let press = press.clone();
            b.connect_clicked(move |_| press(i));
            into.append(&b);
            (b.downgrade(), sign)
        });
        Options(made.collect())
    }

    /// `faded` when the question is over: what was not picked steps back. False once the rows are gone.
    fn paint(&self, picked: &[usize], faded: bool, live: bool) -> bool {
        for (i, (b, sign)) in self.0.iter().enumerate() {
            let Some(b) = b.upgrade() else { return false };
            let on = picked.contains(&i);
            for (class, yes) in [("on", on), ("off", faded && !on)] {
                if yes {
                    b.add_css_class(class);
                } else {
                    b.remove_css_class(class);
                }
            }
            sign.set_visible(on);
            b.set_sensitive(live);
            b.update_state(&[gtk::accessible::State::Selected(Some(on))]);
        }
        true
    }
}

/// A question in an answer: pressing an option sends its words.
pub fn choices(ctx: &Rc<Ctx>, c: &Choices) -> gtk::Widget {
    let out = column(8);
    if let Some(q) = &c.question {
        out.append(&words(q, &["answer"]));
    }
    let (weak, options) = (Rc::downgrade(ctx), c.options.clone());
    let all = options.clone();
    let rows = Options::new(&out, &c.options, move |i| {
        if let Some(ctx) = weak.upgrade().filter(|c| c.open()) {
            ctx.send(&all[i]);
        }
    });
    ctx.watch(move |ctx| {
        let state = read::choice_state(&options, ctx.later().first().map(String::as_str));
        let picked = if let ChoiceState::Picked(i) = state { vec![i] } else { Vec::new() };
        rows.paint(&picked, state != ChoiceState::Live, ctx.open())
    });
    out.upcast()
}

/// The picks a later message holds for the question `id`, or `None` while nothing was said.
fn picked_later(options: &[String], id: &str, later: &[String]) -> Option<Vec<usize>> {
    let next = later.first()?;
    Some(match read::split_choice_answer(next) {
        Some((_, of, picks)) if of == id => picks,
        _ => (0..options.len()).filter(|i| options[*i].to_lowercase() == next.trim().to_lowercase()).collect(),
    })
}

/// The question of a layout, `name` in the block at `index`: its answer names the question.
pub fn layout_choices(ctx: &Rc<Ctx>, c: &Choices, multi: bool, index: usize, name: &str) -> gtk::Widget {
    let out = column(8);
    if let Some(q) = &c.question {
        out.append(&words(q, &["answer"]));
    }
    let (options, name) = (Rc::new(c.options.clone()), name.to_owned());
    let id = move |ctx: &Ctx| format!("{}/{name}", ctx.id(index));
    let chosen: Rc<RefCell<Vec<usize>>> = Rc::default();
    let paint: Rc<RefCell<Option<Paint>>> = Rc::default();
    let (weak, all, sel, again, id2) = (Rc::downgrade(ctx), options.clone(), chosen.clone(), paint.clone(), id.clone());
    let rows = Options::new(&out, &c.options, move |i| {
        let Some(ctx) = weak.upgrade().filter(|c| c.open() && c.stored()) else { return };
        if !multi {
            return ctx.send(&read::choice_answer(&id2(&ctx), &all, &[i]));
        }
        {
            let mut sel = sel.borrow_mut();
            match sel.iter().position(|x| *x == i) {
                Some(at) => drop(sel.remove(at)),
                None => sel.push(i),
            }
        }
        if let Some(paint) = again.borrow().as_ref() {
            paint();
        }
    });
    let send = multi.then(|| {
        let b = pill("Send", true);
        b.set_halign(gtk::Align::End);
        let (weak, all, sel, id) = (Rc::downgrade(ctx), options.clone(), chosen.clone(), id.clone());
        b.connect_clicked(move |_| {
            if let Some(ctx) = weak.upgrade().filter(|c| c.open() && c.stored() && !sel.borrow().is_empty()) {
                ctx.send(&read::choice_answer(&id(&ctx), &all, &sel.borrow()));
            }
        });
        out.append(&b);
        b.downgrade()
    });
    let show = move |ctx: &Ctx| {
        let picked = picked_later(&options, &id(ctx), &ctx.later());
        let live = ctx.open() && ctx.stored();
        if let Some(b) = send.as_ref().and_then(|b| b.upgrade()) {
            b.set_visible(picked.is_none());
            b.set_sensitive(live && !chosen.borrow().is_empty());
        }
        let over = picked.is_some();
        rows.paint(&picked.unwrap_or_else(|| chosen.borrow().clone()), over, live)
    };
    let show = Rc::new(show);
    let (weak, s) = (Rc::downgrade(ctx), Rc::downgrade(&show));
    paint.replace(Some(Box::new(move || {
        if let (Some(ctx), Some(show)) = (weak.upgrade(), s.upgrade()) {
            show(&ctx);
        }
    })));
    ctx.watch(move |ctx| show(ctx));
    out.upcast()
}

/// The questions of a layout with more than one: a press only picks, and one button sends every
/// answer.
pub struct Together {
    ui: Rc<Ui>,
    live: Rc<Live>,
    index: usize,
    /// The answers as they were sent; `None` while they are not.
    sent: RefCell<Option<Picks>>,
    paints: RefCell<Vec<Paint>>,
}

impl Together {
    pub fn new(ctx: &Rc<Ctx>, ui: &Rc<Ui>, live: &Rc<Live>, index: usize) -> Rc<Together> {
        let me = Rc::new(Together { ui: ui.clone(), live: live.clone(), index, sent: RefCell::default(), paints: RefCell::default() });
        let weak = Rc::downgrade(&me);
        ctx.watch(move |ctx| {
            let Some(me) = weak.upgrade() else { return false };
            me.sent.replace(me.find(&ctx.id(index), &ctx.later()));
            me.paint();
            true
        });
        me
    }

    fn questions(&self) -> Vec<(String, usize)> {
        let mut all = Vec::new();
        self.ui.root.walk(&mut |n| {
            if n.kind == "choices" {
                all.push((sheet::question_name(all.len(), n), n.words("options").len()));
            }
        });
        all
    }

    fn find(&self, id: &str, later: &[String]) -> Option<Picks> {
        if let Some(values) = sheet::find(later, &format!("{id}/choices")) {
            return Some(sheet::read_picks(&self.ui.root, &values));
        }
        // An app from before this one answered a single question with a press.
        later.iter().find_map(|t| {
            let (_, of, at) = read::split_choice_answer(t)?;
            let name = self.questions().into_iter().map(|q| q.0).find(|name| of == format!("{id}/{name}"))?;
            Some(Picks::from([(name, at)]))
        })
    }

    fn picked(&self, name: &str) -> Vec<usize> {
        if let Some(sent) = self.sent.borrow().as_ref() {
            return sent.get(name).cloned().unwrap_or_default();
        }
        self.live.recall(&format!("p:{name}")).map(|v| v.split(',').filter_map(|i| i.parse().ok()).collect()).unwrap_or_default()
    }

    fn paint(&self) {
        self.paints.borrow().iter().for_each(|p| p());
    }

    fn ready(&self, ctx: &Ctx) -> bool {
        self.sent.borrow().is_none() && !ctx.live() && !ctx.pressed() && ctx.stored()
    }

    /// One of the questions.
    pub fn question(self: &Rc<Self>, ctx: &Rc<Ctx>, c: &Choices, multi: bool, name: &str) -> gtk::Widget {
        let out = column(8);
        if let Some(q) = &c.question {
            let q = words(q, &["answer"]);
            // It stands nearer to its own answers than to those above it.
            q.set_margin_top(8);
            out.append(&q);
        }
        let (weak, me, key) = (Rc::downgrade(ctx), Rc::downgrade(self), name.to_owned());
        let rows = Options::new(&out, &c.options, move |i| {
            let (Some(ctx), Some(me)) = (weak.upgrade(), me.upgrade()) else { return };
            if !me.ready(&ctx) {
                return;
            }
            let mut at = me.picked(&key);
            match at.iter().position(|x| *x == i) {
                Some(p) => drop(at.remove(p)),
                None if multi => at.push(i),
                None => at = vec![i],
            }
            at.sort_unstable();
            me.live.put(&format!("p:{key}"), &at.iter().map(usize::to_string).collect::<Vec<_>>().join(","));
            me.paint();
        });
        let (weak, me, key) = (Rc::downgrade(ctx), Rc::downgrade(self), name.to_owned());
        let show = move || {
            if let (Some(ctx), Some(me)) = (weak.upgrade(), me.upgrade()) {
                let over = me.sent.borrow().is_some();
                rows.paint(&me.picked(&key), over, me.ready(&ctx));
            }
        };
        show();
        self.paints.borrow_mut().push(Box::new(show));
        out.upcast()
    }

    /// The line under the questions: how many are answered, and the button.
    pub fn send(self: &Rc<Self>, ctx: &Rc<Ctx>) -> gtk::Widget {
        let line = row(12);
        line.add_css_class("sheet-foot");
        let count = words("", &["small", "dim", "nums"]);
        count.set_hexpand(true);
        let b = pill("Send", true);
        b.set_valign(gtk::Align::Center);
        line.append(&count);
        line.append(&b);
        let (weak, me) = (Rc::downgrade(ctx), self.clone());
        b.connect_clicked(move |_| {
            let Some(ctx) = weak.upgrade().filter(|c| me.ready(c)) else { return };
            let all: Picks = me.questions().into_iter().map(|(name, _)| (name.clone(), me.picked(&name))).collect();
            if all.values().any(|p| !p.is_empty()) {
                ctx.send(&sheet::picks(&me.ui.root, &format!("{}/choices", ctx.id(me.index)), &me.ui.root.s("title").unwrap_or_default(), &all));
            }
        });
        let (weak, me, b, count) = (Rc::downgrade(ctx), Rc::downgrade(self), b.downgrade(), count.downgrade());
        let show = move || {
            let (Some(ctx), Some(me), Some(b), Some(count)) = (weak.upgrade(), me.upgrade(), b.upgrade(), count.upgrade()) else { return };
            let all = me.questions();
            let given = all.iter().filter(|q| !me.picked(&q.0).is_empty()).count();
            let sent = me.sent.borrow().is_some();
            count.set_label(&if sent { "Sent".to_owned() } else { format!("{given} of {} answered", all.len()) });
            b.set_visible(!sent);
            b.set_sensitive(given > 0 && me.ready(&ctx));
        };
        show();
        self.paints.borrow_mut().push(Box::new(show));
        line.upcast()
    }
}

// ---- forms ----

#[derive(Clone, Debug, PartialEq)]
enum Stage {
    /// The message is still being written or stored, or the answer is on its way.
    Quiet,
    Open,
    Sent(Values),
}

/// The answer to the form `id` among the later messages.
fn sent_values(form: &Form, id: &str, later: &[String]) -> Option<Values> {
    later.iter().find(|t| read::split_form_answer(t).is_some_and(|a| a.1 == id)).and_then(|t| read::answer_values(form, t))
}

/// A form; `nth` counts the forms inside one layout.
pub fn form(ctx: &Rc<Ctx>, f: &Form, index: usize, nth: usize) -> gtk::Widget {
    let p = plate(16);
    p.append(&words(&f.title, &["plate-title"]));
    let holder = gtk::Box::new(gtk::Orientation::Vertical, 0);
    p.append(&holder);
    let id = move |ctx: &Ctx| ctx.id(index) + &if nth > 0 { format!(".{nth}") } else { String::new() };
    let (form, values) = (Rc::new(f.clone()), Rc::new(RefCell::new(read::initial_values(f))));
    let shown: RefCell<Option<Stage>> = RefCell::default();
    let restored = Cell::new(false);
    let weak = holder.downgrade();
    let me = Rc::downgrade(ctx);
    ctx.watch(move |now| {
        let Some(holder) = weak.upgrade() else { return false };
        let name = id(now);
        // What was typed before a restart. Only a stored message has its lasting name.
        if now.stored() && !restored.replace(true) {
            let kept: Option<Values> = now.env.store.borrow().get(&format!("form:{name}")).and_then(|v| serde_json::from_value(v).ok());
            if let Some(kept) = kept.filter(|k| k.len() == form.fields.len()) {
                values.replace(kept);
                shown.replace(None);
            }
        }
        let stage = match sent_values(&form, &name, &now.later()) {
            Some(v) => Stage::Sent(v),
            None if now.live() || !now.stored() || now.pressed() => Stage::Quiet,
            None => Stage::Open,
        };
        if shown.borrow().as_ref() == Some(&stage) {
            return true;
        }
        if let Stage::Sent(_) = stage {
            now.env.store.borrow().remove(&format!("form:{name}"));
        }
        while let Some(c) = holder.first_child() {
            holder.remove(&c);
        }
        holder.append(&fields(&me, &form, &values, &name, &stage));
        shown.replace(Some(stage));
        true
    });
    p.upcast()
}

type Changed = Rc<dyn Fn(usize, String)>;

fn fields(ctx: &std::rc::Weak<Ctx>, form: &Rc<Form>, values: &Rc<RefCell<Values>>, id: &str, stage: &Stage) -> gtk::Widget {
    let out = column(16);
    let now = match stage {
        Stage::Sent(v) => v.clone(),
        _ => values.borrow().clone(),
    };
    let submit = pill(&form.submit, true);
    let changed: Changed = {
        let (ctx, form, values, id, submit) = (ctx.clone(), form.clone(), values.clone(), id.to_owned(), submit.downgrade());
        Rc::new(move |i, v| {
            values.borrow_mut()[i] = v;
            if let Some(ctx) = ctx.upgrade() {
                ctx.env.store.borrow().set(&format!("form:{id}"), &json!(*values.borrow()));
            }
            if let Some(b) = submit.upgrade() {
                b.set_sensitive(read::can_submit(&form, &values.borrow()));
            }
        })
    };
    for (i, f) in form.fields.iter().enumerate() {
        let col = column(6);
        let name = f.label.clone() + if f.required { " *" } else { "" };
        let w = field(f, i, &now[i], &changed);
        if f.kind == FieldKind::Toggle {
            let line = row(16);
            let l = words(&name, &[]);
            l.set_hexpand(true);
            line.append(&l);
            line.append(&w);
            col.append(&line);
        } else {
            col.append(&words(&name, &["small", "dim"]));
            col.append(&w);
        }
        w.update_property(&[gtk::accessible::Property::Label(&f.label)]);
        col.set_sensitive(*stage == Stage::Open);
        out.append(&col);
    }
    if let Stage::Sent(_) = stage {
        out.append(&words("Sent", &["small", "muted"]));
    } else {
        submit.set_sensitive(*stage == Stage::Open && read::can_submit(form, &now));
        let (ctx, form, values, id) = (ctx.clone(), form.clone(), values.clone(), id.to_owned());
        submit.connect_clicked(move |_| {
            let ready = read::can_submit(&form, &values.borrow());
            if let Some(ctx) = ctx.upgrade().filter(|_| ready) {
                let text = read::form_answer(&form, &id, &values.borrow());
                ctx.send(&text);
            }
        });
        out.append(&submit);
    }
    out.upcast()
}

fn mark(b: &gtk::Button, on: bool) {
    if on {
        b.add_css_class("on");
    } else {
        b.remove_css_class("on");
    }
    b.update_state(&[gtk::accessible::State::Pressed(if on { gtk::AccessibleTristate::True } else { gtk::AccessibleTristate::False })]);
}

fn field(f: &Field, i: usize, value: &str, changed: &Changed) -> gtk::Widget {
    let changed = changed.clone();
    match f.kind {
        FieldKind::Text | FieldKind::Number => {
            let e = gtk::Entry::builder().text(value).placeholder_text(f.placeholder.as_deref().unwrap_or("")).build();
            e.add_css_class("field");
            let number = f.kind == FieldKind::Number;
            if number {
                e.set_input_purpose(gtk::InputPurpose::Number);
                let limits = [f.min.map(|v| format!("from {}", read::plain(v))), f.max.map(|v| format!("to {}", read::plain(v)))];
                let limits = limits.into_iter().flatten().collect::<Vec<_>>().join(" ");
                e.set_tooltip_text(Some(limits.as_str()).filter(|l| !l.is_empty()));
            }
            let f = f.clone();
            let check = move |e: &gtk::Entry| {
                let t = e.text();
                if number && !t.trim().is_empty() && read::number_value(&f, &t).is_none() {
                    e.add_css_class("bad");
                } else {
                    e.remove_css_class("bad");
                }
            };
            check(&e);
            e.connect_changed(move |e| {
                check(e);
                changed(i, e.text().to_string());
            });
            e.upcast()
        }
        FieldKind::Choice | FieldKind::Multi => {
            let (wrap, multi) = (adw::WrapBox::builder().child_spacing(8).line_spacing(8).build(), f.kind == FieldKind::Multi);
            let value = Rc::new(RefCell::new(value.to_owned()));
            let f = Rc::new(f.clone());
            let chips: Rc<RefCell<Vec<glib::WeakRef<gtk::Button>>>> = Rc::default();
            let is_on = |f: &Field, v: &str, o: &str| if f.kind == FieldKind::Multi { read::multi_of(f, v).contains(&o) } else { v == o };
            for o in &f.options {
                let b = gtk::Button::with_label(o);
                b.add_css_class("tab");
                mark(&b, is_on(&f, &value.borrow(), o));
                chips.borrow_mut().push(b.downgrade());
                let (f, value, chips, changed, o) = (f.clone(), value.clone(), chips.clone(), changed.clone(), o.clone());
                b.connect_clicked(move |_| {
                    let was = value.borrow().clone();
                    let next = if multi {
                        let on = read::multi_of(&f, &was);
                        f.options.iter().map(String::as_str).filter(|x| on.contains(x) != (*x == o)).collect::<Vec<_>>().join(",")
                    } else if was == o && !f.required {
                        String::new()
                    } else {
                        o.clone()
                    };
                    value.replace(next.clone());
                    for (b, x) in chips.borrow().iter().zip(&f.options) {
                        if let Some(b) = b.upgrade() {
                            mark(&b, is_on(&f, &next, x));
                        }
                    }
                    changed(i, next);
                });
                wrap.append(&b);
            }
            wrap.upcast()
        }
        FieldKind::Toggle => {
            let s = gtk::Switch::builder().active(value == "true").valign(gtk::Align::Center).build();
            s.connect_active_notify(move |s| changed(i, s.is_active().to_string()));
            s.upcast()
        }
        FieldKind::Date => date(value, move |v| changed(i, v)),
        FieldKind::Time => time(value, move |v| changed(i, v)),
    }
}

/// "Fri, Dec 19, 2026".
fn long_date(v: &str) -> Option<String> {
    let (y, m, d) = read::date(v)?;
    glib::DateTime::from_local(y, m as i32, d as i32, 12, 0, 0.0).ok()?.format("%a, %b %-e, %Y").ok().map(|s| s.to_string())
}

fn picker(shown: Option<String>, empty: &str, content: &impl IsA<gtk::Widget>) -> (gtk::MenuButton, gtk::Popover) {
    let pop = gtk::Popover::builder().child(&scale::scaled(content)).build();
    let b = gtk::MenuButton::builder().halign(gtk::Align::Start).label(shown.as_deref().unwrap_or(empty)).popover(&pop).build();
    b.add_css_class("pick-date");
    (b, pop)
}

fn date(value: &str, changed: impl Fn(String) + 'static) -> gtk::Widget {
    let cal = gtk::Calendar::new();
    if let Some((y, m, d)) = read::date(value) {
        if let Ok(t) = glib::DateTime::from_local(y, m as i32, d as i32, 12, 0, 0.0) {
            cal.select_day(&t);
        }
    }
    let set = pill("Set", true);
    set.set_halign(gtk::Align::End);
    let col = column(8);
    col.append(&cal);
    col.append(&set);
    let (b, pop) = picker(long_date(value), "Pick a date", &col);
    let weak = b.downgrade();
    set.connect_clicked(move |_| {
        let t = cal.date();
        let v = format!("{:04}-{:02}-{:02}", t.year(), t.month(), t.day_of_month());
        if let Some(b) = weak.upgrade() {
            b.set_label(&long_date(&v).unwrap_or_else(|| v.clone()));
        }
        pop.popdown();
        changed(v);
    });
    b.upcast()
}

/// The hour of the day of "12 AM" to "11 PM".
fn hour(shown: u32, pm: bool) -> u32 {
    shown % 12 + if pm { 12 } else { 0 }
}

fn time(value: &str, changed: impl Fn(String) + 'static) -> gtk::Widget {
    let start = read::time(value);
    let (h, m) = start.unwrap_or((8, 0));
    let spin = |lo: f64, hi: f64, at: u32, name: &str| {
        let s = gtk::SpinButton::with_range(lo, hi, 1.0);
        s.set_value(at.into());
        s.set_wrap(true);
        s.set_orientation(gtk::Orientation::Vertical);
        s.update_property(&[gtk::accessible::Property::Label(name)]);
        s
    };
    let hours = spin(1.0, 12.0, if h % 12 == 0 { 12 } else { h % 12 }, "Hour");
    let minutes = spin(0.0, 59.0, m, "Minute");
    minutes.connect_output(|s| {
        s.set_text(&format!("{:02}", s.value_as_int()));
        glib::Propagation::Stop
    });
    minutes.update();
    let half = gtk::Button::builder().label(if h < 12 { "AM" } else { "PM" }).valign(gtk::Align::Center).build();
    half.add_css_class("tab");
    half.connect_clicked(|b| b.set_label(if b.label().as_deref() == Some("AM") { "PM" } else { "AM" }));
    let line = row(8);
    line.append(&hours);
    line.append(&words(":", &["plate-title"]));
    line.append(&minutes);
    line.append(&half);
    let set = pill("Set", true);
    set.set_halign(gtk::Align::End);
    let col = column(12);
    col.append(&line);
    col.append(&set);
    let (b, pop) = picker(start.map(clock), "Pick a time", &col);
    let weak = b.downgrade();
    set.connect_clicked(move |_| {
        let at = (hour(hours.value_as_int() as u32, half.label().as_deref() == Some("PM")), minutes.value_as_int() as u32);
        if let Some(b) = weak.upgrade() {
            b.set_label(&clock(at));
        }
        pop.popdown();
        changed(format!("{:02}:{:02}", at.0, at.1));
    });
    b.upcast()
}

// ---- steps ----

/// All steps to read at once; the one the person is at stands out and has the buttons under it.
/// Where they are stays after a restart.
pub fn steps(ctx: &Rc<Ctx>, s: &Steps, index: usize) -> gtk::Widget {
    let p = plate(12);
    let holder = column(12);
    p.append(&holder);
    let (s, weak, me) = (Rc::new(s.clone()), holder.downgrade(), Rc::downgrade(ctx));
    let shown: Cell<Option<usize>> = Cell::new(None);
    ctx.watch(move |now| {
        let Some(holder) = weak.upgrade() else { return false };
        let at = now.env.store.borrow().get(&format!("steps:{}", now.id(index))).and_then(|v| v.as_u64()).map_or(0, |v| (v as usize).min(s.steps.len()));
        if shown.replace(Some(at)) != Some(at) {
            draw_step(&me, &holder, &s, index, at);
        }
        true
    });
    p.upcast()
}

fn draw_step(ctx: &std::rc::Weak<Ctx>, holder: &gtk::Box, s: &Rc<Steps>, index: usize, at: usize) -> gtk::Button {
    while let Some(c) = holder.first_child() {
        holder.remove(&c);
    }
    let go = |b: &gtk::Button, to: usize| {
        let (ctx, weak, s) = (ctx.clone(), holder.downgrade(), s.clone());
        b.connect_clicked(move |_| {
            let (Some(now), Some(holder)) = (ctx.upgrade(), weak.upgrade()) else { return };
            now.env.store.borrow().set(&format!("steps:{}", now.id(index)), &Value::from(to));
            // The keyboard stays in the card: the button that was pressed is gone.
            draw_step(&ctx, &holder, &s, index, to).grab_focus();
        });
    };
    let n = s.steps.len();
    let head = row(12);
    let title = words(s.title.as_deref().unwrap_or_default(), &["plate-title"]);
    title.set_hexpand(true);
    head.append(&title);
    let place = words(&if at >= n { "Done".to_owned() } else { format!("Step {} of {n}", at + 1) }, &["small", "muted"]);
    place.set_wrap(false);
    head.append(&place);
    holder.append(&head);
    let mut focus = None;
    for (i, (title, detail)) in s.steps.iter().enumerate() {
        let line = row(12);
        let sign = if i < at { words("✓", &["accent-text", "list-mark"]) } else { words(&format!("{}.", i + 1), &[if i == at { "accent-text" } else { "dim" }, "list-mark"]) };
        sign.set_valign(gtk::Align::Start);
        sign.set_width_chars(if n > 9 { 3 } else { 2 });
        line.append(&sign);
        let col = column(2);
        col.set_hexpand(true);
        col.append(&super::rich::text(
            title,
            if i == at {
                &["name"]
            } else if i < at {
                &["dim"]
            } else {
                &[]
            },
        ));
        if let Some(d) = detail {
            col.append(&super::rich::text(d, &[if i < at { "muted" } else { "dim" }]));
        }
        if i == at {
            let buttons = row(8);
            buttons.set_margin_top(8);
            let next = pill(if at + 1 == n { "Done" } else { "Next" }, true);
            go(&next, at + 1);
            buttons.append(&next);
            if at > 0 {
                let back = pill("Back", false);
                go(&back, at - 1);
                buttons.append(&back);
            }
            col.append(&buttons);
            focus = Some(next);
        }
        line.append(&col);
        holder.append(&line);
    }
    focus.unwrap_or_else(|| {
        let again = pill("Restart", false);
        again.set_halign(gtk::Align::Start);
        go(&again, 0);
        holder.append(&again);
        again
    })
}

// ---- calculator ----

/// A minus, the value, and a plus. `moved` gets the new value.
pub fn stepper(name: &str, (min, max, step): (f64, f64, f64), value: Rc<Cell<f64>>, unit: &str, moved: impl Fn(f64) + 'static) -> gtk::Box {
    let line = row(10);
    let shown = words("", &["nums", "name"]);
    shown.set_width_chars(5);
    shown.set_wrap(false);
    shown.set_xalign(0.5);
    let button = |sign: &str, what: &str| {
        let b = gtk::Button::builder().label(sign).valign(gtk::Align::Center).build();
        b.add_css_class("round-step");
        b.update_property(&[gtk::accessible::Property::Label(&format!("{what} {name}"))]);
        b
    };
    let (less, more) = (button("−", "Less"), button("+", "More"));
    let unit = unit.to_owned();
    let show = {
        let (less, more, shown, value) = (less.downgrade(), more.downgrade(), shown.clone(), value.clone());
        move || {
            shown.set_label(&read::with_unit(value.get(), &unit));
            if let (Some(less), Some(more)) = (less.upgrade(), more.upgrade()) {
                less.set_sensitive(value.get() > min);
                more.set_sensitive(value.get() < max);
            }
        }
    };
    show();
    let press = Rc::new(move |by: f64| {
        let next = hearth_core::rich_net::on_step(value.get() + by, min, max, step);
        if next != value.get() {
            value.set(next);
            show();
            moved(next);
        }
    });
    let p = press.clone();
    less.connect_clicked(move |_| p(-step));
    more.connect_clicked(move |_| press(step));
    line.append(&less);
    line.append(&shown);
    line.append(&more);
    line
}

pub fn slider(name: &str, (min, max, step): (f64, f64, f64), value: f64) -> gtk::Scale {
    let s = gtk::Scale::with_range(gtk::Orientation::Horizontal, min, max, step);
    s.set_draw_value(false);
    s.set_value(value);
    s.set_hexpand(true);
    s.update_property(&[gtk::accessible::Property::Label(name)]);
    s
}

pub fn calc(ctx: &Rc<Ctx>, c: &Calc, at: &str) -> gtk::Widget {
    let p = plate(12);
    let key = format!("{at}#calc");
    let kept: Vec<f64> = ctx.env.recall(&key).map(|v| v.split(' ').filter_map(|n| n.parse().ok()).collect()).unwrap_or_default();
    let values: Rc<Vec<Rc<Cell<f64>>>> = Rc::new(c.inputs.iter().enumerate().map(|(i, x)| Rc::new(Cell::new(kept.get(i).copied().unwrap_or(x.start)))).collect());
    let now = |v: &[Rc<Cell<f64>>]| v.iter().map(|c| c.get()).collect::<Vec<f64>>();
    let split = |l: &str| l.split_once(": ").map_or_else(|| (l.to_owned(), String::new()), |(a, b)| (a.to_owned(), b.to_owned()));
    let results = column(8);
    let c = Rc::new(c.clone());
    let draw = {
        let (c, values, results, env, key) = (c.clone(), values.clone(), results.clone(), ctx.env.clone(), key);
        Rc::new(move || {
            let v = now(&values);
            while let Some(old) = results.first_child() {
                results.remove(&old);
            }
            for line in c.results(&v) {
                let (label, value) = split(&line);
                results.append(&pair(&label, &value, &["dim"], &["plate-title", "nums"]));
            }
            env.remember(&key, v.iter().map(f64::to_string).collect::<Vec<_>>().join(" "));
        })
    };
    for (i, x) in c.inputs.iter().enumerate() {
        let (range, value) = ((x.min, x.max, x.step), values[i].clone());
        if x.stepper {
            let line = row(16);
            let name = words(&x.name, &["dim"]);
            name.set_hexpand(true);
            line.append(&name);
            let d = draw.clone();
            line.append(&stepper(&x.name, range, value, "", move |_| d()));
            p.append(&line);
        } else {
            let col = column(0);
            let head = pair(&x.name, &read::plain(value.get()), &["dim"], &["name", "nums"]);
            let shown = head.last_child().and_downcast::<gtk::Label>();
            col.append(&head);
            let s = slider(&x.name, range, value.get());
            let d = draw.clone();
            s.connect_value_changed(move |s| {
                value.set(hearth_core::rich_net::on_step(s.value(), range.0, range.1, range.2));
                if let Some(l) = &shown {
                    l.set_label(&read::plain(value.get()));
                }
                d();
            });
            col.append(&s);
            p.append(&col);
        }
    }
    let line = gtk::Box::new(gtk::Orientation::Horizontal, 0);
    line.add_css_class("cell-line");
    p.append(&line);
    p.append(&results);
    draw();
    p.upcast()
}

/// A "Retry" beside an error.
pub fn retry(p: &gtk::Box, error: &str, again: impl Fn() + 'static) {
    let line = row(8);
    let l = words(error, &["small", "error-text"]);
    l.set_hexpand(true);
    line.append(&l);
    let b = action("Retry");
    b.connect_clicked(move |_| again());
    line.append(&b);
    p.append(&line);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_answer_counts_for_its_own_question_only() {
        let options = vec!["Red".to_owned(), "Blue".to_owned()];
        let mine = read::choice_answer("e1:0/c0", &options, &[1]);
        assert_eq!(picked_later(&options, "e1:0/c0", &[]), None);
        assert_eq!(picked_later(&options, "e1:0/c0", std::slice::from_ref(&mine)), Some(vec![1]));
        assert_eq!(picked_later(&options, "e1:0/c1", &[mine]), Some(vec![]), "another question of the same layout");
        assert_eq!(picked_later(&options, "e1:0/c0", &["blue ".to_owned()]), Some(vec![1]));
        assert_eq!(picked_later(&options, "e1:0/c0", &["Something else".to_owned()]), Some(vec![]));
    }

    #[test]
    fn a_form_is_answered_by_the_message_that_names_it() {
        let f = read::form("Trip", "who | text | Who | required\nbig | toggle | Large").unwrap();
        let answer = read::form_answer(&f, "e1:2", &["Ada".to_owned(), "true".to_owned()]);
        let later = ["Hm".to_owned(), answer];
        assert_eq!(sent_values(&f, "e1:2", &later), Some(vec!["Ada".to_owned(), "true".to_owned()]));
        assert_eq!(sent_values(&f, "e1:2.1", &later), None);
        assert_eq!(sent_values(&f, "e1:2", &later[..1]), None);
    }

    #[test]
    fn hours_of_the_day() {
        assert_eq!([hour(12, false), hour(12, true), hour(1, false), hour(11, true)], [0, 12, 1, 23]);
        assert_eq!(long_date("2026-13-01"), None);
    }
}
