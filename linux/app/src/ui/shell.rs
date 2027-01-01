//! The shell: the chat list beside the conversation. Under 720 wide the list becomes a drawer.

use super::listed;
use hearth_core::listed::Listed;
use std::cell::{Cell, RefCell};
use std::collections::{HashMap, HashSet};
use std::rc::Rc;

use adw::prelude::*;
use gtk::{gdk, gio, glib};

use hearth_core::api::{ChatSummary, Profile, SearchHit};
use hearth_core::chat_list::{self, Mark};
use hearth_core::layout::{Menu, Part};
use hearth_core::link::LinkState;
use hearth_core::projects::Project;

use super::agents_page::AgentsPage;
use super::brain::BrainPage;
use super::chat_pane::ChatPane;
use super::controls::ControlsPage;
use super::files::FilesPage;
use super::icons;
use super::inbox::InboxPage;
use super::new_project::{AddRepo, MakeProject};
use super::projects::{AllProjects, ProjectPage, WorkPanel};
use super::scale::scaled;
use super::App;

/// Redraws the side list, for a chevron that toggles a project's recent chats.
type Redraw = Rc<RefCell<Option<Box<dyn Fn()>>>>;

pub struct Shell {
    pub root: adw::OverlaySplitView,
    pub pane: Rc<ChatPane>,
    /// What the content shows: `chat`, `project` (one project's page) or `projects` (all of them).
    pub content: gtk::Stack,
    /// The conversation with, in a wide window, its project's work at the right.
    pub chat_split: adw::OverlaySplitView,
    /// What can be at the right of a chat: "project" (its project's work), "panel" (something opened).
    pub side_stack: gtk::Stack,
    pub chat_work: Rc<WorkPanel>,
    /// The chat is a project's and the window has room for its work.
    pub project_side: Cell<bool>,
    /// Something is open in the panel, which then has the place.
    pub panel_open: Cell<bool>,
    /// The width the person gave the panel. It is as wide as that where there is room.
    pub panel_width: Cell<f64>,
    /// The window has room for the panel beside the chat; else it lies over it.
    pub wide: Cell<bool>,
    pub project_page: ProjectPage,
    pub all_projects: AllProjects,
    pub add_repo: AddRepo,
    pub make_project: MakeProject,
    pub agents: AgentsPage,
    pub inbox: Rc<InboxPage>,
    pub files: Rc<FilesPage>,
    pub brain: Rc<BrainPage>,
    pub controls: Rc<ControlsPage>,
    /// The window has room for the work beside the chat.
    pub roomy: Cell<bool>,
    pub list: gtk::ListBox,
    pub side_body: gtk::Box,
    /// The chat behind each row of the list; `None` for a section heading.
    ids: RefCell<Vec<Row>>,
    /// The projects whose recent chats are shown under them in the side list.
    expanded_projects: Rc<RefCell<HashSet<String>>>,
    /// Redraws the list, for a chevron that toggles a project's recent chats.
    redraw: Redraw,
    /// The order of the parts as drawn last, and when it changed under the person.
    order: RefCell<Option<Vec<Part>>>,
    moved: Cell<Option<std::time::Instant>>,
    new_button: gtk::Button,
    /// Search (Ctrl+K): a box above the list; while it is open the list shows what was found.
    pub search: gtk::SearchEntry,
    search_button: gtk::Button,
    settings_button: gtk::Button,
    update_dot: gtk::Box,
    /// How many results are listed, while searching.
    results: Cell<usize>,
    /// The profile's name at the top of the list; opens the profiles.
    pub profile_button: gtk::MenuButton,
    /// The round picture of the profile that is shown.
    profile_mark: gtk::Box,
    profile_label: gtk::Label,
    profile_dot: gtk::Box,
    profile_list: gtk::ListBox,
    profile_ids: RefCell<Vec<String>>,
    dot: gtk::Box,
    state: gtk::Label,
}

/// What a row of the side list opens.
#[derive(Clone, Debug, PartialEq)]
pub enum Row {
    /// A heading or a note.
    Nothing,
    Inbox,
    Files,
    Brain,
    Controls,
    Chat(String),
    /// A message that a search found: its chat, and the message.
    Message(String, Option<String>),
    Project(String),
    AllProjects,
    NewProject,
}

/// The pages and lists under the Inbox: which page is open, and the order the layout gives them.
pub struct SideParts {
    pub page: Option<Row>,
    pub menu: Option<Menu>,
    /// Whether the chats are here.
    pub listed: Listed,
}

/// What a search found, in the order it is listed (the phone's): projects by name, chats by
/// title, messages, archived projects.
#[derive(Default)]
pub struct Found {
    pub projects: Vec<Project>,
    pub chats: Vec<ChatSummary>,
    pub messages: Vec<SearchHit>,
    pub archived: Vec<Project>,
    /// How far the search in the messages is.
    pub listed: Listed,
}

/// The Inbox on top of the side list.
pub struct SideInbox {
    /// How many rows need the person.
    pub needs: usize,
    pub open: bool,
}

