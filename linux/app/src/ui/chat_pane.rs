//! The conversation: the transcript, one status line, the message box.
//!
//! It draws a [`ChatView`] and nothing more. Rows are kept by key, so a streaming answer only
//! rebuilds its own row and the rest of the page (and a text selection in it) stays put.

use std::cell::{Cell, RefCell};
use std::rc::Rc;
use std::sync::Arc;

use adw::prelude::*;
use gtk::{gdk, glib};

use hearth_core::api::{self, ModelInfo, ModelRef};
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
    /// The model pill; its popover holds the search, the models and the effort levels.
    model_button: gtk::MenuButton,
    model_label: gtk::Label,
    effort_button: gtk::Button,
    effort_label: gtk::Label,
    model_search: gtk::SearchEntry,
    model_list: gtk::ListBox,
    effort_title: gtk::Label,
    effort_row: gtk::Box,
    /// The models this chat's profile may use, once fetched.
    models: RefCell<Vec<ModelInfo>>,
    /// The models behind the rows of the list, as filtered.
    listed: RefCell<Vec<ModelInfo>>,
    /// Where a switch is going while the request is out.
    pending_model: RefCell<Option<ModelRef>>,
    /// What the picker last drew, so a stream of words does not rebuild it.
    picker_key: RefCell<String>,
    on_model: RefCell<Option<Box<dyn Fn(ModelInfo)>>>,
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

        let input = gtk::TextView::builder().wrap_mode(gtk::WrapMode::WordChar).accepts_tab(false).top_margin(7).bottom_margin(7).left_margin(8).right_margin(8).hexpand(true).build();
        let placeholder = gtk::Label::builder().label("Message").xalign(0.0).valign(gtk::Align::Start).margin_top(7).margin_start(8).can_target(false).build();
        placeholder.add_css_class("muted");
        let input_scroll = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vscrollbar_policy(gtk::PolicyType::External).propagate_natural_height(true).max_content_height(180).hexpand(true).child(&input).build();
        let overlay = gtk::Overlay::builder().child(&input_scroll).hexpand(true).build();
        overlay.add_overlay(&placeholder);
        let send_button = gtk::Button::builder().child(&blocks::send_arrow()).tooltip_text("Send (Enter)").valign(gtk::Align::End).sensitive(false).build();
        send_button.add_css_class("send");
        // Under the text: the model and effort on the left, Send on the right.
        let pill = |label: &gtk::Label, icon: bool| {
            let row = gtk::Box::builder().spacing(4).build();
            row.append(label);
            if icon {
                let down = gtk::Image::from_icon_name("pan-down-symbolic");
                down.add_css_class("pill-arrow");
                row.append(&down);
            }
            row
        };
        let model_label = gtk::Label::builder().ellipsize(gtk::pango::EllipsizeMode::End).max_width_chars(22).build();
        let effort_label = gtk::Label::new(None);
        let model_search = gtk::SearchEntry::builder().placeholder_text("Search models").build();
        let model_list = gtk::ListBox::builder().selection_mode(gtk::SelectionMode::None).build();
        model_list.add_css_class("models");
        let model_scroll = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).propagate_natural_height(true).max_content_height(300).child(&model_list).build();
        let effort_title = gtk::Label::builder().label("EFFORT").xalign(0.0).margin_top(6).build();
        effort_title.add_css_class("section");
        let effort_row = gtk::Box::builder().spacing(6).build();
        let picker = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).width_request(300).build();
        picker.append(&model_search);
        picker.append(&model_scroll);
        picker.append(&effort_title);
        picker.append(&effort_row);
        let popover = gtk::Popover::builder().child(&picker).has_arrow(false).position(gtk::PositionType::Top).build();
        popover.add_css_class("picker");
        let model_button = gtk::MenuButton::builder().child(&pill(&model_label, true)).popover(&popover).tooltip_text("Model and effort (Ctrl+M)").visible(false).build();
        model_button.add_css_class("tool");
        let effort_button = gtk::Button::builder().child(&pill(&effort_label, true)).tooltip_text("Effort").visible(false).build();
        effort_button.add_css_class("tool");
        let tools = gtk::Box::builder().spacing(2).build();
        tools.append(&model_button);
        tools.append(&effort_button);
        tools.append(&gtk::Box::builder().hexpand(true).build());
        tools.append(&send_button);
        let composer = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(4).build();
        composer.add_css_class("composer");
        composer.append(&overlay);
        composer.append(&tools);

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
            model_button,
            model_label,
            effort_button,
            effort_label,
            model_search,
            model_list,
            effort_title,
            effort_row,
            models: RefCell::new(Vec::new()),
            listed: RefCell::new(Vec::new()),
            pending_model: RefCell::new(None),
            picker_key: RefCell::new(String::new()),
            on_model: RefCell::new(None),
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

        // The picker: the effort pill opens the same popover; typing narrows the list.
        let weak = Rc::downgrade(&pane);
        pane.effort_button.connect_clicked(move |_| {
            if let Some(pane) = weak.upgrade() {
                pane.open_picker();
            }
        });
        let weak = Rc::downgrade(&pane);
        pane.model_search.connect_search_changed(move |_| {
            if let Some(pane) = weak.upgrade() {
                pane.draw_picker();
            }
        });
        let weak = Rc::downgrade(&pane);
        pane.model_list.connect_row_activated(move |_, row| {
            let Some(pane) = weak.upgrade() else { return };
            let picked = pane.listed.borrow().get(row.index().max(0) as usize).cloned();
            if let Some(model) = picked {
                pane.model_button.popdown();
                if let Some(f) = pane.on_model.borrow().as_ref() {
                    f(model);
                }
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
        self.models.replace(Vec::new());
        self.pending_model.replace(None);
        self.model_button.popdown();
        self.draw_picker();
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

    /// What to do when the person picks a model.
    pub fn connect_model_picked(&self, f: impl Fn(ModelInfo) + 'static) {
        self.on_model.replace(Some(Box::new(f)));
    }

    /// The models this chat's profile may use.
    pub fn set_models(&self, models: Vec<ModelInfo>) {
        self.models.replace(models);
        self.draw_picker();
    }

    /// Shows where a model switch is going (`Some`) or that it is over (`None`).
    pub fn set_pending_model(&self, model: Option<ModelRef>) {
        self.pending_model.replace(model);
        self.draw_picker();
    }

    /// A switch to `model` is over. A newer switch that is still out keeps its mark.
    pub fn end_pending_model(&self, model: &ModelRef) {
        let mine = self.pending_model.borrow().as_ref().is_some_and(|p| p.same(model));
        if mine {
            self.set_pending_model(None);
        }
    }

    /// The model the pill shows: where a switch is going, else what the chat runs on.
    pub fn shown_model(&self) -> Option<ModelRef> {
        self.pending_model.borrow().clone().or_else(|| self.view.borrow().as_ref().and_then(|v| v.model.clone()))
    }

    /// The popover itself, for a picture of it.
    pub fn picker_widget(&self) -> Option<gtk::Widget> {
        self.model_button.popover().map(|p| p.upcast())
    }

    /// Opens the model and effort popover.
    pub fn open_picker(&self) {
        if self.model_button.is_visible() {
            self.model_search.set_text("");
            self.model_button.popup();
            self.model_search.grab_focus();
        }
    }

    /// What the two pills say: the model and the effort ("" when hidden).
    pub fn picker_labels(&self) -> (String, String) {
        let shown = |b: &gtk::Widget, l: &gtk::Label| if b.is_visible() { l.label().to_string() } else { String::new() };
        (shown(self.model_button.upcast_ref(), &self.model_label), shown(self.effort_button.upcast_ref(), &self.effort_label))
    }

    /// How many models the picker lists right now.
    pub fn listed_models(&self) -> usize {
        self.listed.borrow().len()
    }

    /// Picks the listed model with this id, as a click on its row does. False when it is not listed
    /// or cannot be used.
    pub fn pick_listed(&self, id: &str) -> bool {
        let found = self.listed.borrow().iter().find(|m| m.id == id && m.usable).cloned();
        let Some(model) = found else { return false };
        self.model_button.popdown();
        if let Some(f) = self.on_model.borrow().as_ref() {
            f(model);
        }
        true
    }

    /// Types into the picker's search box.
    pub fn search_models(&self, text: &str) {
        self.model_search.set_text(text);
        self.draw_picker();
    }

    /// The model and effort pills and the popover behind them.
    fn draw_picker(&self) {
        let view = self.view.borrow();
        let models = self.models.borrow();
        let current: Option<ModelRef> = self.pending_model.borrow().clone().or_else(|| view.as_ref().and_then(|v| v.model.clone()));
        let effort = view.as_ref().map(|v| v.effort.clone()).unwrap_or_default();
        let query = self.model_search.text().to_string();
        let key = format!("{current:?}|{effort}|{query}|{}|{:?}", models.len(), models.iter().map(|m| (&m.id, m.usable)).collect::<Vec<_>>());
        if *self.picker_key.borrow() == key {
            return;
        }
        self.picker_key.replace(key);

        let info = current.as_ref().and_then(|c| models.iter().find(|m| m.model_ref().same(c)));
        let name = match (info, &current) {
            (Some(m), _) => m.label().to_owned(),
            (None, Some(c)) if !c.name.is_empty() => c.name.clone(),
            (None, Some(c)) => c.id.clone(),
            (None, None) => String::new(),
        };
        self.model_label.set_label(&name);
        self.model_button.set_visible(!name.is_empty());
        // Levels come from the server, per model; a model that does not think shows no effort.
        let levels: Vec<String> = info.map(|m| m.thinking_levels.clone()).unwrap_or_default();
        let has_effort = !effort.is_empty() && (info.is_none() || !levels.is_empty());
        self.effort_label.set_label(&api::effort_label(&effort));
        self.effort_button.set_visible(has_effort && !name.is_empty());

        while let Some(row) = self.model_list.first_child() {
            self.model_list.remove(&row);
        }
        let listed: Vec<ModelInfo> = api::filter_models(&models, &query).into_iter().cloned().collect();
        for m in &listed {
            let text = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(1).hexpand(true).build();
            let title = gtk::Label::builder().label(m.label()).xalign(0.0).ellipsize(gtk::pango::EllipsizeMode::End).build();
            text.append(&title);
            let sub = if m.usable { m.description.clone() } else if m.reason.is_empty() { "Not available".to_owned() } else { m.reason.clone() };
            if !sub.is_empty() {
                let line = gtk::Label::builder().label(&sub).xalign(0.0).wrap(true).build();
                line.add_css_class("small");
                line.add_css_class("dim");
                text.append(&line);
            }
            let line = gtk::Box::builder().spacing(8).build();
            line.append(&text);
            if current.as_ref().is_some_and(|c| m.model_ref().same(c)) {
                let check = gtk::Image::from_icon_name("object-select-symbolic");
                check.add_css_class("accent-text");
                line.append(&check);
            }
            let row = gtk::ListBoxRow::builder().child(&line).build();
            // One this profile cannot use is listed with the reason, and cannot be picked.
            row.set_sensitive(m.usable);
            row.set_activatable(m.usable);
            self.model_list.append(&row);
        }
        if listed.is_empty() {
            let none = gtk::Label::builder().label(if models.is_empty() { "No models" } else { "No match" }).xalign(0.0).margin_top(6).margin_bottom(6).margin_start(8).build();
            none.add_css_class("dim");
            let row = gtk::ListBoxRow::builder().child(&none).activatable(false).selectable(false).build();
            self.model_list.append(&row);
        }
        self.listed.replace(listed);

        while let Some(chip) = self.effort_row.first_child() {
            self.effort_row.remove(&chip);
        }
        self.effort_title.set_visible(!levels.is_empty());
        self.effort_row.set_visible(!levels.is_empty());
        for level in levels {
            let chip = gtk::Button::builder().label(api::effort_label(&level)).build();
            chip.add_css_class("chip");
            if level == effort {
                chip.add_css_class("on");
            }
            let chat = self.chat.borrow().clone();
            chip.connect_clicked(move |_| {
                if let Some(chat) = &chat {
                    chat.set_effort(&level);
                }
            });
            self.effort_row.append(&chip);
        }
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
        let arrived = view.model.as_ref().is_some_and(|m| self.pending_model.borrow().as_ref().is_some_and(|p| p.same(m)));
        if arrived {
            self.pending_model.replace(None);
        }
        self.view.replace(Some(view));
        self.draw_status();
        self.draw_picker();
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
