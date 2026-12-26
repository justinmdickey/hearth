//! A list, label and value lines or a table that the person puts in order or changes in a reply,
//! and sends back with one press. The rules are in `hearth_core::rich_sheet`; the phone's is
//! `SheetView.kt`. What was changed is kept until it is sent; after that it shows what was sent,
//! read from the person's own message.

use std::cell::{Cell, RefCell};
use std::rc::{Rc, Weak};

use adw::prelude::*;
use gtk::{gdk, glib, graphene};
use hearth_core::rich_pieces as pieces;
use hearth_core::rich_sheet::{self as sheet, Kind, Row, Sheet};
use hearth_core::rich_table;
use hearth_core::rich_ui::Node;

use super::icons;
use super::rich::{self as draw, action, column, pill, row, words, Ctx};
use super::rich_pieces::{self as parts, Live};

/// A line of a list on the page. It stays the same widget wherever it goes.
struct Line {
    /// Tells it from the others.
    id: usize,
    root: gtk::Box,
    number: gtk::Label,
    words: gtk::Label,
    /// The line to press, and in its place the field while it is changed.
    head: gtk::Button,
    edit: gtk::Entry,
    pencil: gtk::Image,
    tools: gtk::Box,
    up: gtk::Button,
    down: gtk::Button,
    remove: gtk::Button,
    grip: gtk::Box,
}

/// A field of a table: its row, its column, and the sums that follow it are drawn again.
struct Cells {
    fields: Vec<(usize, usize, glib::WeakRef<gtk::Entry>)>,
    total: Vec<(usize, glib::WeakRef<gtk::Label>)>,
}

struct View {
    ctx: Weak<Ctx>,
    live: Rc<Live>,
    node: Node,
    sheet: Sheet,
    index: usize,
    part: String,
    /// The lines as the person left them, and as they were sent.
    now: RefCell<Vec<Row>>,
    sent: RefCell<Option<Vec<Row>>>,
    /// It can be changed: the answer is stored and nothing is on its way.
    on: Cell<bool>,
    read: Cell<bool>,
    drawn: Cell<bool>,
    lines: RefCell<Vec<Line>>,
    made: Cell<usize>,
    open: Cell<Option<usize>>,
    cells: RefCell<Cells>,
    /// What was removed last, and the lines from before it.
    gone: RefCell<Vec<Row>>,
    body: gtk::Box,
    undo: gtk::Box,
    undo_words: gtk::Label,
    add: gtk::Box,
    /// Where a new line is typed.
    field: gtk::Entry,
    says: gtk::Label,
    reset: gtk::Button,
    send: gtk::Button,
}

fn class(w: &impl IsA<gtk::Widget>, name: &str, on: bool) {
    if on {
        w.add_css_class(name);
    } else {
        w.remove_css_class(name);
    }
}