/// The projects part of the side list.
pub struct SideProjects<'a> {
    pub list: &'a [Project],
    /// All chats of the profile, including the ones under projects, for the expanded rows.
    pub chats: &'a [ChatSummary],
    /// The ones with a row, in the order of the rows.
    pub rows: &'a [Project],
    /// The project whose page or chat is shown.
    pub open: Option<&'a str>,
    /// Why project chats cannot run yet, when the server says so.
    pub note: Option<&'a str>,
    /// Whether they are here.
    pub listed: Listed,
}

/// Now, and how far local time is from UTC, for the list's sections and times.
pub fn clock() -> (i64, i64) {
    match glib::DateTime::now_local() {
        Ok(now) => (now.to_unix() * 1000, now.utc_offset().as_seconds()),
        Err(_) => (0, 0),
    }
}

/// A time as the list shows it.
pub fn short_time(stamp: i64) -> String {
    let (now, offset) = clock();
    chat_list::when_label(stamp, now, offset)
}

/// Under this a window shows one pane.
const PANEL_FULL: i32 = 720;

/// The width of the project's work beside a chat; an open diff takes more.
fn project_width(split: &adw::OverlaySplitView, diff: bool) {
    split.set_min_sidebar_width(320.0);
    split.set_max_sidebar_width(if diff { 720.0 } else { 400.0 });
    split.set_sidebar_width_fraction(if diff { 0.5 } else { 0.32 });
}

/// The dot of a chat in a list: unread, working, or waiting for the person.
pub fn dot(mark: Mark) -> Option<gtk::Box> {
    let (class, tip) = match mark {
        Mark::None => return None,
        Mark::Unread => ("unread", "Unread"),
        Mark::Working => ("live", "Working"),
        Mark::NeedsYou => ("warn", "Needs you"),
    };
    let dot = gtk::Box::builder().valign(gtk::Align::Center).tooltip_text(tip).build();
    dot.set_css_classes(&["dot", class]);
    Some(dot)
}

impl Shell {
    /// The one place that decides what is at the right of the chat, how wide it is, and whether
    /// it lies over the chat. Call it after a change of `panel_open` or `panel_width`.
    pub fn draw_side(&self) {
        let panel = self.panel_open.get();
        let split = &self.chat_split;
        if !panel {
            project_width(split, self.chat_work.tab() == "diff");
        } else if self.root.is_collapsed() {
            // A narrow window: the panel takes all of it.
            split.set_max_sidebar_width(f64::from(PANEL_FULL));
            split.set_min_sidebar_width(320.0);
            split.set_sidebar_width_fraction(1.0);
        } else {
            // As wide as asked, and never more than leaves the chat room to be read.
            let width = self.panel_width.get().max(320.0);
            split.set_max_sidebar_width(width);
            split.set_min_sidebar_width(320.0);
            split.set_sidebar_width_fraction(if width > hearth_core::panel::WIDTH_FIRST { 0.65 } else { 0.5 });
        }
        split.set_collapsed(panel && !self.wide.get());
        // A side that closes keeps what it showed until it is gone.
        if panel || self.project_side.get() {
            self.side_stack.set_visible_child_name(if panel { "panel" } else { "project" });
        }
        self.chat_split.set_show_sidebar(panel || self.project_side.get());
    }

    pub fn new(bin: &adw::BreakpointBin) -> Shell {
        let pane = ChatPane::new();

        // The name of the profile, in the place of the app's name. One profile: nothing to open.
        let profile_label = gtk::Label::builder().label("Hearth").xalign(0.0).ellipsize(gtk::pango::EllipsizeMode::End).build();
        let profile_arrow = icons::image("chevron-down");
        profile_arrow.add_css_class("pill-arrow");
        let profile_row = gtk::Box::builder().spacing(8).build();
        let profile_mark = gtk::Box::builder().build();
        profile_row.append(&profile_mark);
        let profile_dot = gtk::Box::builder().valign(gtk::Align::Center).visible(false).build();
        profile_dot.add_css_class("dot");
        profile_dot.add_css_class("warn");
        profile_row.append(&profile_label);
        profile_row.append(&profile_dot);
        profile_row.append(&profile_arrow);
        let profile_list = gtk::ListBox::builder().selection_mode(gtk::SelectionMode::None).build();
        super::group::one_stop(&profile_list);
        profile_list.add_css_class("models");
        let profile_pop = gtk::Popover::builder().child(&scaled(&profile_list)).has_arrow(false).build();
        profile_pop.add_css_class("picker");
        let title = gtk::MenuButton::builder().child(&profile_row).popover(&profile_pop).tooltip_text("Profile").sensitive(false).build();
        title.add_css_class("profile");
        let new_button = icons::button("new-chat", "New chat (Ctrl+N)");
        let header = adw::HeaderBar::builder().show_title(false).show_end_title_buttons(false).build();
        header.pack_start(&title);
        header.pack_end(&new_button);
        let search_button = icons::button("search", "Search (Ctrl+K)");
        header.pack_end(&search_button);
        let search = gtk::SearchEntry::builder().placeholder_text("Search chats").margin_start(12).margin_end(12).margin_bottom(6).visible(false).build();
        icons::search(&search);

        let list = gtk::ListBox::builder().selection_mode(gtk::SelectionMode::Single).build();
        super::group::one_stop(&list);
        list.add_css_class("chats");
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).child(&list).build();
        super::rubber::band(&scroller);
        // The list pages through its own scroller, which it no longer finds by itself.
        list.set_adjustment(Some(&scroller.vadjustment()));

