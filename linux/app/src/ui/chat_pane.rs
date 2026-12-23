//! The conversation: the transcript, one status line, the message box.
//!
//! It draws a [`ChatView`] and nothing more. Rows are kept by key, so a streaming answer only
//! rebuilds its own row and the rest of the page (and a text selection in it) stays put.

use std::cell::{Cell, RefCell};
use std::rc::Rc;
use std::sync::Arc;

use adw::prelude::*;
use gtk::{gdk, glib};

use hearth_core::chat::{Chat, ChatView, Outgoing, Source};
use hearth_core::draft;
use hearth_core::transcript::{Approval, Item};

use super::blocks;

/// One row of the page.
#[derive(Clone, PartialEq)]
pub enum RowSpec {
    Item(Item),
    Out(Outgoing),
    Queued(String),
    Approval(Approval),
}

impl RowSpec {
    fn key(&self) -> String {
        match self {
            RowSpec::Item(i) => format!("i:{}", i.key),
            RowSpec::Out(o) => format!("o:{}", o.id),
            RowSpec::Queued(t) => format!("q:{t}"),
            RowSpec::Approval(a) => format!("a:{}", a.id),
        }
    }
}

struct Row {
    spec: RowSpec,
    holder: gtk::Box,
}

pub struct ChatPane {
    pub root: adw::ToolbarView,
    pub menu_button: gtk::Button,
    title: gtk::Label,
    scroller: gtk::ScrolledWindow,
    page: gtk::Box,
    rows: RefCell<Vec<Row>>,
    status_row: gtk::Box,
    status: gtk::Label,
    stop_button: gtk::Button,
    dismiss_button: gtk::Button,
    composer: gtk::Box,
    pub input: gtk::TextView,
    send_button: gtk::Button,
    chat: RefCell<Option<Chat>>,
    view: RefCell<Option<Arc<ChatView>>>,
    /// A line of our own (a failed "new chat", say), shown like the chat's notice.
    own_notice: RefCell<Option<String>>,
    seen_returned: Cell<u64>,
    seen_retracted: Cell<u64>,
    /// True while the page follows the newest line.
    follow: Cell<bool>,
    follow_queued: Cell<bool>,
    generation: Cell<u64>,
}

impl ChatPane {
    pub fn new() -> Rc<ChatPane> {
        let menu_button = gtk::Button::builder().icon_name("sidebar-show-symbolic").tooltip_text("Chats").visible(false).build();
        menu_button.add_css_class("icon");
        let title = gtk::Label::builder().ellipsize(gtk::pango::EllipsizeMode::End).single_line_mode(true).build();
        title.add_css_class("chat-title");
        let header = adw::HeaderBar::builder().title_widget(&title).build();
        header.pack_start(&menu_button);

        let page = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(14).margin_top(12).margin_bottom(18).margin_start(20).margin_end(20).build();
        let clamp = adw::Clamp::builder().maximum_size(760).child(&page).valign(gtk::Align::Start).build();
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).child(&clamp).build();

        let status = gtk::Label::builder().xalign(0.0).hexpand(true).wrap(true).build();
        status.add_css_class("status");
        let stop_button = gtk::Button::builder().label("Stop").tooltip_text("Stop (Esc)").visible(false).build();
        stop_button.add_css_class("stop");
        let dismiss_button = gtk::Button::builder().label("OK").visible(false).build();
        dismiss_button.add_css_class("quiet");
        let status_row = gtk::Box::builder().spacing(8).margin_start(26).margin_end(20).visible(false).build();
        status_row.append(&status);
        status_row.append(&dismiss_button);
        status_row.append(&stop_button);

