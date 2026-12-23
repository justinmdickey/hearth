//! One row of the conversation as widgets. Nothing from the server is ever drawn as HTML or
//! shown as raw JSON: text is escaped markup made in `hearth_core::markdown`, links open in the
//! browser, and steps read in plain words.

use std::rc::Rc;

use adw::prelude::*;
use gtk::pango;

use hearth_core::approval as rules;
use hearth_core::chat::{Answer, OutState, Outgoing};
use hearth_core::markdown::MdBlock;
use hearth_core::rich as read;
use hearth_core::steps;
use hearth_core::transcript::{Approval, Block, Ending, Item, StepState};

use hearth_core::pictures::Picture;

use super::chat_pane::{ChatPane, RowSpec};
use super::picture;
use super::rich::{self, Ctx, Env};

/// The Send arrow: a stem with a head, drawn in the button's own text colour.
pub fn send_arrow() -> gtk::DrawingArea {
    let area = gtk::DrawingArea::builder().content_width(16).content_height(16).halign(gtk::Align::Center).valign(gtk::Align::Center).build();
    area.set_draw_func(|area, cr, width, height| {
        let c = area.color();
        let s = width.min(height) as f64 / 24.0;
        cr.scale(s, s);
        cr.set_source_rgba(c.red() as f64, c.green() as f64, c.blue() as f64, c.alpha() as f64);
        cr.set_line_width(2.2);
        cr.set_line_cap(gtk::cairo::LineCap::Round);
        cr.set_line_join(gtk::cairo::LineJoin::Round);
        cr.move_to(12.0, 19.0);
        cr.line_to(12.0, 5.0);
        cr.move_to(6.0, 11.0);
        cr.line_to(12.0, 5.0);
        cr.line_to(18.0, 11.0);
        let _ = cr.stroke();
    });
    area
}

fn text_label(env: &Rc<Env>, markup: &str) -> gtk::Label {
    rich::marked(env, markup, &["answer"])
}

fn plain_label(text: &str, class: &str) -> gtk::Label {
    let l = gtk::Label::builder().label(text).xalign(0.0).wrap(true).wrap_mode(pango::WrapMode::WordChar).build();
    l.add_css_class(class);
    l
}

fn column(spacing: i32) -> gtk::Box {
    gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(spacing).build()
}

pub fn code_block(lang: &str, text: &str) -> gtk::Widget {
    let name = gtk::Label::builder().label(lang).xalign(0.0).hexpand(true).build();
    name.add_css_class("code-lang");
    let copy = gtk::Button::with_label("Copy");
    copy.add_css_class("quiet");
    let owned = text.to_owned();
    copy.connect_clicked(move |button| {
        button.clipboard().set_text(&owned);
        button.set_label("Copied");
    });
    let head = gtk::Box::builder().spacing(8).build();
    head.append(&name);
    head.append(&copy);
    let body = gtk::Label::builder().label(text).xalign(0.0).selectable(true).build();
    body.add_css_class("mono");
    // Long lines scroll sideways inside the block; the page itself never does.
    let scroll = gtk::ScrolledWindow::builder().vscrollbar_policy(gtk::PolicyType::Never).child(&body).build();
    let block = column(4);
    block.add_css_class("code");
    block.append(&head);
    block.append(&scroll);
    block.upcast()
}

fn table(env: &Rc<Env>, head: &[String], rows: &[Vec<String>]) -> gtk::Widget {
    let grid = gtk::Grid::builder().column_spacing(24).build();
    for (c, cell) in head.iter().enumerate() {
        let l = gtk::Label::builder().use_markup(true).label(cell).xalign(0.0).build();
        l.add_css_class("th");
        grid.attach(&l, c as i32, 0, 1, 1);
    }
    for (r, row) in rows.iter().enumerate() {
        for (c, cell) in row.iter().enumerate() {
            let l = rich::marked(env, cell, &["td"]);
            l.set_wrap(false);
            grid.attach(&l, c as i32, r as i32 + 1, 1, 1);
        }
    }
    let scroll = gtk::ScrolledWindow::builder().vscrollbar_policy(gtk::PolicyType::Never).child(&grid).build();
    let frame = column(0);
    frame.add_css_class("table");
    frame.append(&scroll);
    frame.upcast()
}