/// `part` is its name within the layout at `index`.
pub fn view(ctx: &Rc<Ctx>, live: &Rc<Live>, n: &Node, sheet: Sheet, index: usize, part: &str) -> gtk::Widget {
    let root = column(0);
    root.add_css_class("sheet");
    root.set_overflow(gtk::Overflow::Hidden);
    if !sheet.title.trim().is_empty() {
        root.append(&words(&sheet.title, &["plate-title", "sheet-title"]));
    }
    let body = column(0);
    root.append(&body);

    let undo = row(12);
    undo.add_css_class("sheet-undo");
    let undo_words = words("", &["dim"]);
    undo_words.set_hexpand(true);
    let back = action("Undo");
    undo.append(&undo_words);
    undo.append(&back);
    undo.set_visible(false);
    root.append(&undo);

    let add = row(8);
    add.add_css_class("sheet-add");
    let field = gtk::Entry::builder().placeholder_text("Add a line").hexpand(true).build();
    field.add_css_class("field");
    field.update_property(&[gtk::accessible::Property::Label("Add a line")]);
    let plus = action("Add");
    plus.set_sensitive(false);
    add.append(&field);
    add.append(&plus);
    add.set_visible(false);
    root.append(&add);

    let foot = row(8);
    foot.add_css_class("sheet-foot");
    let says = words("Sent", &["small", "muted"]);
    says.set_hexpand(true);
    let reset = pill("Reset", false);
    let send = pill(if sheet.edit.is_empty() { "Send order" } else { "Send changes" }, true);
    [&reset, &send].iter().for_each(|b| b.set_valign(gtk::Align::Center));
    foot.append(&says);
    foot.append(&reset);
    foot.append(&send);
    root.append(&foot);

    let now = RefCell::new(sheet.start());
    let v = Rc::new(View {
        ctx: Rc::downgrade(ctx),
        live: live.clone(),
        node: n.clone(),
        sheet,
        index,
        part: part.to_owned(),
        now,
        sent: RefCell::default(),
        on: Cell::default(),
        read: Cell::default(),
        drawn: Cell::default(),
        lines: RefCell::default(),
        made: Cell::default(),
        open: Cell::default(),
        cells: RefCell::new(Cells { fields: Vec::new(), total: Vec::new() }),
        gone: RefCell::default(),
        body,
        undo,
        undo_words,
        add,
        field: field.clone(),
        says,
        reset: reset.clone(),
        send: send.clone(),
    });

    let me = Rc::downgrade(&v);
    reset.connect_clicked(move |_| {
        if let Some(v) = me.upgrade().filter(|v| v.on.get()) {
            v.now.replace(v.sheet.start());
            v.gone.take();
            v.open.set(None);
            v.keep();
            v.build();
        }
    });
    let me = Rc::downgrade(&v);
    back.connect_clicked(move |_| {
        if let Some(v) = me.upgrade().filter(|v| v.on.get() && !v.gone.borrow().is_empty()) {
            v.now.replace(v.gone.take());
            v.open.set(None);
            v.keep();
            v.build();
        }
    });
    let (me, f) = (Rc::downgrade(&v), field.downgrade());
    let adds = Rc::new(move || {
        let (Some(v), Some(f)) = (me.upgrade(), f.upgrade()) else { return };
        let typed = f.text();
        if v.on.get() && !sheet::clean(&typed).is_empty() {
            v.gone.take();
            Sheet::add(&mut v.now.borrow_mut(), &typed);
            f.set_text("");
            v.keep();
            let line = v.now.borrow().last().map(|r| v.line(r));
            if let Some(line) = line {
                v.body.append(&line.root);
                v.lines.borrow_mut().push(line);
            }
            v.show();
        }
    });
    let a = adds.clone();
    field.connect_activate(move |_| a());
    let (me, a) = (Rc::downgrade(&v), adds.clone());
    send.connect_clicked(move |_| {
        // A line that was typed goes along, also when "Add" was not pressed.
        a();
        let Some(v) = me.upgrade().filter(|v| v.on.get()) else { return };
        if let Some(ctx) = v.ctx.upgrade().filter(|_| v.sheet.edit.is_empty() || v.sheet.changed(&v.now.borrow())) {
            let text = v.sheet.answer(&v.id(&ctx), &v.now.borrow());
            ctx.send(&text);
        }
    });
    plus.connect_clicked(move |_| adds());
    let (weak, me) = (plus.downgrade(), Rc::downgrade(&v));
    field.connect_changed(move |f| {
        weak.upgrade().iter().for_each(|b| b.set_sensitive(!f.text().trim().is_empty()));
        me.upgrade().iter().for_each(|v| v.can_send());
    });

    // The page holds the view, through what stands on it.
    let me = RefCell::new(Some(v.clone()));
    root.connect_destroy(move |_| drop(me.take()));
    let me = Rc::downgrade(&v);
    ctx.watch(move |ctx| me.upgrade().map(|v| v.hear(ctx)).is_some());
    root.upcast()
}