        let dot = gtk::Box::builder().valign(gtk::Align::Center).build();
        dot.add_css_class("dot");
        let state = gtk::Label::builder().xalign(0.0).ellipsize(gtk::pango::EllipsizeMode::End).build();
        state.add_css_class("small");
        state.add_css_class("dim");
        let footer = gtk::Box::builder().spacing(8).margin_start(16).margin_end(8).margin_top(4).margin_bottom(4).build();
        footer.append(&dot);
        footer.append(&state);
        state.set_hexpand(true);
        let settings_button = icons::button("gear", "Settings (Ctrl+,)");
        // An accent dot on the gear when a newer version is out.
        let update_dot = gtk::Box::builder().halign(gtk::Align::End).valign(gtk::Align::Start).margin_top(4).margin_end(4).visible(false).can_target(false).build();
        update_dot.add_css_class("dot");
        update_dot.add_css_class("unread");
        let gear = gtk::Overlay::builder().child(&settings_button).build();
        gear.add_overlay(&update_dot);
        footer.append(&gear);
        let footer_wrap = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
        footer_wrap.add_css_class("footer");
        footer_wrap.append(&footer);

        let side = adw::ToolbarView::new();
        side.add_top_bar(&header);
        let side_body = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
        side_body.append(&search);
        side_body.append(&scroller);
        side.set_content(Some(&side_body));
        side.add_bottom_bar(&footer_wrap);