        let input = gtk::TextView::builder().wrap_mode(gtk::WrapMode::WordChar).accepts_tab(false).top_margin(7).bottom_margin(7).hexpand(true).build();
        let placeholder = gtk::Label::builder().label("Message").xalign(0.0).valign(gtk::Align::Start).margin_top(7).can_target(false).build();
        placeholder.add_css_class("muted");
        let input_scroll = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).propagate_natural_height(true).max_content_height(180).hexpand(true).child(&input).build();
        let overlay = gtk::Overlay::builder().child(&input_scroll).hexpand(true).build();
        overlay.add_overlay(&placeholder);
        let send_button = gtk::Button::builder().child(&blocks::send_arrow()).tooltip_text("Send (Enter)").valign(gtk::Align::End).sensitive(false).build();
        send_button.add_css_class("send");
        let composer = gtk::Box::builder().spacing(8).build();
        composer.add_css_class("composer");
        composer.append(&overlay);
        composer.append(&send_button);

        let bottom = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).margin_start(12).margin_end(12).margin_bottom(12).margin_top(4).build();
        bottom.append(&status_row);
        bottom.append(&composer);
        let bottom_clamp = adw::Clamp::builder().maximum_size(784).child(&bottom).build();

        let body = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
        body.append(&scroller);
        body.append(&bottom_clamp);

        let root = adw::ToolbarView::new();
        root.add_top_bar(&header);
        root.set_content(Some(&body));

        let pane = Rc::new(ChatPane {
            root,
            menu_button,
            title,
            scroller,
            page,
            rows: RefCell::new(Vec::new()),
            status_row,
            status,
            stop_button,
            dismiss_button,
            composer,
            input,
            send_button,
            chat: RefCell::new(None),
            view: RefCell::new(None),
            own_notice: RefCell::new(None),
            seen_returned: Cell::new(0),
            seen_retracted: Cell::new(0),
            follow: Cell::new(true),
            follow_queued: Cell::new(false),
            generation: Cell::new(0),
        });
        pane.composer.set_visible(false);

        // The box: Enter sends, Shift+Enter is a new line.
        let keys = gtk::EventControllerKey::new();
        keys.set_propagation_phase(gtk::PropagationPhase::Capture);
        let weak = Rc::downgrade(&pane);
        keys.connect_key_pressed(move |_, key, _, mods| {
            let enter = matches!(key, gdk::Key::Return | gdk::Key::KP_Enter | gdk::Key::ISO_Enter);
            if enter && !mods.contains(gdk::ModifierType::SHIFT_MASK) {
                if let Some(pane) = weak.upgrade() {
                    pane.send();
                }
                return glib::Propagation::Stop;
            }
            glib::Propagation::Proceed
        });
        pane.input.add_controller(keys);

        let weak = Rc::downgrade(&pane);
        pane.input.buffer().connect_changed(move |buffer| {
            let empty = buffer.char_count() == 0;
            placeholder.set_visible(empty);
            if let Some(pane) = weak.upgrade() {
                pane.send_button.set_sensitive(!pane.text().trim().is_empty());
            }
        });
        let weak = Rc::downgrade(&pane);
        pane.send_button.connect_clicked(move |_| {
            if let Some(pane) = weak.upgrade() {
                pane.send();
            }
        });
        let weak = Rc::downgrade(&pane);
        pane.stop_button.connect_clicked(move |_| {
            if let Some(pane) = weak.upgrade() {
                pane.stop();
            }
        });
        let weak = Rc::downgrade(&pane);
        pane.dismiss_button.connect_clicked(move |_| {
            if let Some(pane) = weak.upgrade() {
                pane.own_notice.replace(None);
                if let Some(chat) = pane.chat.borrow().as_ref() {
                    chat.dismiss_notice();
                }
                pane.draw_status();
            }
        });

        // Follow the newest line unless the person moved up. Only a move UP to somewhere above the
        // end lets go: the page growing, or the space for it shrinking, never moves the value up.
        let adj = pane.scroller.vadjustment();
        let weak = Rc::downgrade(&pane);
        let last = Cell::new(0.0f64);
        adj.connect_value_changed(move |a| {
            let Some(pane) = weak.upgrade() else { return };
            let at_end = a.value() + a.page_size() >= a.upper() - 48.0;
            if at_end {
                pane.follow.set(true);
            } else if a.value() < last.get() - 0.5 {
                pane.follow.set(false);
            }
            last.set(a.value());
        });
        let weak = Rc::downgrade(&pane);
        adj.connect_changed(move |_| {
            let Some(pane) = weak.upgrade() else { return };
            // Not from inside this signal: it fires in the middle of a layout pass, where the move
            // would be recorded but never drawn. Right after the pass instead, once.
            if pane.follow.get() && !pane.follow_queued.replace(true) {
                let weak = Rc::downgrade(&pane);
                glib::idle_add_local_once(move || {
                    if let Some(pane) = weak.upgrade() {
                        pane.follow_queued.set(false);
                        if pane.follow.get() {
                            let a = pane.scroller.vadjustment();
                            a.set_value(a.upper() - a.page_size());
                        }
                    }
                });
            }
        });
        pane
    }

    /// What is in the box.
    pub fn text(&self) -> String {
        let b = self.input.buffer();
        b.text(&b.start_iter(), &b.end_iter(), false).to_string()
    }

    /// Replaces what is in the box and puts the cursor at the end.
    pub fn set_text(&self, text: &str) {
        let b = self.input.buffer();
        b.set_text(text);
        b.place_cursor(&b.end_iter());
    }

    pub fn focus(&self) {
        self.input.grab_focus();
    }

    pub fn set_title(&self, title: &str) {
        self.title.set_label(title);
    }

    pub fn is_running(&self) -> bool {
        self.view.borrow().as_ref().map(|v| v.running).unwrap_or(false)
    }

    /// The last view drawn (dev walk and checks).
    pub fn current(&self) -> Option<Arc<ChatView>> {
        self.view.borrow().clone()
    }

    /// Where the page is scrolled: (value, page size, upper).
    pub fn scroll_position(&self) -> (f64, f64, f64) {
        let a = self.scroller.vadjustment();
        (a.value(), a.page_size(), a.upper())
    }

    pub fn show_notice(&self, text: &str) {
        self.own_notice.replace(Some(text.to_owned()));
        self.draw_status();
    }

    /// Shows `chat` (closing the one before), or nothing.
    pub fn set_chat(self: &Rc<Self>, chat: Option<Chat>, title: &str) {
        let generation = self.generation.get() + 1;
        self.generation.set(generation);
        if let Some(old) = self.chat.borrow_mut().take() {
            old.close();
        }
        self.clear_rows();
        self.view.replace(None);
        self.own_notice.replace(None);
        self.seen_returned.set(0);
        self.seen_retracted.set(0);
        self.follow.set(true);
        self.set_text("");
        self.set_title(title);
        self.composer.set_visible(chat.is_some());
        self.draw_status();
        let Some(chat) = chat else { return };
        let mut views = chat.view();
        self.chat.replace(Some(chat));
        let pane = self.clone();
        glib::spawn_future_local(async move {
            loop {
                let view = views.borrow_and_update().clone();
                if pane.generation.get() != generation {
                    break;
                }
                pane.draw(view);
                if views.changed().await.is_err() {
                    break;
                }
            }
        });
    }

    /// Sends what is in the box. While a run is going the server queues it.
    pub fn send(&self) {
        let text = self.text();
        if text.trim().is_empty() {
            return;
        }
        let Some(chat) = self.chat.borrow().clone() else { return };
        chat.send(text.trim());
        self.set_text("");
        self.follow.set(true);
    }

    pub fn stop(&self) {
        if let Some(chat) = self.chat.borrow().as_ref() {
            chat.stop();
        }
    }

    pub fn with_chat(&self, f: impl FnOnce(&Chat)) {
        if let Some(chat) = self.chat.borrow().as_ref() {
            f(chat);
        }
    }

    fn clear_rows(&self) {
        for row in self.rows.borrow_mut().drain(..) {
            self.page.remove(&row.holder);
        }
    }

    fn draw(self: &Rc<Self>, view: Arc<ChatView>) {
        // A message that came back goes above anything typed since; one that arrived after all leaves again.
        if let Some((serial, text)) = &view.returned {
            if *serial > self.seen_returned.get() {
                self.seen_returned.set(*serial);
                self.set_text(&draft::merge_returned(&self.text(), text));
                self.focus();
            }
        }
        if let Some((serial, text)) = &view.retracted {
            if *serial > self.seen_retracted.get() {
                self.seen_retracted.set(*serial);
                self.set_text(&draft::retract_returned(&self.text(), text));
            }
        }

        let mut specs: Vec<RowSpec> = view.items.iter().cloned().map(RowSpec::Item).collect();
        specs.extend(view.outbox.iter().cloned().map(RowSpec::Out));
        specs.extend(view.queued_elsewhere.iter().cloned().map(RowSpec::Queued));
        specs.extend(view.approvals.iter().cloned().map(RowSpec::Approval));

        let mut rows = self.rows.borrow_mut();
        // Rows that kept their key are updated in place; from the first key that differs, the rest is rebuilt.
        let same = rows.iter().zip(&specs).take_while(|(row, spec)| row.spec.key() == spec.key()).count();
        for row in rows.drain(same..) {
            self.page.remove(&row.holder);
        }
        for (i, spec) in specs.into_iter().enumerate() {
            if let Some(row) = rows.get_mut(i) {
                if row.spec != spec {
                    while let Some(child) = row.holder.first_child() {
                        row.holder.remove(&child);
                    }
                    row.holder.append(&blocks::build(self, &spec));
                    row.spec = spec;
                }
            } else {
                let holder = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
                holder.append(&blocks::build(self, &spec));
                self.page.append(&holder);
                rows.push(Row { spec, holder });
            }
        }
        drop(rows);
        self.view.replace(Some(view));
        self.draw_status();
    }

    /// The one line above the box: what went wrong, or what is going on, with Stop while a run goes.
    fn draw_status(&self) {
        let view = self.view.borrow();
        let notice = self.own_notice.borrow().clone().or_else(|| view.as_ref().and_then(|v| v.notice.clone()));
        let running = view.as_ref().map(|v| v.running).unwrap_or(false);
        let mut text = String::new();
        if let Some(v) = view.as_ref() {
            if let Source::SavedCopy { saved_at } = v.source {
                text = format!("Saved copy · {}", super::shell::short_time(saved_at));
            } else if v.waiting_subagents > 0 {
                text = "Waiting for subagents".to_owned();
            } else if !v.approvals.is_empty() {
                text = "Waiting for your answer".to_owned();
            } else if running {
                text = "Working".to_owned();
            }
        }
        let is_notice = notice.is_some();
        if let Some(n) = notice {
            text = n;
        }
        if is_notice {
            self.status.add_css_class("error-text");
        } else {
            self.status.remove_css_class("error-text");
        }
        self.status.set_label(&text);
        self.dismiss_button.set_visible(is_notice);
        self.stop_button.set_visible(running);
        self.status_row.set_visible(!text.is_empty() || running);
    }
}