fn list(env: &Rc<Env>, start: Option<u64>, items: &[String]) -> gtk::Widget {
    let out = column(6);
    for (i, item) in items.iter().enumerate() {
        let mark = match start {
            Some(n) => format!("{}.", n + i as u64),
            None => "•".to_owned(),
        };
        let mark = gtk::Label::builder().label(mark).xalign(1.0).valign(gtk::Align::Start).width_chars(2).build();
        mark.add_css_class("dim");
        mark.add_css_class("answer");
        let line = gtk::Box::builder().spacing(8).build();
        line.append(&mark);
        let text = text_label(env, item);
        text.set_hexpand(true);
        line.append(&text);
        out.append(&line);
    }
    out.upcast()
}

pub fn md_block(env: &Rc<Env>, block: &MdBlock) -> gtk::Widget {
    match block {
        MdBlock::Para(m) => text_label(env, m).upcast(),
        MdBlock::Heading(level, m) => {
            let l = text_label(env, m);
            l.add_css_class(match level {
                1 => "h1",
                2 => "h2",
                _ => "h3",
            });
            l.upcast()
        }
        MdBlock::Code { lang, text } => code_block(lang, text),
        MdBlock::List { start, items } => list(env, *start, items),
        MdBlock::Table { head, rows } => table(env, head, rows),
        MdBlock::Quote(m) => {
            let l = text_label(env, m);
            l.add_css_class("quote");
            l.upcast()
        }
        MdBlock::Rule => gtk::Separator::new(gtk::Orientation::Horizontal).upcast(),
    }
}

/// An answer as native widgets, one per block. While it streams, only the blocks that changed
/// are touched: the ones above the newest words stay as they are, and a paragraph that grew
/// keeps its label and gets the new words.
pub struct AnswerRow {
    root: gtk::Box,
    pub ctx: Rc<Ctx>,
    /// The text that is drawn, and whether it was still growing.
    text: Option<(String, bool)>,
    blocks: Vec<read::Block>,
    widgets: Vec<gtk::Widget>,
    note: Option<gtk::Widget>,
}

impl AnswerRow {
    fn new(pane: &Rc<ChatPane>, item: &Item) -> AnswerRow {
        let mut row = AnswerRow { root: column(10), ctx: Ctx::new(pane, &item.key), text: None, blocks: Vec::new(), widgets: Vec::new(), note: None };
        row.update(item);
        row
    }

    pub fn update(&mut self, item: &Item) {
        let Block::Text { text, ending } = &item.block else { return };
        self.ctx.set(&item.entry, *ending == Ending::Open);
        let now = (text.clone(), item.live);
        if self.text.as_ref() != Some(&now) {
            self.draw(if item.live { read::visible(text) } else { text });
            self.text = Some(now);
        }
        if let Some(note) = self.note.take() {
            self.root.remove(&note);
        }
        let note = match ending {
            Ending::Stopped => Some(plain_label("Stopped", "note")),
            Ending::Failed => Some(plain_label("Did not finish", "note")),
            Ending::Open | Ending::End => None,
        };
        if let Some(note) = note {
            let note = rich::narrow(&note);
            self.root.append(&note);
            self.note = Some(note);
        }
    }