        let chat_work = WorkPanel::new(true);
        let work_scroll = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).child(&chat_work.root).build();
        super::rubber::band(&work_scroll);
        let work_side = adw::ToolbarView::new();
        work_side.add_top_bar(&adw::HeaderBar::builder().show_title(false).build());
        work_side.set_content(Some(&work_scroll));
        work_side.add_css_class("work-side");
        let side_stack = gtk::Stack::new();
        side_stack.add_named(&work_side, Some("project"));
        let chat_split = adw::OverlaySplitView::builder().sidebar_width_unit(adw::LengthUnit::Px).content(&pane.root).sidebar(&side_stack).sidebar_position(gtk::PackType::End).show_sidebar(false).pin_sidebar(true).build();
        project_width(&chat_split, false);
        let project_page = ProjectPage::new();
        let all_projects = AllProjects::new();
        let (add_repo, make_project, agents) = (AddRepo::new(), MakeProject::new(), AgentsPage::new());
        let content = gtk::Stack::builder().transition_type(gtk::StackTransitionType::Crossfade).transition_duration(120).build();
        content.add_named(&chat_split, Some("chat"));
        content.add_named(&project_page.root, Some("project"));
        content.add_named(&all_projects.root, Some("projects"));
        content.add_named(&add_repo.root, Some("add-repo"));
        content.add_named(&make_project.root, Some("make-project"));
        content.add_named(&agents.root, Some("agents"));
        let inbox = InboxPage::new();
        content.add_named(&inbox.root, Some("inbox"));
        let files = FilesPage::new();
        content.add_named(&files.root, Some("files"));
        let brain = BrainPage::new();
        content.add_named(&brain.root, Some("brain"));
        let controls = ControlsPage::new();
        content.add_named(&controls.root, Some("controls"));

        let root = adw::OverlaySplitView::builder().sidebar_width_unit(adw::LengthUnit::Px).sidebar(&side).content(&content).min_sidebar_width(260.0).max_sidebar_width(320.0).build();

        // Under 720: one pane, the list is a drawer behind the menu button.
        let narrow = adw::Breakpoint::new(adw::BreakpointCondition::parse("max-width: 720px").expect("breakpoint"));
        narrow.add_setter(&root, "collapsed", Some(&true.to_value()));
        narrow.add_setter(&root, "show-sidebar", Some(&false.to_value()));
        narrow.add_setter(&pane.menu_button, "visible", Some(&true.to_value()));
        narrow.add_setter(&project_page.menu_button, "visible", Some(&true.to_value()));
        narrow.add_setter(&files.menu_button, "visible", Some(&true.to_value()));
        narrow.add_setter(&brain.menu_button, "visible", Some(&true.to_value()));
        narrow.add_setter(&controls.menu_button, "visible", Some(&true.to_value()));
        narrow.add_setter(&inbox.menu_button, "visible", Some(&true.to_value()));
        narrow.add_setter(&all_projects.menu_button, "visible", Some(&true.to_value()));
        bin.add_breakpoint(narrow);

        Shell {
            side_body,
            root,
            pane,
            content,
            chat_split,
            side_stack,
            chat_work,
            project_side: Cell::new(false),
            panel_open: Cell::new(false),
            panel_width: Cell::new(480.0),
            wide: Cell::new(false),
            project_page,
            all_projects,
            add_repo,
            make_project,
            agents,
            inbox,
            files,
            brain,
            controls,
            roomy: Cell::new(false),
            list,
            ids: RefCell::new(Vec::new()),
            expanded_projects: Rc::new(RefCell::new(HashSet::new())),
            redraw: Rc::new(RefCell::new(None)),
            order: RefCell::default(),
            moved: Cell::new(None),
            new_button,
            search,
            search_button,
            settings_button,
            update_dot,
            results: Cell::new(0),
            profile_button: title,
            profile_mark,
            profile_label,
            profile_dot,
            profile_list,
            profile_ids: RefCell::new(Vec::new()),
            dot,
            state,
        }
    }

    /// Redraws the list. `open` is the chat shown in the conversation pane; `statuses` is the
    /// newest status heard for each chat.
    pub fn set_chats(&self, chats: &[ChatSummary], open: Option<&str>, statuses: &HashMap<String, String>, inbox: Option<&SideInbox>, parts: Option<&SideParts>, projects: Option<&SideProjects>) {
        // While searching, the list belongs to the results.
        if self.searching() {
            return;
        }
        while let Some(row) = self.list.first_child() {
            self.list.remove(&row);
        }
        let mut ids = Vec::new();
        let (now, offset) = clock();
        let heading = |text: &str| {
            let label = gtk::Label::builder().label(text.to_uppercase()).xalign(0.0).build();
            label.add_css_class("section");
            let head = gtk::ListBoxRow::builder().child(&label).selectable(false).activatable(false).can_focus(false).build();
            head.add_css_class("section-row");
            head
        };
        if let Some(inbox) = inbox {
            let line = gtk::Box::builder().spacing(10).tooltip_text("Ctrl+I").build();
            line.append(&icons::in_column(Some("inbox")));
            line.append(&gtk::Label::builder().label("Inbox").xalign(0.0).hexpand(true).build());
            if inbox.needs > 0 {
                let n = gtk::Label::new(Some(&inbox.needs.to_string()));
                n.add_css_class("count");
                n.set_tooltip_text(Some("Needs you"));
                line.append(&n);
            }
            let row = gtk::ListBoxRow::builder().child(&line).build();
            self.list.append(&row);
            if inbox.open {
                self.list.select_row(Some(&row));
            }
            ids.push(Row::Inbox);
        }
        let order = match parts.and_then(|p| p.menu.as_ref()) {
            Some(menu) => menu.parts(),
            None => vec![Part::Files, Part::Brain, Part::Controls, Part::Projects, Part::Chats],
        };
        if self.order.borrow().as_ref().is_some_and(|was| *was != order) {
            self.moved.set(Some(std::time::Instant::now()));
        }
        let mut after_list = false;
        for part in &order {
            match part {
                Part::Files | Part::Brain | Part::Controls => {
                    let Some(open) = parts else { continue };
                    let (icon, name, leads) = match part {
                        Part::Files => ("file", "Files", Row::Files),
                        Part::Brain => ("book", "Brain", Row::Brain),
                        _ => ("shield", "Controls", Row::Controls),
                    };
                    let line = gtk::Box::builder().spacing(10).build();
                    line.append(&icons::in_column(Some(icon)));
                    line.append(&gtk::Label::builder().label(name).xalign(0.0).build());
                    let row = gtk::ListBoxRow::builder().child(&line).build();
                    // Under a list a page is not one of its rows.
                    if after_list {
                        row.add_css_class("apart");
                    }
                    after_list = false;
                    self.list.append(&row);
                    if open.page.as_ref() == Some(&leads) {
                        self.list.select_row(Some(&row));
                    }
                    ids.push(leads);
                }
                Part::Projects => {
                    if let Some(side) = projects {
                        self.list.append(&heading("Projects"));
                        ids.push(Row::Nothing);
                        if let Some(note) = side.note {
                            let l = super::projects::label(note, &["small", "muted"]);
                            let row = gtk::ListBoxRow::builder().child(&l).selectable(false).activatable(false).can_focus(false).build();
                            self.list.append(&row);
                            ids.push(Row::Nothing);
                        }
                        if side.list.is_empty() && (side.listed != Listed::Ready) {
                            self.list.append(&listed::side_row(side.listed, "", "Couldn’t load the projects", "side.again"));
                            ids.push(Row::Nothing);
                        }
                        for p in side.rows.iter() {
                            let recent = hearth_core::tracker::recent_chats(side.chats, &p.id);
                            let expanded = self.expanded_projects.borrow().contains(&p.id);
                            let line = super::projects::project_row(p, now, offset);
                            if !recent.is_empty() {
                                // An image with a click gesture, not a button: a button inside a
                                // row takes the arrow keys off the row-to-row walk.
                                let chevron = icons::image(if expanded { "chevron-up" } else { "chevron-down" });
                                chevron.set_valign(gtk::Align::Start);
                                let (expanded_projects, redraw, id) = (self.expanded_projects.clone(), self.redraw.clone(), p.id.clone());
                                let click = gtk::GestureClick::new();
                                click.connect_pressed(move |_, _, _, _| {
                                    let mut expanded = expanded_projects.borrow_mut();
                                    if expanded.contains(&id) {
                                        expanded.remove(&id);
                                    } else {
                                        expanded.insert(id.clone());
                                    }
                                    drop(expanded);
                                    if let Some(redraw) = redraw.borrow().as_ref() {
                                        redraw();
                                    }
                                });
                                chevron.add_controller(click);
                                line.append(&chevron);
                            }
                            let row = gtk::ListBoxRow::builder().child(&line).build();
                            self.list.append(&row);
                            if side.open == Some(p.id.as_str()) {
                                self.list.select_row(Some(&row));
                            }
                            ids.push(Row::Project(p.id.clone()));
                            if expanded {
                                for chat in &recent {
                                    let line = gtk::Box::builder().spacing(8).margin_start(36).build();
                                    line.append(&gtk::Label::builder().label(chat.display_title()).xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::End).build());
                                    let time = gtk::Label::new(Some(&chat_list::when_label(chat.updated_at, now, offset)));
                                    time.add_css_class("chat-time");
                                    line.append(&time);
                                    let row = gtk::ListBoxRow::builder().child(&line).build();
                                    self.list.append(&row);
                                    if Some(chat.id.as_str()) == open {
                                        self.list.select_row(Some(&row));
                                    }
                                    ids.push(Row::Chat(chat.id.clone()));
                                }
                            }
                        }
                        let more = |text: &str, mark: &gtk::Box| {
                            let line = gtk::Box::builder().spacing(10).build();
                            line.append(mark);
                            line.append(&gtk::Label::builder().label(text).xalign(0.0).hexpand(true).build());
                            line.add_css_class("dim");
                            gtk::ListBoxRow::builder().child(&line).selectable(false).build()
                        };
                        if !side.list.is_empty() {
                            let row = more(&format!("All projects · {}", side.list.len()), &icons::in_column(None));
                            if let Some(line) = row.child().and_downcast::<gtk::Box>() {
                                let end = icons::image("chevron");
                                end.add_css_class("chevron");
                                line.append(&end);
                            }
                            self.list.append(&row);
                            ids.push(Row::AllProjects);
                        }
                        self.list.append(&more("New project", &icons::folder_tile(true)));
                        ids.push(Row::NewProject);
                    }
                    after_list = true;
                }
                Part::Chats => {
                    if let Some(now) = parts.map(|p| p.listed).filter(|_| chats.is_empty()) {
                        self.list.append(&heading("Chats"));
                        self.list.append(&listed::side_row(now, "No chats", "Couldn’t load the chats", "side.again"));
                        ids.extend([Row::Nothing, Row::Nothing]);
                    }
                    for section in chat_list::sections(chats, now, offset) {
                        self.list.append(&heading(&section.label));
                        ids.push(Row::Nothing);
                        for chat in &section.chats {
                            let mark = chat_list::mark_of(chat, statuses);
                            let title = gtk::Label::builder().label(chat.display_title()).xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::End).build();
                            let time = gtk::Label::new(Some(&chat_list::when_label(chat.updated_at, now, offset)));
                            time.add_css_class("chat-time");
                            let line = gtk::Box::builder().spacing(8).build();
                            // The phone marks these two kinds of chat, and no others.
                            if let Some((icon, name)) = [("auto", "clock", "Automation"), ("live", "wave", "Live")].iter().find(|k| k.0 == chat.kind).map(|k| (k.1, k.2)) {
                                let i = icons::image(icon);
                                i.add_css_class("chat-kind");
                                i.set_tooltip_text(Some(name));
                                line.append(&i);
                            }
                            line.append(&title);
                            if let Some(dot) = dot(mark) {
                                line.append(&dot);
                                if mark != Mark::Working {
                                    title.add_css_class("strong");
                                }
                            }
                            // "More" stands where the time is while the row is pointed at.
                            let more = icons::button("more", "Pin, rename or delete");
                            more.add_css_class("row-more");
                            more.set_can_focus(false);
                            more.set_halign(gtk::Align::End);
                            more.set_valign(gtk::Align::Center);
                            more.set_action_name(Some("side.menu"));
                            more.set_action_target_value(Some(&chat.id.to_variant()));
                            let end = gtk::Overlay::builder().child(&time).build();
                            end.add_overlay(&more);
                            end.set_measure_overlay(&more, true);
                            time.set_halign(gtk::Align::End);
                            line.append(&end);
                            let row = gtk::ListBoxRow::builder().child(&line).build();
                            self.list.append(&row);
                            if Some(chat.id.as_str()) == open {
                                self.list.select_row(Some(&row));
                            }
                            ids.push(Row::Chat(chat.id.clone()));
                        }
                    }
                    after_list = true;
                }
            }
        }
        self.order.replace(parts.map(|_| order));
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

    /// The side list itself (dev walk).
    pub fn list_widget(&self) -> gtk::Widget {
        self.list.clone().upcast()
    }

    /// The row that is marked as open (dev walk).
    pub fn marked(&self) -> Option<Row> {
        self.list.selected_row().and_then(|r| self.ids.borrow().get(r.index().max(0) as usize).cloned())
    }

    /// Presses a row, as a click does (dev walk).
    pub fn press_row(&self, row: &Row) -> bool {
        let at = self.ids.borrow().iter().position(|r| r == row);
        at.and_then(|i| self.list.row_at_index(i as i32)).is_some_and(|r| r.activate())
    }

    /// What each row of the side list opens (dev walk).
    pub fn rows(&self) -> Vec<Row> {
        self.ids.borrow().clone()
    }

    /// How many section headings the list shows (dev walk).
    pub fn heading_count(&self) -> usize {
        self.ids.borrow().iter().filter(|id| **id == Row::Nothing).count()
    }

    /// The profiles, which one is shown, and which others need the person.
    pub fn set_profiles(&self, profiles: &[Profile], shown: &str, need: &HashSet<String>) {
        while let Some(row) = self.profile_list.first_child() {
            self.profile_list.remove(&row);
        }
        for p in profiles {
            let line = gtk::Box::builder().spacing(12).width_request(200).build();
            line.append(&icons::avatar(p, 28));
            line.append(&gtk::Label::builder().label(&p.name).xalign(0.0).hexpand(true).build());
            if p.id == shown {
                let check = icons::image("check");
                check.add_css_class("accent-text");
                line.append(&check);
            }
            if p.id != shown && need.contains(&p.id) {
                let dot = gtk::Box::builder().valign(gtk::Align::Center).tooltip_text("Needs you").build();
                dot.add_css_class("dot");
                dot.add_css_class("warn");
                line.append(&dot);
            }
            self.profile_list.append(&gtk::ListBoxRow::builder().child(&line).build());
        }
        let other = profiles.iter().find(|p| p.id != shown && need.contains(&p.id));
        self.profile_dot.set_visible(other.is_some());
        self.profile_button.set_tooltip_text(Some(&other.map(|p| format!("{} needs you", p.name)).unwrap_or_else(|| "Profile".to_owned())));
        self.profile_ids.replace(profiles.iter().map(|p| p.id.clone()).collect());
        let name = profiles.iter().find(|p| p.id == shown).map(|p| p.name.as_str()).filter(|n| !n.is_empty()).unwrap_or("Hearth");
        self.profile_label.set_label(name);
        super::projects::clear(&self.profile_mark);
        if let Some(p) = profiles.iter().find(|p| p.id == shown) {
            self.profile_mark.append(&icons::avatar(p, 26));
        }
        self.profile_button.set_sensitive(profiles.len() > 1);
    }

    /// True while the search box is open.
    pub fn searching(&self) -> bool {
        self.search.is_visible()
    }

    /// The dot on the Settings button: a newer version is out.
    pub fn set_update_dot(&self, on: bool) {
        self.update_dot.set_visible(on);
        self.settings_button.set_tooltip_text(Some(if on { "Settings (Ctrl+,) · an update is out" } else { "Settings (Ctrl+,)" }));
    }

    pub fn update_dot_shown(&self) -> bool {
        self.update_dot.get_visible()
    }

    /// Opens the search box (and the drawer, in a narrow window).
    pub fn open_search(&self) {
        if self.root.is_collapsed() {
            self.root.set_show_sidebar(true);
        }
        self.search.set_visible(true);
        self.search.grab_focus();
        self.set_results(&Found::default(), "");
    }

    /// Puts the search box away. The caller draws the chats again.
    pub fn close_search(&self) {
        self.search.set_visible(false);
        self.search.set_text("");
        self.results.set(0);
    }

    /// How many results are listed.
    pub fn result_count(&self) -> usize {
        self.results.get()
    }

    /// What the result rows lead to, in order (dev walk): "project:id", "chat:id", "archived".
    pub fn result_rows(&self) -> Vec<String> {
        if !self.searching() {
            return Vec::new();
        }
        self.ids
            .borrow()
            .iter()
            .filter_map(|row| match row {
                Row::Project(id) => Some(format!("project:{id}")),
                Row::Chat(id) | Row::Message(id, _) => Some(format!("chat:{id}")),
                Row::AllProjects => Some("archived".to_owned()),
                _ => None,
            })
            .collect()
    }

    /// The chat of the first result, and the message in it when that was found.
    pub fn first_result(&self) -> Option<(String, Option<String>)> {
        self.ids.borrow().iter().find_map(|row| match row {
            Row::Chat(id) => Some((id.clone(), None)),
            Row::Message(id, message) => Some((id.clone(), message.clone())),
            _ => None,
        })
    }

    /// Draws what a search found, for the words `query`.
    pub fn set_results(&self, found: &Found, query: &str) {
        while let Some(row) = self.list.first_child() {
            self.list.remove(&row);
        }
        let mut ids = Vec::new();
        let (now, offset) = clock();
        let cap = |text: &str, ids: &mut Vec<Row>| {
            let label = gtk::Label::builder().label(text.to_uppercase()).xalign(0.0).build();
            label.add_css_class("section");
            self.list.append(&gtk::ListBoxRow::builder().child(&label).selectable(false).activatable(false).can_focus(false).build());
            ids.push(Row::Nothing);
        };
        if !found.projects.is_empty() {
            cap("Projects", &mut ids);
        }
        for p in &found.projects {
            self.list.append(&gtk::ListBoxRow::builder().child(&super::projects::project_row(p, now, offset)).build());
            ids.push(Row::Project(p.id.clone()));
        }
        if !found.chats.is_empty() {
            cap("Chats", &mut ids);
        }
        for chat in &found.chats {
            let title = gtk::Label::builder().label(chat.display_title()).xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::End).build();
            let time = gtk::Label::new(Some(&chat_list::when_label(chat.updated_at, now, offset)));
            time.add_css_class("chat-time");
            let top = gtk::Box::builder().spacing(8).build();
            top.append(&title);
            top.append(&time);
            self.list.append(&gtk::ListBoxRow::builder().child(&top).build());
            ids.push(Row::Chat(chat.id.clone()));
        }
        if !found.messages.is_empty() {
            cap("Messages", &mut ids);
        }
        for hit in &found.messages {
            let title = gtk::Label::builder().xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::End).build();
            let time = gtk::Label::new(Some(&chat_list::when_label(hit.at, now, offset)));
            time.add_css_class("chat-time");
            let top = gtk::Box::builder().spacing(8).build();
            top.append(&title);
            top.append(&time);
            let cell = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(2).build();
            cell.append(&top);
            title.set_label(if hit.chat_title.is_empty() { "New chat" } else { &hit.chat_title });
            let words = gtk::Label::builder().xalign(0.0).ellipsize(gtk::pango::EllipsizeMode::End).lines(2).wrap(true).wrap_mode(gtk::pango::WrapMode::WordChar).build();
            words.set_markup(&hit.snippet_markup());
            words.add_css_class("small");
            words.add_css_class("dim");
            cell.append(&words);
            self.list.append(&gtk::ListBoxRow::builder().child(&cell).build());
            ids.push(Row::Message(hit.chat_id.clone(), hit.message.clone()));
        }
        if !found.archived.is_empty() {
            cap("Archived", &mut ids);
        }
        for p in &found.archived {
            let line = gtk::Box::builder().spacing(8).build();
            line.append(&gtk::Label::builder().label(&p.name).xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::End).build());
            let what = gtk::Label::new(Some("archived project"));
            what.add_css_class("chat-time");
            line.append(&what);
            self.list.append(&gtk::ListBoxRow::builder().child(&line).build());
            // An archived project is restored from the list of all projects.
            ids.push(Row::AllProjects);
        }
        let count = found.projects.len() + found.chats.len() + found.messages.len() + found.archived.len();
        // That the messages could not be searched is said under what was found, too.
        if count == 0 || found.listed == Listed::Failed {
            let row = match (query.trim().chars().count(), found.listed) {
                (0, _) => listed::side_row(Listed::Ready, "Projects, chats and messages of this profile", "", ""),
                (1, _) => listed::side_row(Listed::Ready, "Type two letters", "", ""),
                (_, Listed::Loading) => listed::side_row(Listed::Ready, "Searching", "", ""),
                (_, now) => listed::side_row(now, "No matches", "Couldn’t search the messages", "side.search"),
            };
            self.list.append(&row);
            ids.push(Row::Nothing);
        }
        self.results.set(count);
        self.ids.replace(ids);
    }

    /// Another profile needs the person (dev walk).
    pub fn profile_dot_shown(&self) -> bool {
        self.profile_dot.get_visible()
    }

    /// What the footer says about the connection.
    pub fn state_text(&self) -> String {
        self.state.label().to_string()
    }

    /// The name at the top of the list.
    pub fn profile_name(&self) -> String {
        self.profile_label.label().to_string()
    }

    /// In a narrow window, puts the drawer away.
    /// Puts the keyboard in the chat list.
    pub fn focus_list(&self) {
        self.list.grab_focus();
    }

    pub fn close_drawer(&self) {
        if self.root.is_collapsed() {
            self.root.set_show_sidebar(false);
        }
    }
}