impl View {
    fn id(&self, ctx: &Ctx) -> String {
        format!("{}/{}", ctx.id(self.index), self.part)
    }

    /// The answer was stored or sent, or something was said after it.
    fn hear(self: &Rc<Self>, ctx: &Ctx) {
        let id = self.id(ctx);
        let mut new = !self.drawn.replace(true);
        // What was changed before a restart. Only a stored message has its lasting name.
        if ctx.stored() && !self.read.replace(true) {
            let kept = ctx.env.store.borrow().get(&format!("sheet:{id}")).and_then(|k| self.sheet.restore(&k));
            if let Some(kept) = kept {
                self.now.replace(kept);
                new = true;
            }
        }
        let sent = sheet::find(&ctx.later(), &id).and_then(|v| self.sheet.read(&v));
        if sent.is_some() {
            ctx.env.store.borrow().remove(&format!("sheet:{id}"));
        }
        let on = sent.is_none() && !ctx.live() && ctx.stored() && !ctx.pressed();
        new |= *self.sent.borrow() != sent || self.on.replace(on) != on;
        self.sent.replace(sent);
        if new {
            self.open.set(None);
            self.build();
        }
    }

    fn rows(&self) -> Vec<Row> {
        self.sent.borrow().clone().unwrap_or_else(|| self.now.borrow().clone())
    }

    fn keep(&self) {
        let Some(ctx) = self.ctx.upgrade().filter(|c| c.stored()) else { return };
        let (key, now, store) = (format!("sheet:{}", self.id(&ctx)), self.now.borrow(), ctx.env.store.borrow().clone());
        if self.sheet.changed(&now) {
            store.set(&key, &Sheet::write(&now));
        } else {
            store.remove(&key);
        }
    }

    /// Draws all of it.
    fn build(self: &Rc<Self>) {
        while let Some(c) = self.body.first_child() {
            self.body.remove(&c);
        }
        if self.sheet.kind == Kind::List {
            let lines: Vec<Line> = self.rows().iter().map(|r| self.line(r)).collect();
            lines.iter().for_each(|l| self.body.append(&l.root));
            self.lines.replace(lines);
        } else {
            let me = Rc::downgrade(self);
            self.body.append(&parts::by_width(move |w| me.upgrade().map_or_else(|| column(0).upcast(), |v| v.grid(w))));
        }
        self.show();
    }

    /// An order that is right as it is can be sent too; without a change there are no changes to
    /// send.
    fn can_send(&self) {
        let some = self.sheet.edit.is_empty() || self.sheet.changed(&self.rows()) || !self.field.text().trim().is_empty();
        self.send.set_sensitive(self.on.get() && some);
    }

