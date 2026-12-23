//! The shell: the chat list beside the conversation. Under 720 wide the list becomes a drawer.

use std::cell::RefCell;
use std::rc::Rc;

use adw::prelude::*;
use gtk::glib;

use hearth_core::api::ChatSummary;
use hearth_core::link::LinkState;

use super::chat_pane::ChatPane;
use super::App;

pub struct Shell {
    pub root: adw::OverlaySplitView,
    pub pane: Rc<ChatPane>,
    list: gtk::ListBox,
    ids: RefCell<Vec<String>>,
    new_button: gtk::Button,
    dot: gtk::Box,
    state: gtk::Label,
}

/// A time for the list: today as "9:41 AM", this year as "Dec 3", older with the year.
pub fn short_time(stamp: i64) -> String {
    if stamp <= 0 {
        return String::new();
    }
    let secs = if stamp > 100_000_000_000 { stamp / 1000 } else { stamp };
    let (Ok(then), Ok(now)) = (glib::DateTime::from_unix_local(secs), glib::DateTime::now_local()) else { return String::new() };
    let format = if then.year() == now.year() && then.day_of_year() == now.day_of_year() {
        "%-l:%M %p"
    } else if then.year() == now.year() {
        "%b %-e"
    } else {
        "%b %-e, %Y"
    };
    then.format(format).map(|s| s.trim().to_string()).unwrap_or_default()
}

impl Shell {
    pub fn new(window: &adw::ApplicationWindow) -> Shell {
        let pane = ChatPane::new();

        let title = gtk::Label::builder().label("Hearth").xalign(0.0).margin_start(10).build();
        title.add_css_class("sidebar-title");
        let new_button = gtk::Button::builder().icon_name("list-add-symbolic").tooltip_text("New chat (Ctrl+N)").build();
        new_button.add_css_class("icon");
        let header = adw::HeaderBar::builder().show_title(false).show_end_title_buttons(false).build();
        header.pack_start(&title);
        header.pack_end(&new_button);

        let list = gtk::ListBox::builder().selection_mode(gtk::SelectionMode::Single).build();
        list.add_css_class("chats");
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).child(&list).build();

        let dot = gtk::Box::builder().valign(gtk::Align::Center).build();
        dot.add_css_class("dot");
        let state = gtk::Label::builder().xalign(0.0).ellipsize(gtk::pango::EllipsizeMode::End).build();
        state.add_css_class("small");
        state.add_css_class("dim");
        let footer = gtk::Box::builder().spacing(8).margin_start(16).margin_end(16).margin_top(10).margin_bottom(10).build();
        footer.append(&dot);
        footer.append(&state);
        let footer_wrap = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
        footer_wrap.add_css_class("footer");
        footer_wrap.append(&footer);

        let side = adw::ToolbarView::new();
        side.add_top_bar(&header);
        side.set_content(Some(&scroller));
        side.add_bottom_bar(&footer_wrap);

        let root = adw::OverlaySplitView::builder().sidebar(&side).content(&pane.root).min_sidebar_width(260.0).max_sidebar_width(320.0).build();

        // Under 720: one pane, the list is a drawer behind the menu button.
        let narrow = adw::Breakpoint::new(adw::BreakpointCondition::parse("max-width: 720sp").expect("breakpoint"));
        narrow.add_setter(&root, "collapsed", Some(&true.to_value()));
        narrow.add_setter(&root, "show-sidebar", Some(&false.to_value()));
        narrow.add_setter(&pane.menu_button, "visible", Some(&true.to_value()));
        window.add_breakpoint(narrow);

        Shell { root, pane, list, ids: RefCell::new(Vec::new()), new_button, dot, state }
    }

    /// Redraws the list. `open` is the chat shown in the conversation pane.
    pub fn set_chats(&self, chats: &[ChatSummary], open: Option<&str>) {
        while let Some(row) = self.list.first_child() {
            self.list.remove(&row);
        }
        let mut ids = Vec::new();
        for chat in chats {
            let title = gtk::Label::builder().label(chat.display_title()).xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::End).build();
            let time = gtk::Label::new(Some(&short_time(chat.updated_at)));
            time.add_css_class("chat-time");
            let line = gtk::Box::builder().spacing(10).build();
            if chat.unread {
                let dot = gtk::Box::builder().valign(gtk::Align::Center).build();
                dot.add_css_class("dot");
                dot.add_css_class("live");
                line.append(&dot);
            }
            line.append(&title);
            line.append(&time);
            let row = gtk::ListBoxRow::builder().child(&line).build();
            self.list.append(&row);
            if Some(chat.id.as_str()) == open {
                self.list.select_row(Some(&row));
            }
            ids.push(chat.id.clone());
        }
        *self.ids.borrow_mut() = ids;
    }

    /// The footer line: what the connection is doing.
    pub fn set_link_state(&self, state: &LinkState) {
        let (class, text) = match state {
            LinkState::Online(_) => ("ok", "Connected".to_owned()),
            LinkState::Connecting => ("", "Connecting".to_owned()),
            LinkState::Offline => ("bad", "Offline".to_owned()),
            LinkState::Stopped(reason) => ("bad", reason.plain().to_owned()),
        };
        for c in ["ok", "bad"] {
            self.dot.remove_css_class(c);
        }
        if !class.is_empty() {
            self.dot.add_css_class(class);
        }
        self.state.set_label(&text);
    }

    /// In a narrow window, puts the drawer away.
    pub fn close_drawer(&self) {
        if self.root.is_collapsed() {
            self.root.set_show_sidebar(false);
        }
    }
}

pub fn wire(app: &Rc<App>) {
    let shell = &app.shell;
    let app2 = app.clone();
    shell.list.connect_row_activated(move |_, row| {
        let id = app2.shell.ids.borrow().get(row.index().max(0) as usize).cloned();
        if let Some(id) = id {
            app2.open_chat(&id, true);
        }
    });
    let app2 = app.clone();
    shell.new_button.connect_clicked(move |_| app2.new_chat());
    let app2 = app.clone();
    shell.pane.menu_button.connect_clicked(move |_| app2.shell.root.set_show_sidebar(true));
}