/// The menu of a chat in the side list: by "More", the right button, and the Menu key or Shift+F10.
fn wire_row_menus(app: &Rc<App>) {
    let list = &app.shell.list;
    let chat_at = |app: &App, index: i32| match app.shell.ids.borrow().get(index.max(0) as usize) {
        Some(Row::Chat(id)) => Some(id.clone()),
        _ => None,
    };
    let under = |app: &Rc<App>, row: &gtk::ListBoxRow, id: &str| {
        if let Some(b) = row.compute_bounds(&app.shell.list) {
            app.row_menu(id, f64::from(b.x() + 24.0), f64::from(b.y() + b.height()));
        }
    };
    let action = gio::SimpleAction::new("menu", Some(glib::VariantTy::STRING));
    let weak = Rc::downgrade(app);
    action.connect_activate(move |_, id| {
        let (Some(app), Some(id)) = (weak.upgrade(), id.and_then(|v| v.get::<String>())) else { return };
        let at = app.shell.ids.borrow().iter().position(|r| *r == Row::Chat(id.clone()));
        at.and_then(|i| app.shell.list.row_at_index(i as i32)).iter().for_each(|row| under(&app, row, &id));
    });
    let actions = gio::SimpleActionGroup::new();
    actions.add_action(&action);
    type Does = fn(&Rc<App>);
    let again: [(&str, Does); 2] = [("again", |app| app.retry_lists()), ("search", |app| app.search_for(app.shell.search.text().as_str()))];
    for (name, does) in again {
        let (action, weak) = (gio::SimpleAction::new(name, None), Rc::downgrade(app));
        action.connect_activate(move |_, _| weak.upgrade().iter().for_each(does));
        actions.add_action(&action);
    }
    list.insert_action_group("side", Some(&actions));
    let right = gtk::GestureClick::builder().button(gdk::BUTTON_SECONDARY).build();
    let weak = Rc::downgrade(app);
    right.connect_pressed(move |g, _, x, y| {
        let Some(app) = weak.upgrade() else { return };
        if let Some(id) = app.shell.list.row_at_y(y as i32).and_then(|r| chat_at(&app, r.index())) {
            g.set_state(gtk::EventSequenceState::Claimed);
            app.row_menu(&id, x, y);
        }
    });
    list.add_controller(right);
    let keys = gtk::EventControllerKey::new();
    let weak = Rc::downgrade(app);
    keys.connect_key_pressed(move |_, key, _, held| {
        let asked = key == gdk::Key::Menu || (key == gdk::Key::F10 && held.contains(gdk::ModifierType::SHIFT_MASK));
        let Some(app) = weak.upgrade().filter(|_| asked) else { return glib::Propagation::Proceed };
        let row = app.shell.list.focus_child().and_downcast::<gtk::ListBoxRow>();
        match row.and_then(|r| chat_at(&app, r.index()).map(|id| (r, id))) {
            Some((row, id)) => {
                under(&app, &row, &id);
                glib::Propagation::Stop
            }
            None => glib::Propagation::Proceed,
        }
    });
    list.add_controller(keys);
}