    /// What stands under the lines, and what each line says about itself.
    fn show(&self) {
        let (now, on, sent) = (self.rows(), self.on.get(), self.sent.borrow().is_some());
        let changed = self.sheet.changed(&now);
        self.says.set_opacity(if sent { 1.0 } else { 0.0 });
        self.reset.set_visible(changed && !sent);
        self.reset.set_sensitive(on);
        self.send.set_visible(!sent);
        self.can_send();
        // All of it stands there while the answer is still being written: nothing moves when it is done.
        self.add.set_visible(self.sheet.grows() && !sent && now.len() < sheet::MOST);
        self.add.set_sensitive(on);
        let gone = self.gone.borrow();
        let lost = gone.iter().find(|r| !now.contains(r)).map(|r| r.cells[0].clone());
        self.undo.set_visible(on && lost.is_some());
        self.undo_words.set_label(&format!("Removed {}", lost.unwrap_or_default()));
        for (i, (l, r)) in self.lines.borrow().iter().zip(&now).enumerate() {
            let open = on && self.open.get() == Some(l.id);
            let edits = open && self.sheet.grows();
            l.number.set_label(&if self.sheet.arrange { format!("{}.", i + 1) } else { "•".to_owned() });
            l.words.set_label(&r.cells[0]);
            class(&l.words, "accent-text", self.sheet.grows() && r.from.is_none_or(|f| self.sheet.rows[f][0] != r.cells[0]));
            l.head.set_visible(!edits);
            l.edit.set_visible(edits);
            l.edit.update_property(&[gtk::accessible::Property::Label(&format!("Line {}", i + 1))]);
            l.head.set_can_target(on);
            l.head.set_focusable(on);
            l.head.update_property(&[gtk::accessible::Property::Label(&format!("{}. {}", i + 1, r.cells[0]))]);
            l.pencil.set_visible(!sent && self.sheet.grows() && !open);
            l.tools.set_visible(open);
            l.up.set_sensitive(i > 0);
            l.down.set_sensitive(i + 1 < now.len());
            l.remove.set_sensitive(now.len() > 1);
            l.grip.set_visible(!sent && self.sheet.arrange);
            l.grip.set_sensitive(on);
        }
        let sum = self.sheet.total_now(&now);
        for (c, l) in &self.cells.borrow().total {
            if let (Some(l), Some(sum)) = (l.upgrade(), &sum) {
                l.set_label(if sum[*c].is_empty() { "–" } else { &sum[*c] });
            }
        }
    }

    fn at(&self, id: usize) -> Option<usize> {
        self.lines.borrow().iter().position(|l| l.id == id)
    }

    // ---- a list ----

    fn line(self: &Rc<Self>, r: &Row) -> Line {
        let id = self.made.replace(self.made.get() + 1);
        let item = r.from.and_then(|i| self.node.arr("items")?.get(i)?.as_object());
        let root = column(0);
        root.add_css_class("sheet-line");
        let top = row(0);
        top.add_css_class("sheet-top");
        let number = words("", &["dim", "nums", "list-mark"]);
        number.set_width_chars(2);
        number.set_valign(gtk::Align::Start);
        let said = words(&r.cells[0], &[]);
        let inner = row(8);
        let text = column(0);
        text.set_hexpand(true);
        text.append(&said);
        if let Some(d) = item.and_then(|o| pieces::text_of(pieces::at(o, "detail"))) {
            text.append(&words(&self.live.fill(d), &["dim"]));
        }
        let pencil = icons::image("edit");
        pencil.add_css_class("muted");
        pencil.set_valign(gtk::Align::Center);
        inner.append(&text);
        if let Some(m) = item.and_then(|o| parts::mark(o, &self.live.vars())) {
            inner.append(&m);
        }
        inner.append(&pencil);
        let head = gtk::Button::builder().child(&inner).hexpand(true).build();
        head.add_css_class("sheet-head");
        head.set_tooltip_text(Some(if self.sheet.grows() { "Edit" } else { "Move" }));
        // While the line is changed, the field stands where its words were.
        let edit = gtk::Entry::builder().text(r.cells[0].as_str()).hexpand(true).valign(gtk::Align::Center).visible(false).build();
        edit.add_css_class("field");
        top.append(&number);
        top.append(&head);
        top.append(&edit);

        // Two bars to pull it by; the keyboard has the buttons, and Alt with the arrows.
        let grip = gtk::Box::builder().halign(gtk::Align::Center).valign(gtk::Align::Fill).tooltip_text("Drag to move").build();
        grip.add_css_class("sheet-grip");
        grip.append(&icons::image("grip"));
        grip.set_cursor_from_name(Some("grab"));
        top.append(&grip);
        root.append(&top);

        let under = column(8);
        under.add_css_class("sheet-tools");
        let tools = adw::WrapBox::builder().child_spacing(8).line_spacing(8).build();
        let (up, down, remove, done) = (pill("Move up", false), pill("Move down", false), pill("Remove", false), pill("Done", false));
        if self.sheet.arrange {
            tools.append(&up);
            tools.append(&down);
        }
        if self.sheet.grows() {
            tools.append(&remove);
        }
        tools.append(&done);
        under.append(&tools);
        root.append(&under);

        let act = |f: fn(&Rc<View>, usize)| {
            let me = Rc::downgrade(self);
            move || {
                if let Some(v) = me.upgrade().filter(|v| v.on.get()) {
                    f(&v, id);
                }
            }
        };
        let f = act(|v, id| v.toggle(id));
        head.connect_clicked(move |_| f());
        let f = act(|v, id| v.toggle(id));
        done.connect_clicked(move |_| f());
        let f = act(|v, id| v.toggle(id));
        edit.connect_activate(move |_| f());
        let f = act(|v, id| v.step(id, false));
        up.connect_clicked(move |_| f());
        let f = act(|v, id| v.step(id, true));
        down.connect_clicked(move |_| f());
        let f = act(|v, id| v.remove(id));
        remove.connect_clicked(move |_| f());
        let me = Rc::downgrade(self);
        edit.connect_changed(move |e| {
            let Some(v) = me.upgrade().filter(|v| v.on.get() && v.open.get() == Some(id)) else { return };
            if let Some(at) = v.at(id) {
                v.typed(at, 0, &e.text());
            }
        });
        let keys = gtk::EventControllerKey::new();
        let (earlier, later, close) = (act(|v, id| v.step(id, false)), act(|v, id| v.step(id, true)), act(|v, id| v.close(id)));
        let arrange = self.sheet.arrange;
        keys.set_propagation_phase(gtk::PropagationPhase::Capture);
        keys.connect_key_pressed(move |_, key, _, held| {
            let alt = held.contains(gdk::ModifierType::ALT_MASK) && arrange;
            match key {
                gdk::Key::Up if alt => earlier(),
                gdk::Key::Down if alt => later(),
                gdk::Key::Escape => close(),
                _ => return glib::Propagation::Proceed,
            }
            glib::Propagation::Stop
        });
        root.add_controller(keys);
        self.pulls(&grip, id);
        Line { id, root, number, words: said, head, edit, pencil, tools: under, up, down, remove, grip }
    }