    fn draw(&mut self, text: &str) {
        let blocks = read::parse(text);
        let same = self.blocks.iter().zip(&blocks).take_while(|(a, b)| a == b).count();
        let mut from = same;
        if let (Some(read::Block::Md(MdBlock::Para(_))), Some(read::Block::Md(MdBlock::Para(markup)))) = (self.blocks.get(same), blocks.get(same)) {
            if let Some(label) = self.widgets[same].downcast_ref::<adw::Clamp>().and_then(|c| c.child()).and_downcast::<gtk::Label>() {
                label.set_markup(&rich::with_targets(markup));
                from = same + 1;
            }
        }
        for old in self.widgets.drain(from..) {
            self.root.remove(&old);
        }
        for (i, block) in blocks.iter().enumerate().skip(from) {
            let w = rich::block(&self.ctx, block, &self.ctx.id(i));
            let w = if rich::wide(block) { w } else { rich::narrow(&w) };
            // Above a note that is still there.
            self.root.insert_child_after(&w, self.widgets.last());
            self.widgets.push(w);
        }
        self.blocks = blocks;
    }
}

/// The pictures of a message, right-aligned above its words, four to a row.
fn thumbs(images: &[Picture]) -> gtk::Widget {
    let grid = gtk::Grid::builder().column_spacing(6).row_spacing(6).halign(gtk::Align::End).build();
    for (i, p) in images.iter().enumerate() {
        grid.attach(&picture::thumb(p, 96), (i % 4) as i32, (i / 4) as i32, 1, 1);
    }
    grid.upcast()
}

fn bubble(text: &str, images: &[Picture], caption: Option<gtk::Widget>) -> gtk::Widget {
    let l = gtk::Label::builder().label(text).xalign(0.0).wrap(true).wrap_mode(pango::WrapMode::WordChar).selectable(true).build();
    l.add_css_class("bubble");
    l.set_halign(gtk::Align::End);
    let out = column(4);
    out.set_halign(gtk::Align::End);
    out.set_margin_start(48);
    if !images.is_empty() {
        out.append(&thumbs(images));
    }
    // A picture alone has no words under it.
    if !text.is_empty() || images.is_empty() {
        out.append(&l);
    }
    if let Some(c) = caption {
        c.set_halign(gtk::Align::End);
        out.append(&c);
    }
    out.upcast()
}

fn outgoing(pane: &Rc<ChatPane>, o: &Outgoing) -> gtk::Widget {
    let caption: Option<gtk::Widget> = match o.state {
        OutState::Sending => Some(plain_label("Sending", "outstate").upcast()),
        OutState::Waiting => Some(plain_label("Waiting", "outstate").upcast()),
        OutState::Sent => None,
        OutState::Offline => {
            let line = gtk::Box::builder().spacing(6).build();
            let waits = plain_label("Waiting to send", "outstate");
            waits.set_wrap(false);
            line.append(&waits);
            let cancel = gtk::Button::with_label("Cancel");
            cancel.add_css_class("quiet");
            let (weak, id) = (Rc::downgrade(pane), o.id.clone());
            cancel.connect_clicked(move |_| {
                if let Some(pane) = weak.upgrade() {
                    pane.with_chat(|chat| chat.cancel(&id));
                }
            });
            line.append(&cancel);
            Some(line.upcast())
        }
        OutState::NotSent => {
            let line = gtk::Box::builder().spacing(6).build();
            let not_sent = plain_label("Not sent", "outstate");
            not_sent.set_wrap(false);
            line.append(&not_sent);
            let retry = gtk::Button::with_label("Send again");
            retry.add_css_class("quiet");
            let (weak, id) = (Rc::downgrade(pane), o.id.clone());
            retry.connect_clicked(move |_| {
                if let Some(pane) = weak.upgrade() {
                    pane.with_chat(|chat| chat.retry(&id));
                }
            });
            line.append(&retry);
            Some(line.upcast())
        }
    };
    bubble(&hearth_core::rich_blocks::shown_text(&o.text), &o.images, caption)
}

/// The tallest an approval's text is drawn before it scrolls in its own area.
const APPROVAL_TEXT_HEIGHT: i32 = 260;

fn pill(label: &str, primary: bool) -> gtk::Button {
    let b = gtk::Button::with_label(label);
    b.add_css_class("pill");
    b.add_css_class(if primary { "primary" } else { "outline" });
    b
}