pub fn wire(app: &Rc<App>) {
    wire_row_menus(app);
    let shell = &app.shell;
    let app2 = app.clone();
    shell.redraw.replace(Some(Box::new(move || app2.show_chats())));
    let app2 = app.clone();
    shell.list.connect_row_activated(move |_, row| {
        // Meant for the row that stood there a moment ago.
        if app2.shell.moved.get().is_some_and(|at| at.elapsed() < super::home::SETTLE) {
            return;
        }
        let picked = app2.shell.ids.borrow().get(row.index().max(0) as usize).cloned();
        match picked {
            Some(Row::Files) => app2.show_files(),
            Some(Row::Brain) => app2.show_brain(),
            Some(Row::Controls) => app2.show_controls(),
            Some(Row::Inbox) => app2.show_inbox(),
            Some(Row::Chat(id)) => app2.open_chat(&id, true),
            Some(Row::Message(id, message)) => app2.open_chat_at(&id, None, message.as_deref()),
            Some(Row::Project(id)) => app2.open_project(&id),
            Some(Row::AllProjects) => app2.show_all_projects(false),
            Some(Row::NewProject) => app2.show_all_projects(true),
            _ => {}
        }
    });
    let app2 = app.clone();
    shell.profile_list.connect_row_activated(move |_, row| {
        let id = app2.shell.profile_ids.borrow().get(row.index().max(0) as usize).cloned();
        app2.shell.profile_button.popdown();
        if let Some(id) = id {
            app2.switch_profile(&id);
        }
    });
    let app2 = app.clone();
    shell.settings_button.connect_clicked(move |_| app2.open_settings());
    let app2 = app.clone();
    shell.search_button.connect_clicked(move |_| app2.toggle_search());
    let app2 = app.clone();
    shell.search.connect_search_changed(move |entry| app2.search_for(entry.text().as_str()));
    let app2 = app.clone();
    shell.search.connect_activate(move |_| {
        if let Some((id, message)) = app2.shell.first_result() {
            app2.open_chat_at(&id, None, message.as_deref());
        }
    });
    let app2 = app.clone();
    shell.search.connect_stop_search(move |_| app2.end_search());
    let app2 = app.clone();
    shell.pane.connect_model_picked(move |model| app2.pick_model(model));
    let app2 = app.clone();
    shell.pane.aside.connect_open_chat(move |id| app2.open_chat(id, true));
    let app2 = app.clone();
    shell.pane.connect_always(move |a| app2.always(a));
    let app2 = app.clone();
    shell.new_button.connect_clicked(move |_| app2.new_chat());
    let app2 = app.clone();
    shell.pane.menu_button.connect_clicked(move |_| app2.shell.root.set_show_sidebar(true));
    let app2 = app.clone();
    shell.project_page.menu_button.connect_clicked(move |_| app2.shell.root.set_show_sidebar(true));
    let app2 = app.clone();
    shell.all_projects.menu_button.connect_clicked(move |_| app2.shell.root.set_show_sidebar(true));
    let app2 = app.clone();
    shell.pane.project_open.connect_clicked(move |_| {
        let id = app2.shell.chat_work.project_id();
        if let Some(id) = id {
            app2.open_project(&id);
        }
    });
    let app2 = app.clone();
    shell.pane.project_stop.connect_clicked(move |b| {
        let id = app2.shell.chat_work.project_id();
        if let Some(id) = id {
            b.set_sensitive(false);
            app2.stop_ship(&id);
        }
    });
    shell.chat_work.bind(app);
    let app2 = Rc::downgrade(app);
    shell.chat_work.connect_diff(move |_| {
        if let Some(app) = app2.upgrade() {
            app.shell.draw_side();
        }
    });
    shell.project_page.work.bind(app);
    shell.all_projects.wire(app);
    shell.project_page.wire(app);
    shell.add_repo.wire(app);
    shell.make_project.wire(app);
    shell.agents.wire(app);
    shell.inbox.wire(app);
    shell.files.wire(app);
    shell.brain.wire(app);
    shell.controls.wire(app);
    let (offers, go) = (Rc::downgrade(app), Rc::downgrade(app));
    shell.pane.connect_connectors(move || offers.upgrade().is_some_and(|a| a.has_connectors()), move || go.upgrade().iter().for_each(|a| a.show_connectors()));
    let app2 = app.clone();
    shell.pane.make_button.connect_clicked(move |_| app2.open_make_project());
    let weak = Rc::downgrade(app);
    shell.project_page.work.connect_diff(move |_| {
        if let Some(app) = weak.upgrade() {
            app.shell.project_page.lay_out();
        }
    });
}