    /// The grip: the line changes places with a neighbor once it was pulled over half of it.
    fn pulls(self: &Rc<Self>, grip: &gtk::Box, id: usize) {
        let drag = gtk::GestureDrag::new();
        let from = Rc::new(Cell::new((0.0, 0.0)));
        let (me, f) = (Rc::downgrade(self), from.clone());
        drag.connect_drag_begin(move |g, x, y| {
            let Some(v) = me.upgrade().filter(|v| v.on.get()) else { return };
            g.set_state(gtk::EventSequenceState::Claimed);
            f.set((x, y));
            v.open.set(None);
            v.show();
            v.lines.borrow().iter().filter(|l| l.id == id).for_each(|l| l.root.add_css_class("held"));
        });
        let me = Rc::downgrade(self);
        drag.connect_drag_update(move |g, dx, dy| {
            // Each offset is from where the grip now is: it moves along with its line.
            let (Some(v), Some(grip), (x, y)) = (me.upgrade().filter(|v| v.on.get()), g.widget(), from.get()) else { return };
            if let Some(p) = grip.compute_point(&v.body, &graphene::Point::new((x + dx) as f32, (y + dy) as f32)) {
                v.pull(id, p.y());
            }
        });
        let me = Rc::downgrade(self);
        let end = move || {
            let Some(v) = me.upgrade() else { return };
            v.lines.borrow().iter().for_each(|l| l.root.remove_css_class("held"));
        };
        let e = end.clone();
        drag.connect_drag_end(move |_, _, _| e());
        drag.connect_cancel(move |_, _| end());
        grip.add_controller(drag);
    }

