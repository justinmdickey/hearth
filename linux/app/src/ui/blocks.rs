//! One row of the conversation as widgets. Nothing from the server is ever drawn as HTML or
//! shown as raw JSON: text is escaped markup made in `hearth_core::markdown`, links open in the
//! browser, and steps read in plain words.

use std::rc::Rc;

use adw::prelude::*;
use gtk::pango;

use hearth_core::approval as rules;
use hearth_core::chat::{Answer, OutState, Outgoing};
use hearth_core::connector;
use hearth_core::markdown::MdBlock;
use hearth_core::transcript::{Approval, Block, Item, ItemRef};
use hearth_core::work;

use hearth_core::pictures::Picture;

use super::attach;
use super::chat_pane::{ChatPane, RowSpec};
use super::picture;
use super::rich::{self, Env};
use super::rich_answer::AnswerRow;
use super::rich_pick::INDENT;
use super::text::calm;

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

pub fn plain_label(text: &str, class: &str) -> gtk::Label {
    let l = gtk::Label::builder().label(text).xalign(0.0).wrap(true).wrap_mode(pango::WrapMode::WordChar).build();
    l.add_css_class(class);
    l
}

fn column(spacing: i32) -> gtk::Box {
    gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(spacing).build()
}

pub fn code_block(lang: &str, text: &str) -> gtk::Widget {
    let owned = text.to_owned();
    code_block_of(lang, text, move || owned.clone())
}