/// A question the server waits on, answered in place.
fn approval(pane: &Rc<ChatPane>, a: &Approval) -> gtk::Widget {
    let card = column(8);
    card.add_css_class("approval");
    let confirm = a.method == "confirm";
    // What Allow waits for: the end of the text on screen. `None` when there is no Allow.
    let mut allow: Option<gtk::Button> = None;
    if confirm {
        // The title is a headline and looks like one. The thing that runs is the text below
        // it: exact, monospace, line breaks kept, nothing hidden in it.
        let over = plain_label("Hearth wants to", "small");
        over.add_css_class("muted");
        card.append(&over);
        let head = rules::visible(&rules::headline(&a.title));
        let mut letters = head.chars();
        let head = letters.next().map(|c| c.to_uppercase().collect::<String>() + letters.as_str()).unwrap_or_default();
        card.append(&plain_label(&head, "approval-title"));
        let text = gtk::Label::builder().label(rules::visible(&a.message)).xalign(0.0).yalign(0.0).wrap(true).wrap_mode(pango::WrapMode::Char).selectable(true).build();
        text.add_css_class("mono");
        text.add_css_class("approval-text");
        let scroll = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).propagate_natural_height(true).max_content_height(APPROVAL_TEXT_HEIGHT).child(&text).build();
        // A short text takes its own height; a long one gets the whole area and scrolls in it.
        let lines = a.message.lines().count().max(1) as i32;
        scroll.set_min_content_height((lines * 18 + 20).min(APPROVAL_TEXT_HEIGHT));
        scroll.add_css_class("approval-box");
        card.append(&scroll);
        let seen = pane.approval_end_seen(&a.id, &a.message);
        let hold = plain_label(&rules::hold(a, seen).unwrap_or_default(), "small");
        hold.add_css_class(if a.truncated { "warning-text" } else { "dim" });
        hold.add_css_class("approval-hold");
        // "Scroll to the end" only once the text is known not to fit; "only part" always.
        hold.set_visible(a.truncated);
        card.append(&hold);
        if !a.truncated {
            let yes = pill("Allow", true);
            yes.set_sensitive(rules::may_allow(a, seen));
            allow = Some(yes.clone());
            let adj = scroll.vadjustment();
            let (weak, id, a2, hold2) = (Rc::downgrade(pane), a.id.clone(), a.clone(), hold.clone());
            let look = move |adj: &gtk::Adjustment| {
                let Some(pane) = weak.upgrade() else { return };
                // Not laid out yet: nothing has been on screen.
                if adj.page_size() <= 0.0 {
                    return;
                }
                if adj.value() + adj.page_size() >= adj.upper() - 1.0 {
                    pane.approval_saw_end(&id, &a2.message);
                }
                let seen = pane.approval_end_seen(&id, &a2.message);
                yes.set_sensitive(rules::may_allow(&a2, seen));
                hold2.set_label(&rules::hold(&a2, seen).unwrap_or_default());
                hold2.set_visible(!seen);
            };
            let l = look.clone();
            adj.connect_changed(move |adj| l(adj));
            adj.connect_value_changed(move |adj| look(adj));
        }
    } else {
        if !a.title.is_empty() {
            card.append(&plain_label(&rules::visible(&a.title), "approval-title"));
        }
        if !a.message.is_empty() {
            let m = plain_label(&rules::visible(&a.message), "mono");
            m.set_selectable(true);
            card.append(&m);
        }
    }
    let buttons = gtk::Box::builder().spacing(8).margin_top(4).build();
    // Everything that answers: it goes quiet and wakes as one.
    let live = column(8);
    let answer_with = |button: &gtk::Button, answer: Answer| {
        let (weak, id, row) = (Rc::downgrade(pane), a.id.clone(), live.downgrade());
        button.connect_clicked(move |_| {
            // One answer: the buttons go quiet until the server takes the question away.
            if let (Some(pane), Some(row)) = (weak.upgrade(), row.upgrade()) {
                pane.approval_answered(&row);
                pane.with_chat(|chat| chat.answer(&id, answer.clone()));
            }
        });
    };
    match a.method.as_str() {
        "confirm" => {
            // Deny always works. Allow is not offered at all for text that is not whole.
            let no = pill("Deny", false);
            answer_with(&no, Answer::Confirm(false));
            buttons.append(&no);
            if let Some(yes) = &allow {
                answer_with(yes, Answer::Confirm(true));
                buttons.append(yes);
            }
        }
        "select" => {
            let wrap = column(6);
            for option in &a.options {
                let b = pill(&rules::visible(option).replace('\n', " "), false);
                answer_with(&b, Answer::Value(option.clone()));
                wrap.append(&b);
            }
            live.append(&wrap);
            let cancel = pill("Cancel", false);
            answer_with(&cancel, Answer::Cancel);
            buttons.append(&cancel);
        }
        _ => {
            // `input` and `editor`: one line of text.
            let entry = gtk::Entry::builder().hexpand(true).text(pane.answer_text(&a.id)).build();
            entry.add_css_class("field");
            let (cancel, send) = (pill("Cancel", false), pill("Send", true));
            answer_with(&cancel, Answer::Cancel);
            let (weak, id, row, e) = (Rc::downgrade(pane), a.id.clone(), live.downgrade(), entry.downgrade());
            let submit = move || {
                if let (Some(pane), Some(row), Some(e)) = (weak.upgrade(), row.upgrade(), e.upgrade()) {
                    pane.approval_answered(&row);
                    pane.with_chat(|chat| chat.answer(&id, Answer::Value(e.text().to_string())));
                }
            };
            let s = submit.clone();
            send.connect_clicked(move |_| s());
            entry.connect_activate(move |_| submit());
            let (weak, id) = (Rc::downgrade(pane), a.id.clone());
            entry.connect_changed(move |e| {
                if let Some(pane) = weak.upgrade() {
                    pane.keep_answer_text(&id, &e.text());
                }
            });
            card.append(&entry);
            buttons.append(&cancel);
            buttons.append(&send);
        }
    }
    buttons.set_halign(gtk::Align::End);
    live.append(&buttons);
    pane.hold_approval_row(&live);
    card.append(&live);
    card.upcast()
}