    /// The pointer holds the line at `y` of the list.
    fn pull(&self, id: usize, y: f32) {
        loop {
            let Some(at) = self.at(id) else { return };
            // Worked out from the heights: after a step the lines are laid out only with the next frame.
            let high: Vec<f32> = self.lines.borrow().iter().map(|l| l.root.height() as f32).collect();
            let top: f32 = high[..at].iter().sum();
            if high.get(at + 1).is_some_and(|next| y > top + high[at] + next / 2.0) {
                self.shift(at, at + 1);
            } else if at > 0 && y < top - high[at - 1] / 2.0 {
                self.shift(at, at - 1);
            } else {
                return;
            }
        }
    }

    fn shift(&self, from: usize, to: usize) {
        Sheet::shift(&mut self.now.borrow_mut(), from, to);
        {
            let mut lines = self.lines.borrow_mut();
            let l = lines.remove(from);
            self.body.reorder_child_after(&l.root, to.checked_sub(1).map(|i| &lines[i].root));
            lines.insert(to, l);
        }
        self.gone.take();
        self.keep();
        self.show();
    }

    /// One place up or down; what has the keyboard keeps it.
    fn step(self: &Rc<Self>, id: usize, down: bool) {
        let Some(at) = self.at(id) else { return };
        let to = if down { at + 1 } else { at.wrapping_sub(1) };
        if to >= self.now.borrow().len() {
            return;
        }
        self.shift(at, to);
        // A button that has nothing left to do loses the keyboard: the other one is next to it.
        if let Some(l) = self.lines.borrow().iter().find(|l| l.id == id) {
            let (this, other) = if down { (&l.down, &l.up) } else { (&l.up, &l.down) };
            if !this.is_sensitive() && l.tools.is_visible() && !l.edit.has_focus() {
                other.grab_focus();
            }
        }
    }

    fn close(&self, id: usize) {
        if self.open.get() == Some(id) {
            self.open.set(None);
            self.show();
            if let Some(l) = self.lines.borrow().iter().find(|l| l.id == id) {
                l.head.grab_focus();
            }
        }
    }

    fn toggle(&self, id: usize) {
        if self.open.get() == Some(id) {
            return self.close(id);
        }
        self.open.set(None);
        let text = self.at(id).and_then(|at| self.now.borrow().get(at).map(|r| r.cells[0].clone())).unwrap_or_default();
        let edit = self.lines.borrow().iter().find(|l| l.id == id).map(|l| (l.edit.clone(), l.up.clone(), l.down.clone()));
        let Some((edit, up, down)) = edit else { return };
        // Not yet open: this is no change of the person's.
        edit.set_text(&text);
        self.open.set(Some(id));
        self.show();
        if self.sheet.grows() {
            edit.grab_focus();
        } else if !up.grab_focus() {
            down.grab_focus();
        }
    }

    fn remove(&self, id: usize) {
        let Some(at) = self.at(id).filter(|_| self.now.borrow().len() > 1) else { return };
        let before = self.now.borrow().clone();
        Sheet::drop(&mut self.now.borrow_mut(), at);
        self.gone.replace(before);
        self.open.set(None);
        let l = self.lines.borrow_mut().remove(at);
        self.body.remove(&l.root);
        self.keep();
        self.show();
        if let Some(l) = self.lines.borrow().get(at.min(self.now.borrow().len() - 1)) {
            l.head.grab_focus();
        }
    }

    /// Every letter counts at once, so a press on Send never misses the last one. Emptied, it is as
    /// it was proposed again.
    fn typed(&self, at: usize, col: usize, text: &str) {
        {
            let mut now = self.now.borrow_mut();
            let was = now.get(at).and_then(|r| r.from).map(|i| self.sheet.rows[i][col].clone());
            let text = if text.trim().is_empty() { was.unwrap_or_default() } else { text.to_owned() };
            self.sheet.set(&mut now, at, col, &text);
        }
        self.gone.take();
        self.keep();
        self.show();
    }

    // ---- a table, or labels with values ----