/// A code block whose Copy asks for the text when it is pressed: more may have come.
pub fn code_block_of(lang: &str, text: &str, whole: impl Fn() -> String + 'static) -> gtk::Widget {
    let name = gtk::Label::builder().label(lang).xalign(0.0).hexpand(true).build();
    name.set_css_classes(&["code-lang", "sign"]);
    let copy = gtk::Button::with_label("Copy");
    copy.add_css_class("quiet");
    copy.connect_clicked(move |button| {
        button.clipboard().set_text(&whole());
        button.set_label("Copied");
    });
    let head = gtk::Box::builder().spacing(8).build();
    head.append(&name);
    head.append(&copy);
    let body = gtk::Label::builder().label(text).xalign(0.0).build();
    calm(&body);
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
            let empty = cell.trim().is_empty();
            let l = rich::marked(env, if empty { "–" } else { cell }, if empty { &["td", "muted"] } else { &["td"] });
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
        mark.add_css_class("list-mark");
        mark.add_css_class("answer");
        let words = item.trim_start_matches('\t');
        let line = gtk::Box::builder().spacing(8).margin_start((item.len() - words.len()).min(6) as i32 * INDENT).build();
        line.append(&mark);
        let text = text_label(env, words);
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

/// The pictures of a message, right-aligned above its words, four to a row.
fn thumbs(images: &[Picture]) -> gtk::Widget {
    let grid = gtk::Grid::builder().column_spacing(6).row_spacing(6).halign(gtk::Align::End).build();
    for (i, p) in images.iter().enumerate() {
        grid.attach(&picture::thumb(p, 96), (i % 4) as i32, (i / 4) as i32, 1, 1);
    }
    grid.upcast()
}

/// The room beside the person's words; what can be done with a message stands in it.
pub const BESIDE: i32 = 60;

/// One of the person's messages. `caption` stands under it.
pub fn said(env: &Rc<Env>, item: &Item, caption: Option<gtk::Widget>) -> gtk::Widget {
    let Block::User { text, images, files } = &item.block else { return column(0).upcast() };
    let b = bubble(&hearth_core::rich_blocks::shown_text(text), images, attach::sent(env, files), caption);
    b.set_margin_start(0);
    b
}

/// A part of a conversation to read only: nothing in it sends or acts.
pub fn still(env: &Rc<Env>, items: &[ItemRef]) -> gtk::Widget {
    let page = column(18);
    page.set_hexpand(true);
    let rows = work::rows(items, work::Now { running: false, waiting: false, saved: true });
    for (n, r) in rows.iter().enumerate() {
        let w: gtk::Widget = match r {
            work::Row::Work(w) => plain_label(&w.line(), "step").upcast(),
            work::Row::Item(i) => match &i.block {
                Block::User { .. } => said(env, i, None),
                Block::Text { .. } => {
                    let later: Vec<String> =
                        rows[n + 1..].iter().filter_map(|r| if let work::Row::Item(i) = r { Some(&i.block) } else { None }).filter_map(|b| if let Block::User { text, .. } = b { Some(text.clone()) } else { None }).collect();
                    let answer = AnswerRow::still(env, i, &later);
                    answer.root.upcast()
                }
                Block::Step(step) => plain_label(&hearth_core::steps::step_line(step), "step").upcast(),
                Block::Subagent(s) => rich::subagent(s, || false),
                Block::Note(text) => plain_label(text, "note").upcast(),
                Block::Layout(change) => super::layouts::change_card(change, &Default::default()).0,
                Block::Compacted { summary, before, .. } => super::commands::compacted(summary, *before),
                Block::Automation(name) => automation(name),
                // Its values are those of now, and this is not.
                Block::LiveCard(_) => continue,
            },
        };
        // Find in chat goes to it by its key.
        if let work::Row::Item(i) = r {
            w.set_widget_name(&i.key);
        }
        page.append(&w);
    }
    page.upcast()
}

fn bubble(text: &str, images: &[Picture], files: Option<gtk::Widget>, caption: Option<gtk::Widget>) -> gtk::Widget {
    let l = gtk::Label::builder().label(text).xalign(0.0).wrap(true).wrap_mode(pango::WrapMode::WordChar).build();
    calm(&l);
    l.add_css_class("bubble");
    l.set_halign(gtk::Align::End);
    // No longer lines than an answer has.
    l.set_max_width_chars(90);
    let out = column(4);
    out.set_halign(gtk::Align::End);
    out.set_margin_start(BESIDE);
    if !images.is_empty() {
        out.append(&thumbs(images));
    }
    // A picture or a file alone has no words under it.
    if !text.is_empty() || (images.is_empty() && files.is_none()) {
        out.append(&l);
    }
    if let Some(f) = files {
        out.append(&f);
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
    bubble(&hearth_core::rich_blocks::shown_text(&o.text), &o.images, attach::sent(&pane.rich, &o.files), caption)
}

/// The tallest an approval's text is drawn before it scrolls in its own area.
const APPROVAL_TEXT_HEIGHT: i32 = 260;

/// `text` with a fade over its last lines, shown while it goes on below.
pub fn going_on(text: &impl IsA<gtk::Widget>) -> (gtk::Overlay, gtk::Box) {
    let fade = gtk::Box::builder().valign(gtk::Align::End).height_request(40).can_target(false).visible(false).build();
    fade.add_css_class("approval-fade");
    let over = gtk::Overlay::builder().child(text).build();
    over.add_overlay(&fade);
    (over, fade)
}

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
    if confirm {
        // The title is a headline and looks like one. The thing that runs is the text below
        // it: exact, monospace, line breaks kept, nothing hidden in it.
        let named = a.connector.as_ref().and_then(|c| c.title());
        let over = plain_label(if a.connector.is_some() { "Hearth wants to use a connector" } else { "Hearth wants to" }, "small");
        over.add_css_class("muted");
        card.append(&over);
        let head = named.unwrap_or_else(|| rules::visible(&rules::headline(&a.title)));
        let mut letters = head.chars();
        let head = letters.next().map(|c| c.to_uppercase().collect::<String>() + letters.as_str()).unwrap_or_default();
        card.append(&plain_label(&head, "approval-title"));
        let text = gtk::Label::builder().label(rules::visible(&a.message)).xalign(0.0).yalign(0.0).wrap(true).wrap_mode(pango::WrapMode::Char).build();
        calm(&text);
        text.add_css_class("mono");
        text.add_css_class("approval-text");
        let scroll = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).propagate_natural_height(true).max_content_height(APPROVAL_TEXT_HEIGHT).child(&text).build();
        // A short text takes its own height; a long one gets the whole area and scrolls in it.
        let lines = a.message.lines().count().max(1) as i32;
        scroll.set_min_content_height((lines * 18 + 20).min(APPROVAL_TEXT_HEIGHT));
        scroll.add_css_class("approval-box");
        let (over, fade) = going_on(&scroll);
        card.append(&over);
        if a.connector.as_ref().is_some_and(|c| c.destructive) {
            card.append(&plain_label(connector::DELETES, "warning-text"));
        }
        if let Some(why) = rules::hold(a) {
            let hold = plain_label(&why, "small");
            hold.add_css_class("warning-text");
            hold.add_css_class("approval-hold");
            card.append(&hold);
        }
        let more = plain_label("", "small");
        more.add_css_class("dim");
        more.add_css_class("approval-more");
        // Its line is there from the first frame, and stays when the end is reached: the buttons
        // under it must not move away from a hand that is about to press them.
        more.set_visible(lines * 18 + 20 > APPROVAL_TEXT_HEIGHT);
        let place = column(0);
        place.append(&more);
        place.set_visible(more.is_visible());
        card.append(&place);
        let look = move |adj: &gtk::Adjustment| {
            // Not laid out yet, or in the middle of it.
            if adj.page_size() <= 0.0 {
                return;
            }
            let layout = text.layout();
            let line = f64::from(layout.pixel_size().1) / f64::from(layout.line_count().max(1));
            // The room under the last line is no line.
            let below = adj.upper() - adj.value() - adj.page_size() - 10.0;
            let says = rules::more((below / line.max(1.0)).ceil() as i32);
            fade.set_visible(says.is_some());
            if let Some(says) = &says {
                more.set_label(says);
                more.set_visible(true);
                place.set_visible(true);
                place.set_size_request(-1, more.measure(gtk::Orientation::Vertical, -1).1);
            }
            more.set_visible(says.is_some());
        };
        let l = look.clone();
        scroll.vadjustment().connect_changed(move |adj| l(adj));
        scroll.vadjustment().connect_value_changed(look);
    } else {
        if !a.title.is_empty() {
            card.append(&plain_label(&rules::visible(&a.title), "approval-title"));
        }
        if !a.message.is_empty() {
            let m = plain_label(&rules::visible(&a.message), "mono");
            calm(&m);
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
            if let Some(tool) = a.connector.clone().filter(|_| rules::may_always(a)) {
                let always = pill(connector::ALWAYS, false);
                let (weak, id, row) = (Rc::downgrade(pane), a.id.clone(), live.downgrade());
                always.connect_clicked(move |_| {
                    if let (Some(pane), Some(row)) = (weak.upgrade(), row.upgrade()) {
                        pane.always_allow(&row, &id, &tool);
                    }
                });
                buttons.append(&always);
            }
            if rules::may_allow(a) {
                let yes = pill("Allow", true);
                answer_with(&yes, Answer::Confirm(true));
                buttons.append(&yes);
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

/// A short upright line and "AUTOMATION · MORNING NEWS": who wrote what follows.
fn automation(name: &str) -> gtk::Widget {
    let line = gtk::Box::builder().spacing(8).build();
    line.append(&gtk::Box::builder().valign(gtk::Align::Center).css_classes(["by-mark"]).build());
    let says = gtk::Label::builder().label(format!("Automation · {name}").to_uppercase()).xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::End).css_classes(["section"]).build();
    // Capitals are read letter by letter by some screen readers.
    says.update_property(&[gtk::accessible::Property::Label(&format!("Automation {name}"))]);
    line.append(&says);
    line.upcast()
}

fn item(pane: &Rc<ChatPane>, i: &ItemRef) -> gtk::Widget {
    match &i.block {
        Block::User { .. } => pane.redo.message(pane, i),
        // An answer is made in `build`.
        Block::Text { text, .. } => plain_label(text, "answer").upcast(),
        Block::Step(step) => plain_label(&hearth_core::steps::step_line(step), "step").upcast(),
        Block::Subagent(s) => {
            let (pane, words) = (Rc::downgrade(pane), s.description.clone());
            rich::subagent(s, move || pane.upgrade().is_some_and(|p| p.send_words(&words)))
        }
        Block::Note(text) => plain_label(text, "note").upcast(),
        Block::Layout(change) => pane.layout_card(change),
        Block::LiveCard(made) => super::chat_cards::loose(pane, made, &i.key, &i.entry),
        Block::Compacted { summary, before, .. } => super::commands::compacted(summary, *before),
        Block::Automation(name) => automation(name),
    }
}

/// The widget for one row, and for an answer the handle that updates it in place.
/// `new`: it began while the chat was open.
pub fn build(pane: &Rc<ChatPane>, spec: &RowSpec, new: bool) -> (gtk::Widget, Option<AnswerRow>) {
    let widget = match spec {
        RowSpec::Item(i) => {
            if let Block::Text { .. } = &i.block {
                let answer = AnswerRow::new(pane, i, new);
                return (answer.root.clone().upcast(), Some(answer));
            }
            item(pane, i)
        }
        RowSpec::Out(o) => outgoing(pane, o),
        RowSpec::Work(w) => super::work::WorkRow::new(pane, w).root.clone(),
        RowSpec::Queued(text) => bubble(&hearth_core::rich_blocks::shown_text(text), &[], None, Some(plain_label("Waiting", "outstate").upcast())),
        RowSpec::Approval(a) => approval(pane, a),
        RowSpec::Question(c) => super::questions::card(pane, c),
    };
    (rich::in_column(&widget), None)
}