fn item(pane: &Rc<ChatPane>, i: &Item) -> gtk::Widget {
    match &i.block {
        Block::User { text, images } => bubble(&hearth_core::rich_blocks::shown_text(text), images, None),
        // An answer is made in `build`.
        Block::Text { text, .. } => plain_label(text, "answer").upcast(),
        Block::Step(step) => {
            let out = column(2);
            let line = plain_label(&steps::step_line(step), "step");
            if step.state == StepState::Failed {
                line.add_css_class("error-text");
            }
            out.append(&line);
            if let Some(detail) = steps::step_detail(step) {
                let d = plain_label(&rules::visible(&detail), "mono");
                d.add_css_class("muted");
                out.append(&d);
            }
            out.upcast()
        }
        Block::Subagent(s) => {
            let (pane, words) = (Rc::downgrade(pane), s.description.clone());
            rich::subagent(s, move || pane.upgrade().is_some_and(|p| p.send_words(&words)))
        }
        Block::Note(text) => plain_label(text, "note").upcast(),
    }
}

/// The widget for one row, and for an answer the handle that updates it in place.
pub fn build(pane: &Rc<ChatPane>, spec: &RowSpec) -> (gtk::Widget, Option<AnswerRow>) {
    let widget = match spec {
        RowSpec::Item(i) => {
            if let Block::Text { .. } = &i.block {
                let answer = AnswerRow::new(pane, i);
                return (answer.root.clone().upcast(), Some(answer));
            }
            item(pane, i)
        }
        RowSpec::Out(o) => outgoing(pane, o),
        RowSpec::Queued(text) => bubble(&hearth_core::rich_blocks::shown_text(text), &[], Some(plain_label("Waiting", "outstate").upcast())),
        RowSpec::Approval(a) => approval(pane, a),
    };
    (rich::narrow(&widget), None)
}