    /// The grid as wide as `width` allows: beside each other, or each row's values under its name.
    fn grid(self: &Rc<Self>, width: i32) -> gtk::Widget {
        let (s, now, on) = (&self.sheet, self.rows(), self.sent.borrow().is_none());
        let cols = s.heads.len();
        let named = s.heads.iter().any(|h| !h.trim().is_empty());
        let texts: Vec<Vec<&str>> = s.rows.iter().map(|r| r.iter().map(String::as_str).collect()).collect();
        let right = rich_table::rights(&texts, cols, &[]);
        // As wide as what was proposed needs, with room to type a longer one: no column moves while a value is typed.
        let most = |c: usize| s.rows.iter().chain(&s.total).map(|r| r[c].chars().count()).max().unwrap_or(0) as i32;
        let chars: Vec<i32> = (0..cols).map(|c| (most(c) + if s.edit.contains(&c) { 1 } else { 0 }).max(if s.edit.contains(&c) { 7 } else { s.heads[c].chars().count() as i32 })).collect();
        let takes = |c: usize| chars[c].max(s.heads[c].chars().count() as i32) * 9 + if s.edit.contains(&c) { 26 } else { 4 } + 12;
        let beside = takes(0).min(if cols == 2 { 150 } else { 100 }) + (1..cols).map(takes).sum::<i32>() <= width - 32;
        let mut held = Cells { fields: Vec::new(), total: Vec::new() };
        // A long text has a field over the whole width where it stands under its name.
        let cell = |held: &mut Cells, at: usize, c: usize| -> gtk::Widget {
            let (r, edits) = (&now[at], s.edit.contains(&c));
            let end = right[c] && beside;
            if !edits || !on {
                let l = draw::text(if r.cells[c].is_empty() { "–" } else { &r.cells[c] }, &["nums"]);
                class(&l, "dim", !edits);
                class(&l, "sheet-said", edits);
                class(&l, "accent-text", edits && r.from.is_some_and(|i| s.rows[i][c] != r.cells[c]));
                l.set_xalign(if end { 1.0 } else { 0.0 });
                // As wide as its field was: nothing moves when it is sent.
                l.set_width_chars(if edits && beside { chars[c] } else { -1 });
                return l.upcast();
            }
            let e = gtk::Entry::builder().text(r.cells[c].as_str()).sensitive(self.on.get()).build();
            e.add_css_class("field");
            e.add_css_class("nums");
            e.set_width_chars(if beside { chars[c] } else { 6 });
            e.set_max_width_chars(if beside { chars[c] } else { 60 });
            e.set_hexpand(!beside);
            EntryExt::set_alignment(&e, if end { 1.0 } else { 0.0 });
            let name = if s.heads[c].trim().is_empty() { r.cells[0].clone() } else { format!("{}, {}", r.cells[0], s.heads[c]) };
            e.update_property(&[gtk::accessible::Property::Label(&name)]);
            let proposed = r.from.map(|i| s.rows[i][c].clone()).unwrap_or_default();
            class(&e, "changed", r.cells[c] != proposed);
            let me = Rc::downgrade(self);
            e.connect_changed(move |e| {
                let Some(v) = me.upgrade().filter(|v| v.on.get()) else { return };
                if v.now.borrow()[at].cells[c] != e.text() {
                    v.typed(at, c, &e.text());
                }
                class(e, "changed", v.now.borrow()[at].cells[c] != v.sheet.rows[at][c]);
            });
            // How it is written ("950" over "$900" is "$950") shows when the field is left.
            let settle = {
                let (me, e) = (Rc::downgrade(self), e.downgrade());
                move || {
                    let (Some(v), Some(e)) = (me.upgrade(), e.upgrade()) else { return };
                    let is = v.now.borrow()[at].cells[c].clone();
                    if e.text() != is {
                        e.set_text(&is);
                    }
                }
            };
            let focus = gtk::EventControllerFocus::new();
            let f = settle.clone();
            focus.connect_leave(move |_| f());
            e.add_controller(focus);
            e.connect_activate(move |e| {
                settle();
                e.child_focus(gtk::DirectionType::TabForward);
            });
            held.fields.push((at, c, e.downgrade()));
            e.upcast()
        };
        let sum = s.total_now(&now);
        let summed = |held: &mut Cells, c: usize| {
            let t = sum.as_ref().map(|t| t[c].clone()).unwrap_or_default();
            let l = draw::text(if t.is_empty() { "–" } else { &t }, &["name", "nums"]);
            l.set_xalign(if right[c] && beside { 1.0 } else { 0.0 });
            class(&l, "sheet-said", s.edit.contains(&c));
            held.total.push((c, l.downgrade()));
            l
        };
        let out = column(0);
        if beside {
            let grid = gtk::Grid::builder().column_spacing(12).build();
            let line = |top: i32| {
                let line = gtk::Box::new(gtk::Orientation::Horizontal, 0);
                line.add_css_class("cell-line");
                grid.attach(&line, 0, top, cols as i32 + 2, 1);
            };
            // The lines go from edge to edge; the cells stand in from it.
            let edge = |c: i32| {
                let b = gtk::Box::builder().width_request(4).build();
                grid.attach(&b, c, 0, 1, 1);
            };
            edge(0);
            edge(cols as i32 + 1);
            let mut top = 1;
            if named {
                for (c, h) in s.heads.iter().enumerate() {
                    let l = words(h, &["small", "muted"]);
                    l.set_wrap(false);
                    l.set_xalign(if right[c] { 1.0 } else { 0.0 });
                    l.add_css_class("sheet-head-cell");
                    class(&l, "sheet-over", s.edit.contains(&c));
                    grid.attach(&l, c as i32 + 1, top, 1, 1);
                }
                top += 1;
            }
            for (at, r) in now.iter().enumerate() {
                if top > 1 {
                    line(top);
                }
                for c in 0..cols {
                    let w = if c == 0 { words(&r.cells[0], &[]).upcast() } else { cell(&mut held, at, c) };
                    w.set_hexpand(c == 0);
                    w.set_valign(gtk::Align::Center);
                    w.add_css_class("sheet-cell");
                    grid.attach(&w, c as i32 + 1, top + 1, 1, 1);
                }
                top += 2;
            }
            if let Some(t) = &sum {
                line(top);
                for c in 0..cols {
                    let w = if c == 0 { words(&t[0], &["name"]) } else { summed(&mut held, c) };
                    w.add_css_class("sheet-cell");
                    grid.attach(&w, c as i32 + 1, top + 1, 1, 1);
                }
            }
            out.append(&grid);
        } else {
            let stack = |name: &str, total: bool| {
                let col = column(6);
                col.add_css_class("sheet-stack");
                col.append(&words(name, if total || named { &["name"] } else { &["dim"] }));
                out.append(&col);
                col
            };
            let under = |col: &gtk::Box, c: usize, w: &gtk::Widget| {
                if s.heads[c].trim().is_empty() {
                    return col.append(w);
                }
                let line = gtk::Box::builder().spacing(12).homogeneous(true).build();
                line.append(&words(&s.heads[c], &["dim"]));
                line.append(w);
                class(w, "sheet-in", !s.edit.contains(&c));
                col.append(&line);
            };
            for (at, r) in now.iter().enumerate() {
                let col = stack(&r.cells[0], false);
                (1..cols).for_each(|c| under(&col, c, &cell(&mut held, at, c)));
            }
            if let Some(t) = &sum {
                let col = stack(&t[0], true);
                (1..cols).filter(|c| !t[*c].is_empty()).for_each(|c| under(&col, c, summed(&mut held, c).upcast_ref()));
            }
        }
        self.cells.replace(held);
        out.upcast()
    }
}
