//! The conversation: the transcript, one status line, the message box.
//!
//! It draws a [`ChatView`] and nothing more. Rows are kept by key, so a streaming answer only
//! rebuilds its own row and the rest of the page (and a text selection in it) stays put.

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::Rc;
use std::sync::Arc;
use std::time::Instant;

use adw::prelude::*;
use gtk::{gdk, glib};

use hearth_core::api::{self, ModelInfo, ModelRef};
use hearth_core::approval::Hold;
use hearth_core::chat::{Answer, Chat, ChatView, Outgoing, Source};
use hearth_core::connector::{self, Ask};
use hearth_core::draft::{self, Draft, Drafts};
use hearth_core::links;
use hearth_core::models::PickRow;
use hearth_core::rich_flow::timing::GLIDE_MS;
use hearth_core::transcript::{Approval, Block, ItemRef};
use hearth_core::work::{self, Now, Work};

use hearth_core::pictures::Picture;
use hearth_core::questions::Card;

use super::attach::{self, Tray};
use super::blocks;
use super::icons;
use super::picture;
use super::rich::COLUMN;
use super::rich_soft;
use super::scale::{self, scaled};
use super::steps::StepsView;
use super::work::WorkRow;

/// One row of the page.
#[derive(Clone, PartialEq)]
pub enum RowSpec {
    Item(ItemRef),
    Work(Work),
    Out(Outgoing),
    Queued(String),
    Approval(Approval),
    /// What an agent asked and waits for.
    Question(Card),
}

impl RowSpec {
    /// True when both are the same row (whatever it says now). Runs for every row on every
    /// draw, so it makes no strings.
    fn same_row(&self, other: &RowSpec) -> bool {
        match (self, other) {
            (RowSpec::Item(a), RowSpec::Item(b)) => a.key == b.key,
            (RowSpec::Work(a), RowSpec::Work(b)) => a.key == b.key,
            (RowSpec::Out(a), RowSpec::Out(b)) => a.id == b.id,
            (RowSpec::Queued(a), RowSpec::Queued(b)) => a == b,
            (RowSpec::Approval(a), RowSpec::Approval(b)) => a.id == b.id,
            (RowSpec::Question(a), RowSpec::Question(b)) => a.asked.q.id == b.asked.q.id,
            _ => false,
        }
    }
}

struct Row {
    spec: RowSpec,
    holder: gtk::Box,
    /// An answer's own widgets, so that new words change its last block and not all of it.
    answer: Option<super::rich_answer::AnswerRow>,
    /// The same for a run of work.
    work: Option<Rc<WorkRow>>,
}

/// The conversation as rows, oldest first: steps in a row are one.
fn page_rows(view: &ChatView) -> Vec<RowSpec> {
    let row = |r| match r {
        work::Row::Item(i) => RowSpec::Item(i),
        work::Row::Work(w) => RowSpec::Work(w),
    };
    work_rows(view).into_iter().map(row).collect()
}

fn work_rows(view: &ChatView) -> Vec<work::Row> {
    let now = Now { running: view.running, waiting: view.waiting_subagents > 0, saved: matches!(view.source, Source::SavedCopy { .. }) };
    work::rows(&view.items, now)
}

/// A point in the text of the page and how far from the top of the page it lies.
pub struct Place {
    label: glib::WeakRef<gtk::Widget>,
    /// How far down the label, as a part of its height.
    into: f32,
    at: f32,
}

/// What is read keeps its place in the window while earlier rows come above it.
struct Anchor {
    /// The rows and the room each took when last looked at.
    heights: Vec<(gtk::Box, i32)>,
    frames: u32,
}
const ANCHOR_FRAMES: u32 = 30;

/// How many of the newest rows a chat opens with, and how many more come each time the
/// person reaches the top. A long chat is not built whole to show its end.
const WINDOW: usize = 40;
const MORE: usize = 12;
/// Boxes of earlier rows inside each other, at most.
const DEEP: usize = 64;
/// This many new rows at once, and the page starts again at its end.
const TOO_MANY: usize = 200;
/// The frames a page has to lie still after a change of size.
const PLACE_STILL: u32 = 8;
/// How far from the top of the page a message lands that was gone to, and how long it is marked.
const LANDS_AT: f32 = 24.0;
const MARKED_FOR: std::time::Duration = std::time::Duration::from_millis(1600);
/// Earlier rows are added when the page is within this many pixels of its top: early enough that
/// a quick scroll does not reach it.
const NEAR_TOP: f64 = 2000.0;

/// Marks the steps that follow an answer: they stand as close to it as to what is next.
fn mark_steps(rows: &[Row]) {
    for (i, row) in rows.iter().enumerate() {
        let on = row.work.is_some() && i > 0 && rows[i - 1].answer.is_some();
        if on != row.holder.has_css_class("after-answer") {
            if on {
                row.holder.add_css_class("after-answer")
            } else {
                row.holder.remove_css_class("after-answer")
            }
        }
    }
}

/// Takes a row off the page, and the boxes around it that are empty then.
fn take_out(row: &gtk::Box) {
    let mut gone = row.clone();
    while let Some(b) = gone.parent().and_downcast::<gtk::Box>() {
        b.remove(&gone);
        if b.first_child().is_some() || !b.has_css_class(super::rich_pick::EARLIER) {
            return;
        }
        gone = b;
    }
}

/// "Always allow", or its Undo, for whoever talks to the server; `then` hears whether it worked.
pub struct Always {
    pub tool: Ask,
    pub allow: bool,
    pub then: Box<dyn Fn(bool)>,
}

type Connectors = (Box<dyn Fn() -> bool>, Rc<dyn Fn()>);

/// What the model picker knows besides the models.
#[derive(Clone, Debug, Default)]
pub struct Around {
    /// The providers' names, by id.
    pub names: HashMap<String, String>,
    /// The models used last in this profile.
    pub recent: Vec<String>,
    /// The profile's name, and what its new chats start with.
    pub profile: String,
    pub default: Option<ModelRef>,
    /// Its new chats run on Claude Code.
    pub claude: bool,
}

pub struct ChatPane {
    /// What the cards in the answers work with.
    pub rich: Rc<super::rich::Env>,
    /// The live cards of the open chat.
    pub live: super::chat_cards::Here,
    /// What is selected on the page.
    pub picks: Rc<super::rich_pick::Picks>,
    pub root: adw::ToolbarView,
    pub menu_button: gtk::Button,
    /// To the page of the project the chat is in.
    pub back_button: gtk::Button,
    /// "Make this a project", for a chat that can become one.
    pub make_button: gtk::Button,
    /// The open chat's project in one line; pressing it opens the project.
    /// The line above the message box while the chat's project ships.
    pub project_bar: gtk::Box,
    /// Its words: opens the project.
    pub project_open: gtk::Button,
    pub project_stop: gtk::Button,
    title: gtk::Label,
    pub title_button: gtk::MenuButton,
    title_arrow: gtk::Image,
    /// Find in chat: its bar takes the place of the title.
    pub find: super::find::Find,
    pub scroller: gtk::ScrolledWindow,
    page: gtk::Box,
    /// What an empty chat shows with a layout, in the place of the conversation.
    pub home: super::home::Home,
    /// Over the conversation: said of a chat that is empty on the server.
    pub no_messages: gtk::Label,
    /// Over the conversation: the parts the chat left when it changed engine.
    pub parts: super::handoff::PartsView,
    /// Called when the chat is found to be empty, or no longer.
    on_blank: super::Callback<()>,
    blank: Cell<bool>,
    /// See [`know_engine`](Self::know_engine).
    engine: RefCell<String>,
    /// The profile and `rev` of the layout in use, and the Undo of each "Layout changed" here.
    layout_now: RefCell<super::layouts::InUse>,
    on_page_change: super::Callback<String>,
    layout_cards: RefCell<Vec<(glib::WeakRef<gtk::Button>, hearth_core::layout::Change)>>,
    rows: RefCell<Vec<Row>>,
    status_row: gtk::Box,
    pub blocked: super::blocked::Blocked,
    status: gtk::Label,
    stop_button: gtk::Button,
    pub queue_row: super::queue_row::QueueRow,
    /// The seconds of a run are being counted.
    counting: Cell<bool>,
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
    /// The rows of the picker, as they stand there.
    listed: RefCell<Vec<PickRow>>,
    /// What else the picker needs to know: `Around`.
    around: RefCell<Around>,
    model_default: gtk::Button,
    pub model_logins: gtk::Button,
    /// Says why nothing can be picked while an answer is written.
    model_locked: gtk::Label,
    pub model_refresh: gtk::Button,
    /// Where a switch is going while the request is out.
    pending_model: RefCell<Option<ModelRef>>,
    /// What the picker last drew, so a stream of words does not rebuild it.
    picker_key: RefCell<String>,
    on_model: super::Callback<ModelInfo>,
    on_always: super::Callback<Always>,
    /// "Always allowed: send message", with Undo, until something else is said.
    allowed: RefCell<Option<Ask>>,
    /// Pictures picked for the next message, and the strip that shows them above the text.
    pending: RefCell<Vec<Picture>>,
    strip: gtk::Box,
    /// The files of the next message.
    pub tray: Rc<Tray>,
    pub redo: super::again::Redo,
    pub aside: super::aside::Aside,
    pub dictate: super::dictate::Dictate,
    pub slash: super::commands::Slash,
    /// How full the chat is, and what the plan says.
    pub meters: super::usage::Meters,
    /// The project of a new chat, over its box.
    pub pick: Rc<super::project_pick::ProjectPick>,
    /// The versions of the view that is being drawn: the rows ask for theirs.
    drawing: RefCell<Arc<hearth_core::again::Versions>>,
    /// The line that says which file the message waits for, while it is shown.
    held: RefCell<Option<String>>,
    on_connectors: RefCell<Option<Connectors>>,
    attach_button: gtk::Button,
    /// Pictures still being read and shrunk.
    preparing: Cell<u32>,
    chat: RefCell<Option<Chat>>,
    view: RefCell<Option<Arc<ChatView>>>,
    /// A line of our own (a failed "new chat", say), shown like the chat's notice.
    own_notice: RefCell<Option<String>>,
    seen_returned: Cell<u64>,
    /// How many of the oldest rows are not built (see `WINDOW`).
    hidden: Cell<usize>,
    /// How many rows a chat opens with: `WINDOW`, unless a measurement asks for another.
    window: Cell<usize>,
    /// The row that stays under the person's eyes while earlier ones are added above it.
    anchor: RefCell<Option<Anchor>>,
    /// The box with the earliest rows, and how deep it lies in others.
    earliest: RefCell<Option<(gtk::Box, usize)>>,
    /// How often the page was drawn, the time that took in all, and the longest one.
    pub draw_stats: Cell<(u32, std::time::Duration, std::time::Duration)>,
    /// The buttons of the questions on the page, and whether each takes presses now.
    approval_rows: RefCell<Vec<(glib::WeakRef<gtk::Box>, Hold)>>,
    /// What the agents of this chat asked, and who takes the answer.
    questions: RefCell<Vec<Card>>,
    on_question: super::Callback<(String, String)>,
    rows_look_queued: Cell<bool>,
    /// What is typed in the box of a question, by its id: a row drawn again keeps that too.
    answer_texts: RefCell<HashMap<String, String>>,
    /// The runs of work that are open.
    pub steps: Rc<StepsView>,
    seen_answers_failed: Cell<u64>,
    /// What is typed and picked for the chats that are not shown, by chat id. A draft belongs
    /// to its chat: switching away keeps it, coming back brings it back.
    drafts: RefCell<HashMap<String, Draft>>,
    /// The drafts on disk (none with a pretend server), and the server they are for.
    store: RefCell<Option<Drafts>>,
    server: RefCell<String>,
    /// Messages that came back into the box, with their ids.
    came_back: RefCell<Vec<(String, String)>>,
    save_queued: Cell<bool>,
    /// The chat id the box belongs to now. Empty when no chat is shown.
    draft_key: RefCell<String>,
    seen_retracted: Cell<u64>,
    /// True while the page follows the newest line.
    follow: Cell<bool>,
    earlier_queued: Cell<bool>,
    /// The way back to the end, there while the page does not follow it.
    latest_button: gtk::Button,
    follow_queued: Cell<bool>,
    gliding: Cell<bool>,
    /// Where the page has to stay while the size of the interface changes.
    place: RefCell<Option<Place>>,
    /// For how many frames it has stayed there.
    place_still: Cell<u32>,
    /// The message to go to, once it is here.
    aim: RefCell<Option<String>>,
    generation: Cell<u64>,
}

impl ChatPane {
    pub fn new() -> Rc<ChatPane> {
        let menu_button = icons::button("menu", "Chats");
        menu_button.set_visible(false);
        let title = gtk::Label::builder().ellipsize(gtk::pango::EllipsizeMode::End).single_line_mode(true).build();
        title.add_css_class("chat-title");
        // The name opens what can be done with the chat.
        let title_line = gtk::Box::builder().spacing(4).build();
        title_line.append(&title);
        let title_arrow = icons::image("chevron-down");
        title_arrow.add_css_class("pill-arrow");
        title_line.append(&title_arrow);
        let title_button = gtk::MenuButton::builder().child(&title_line).tooltip_text("Find, pin, rename or delete").valign(gtk::Align::Center).build();
        title_button.add_css_class("title-button");
        let (before, after) = (gtk::Box::builder().spacing(6).build(), gtk::Box::new(gtk::Orientation::Horizontal, 0));
        let find = super::find::Find::new(&title_button, [&before, &after]);
        let header = adw::HeaderBar::builder().title_widget(&find.root).build();
        header.pack_start(&before);
        before.append(&menu_button);
        let back_button = icons::button("back", "Back to the project");
        back_button.set_visible(false);
        before.append(&back_button);
        let make_button = icons::button("folder", "Make this a project");
        make_button.set_visible(false);
        header.pack_end(&after);
        after.append(&make_button);

        let page = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(14).margin_top(12).margin_bottom(18).margin_start(20).margin_end(20).build();
        page.set_valign(gtk::Align::Start);
        let parts = super::handoff::PartsView::new();
        page.append(&parts.root);
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).child(&page).build();
        super::rubber::band(&scroller);

        let status = gtk::Label::builder().xalign(0.0).hexpand(true).wrap(true).build();
        status.add_css_class("status");
        let stop_button = gtk::Button::builder().label("Stop").tooltip_text("Stop (Esc)").visible(false).build();
        stop_button.add_css_class("stop");
        let dismiss_button = gtk::Button::builder().label("OK").visible(false).build();
        dismiss_button.add_css_class("quiet");
        let status_row = gtk::Box::builder().spacing(8).visible(false).build();
        status_row.add_css_class("status-row");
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
                let down = icons::image("chevron-down");
                down.add_css_class("pill-arrow");
                row.append(&down);
            }
            row
        };
        let model_label = gtk::Label::builder().ellipsize(gtk::pango::EllipsizeMode::End).max_width_chars(22).build();
        let effort_label = gtk::Label::new(None);
        let model_search = gtk::SearchEntry::builder().placeholder_text("Search models").build();
        let model_list = gtk::ListBox::builder().selection_mode(gtk::SelectionMode::None).build();
        super::group::one_stop(&model_list);
        model_list.add_css_class("models");
        let model_scroll = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).propagate_natural_height(true).max_content_height(300).child(&model_list).build();
        let effort_title = gtk::Label::builder().label("Effort").xalign(0.0).margin_top(6).build();
        effort_title.add_css_class("section");
        let effort_row = gtk::Box::builder().spacing(6).build();
        let picker = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).width_request(300).build();
        model_search.set_hexpand(true);
        let model_refresh = icons::button("retry", "Read the models again");
        let model_top = gtk::Box::builder().spacing(4).build();
        model_top.append(&model_search);
        model_top.append(&model_refresh);
        let model_default = gtk::Button::builder().halign(gtk::Align::Start).visible(false).css_classes(["chip"]).build();
        picker.append(&model_top);
        let model_locked = gtk::Label::builder().label(hearth_core::parts::BUSY).xalign(0.0).wrap(true).visible(false).css_classes(["small", "dim"]).build();
        picker.append(&model_locked);
        picker.append(&model_scroll);
        picker.append(&model_default);
        let model_logins = gtk::Button::builder().label("Models and logins").halign(gtk::Align::Start).css_classes(["chip"]).build();
        picker.append(&effort_title);
        picker.append(&effort_row);
        picker.append(&model_logins);
        let popover = gtk::Popover::builder().child(&scaled(&picker)).has_arrow(false).position(gtk::PositionType::Top).build();
        popover.add_css_class("picker");
        let model_button = gtk::MenuButton::builder().child(&pill(&model_label, true)).popover(&popover).tooltip_text("Model and effort (Ctrl+M)").visible(false).build();
        model_button.add_css_class("tool");
        let effort_button = gtk::Button::builder().child(&pill(&effort_label, true)).tooltip_text("Effort").visible(false).build();
        effort_button.add_css_class("tool");
        let tools = gtk::Box::builder().spacing(2).build();
        let attach_button = gtk::Button::builder().child(&icons::image("plus")).tooltip_text("Add").build();
        attach_button.update_property(&[gtk::accessible::Property::Label("Add"), gtk::accessible::Property::HasPopup(true)]);
        attach_button.add_css_class("tool");
        attach_button.add_css_class("round");
        tools.append(&attach_button);
        tools.append(&model_button);
        tools.append(&effort_button);
        tools.append(&gtk::Box::builder().hexpand(true).build());
        let dictate = super::dictate::Dictate::new();
        let meters = super::usage::Meters::new();
        tools.append(&meters.ring);
        tools.append(&dictate.button);
        tools.append(&send_button);
        let composer = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(4).build();
        composer.add_css_class("composer");
        let strip = gtk::Box::builder().spacing(8).margin_start(8).margin_top(6).visible(false).build();
        composer.append(&strip);
        let tray = Tray::new();
        composer.append(&tray.root);
        composer.append(&overlay);
        composer.append(&dictate.said);
        composer.append(&dictate.level);
        composer.append(&tools);

        let bottom = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).margin_start(20).margin_end(20).margin_bottom(12).margin_top(4).build();
        let queue_row = super::queue_row::QueueRow::new();
        bottom.append(&queue_row.root);
        bottom.append(&status_row);
        let aside = super::aside::Aside::new();
        bottom.append(&aside.line);
        bottom.append(&meters.limit);
        let blocked = super::blocked::Blocked::new();
        bottom.append(&blocked.root);
        bottom.append(&dictate.row);
        bottom.append(&composer);
        let bottom_clamp = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(COLUMN + 40).tightening_threshold(COLUMN + 40).child(&bottom).build();

        // In a window too narrow for the project's work beside the chat: one line that opens it.
        let project_bar = gtk::Box::builder().visible(false).spacing(8).margin_start(20).margin_end(20).margin_top(4).build();
        let project_open = gtk::Button::builder().hexpand(true).tooltip_text("Open the project").build();
        project_open.add_css_class("project-bar");
        let project_stop = gtk::Button::builder().label("Stop").valign(gtk::Align::Center).build();
        project_stop.add_css_class("pill");
        project_bar.append(&project_open);
        project_bar.append(&project_stop);
        let bar_clamp = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(COLUMN + 40).tightening_threshold(COLUMN + 40).child(&project_bar).build();

        let body = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
        // Over the page, so that nothing moves when it comes and goes.
        let latest_button = gtk::Button::builder().label("Jump to latest").halign(gtk::Align::Center).valign(gtk::Align::End).margin_bottom(12).visible(false).build();
        latest_button.add_css_class("jump");
        let page_over = gtk::Overlay::builder().child(&scroller).build();
        page_over.add_overlay(&latest_button);
        let no_messages = gtk::Label::builder().label("No messages yet").halign(gtk::Align::Center).valign(gtk::Align::Center).can_target(false).visible(false).css_classes(["dim"]).build();
        page_over.add_overlay(&no_messages);
        // Home stands in the place of the page.
        scroller.bind_property("visible", &page_over, "visible").sync_create().build();
        body.append(&page_over);
        let home = super::home::Home::new();
        body.append(&home.root);
        body.append(&bar_clamp);
        let pick = super::project_pick::ProjectPick::new();
        body.append(&pick.root);
        body.append(&bottom_clamp);

        let root = adw::ToolbarView::new();
        root.add_top_bar(&header);
        root.set_content(Some(&body));

        let pane = Rc::new_cyclic(|me: &std::rc::Weak<ChatPane>| ChatPane {
            picks: super::rich_pick::Picks::new(
                &page,
                &scroller,
                {
                    let me = me.clone();
                    Box::new(move |row| me.upgrade()?.message_of(row))
                },
                {
                    let me = me.clone();
                    Box::new(move |row| me.upgrade().map(|me| me.acts_on(row)).unwrap_or_default())
                },
            ),
            rich: super::rich::Env::new(),
            root,
            menu_button,
            back_button,
            make_button,
            project_bar,
            project_open,
            project_stop,
            title,
            title_button,
            title_arrow,
            find,
            scroller,
            parts,
            home,
            no_messages,
            on_blank: super::Callback::default(),
            blank: Cell::new(false),
            engine: RefCell::default(),
            layout_now: RefCell::default(),
            on_page_change: super::Callback::default(),
            layout_cards: RefCell::default(),
            page,
            rows: RefCell::new(Vec::new()),
            status_row,
            blocked,
            status,
            stop_button,
            queue_row,
            counting: Cell::new(false),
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
            around: RefCell::default(),
            model_default,
            model_logins,
            model_locked,
            model_refresh,
            pending_model: RefCell::new(None),
            picker_key: RefCell::new(String::new()),
            on_model: RefCell::new(None),
            on_always: RefCell::new(None),
            allowed: RefCell::new(None),
            pending: RefCell::new(Vec::new()),
            strip,
            tray,
            redo: Default::default(),
            aside,
            dictate,
            slash: super::commands::Slash::new(),
            meters,
            pick,
            drawing: RefCell::default(),
            held: RefCell::default(),
            on_connectors: RefCell::default(),
            attach_button,
            preparing: Cell::new(0),
            chat: RefCell::new(None),
            view: RefCell::new(None),
            own_notice: RefCell::new(None),
            seen_returned: Cell::new(0),
            hidden: Cell::new(0),
            window: Cell::new(WINDOW),
            anchor: RefCell::default(),
            earliest: RefCell::default(),
            draw_stats: Cell::new((0, std::time::Duration::ZERO, std::time::Duration::ZERO)),
            approval_rows: RefCell::new(Vec::new()),
            questions: RefCell::default(),
            on_question: RefCell::default(),
            rows_look_queued: Cell::new(false),
            answer_texts: RefCell::new(HashMap::new()),
            steps: StepsView::new(),
            seen_answers_failed: Cell::new(0),
            drafts: RefCell::new(HashMap::new()),
            store: RefCell::new(None),
            server: RefCell::new(String::new()),
            came_back: RefCell::new(Vec::new()),
            save_queued: Cell::new(false),
            draft_key: RefCell::new(String::new()),
            seen_retracted: Cell::new(0),
            live: Default::default(),
            follow: Cell::new(true),
            earlier_queued: Cell::default(),
            latest_button: latest_button.clone(),
            follow_queued: Cell::new(false),
            gliding: Cell::new(false),
            place: RefCell::new(None),
            place_still: Cell::new(0),
            aim: RefCell::default(),
            generation: Cell::new(0),
        });
        pane.composer.set_visible(false);
        pane.steps.wire(&pane);
        super::find::Find::wire(&pane);

        // The box: Enter sends, Shift+Enter is a new line.
        let keys = gtk::EventControllerKey::new();
        keys.set_propagation_phase(gtk::PropagationPhase::Capture);
        let weak = Rc::downgrade(&pane);
        keys.connect_key_pressed(move |_, key, _, mods| {
            if weak.upgrade().is_some_and(|p| p.slash.key(&p, key)) {
                return glib::Propagation::Stop;
            }
            let enter = matches!(key, gdk::Key::Return | gdk::Key::KP_Enter | gdk::Key::ISO_Enter);
            if enter && !mods.contains(gdk::ModifierType::SHIFT_MASK) {
                if let Some(pane) = weak.upgrade() {
                    pane.send();
                }
                return glib::Propagation::Stop;
            }
            // Ctrl+V with a picture (or picture files) on the clipboard attaches it; text pastes as usual.
            let paste = matches!(key, gdk::Key::v | gdk::Key::V) && mods.contains(gdk::ModifierType::CONTROL_MASK);
            if paste {
                if let Some(pane) = weak.upgrade() {
                    if pane.paste_pictures() {
                        return glib::Propagation::Stop;
                    }
                }
            }
            glib::Propagation::Proceed
        });
        pane.input.add_controller(keys);

        // Files dropped anywhere on the conversation.
        let drop = gtk::DropTarget::new(gdk::FileList::static_type(), gdk::DragAction::COPY);
        let weak = Rc::downgrade(&pane);
        drop.connect_drop(move |_, value, _, _| {
            let (Some(pane), Ok(files)) = (weak.upgrade(), value.get::<gdk::FileList>()) else { return false };
            pane.add_files(&files)
        });
        // While something is held over the chat, the box says that it takes it.
        let weak = Rc::downgrade(&pane);
        drop.connect_current_drop_notify(move |drop| {
            let Some(pane) = weak.upgrade().filter(|p| p.chat.borrow().is_some()) else { return };
            let Some(composer) = pane.tray.root.parent() else { return };
            if drop.current_drop().is_some() {
                composer.add_css_class("dropping");
            } else {
                composer.remove_css_class("dropping");
            }
        });
        pane.root.add_controller(drop);

        let weak = Rc::downgrade(&pane);
        pane.input.buffer().connect_changed(move |buffer| {
            let empty = buffer.char_count() == 0;
            placeholder.set_visible(empty);
            if let Some(pane) = weak.upgrade() {
                pane.update_send();
                pane.slash.typed(&pane);
                pane.keep_soon();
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
        pane.blocked.pick.connect_clicked(move |_| {
            if let Some(pane) = weak.upgrade() {
                pane.open_picker();
            }
        });
        let weak = Rc::downgrade(&pane);
        pane.dismiss_button.connect_clicked(move |_| {
            if let Some(pane) = weak.upgrade() {
                let undo = if pane.notice().is_none() { pane.allowed.take() } else { None };
                if let Some(tool) = undo {
                    pane.undo_always(tool);
                    return pane.draw_status();
                }
                pane.own_notice.replace(None);
                if let Some(chat) = pane.chat.borrow().as_ref() {
                    chat.dismiss_notice();
                }
                pane.draw_status();
            }
        });

        let weak = Rc::downgrade(&pane);
        pane.attach_button.connect_clicked(move |_| {
            if let Some(pane) = weak.upgrade() {
                pane.open_add();
            }
        });
        pane.aside.wire(&pane);
        pane.queue_row.wire(&pane);
        pane.meters.wire(&pane);
        let (weak, away) = (Rc::downgrade(&pane), Rc::downgrade(&pane));
        pane.tray.wire(
            move || {
                if let Some(pane) = weak.upgrade() {
                    // The file it waited for is there, or gone: the line has had its say.
                    let said = pane.held.borrow().clone();
                    if said.is_some() && pane.tray.holds_up() != said && *pane.own_notice.borrow() == said {
                        pane.held.replace(None);
                        pane.own_notice.replace(None);
                        pane.draw_status();
                    }
                    pane.update_send();
                    pane.redo.mark(&pane);
                    pane.keep_soon();
                }
            },
            move |f| {
                if let Some(pane) = away.upgrade() {
                    pane.file_went_on(f);
                }
            },
        );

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
            let picked = pane.listed.borrow().get(row.index().max(0) as usize).and_then(PickRow::model).cloned();
            if let Some(model) = picked {
                pane.model_button.popdown();
                if let Some(f) = pane.on_model.borrow().as_ref() {
                    f(model);
                }
            }
        });

        let weak = Rc::downgrade(&pane);
        pane.latest_button.connect_clicked(move |_| {
            let Some(pane) = weak.upgrade() else { return };
            // Before the button goes, and the keyboard with it.
            pane.input.grab_focus();
            pane.to_the_end();
            pane.to_end();
        });
        // Follow the newest line unless the person moved up. Only a move UP to somewhere above the
        // end lets go: the page growing, or the space for it shrinking, never moves the value up.
        let adj = pane.scroller.vadjustment();
        let weak = Rc::downgrade(&pane);
        let last = Cell::new(0.0f64);
        adj.connect_value_changed(move |a| {
            let Some(pane) = weak.upgrade() else { return };
            pane.find.paint_soon(&pane);
            // The size of the interface is changing: these moves are not the person's.
            if pane.place.borrow().is_some() {
                last.set(a.value());
                return;
            }
            let at_end = a.value() + a.page_size() >= a.upper() - 48.0;
            if at_end && a.value() > last.get() + 0.5 {
                pane.find.let_go();
            }
            if at_end {
                pane.set_follow(true);
            } else if a.value() < last.get() - 0.5 {
                pane.set_follow(false);
            }
            last.set(a.value());
            pane.look_at_rows_soon();
            if a.value() < NEAR_TOP && !at_end {
                pane.show_earlier_soon();
            }
        });
        let weak = Rc::downgrade(&pane);
        adj.connect_changed(move |a| {
            let Some(pane) = weak.upgrade() else { return };
            pane.look_at_rows_soon();
            // The first rows are few: short ones in a tall window leave nothing to scroll.
            if pane.hidden.get() > 0 && a.page_size() > 1.0 && a.upper() < a.page_size() * 2.0 {
                pane.show_earlier_soon();
            }
            if pane.place.borrow().is_some() {
                let weak = Rc::downgrade(&pane);
                glib::idle_add_local_once(move || {
                    if let Some(pane) = weak.upgrade() {
                        let _ = pane.back_to_place();
                    }
                });
                return;
            }
            // Not from inside this signal: it fires in the middle of a layout pass, where the move
            // would be recorded but never drawn. Right after the pass instead, once.
            if pane.follow.get() && !pane.follow_queued.replace(true) {
                let weak = Rc::downgrade(&pane);
                glib::idle_add_local_once(move || {
                    if let Some(pane) = weak.upgrade() {
                        pane.follow_queued.set(false);
                        if pane.follow.get() {
                            pane.to_end();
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
        self.dictate.leave(self);
        let b = self.input.buffer();
        b.set_text(text);
        b.place_cursor(&b.end_iter());
    }

    /// The open chat is known to have nothing in it.
    pub fn is_blank(&self) -> bool {
        let nothing = |v: &ChatView| matches!(v.source, Source::Server) && !v.running && v.items.is_empty() && v.outbox.is_empty() && v.queued_elsewhere.is_empty() && v.approvals.is_empty();
        self.view.borrow().as_ref().is_some_and(|v| nothing(v)) && !self.parts.any() && self.questions.borrow().is_empty()
    }

    pub(super) fn note_blank(&self) {
        let blank = self.is_blank();
        if self.blank.replace(blank) != blank {
            self.on_blank.borrow().iter().for_each(|f| f(()));
        }
    }

    pub fn connect_blank(&self, f: impl Fn(()) + 'static) {
        self.on_blank.replace(Some(Box::new(f)));
    }

    /// Puts `prompt` in the box, to be sent or changed. What was typed stays, above it; one of
    /// `others` that was put there before goes.
    pub fn offer(&self, prompt: &str, others: &[String]) {
        let typed = self.text();
        let typed = typed.trim_end();
        if typed.is_empty() || others.iter().any(|o| o == typed) {
            self.set_text(prompt);
        } else {
            self.set_text(&format!("{typed}\n{prompt}"));
        }
        self.focus();
    }

    /// What is in use, for the Undo of what was changed in this chat.
    pub fn set_layout_now(&self, now: super::layouts::InUse) {
        if *self.layout_now.borrow() == now {
            return;
        }
        self.layout_cards.borrow_mut().retain(|(undo, change)| undo.upgrade().map(|b| b.set_visible(super::layouts::can_undo(change, &now))).is_some());
        self.layout_now.replace(now);
    }

    pub(super) fn layout_card(&self, change: &hearth_core::layout::Change) -> gtk::Widget {
        let (card, undo) = super::layouts::change_card(change, &self.layout_now.borrow());
        self.layout_cards.borrow_mut().push((undo.downgrade(), change.clone()));
        if let Some(project) = &change.project {
            self.on_page_change.borrow().iter().for_each(|f| f(project.clone()));
        }
        card
    }

    /// `f` hears of each project whose page was changed in the chat on screen.
    pub fn connect_page_change(&self, f: impl Fn(String) + 'static) {
        self.on_page_change.replace(Some(Box::new(f)));
    }

    /// The projects whose pages were changed in this chat.
    pub fn changed_pages(&self) -> Vec<String> {
        let cards = self.layout_cards.borrow();
        cards.iter().filter(|(undo, _)| undo.upgrade().is_some()).filter_map(|(_, c)| c.project.clone()).collect()
    }

    pub fn focus(&self) {
        self.input.grab_focus();
    }

    /// The line while the chat's project ships (its name, the step, whether Stop was pressed), or none.
    pub fn set_project_bar(&self, line: Option<(&str, &str, bool)>) {
        self.project_bar.set_visible(line.is_some());
        if let Some((name, state, stopping)) = line {
            let row = gtk::Box::builder().spacing(8).build();
            let name = gtk::Label::builder().label(name).ellipsize(gtk::pango::EllipsizeMode::End).build();
            name.add_css_class("strong");
            row.append(&name);
            let state = gtk::Label::builder().label(state).xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::End).build();
            state.add_css_class("dim");
            row.append(&state);
            self.project_open.set_child(Some(&row));
            self.project_stop.set_label(if stopping { "Stopping" } else { "Stop" });
            self.project_stop.set_sensitive(!stopping);
        }
    }

    /// Whether the open chat has a menu: an empty one has none, and its name is only a name.
    pub fn set_title_menu(&self, on: bool) {
        self.title_arrow.set_visible(on);
        self.title_button.set_can_target(on);
        self.title_button.set_can_focus(on);
        self.title_button.set_has_tooltip(on);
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

    /// The size of the interface is about to change: keeps the line at the top of the page where
    /// it is, however the text wraps then. A page at its end stays at its end by itself.
    pub fn hold_place(self: &Rc<Self>) {
        if self.follow.get() {
            return;
        }
        if self.place.borrow().is_some() {
            return self.place_still.set(0);
        }
        if let Some(place) = self.top_line() {
            self.keep_at(place);
        }
    }

    /// Keeps `place` where it says until the page has been still for some frames.
    fn keep_at(self: &Rc<Self>, place: Place) {
        self.place_still.set(0);
        if self.place.replace(Some(place)).is_some() {
            return;
        }
        // Let go once the new layout is there and has been still for some frames. While Settings
        // is open the page is not laid out, so nothing counts until it is back.
        let weak = Rc::downgrade(self);
        self.root.add_tick_callback(move |_, _| {
            let Some(pane) = weak.upgrade() else { return glib::ControlFlow::Break };
            if !pane.scroller.is_mapped() {
                return glib::ControlFlow::Continue;
            }
            let off = pane.place.borrow().as_ref().and_then(|p| pane.strayed(p));
            match off {
                None => {
                    pane.place.take();
                    return glib::ControlFlow::Break;
                }
                Some(off) if off.abs() >= 1.0 => {
                    // At an end of the page it goes no further.
                    let still = if pane.back_to_place() { 0 } else { pane.place_still.get() + 1 };
                    pane.place_still.set(still);
                }
                Some(_) => pane.place_still.set(pane.place_still.get() + 1),
            }
            if pane.place_still.get() >= PLACE_STILL {
                pane.place.take();
                let a = pane.scroller.vadjustment();
                pane.set_follow(a.value() + a.page_size() >= a.upper() - 48.0);
                return glib::ControlFlow::Break;
            }
            glib::ControlFlow::Continue
        });
    }

    /// The text at the top of the page: its label, how far into it the top is, and how far
    /// from the top of the page that point lies.
    pub fn top_line(&self) -> Option<Place> {
        let x = f64::from(self.scroller.width()) / 2.0;
        (0..self.scroller.height()).step_by(6).find_map(|y| {
            // The answer's text starts at the left and may be short: look there too.
            let label = [x, x / 2.0].into_iter().find_map(|x| self.scroller.pick(x, f64::from(y), gtk::PickFlags::INSENSITIVE).filter(|w| w.is::<gtk::Label>()))?;
            let top = label.compute_point(&self.scroller, &gtk::graphene::Point::new(0.0, 0.0))?;
            let into = (y as f32 - top.y()) / (label.height().max(1) as f32);
            Some(Place { label: label.downgrade(), into, at: y as f32 })
        })
    }

    /// True while the page is still being laid out for a new size (dev walk).
    pub fn holds_place(&self) -> bool {
        self.place.borrow().is_some()
    }

    /// How far a place now lies from where it was. `None` when its text is gone.
    pub fn strayed(&self, place: &Place) -> Option<f32> {
        let label = place.label.upgrade()?;
        let point = gtk::graphene::Point::new(0.0, place.into * label.height() as f32);
        Some(label.compute_point(&self.scroller, &point)?.y() - place.at)
    }

    /// True when the page moved.
    fn back_to_place(&self) -> bool {
        let off = self.place.borrow().as_ref().and_then(|p| self.strayed(p));
        let a = self.scroller.vadjustment();
        let was = a.value();
        if let Some(off) = off {
            a.set_value(was + f64::from(off));
        }
        (a.value() - was).abs() >= 0.5
    }

    // ---- for Find in chat ----

    /// The rows that can be searched, oldest first, also those that are not built.
    pub fn all_rows(&self) -> Vec<RowSpec> {
        let Some(view) = self.view.borrow().clone() else { return Vec::new() };
        let mut all = page_rows(&view);
        all.extend(view.outbox.iter().cloned().map(RowSpec::Out));
        all.extend(view.queued_elsewhere.iter().cloned().map(RowSpec::Queued));
        all
    }

    /// The rows that are built.
    pub fn built_rows(&self) -> Vec<(RowSpec, gtk::Box)> {
        self.rows.borrow().iter().map(|r| (r.spec.clone(), r.holder.clone())).collect()
    }

    /// Builds the row number `at` of [`Self::all_rows`]. What is read then stays no longer.
    pub fn build_row(self: &Rc<Self>, at: usize) {
        if at < self.hidden.get() {
            self.build_from(at.saturating_sub(MORE));
            self.anchor.take();
        }
    }

    /// The widget of the block number `n` of an answer.
    pub fn block_at(&self, holder: &gtk::Box, n: usize) -> Option<gtk::Widget> {
        self.rows.borrow().iter().find(|r| r.holder == *holder)?.answer.as_ref()?.block(n)
    }

    /// Puts the point `into` (a part of the height) of `w` at `at` from the top of the page.
    pub fn bring(self: &Rc<Self>, w: &gtk::Widget, into: f32, at: f32) {
        self.keep_at(Place { label: w.downgrade(), into, at });
    }

    /// The page stays where it is, whatever comes at its end.
    pub fn stay(&self) {
        self.follow.set(false);
        self.latest_button.set_visible(!self.is_at_end());
    }

    pub fn is_at_end(&self) -> bool {
        let a = self.scroller.vadjustment();
        a.value() + a.page_size() >= a.upper() - 48.0
    }

    /// The page goes along with its end again, when that is what is seen.
    pub fn follow_again(&self) {
        self.set_follow(self.is_at_end());
    }

    /// Goes to a message of the chat that was just opened, now or when the chat is here, and
    /// marks it for a moment. One that is not in it changes nothing.
    pub fn go_to(self: &Rc<Self>, message: &str) {
        self.aim.replace(Some(message.to_owned()));
        self.take_aim();
    }

    fn take_aim(self: &Rc<Self>) {
        let (Some(want), Some(view)) = (self.aim.borrow().clone(), self.view.borrow().clone()) else { return };
        let (at, steps) = match links::place(&want, &work_rows(&view), &view.versions) {
            Some(links::Place::Row(at)) => (at, false),
            Some(links::Place::Step(at)) => (at, true),
            Some(links::Place::Older { message, n }) => {
                self.aim.take();
                return super::again::older(self, &message, Some(n));
            }
            None => {
                // All of it is here and the message is not: nothing jumps later.
                if view.source == Source::Server {
                    self.aim.take();
                }
                return;
            }
        };
        self.aim.take();
        if at < self.hidden.get() {
            self.build_from(at.saturating_sub(MORE));
            // The message is what stays in its place, not what was on the page.
            self.anchor.take();
        }
        let row = self.rows.borrow().get(at.wrapping_sub(self.hidden.get())).map(|r| (r.holder.clone(), r.work.clone()));
        let Some((holder, work)) = row else { return };
        self.set_follow(false);
        self.keep_at(Place { label: holder.upcast_ref::<gtk::Widget>().downgrade(), into: 0.0, at: LANDS_AT });
        match work.filter(|_| steps) {
            Some(work) => self.steps.open(&work.work()),
            None => {
                holder.add_css_class("found");
                glib::timeout_add_local_once(MARKED_FOR, move || holder.remove_css_class("found"));
            }
        }
    }

    /// Closes the model popover (dev walk).
    pub fn close_picker(&self) {
        self.model_button.popdown();
    }

    /// Where the page is scrolled: (value, page size, upper).
    pub fn scroll_position(&self) -> (f64, f64, f64) {
        let a = self.scroller.vadjustment();
        (a.value(), a.page_size(), a.upper())
    }

    pub fn show_notice(&self, text: &str) {
        self.held.replace(None);
        self.own_notice.replace(Some(text.to_owned()));
        self.draw_status();
    }

    pub fn composer(&self) -> &gtk::Box {
        &self.composer
    }

    /// What was said here last has had its say.
    pub fn clear_notice(&self) {
        self.own_notice.replace(None);
        self.with_chat(|c| c.dismiss_notice());
        self.draw_status();
    }

    /// `/compact`: shrinks the chat, keeping what `keep` says.
    pub fn compact(&self, keep: &str) {
        if self.view.borrow().as_ref().is_some_and(|v| v.source == Source::Server && v.items.is_empty()) {
            return self.show_notice("Nothing to compact yet");
        }
        self.with_chat(|c| c.compact(keep));
    }

    /// The model `/model <words>` means.
    pub fn model_named(&self, words: &str) -> Option<ModelInfo> {
        hearth_core::commands::model_named(words, &self.models.borrow(), self.on_claude(), !self.engine.borrow().is_empty())
    }

    /// `/effort <words>`.
    pub fn effort_named(&self, words: &str) {
        let levels = self.shown_model().filter(|_| !self.own_answers()).and_then(|c| self.models.borrow().iter().find(|m| m.model_ref().same(&c)).map(|m| m.thinking_levels.clone())).unwrap_or_default();
        if levels.is_empty() {
            return self.show_notice("This model has no effort to set");
        }
        match hearth_core::commands::effort_named(words, &levels) {
            Ok(level) => self.with_chat(|c| c.set_effort(&level)),
            Err(why) => self.show_notice(&why),
        }
    }

    /// Takes back what [`show_notice`](Self::show_notice) said, if it still says that.
    pub fn drop_notice(&self, text: &str) {
        if self.own_notice.borrow().as_deref() == Some(text) {
            self.own_notice.replace(None);
            self.draw_status();
        }
    }

    /// Where drafts are kept from here on: those of `server`, on disk when there is a `store`.
    /// Nothing is ever forgotten because a connection ended: a chat opened again has its draft.
    pub fn set_store(&self, server: &str, store: Option<Drafts>) {
        if *self.server.borrow() != server {
            self.server.replace(server.to_owned());
            self.drafts.borrow_mut().clear();
        }
        self.store.replace(store);
    }

    /// The draft kept for a chat that is not shown: its words and how many pictures.
    pub fn draft_of(&self, chat_id: &str) -> Option<(String, usize)> {
        self.drafts.borrow().get(chat_id).map(|d| (d.text.clone(), d.pictures.len()))
    }

    /// What is in the box now.
    pub fn in_box(&self) -> Draft {
        let text = self.text();
        // A message that came back is one of ours only while its words are in the box.
        let came_back = self.came_back.borrow().iter().filter(|(words, _)| text.contains(words.as_str())).cloned().collect();
        Draft { text, pictures: self.pending.borrow().clone(), files: self.tray.files(), came_back }
    }

    /// The box changed: it is written to disk in a moment, once for a burst of keys.
    fn keep_soon(self: &Rc<Self>) {
        if self.store.borrow().is_none() || self.save_queued.replace(true) {
            return;
        }
        let weak = Rc::downgrade(self);
        glib::timeout_add_local_once(std::time::Duration::from_millis(400), move || {
            if let Some(pane) = weak.upgrade() {
                pane.save_queued.set(false);
                pane.keep_now(false);
            }
        });
    }

    /// Writes the box to disk. With `wait` it is there when this returns.
    pub fn keep_now(&self, wait: bool) {
        let key = self.draft_key.borrow();
        if let Some(store) = self.store.borrow().as_ref() {
            if !key.is_empty() {
                store.save(&key, self.in_box());
            }
            if wait {
                store.sync();
            }
        }
    }

    /// The draft of a chat that is not shown, from this run or from disk.
    fn take_draft(&self, chat_id: &str) -> Draft {
        let held = self.drafts.borrow_mut().remove(chat_id);
        held.or_else(|| self.store.borrow().as_ref().filter(|_| !chat_id.is_empty()).map(|s| s.load(chat_id))).unwrap_or_default()
    }

    /// Keeps the draft of a chat that is not shown.
    fn put_draft(&self, chat_id: String, draft: Draft) {
        if let Some(store) = self.store.borrow().as_ref() {
            store.save(&chat_id, draft.clone());
        }
        if !draft.is_empty() {
            self.drafts.borrow_mut().insert(chat_id, draft);
        }
    }

    /// The chat the box belongs to. Empty when none is shown.
    pub fn chat_id(&self) -> String {
        self.draft_key.borrow().clone()
    }

    /// Changes the words in the box of a chat, whether it is shown or not.
    pub fn change_draft(&self, chat_id: &str, change: impl Fn(&str) -> String) {
        if chat_id.is_empty() {
            return;
        }
        // Its box may have gone to another chat since.
        let went = self.pick.carried.borrow().clone();
        let chat_id = if went.0 == chat_id { &went.1 } else { chat_id };
        if *self.draft_key.borrow() == chat_id {
            let (was, now) = (self.text(), change(&self.text()));
            if was != now {
                self.set_text(&now);
            }
            return;
        }
        let mut draft = self.take_draft(chat_id);
        draft.text = change(&draft.text);
        self.put_draft(chat_id.to_owned(), draft);
    }

    /// What is in the box goes to the chat `id`, which opens next in this one's place. Files belong
    /// to the profile until they are sent, so they go along.
    pub fn carry_box_to(self: &Rc<Self>, id: &str) {
        // The words that were spoken so far go along, and so do the last ones and what waits.
        self.dictate.leave(self);
        let all = self.in_box();
        let from = self.draft_key.borrow().clone();
        if let Some(r) = self.dictate.recordings() {
            r.move_to(&from, id);
        }
        self.pick.carried.replace((from, id.to_owned()));
        self.pending.take();
        self.tray.show(Vec::new());
        self.set_text("");
        self.put_draft(id.to_owned(), all);
    }

    /// Why the box cannot go to another chat now.
    pub fn cannot_move(&self) -> Option<&'static str> {
        if self.preparing.get() > 0 || self.tray.files().iter().any(|f| f.going()) {
            return Some("A file is on its way. Choose the project in a moment.");
        }
        self.pending_model.borrow().is_some().then_some("The chat is changing its model. Choose the project in a moment.")
    }

    /// Shows `chat` (closing the one before), or nothing. `chat_id` names the chat whose draft
    /// the box holds from here on; what was in the box stays with the chat that is left.
    pub fn set_chat(self: &Rc<Self>, chat: Option<Chat>, title: &str, chat_id: &str) {
        let generation = self.generation.get() + 1;
        self.generation.set(generation);
        let left = self.draft_key.replace(chat_id.to_owned());
        self.dictate.leave(self);
        if left != chat_id {
            super::aloud::get().stop();
            // What is open beside a chat belongs to it.
            super::panel::get().iter().for_each(|p| p.close_all());
        }
        if !left.is_empty() {
            self.put_draft(left, self.in_box());
        }
        let kept = self.take_draft(chat_id);
        if let Some(old) = self.chat.borrow_mut().take() {
            old.close();
        }
        self.find.end(self);
        self.clear_rows();
        self.parts.clear();
        self.aim.take();
        self.place.take();
        self.view.replace(None);
        self.engine.take();
        self.note_blank();
        self.own_notice.replace(None);
        self.allowed.replace(None);
        self.queue_row.forget();
        self.seen_returned.set(0);
        self.seen_answers_failed.set(0);
        self.approval_rows.borrow_mut().clear();
        self.questions.borrow_mut().clear();
        self.seen_retracted.set(0);
        self.models.replace(Vec::new());
        self.pending.replace(kept.pictures);
        self.tray.show(kept.files);
        self.draw_strip();
        self.pending_model.replace(None);
        self.model_button.popdown();
        self.draw_picker();
        self.set_follow(true);
        self.set_text(&kept.text);
        self.set_title(title);
        self.composer.set_visible(chat.is_some());
        self.draw_status();
        self.dictate.know(self);
        self.meters.draw(self);
        self.came_back.replace(kept.came_back);
        let Some(chat) = chat else { return };
        for (words, id) in self.came_back.borrow().iter() {
            chat.came_back(words, id);
        }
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

    /// What gives an answer to a question: its id and the answer's words.
    pub fn connect_question(&self, f: impl Fn(String, String) + 'static) {
        self.on_question.replace(Some(Box::new(move |(id, label)| f(id, label))));
    }

    /// An answer was pressed. The keyboard goes to the message box: the buttons go away.
    pub fn answer_question(&self, id: &str, label: &str) {
        self.focus();
        if let Some(f) = self.on_question.borrow().as_ref() {
            f((id.to_owned(), label.to_owned()));
        }
    }

    /// The questions of the open chat, under what was said in it.
    pub fn set_questions(self: &Rc<Self>, cards: Vec<Card>) {
        if *self.questions.borrow() == cards {
            return;
        }
        self.questions.replace(cards);
        let view = self.view.borrow().clone();
        if let Some(view) = view {
            self.draw(view);
        }
    }

    /// What tells the server that a connector's tool may always run, or not any more.
    pub fn connect_always(&self, f: impl Fn(Always) + 'static) {
        self.on_always.replace(Some(Box::new(f)));
    }

    /// Tells the server first, then answers. When the first fails nothing is answered.
    pub fn always_allow(self: &Rc<Self>, row: &gtk::Box, id: &str, tool: &Ask) {
        self.approval_answered(row);
        let (weak, generation, row, id, asked) = (Rc::downgrade(self), self.generation.get(), row.downgrade(), id.to_owned(), tool.clone());
        let then = Box::new(move |ok: bool| {
            // Another chat is open by now: its question stays, and can be answered there.
            let Some(pane) = weak.upgrade().filter(|p| p.generation.get() == generation) else { return };
            if ok {
                pane.with_chat(|chat| chat.answer(&id, Answer::Confirm(true)));
                pane.own_notice.replace(None);
                pane.allowed.replace(Some(asked.clone()));
                let (weak, asked) = (weak.clone(), asked.clone());
                glib::timeout_add_local_once(hearth_core::inbox::HOLD, move || {
                    let Some(pane) = weak.upgrade() else { return };
                    let ours = pane.allowed.borrow().as_ref() == Some(&asked);
                    if ours {
                        pane.allowed.replace(None);
                        pane.draw_status();
                    }
                });
                return pane.draw_status();
            }
            for (r, hold) in pane.approval_rows.borrow_mut().iter_mut() {
                if r.upgrade().is_some() && r.upgrade() == row.upgrade() {
                    hold.failed();
                }
            }
            pane.wake_rows();
            pane.show_notice(connector::NOT_ALWAYS);
        });
        self.tell_always(Always { tool: tool.clone(), allow: true, then });
    }

    fn undo_always(self: &Rc<Self>, tool: Ask) {
        let weak = Rc::downgrade(self);
        let then = Box::new(move |ok: bool| {
            if let (false, Some(pane)) = (ok, weak.upgrade()) {
                pane.show_notice(connector::STILL_ALWAYS);
            }
        });
        self.tell_always(Always { tool, allow: false, then });
    }

    fn tell_always(&self, always: Always) {
        if let Some(f) = self.on_always.borrow().as_ref() {
            f(always);
        }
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

    /// Which engine runs the chat, on a server where a Claude Code chat can answer with other
    /// models; empty on any other.
    pub fn know_engine(&self, engine: &str) {
        self.engine.replace(engine.to_owned());
        self.with_chat(|c| c.know_engine(engine));
    }

    /// The chat runs on Claude Code, whichever model answers in it.
    pub fn on_claude(&self) -> bool {
        hearth_core::own_models::on_claude(&self.engine.borrow(), self.shown_model().as_ref())
    }

    /// A model of the person's own provider is chosen in a Claude Code chat.
    pub fn own_answers(&self) -> bool {
        hearth_core::own_models::answers(&self.engine.borrow(), self.shown_model().as_ref())
    }

    /// True while the model picker is open.
    pub fn picker_open(&self) -> bool {
        self.model_button.popover().is_some_and(|p| p.is_visible())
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
    /// The line above the box (dev checks).
    pub fn status_text(&self) -> String {
        self.status.text().into()
    }

    pub fn picker_labels(&self) -> (String, String) {
        let shown = |b: &gtk::Widget, l: &gtk::Label| if b.is_visible() { l.label().to_string() } else { String::new() };
        (shown(self.model_button.upcast_ref(), &self.model_label), shown(self.effort_button.upcast_ref(), &self.effort_label))
    }

    /// How many models the picker lists right now.
    pub fn listed_models(&self) -> usize {
        self.listed.borrow().iter().filter(|r| matches!(r, PickRow::Model(_))).count()
    }

    /// Picks the listed model with this id, as a click on its row does. False when it is not listed
    /// or cannot be used.
    pub fn pick_listed(&self, id: &str) -> bool {
        if self.is_running() {
            return false;
        }
        let found = self.listed.borrow().iter().filter_map(PickRow::model).find(|m| m.id == id).cloned();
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

    /// What the picker shows around the models.
    pub fn set_around(&self, around: Around) {
        self.around.replace(around);
        self.draw_picker();
    }

    /// The button under the models: makes the chat's model the one new chats start with, or says it is.
    fn draw_default(&self, info: Option<&ModelInfo>, around: &Around) {
        // What new chats of a Claude Code profile start with stays a Claude model.
        let own = self.own_answers();
        let Some(m) = info.filter(|m| m.usable && !around.profile.is_empty() && !(own && around.claude)) else { return self.model_default.set_visible(false) };
        let is = around.default.as_ref().is_some_and(|d| d.same(&m.model_ref()));
        let words = if is { format!("Default for {} ✓", around.profile) } else { format!("Make default for {}", around.profile) };
        self.model_default.set_label(&words);
        self.model_default.set_sensitive(!is);
        self.model_default.set_visible(true);
    }

    pub fn default_button(&self) -> &gtk::Button {
        &self.model_default
    }

    /// The model and effort pills and the popover behind them.
    fn draw_picker(&self) {
        let view = self.view.borrow();
        let models = self.models.borrow();
        let current: Option<ModelRef> = self.pending_model.borrow().clone().or_else(|| view.as_ref().and_then(|v| v.model.clone()));
        let effort = view.as_ref().map(|v| v.effort.clone()).unwrap_or_default();
        let query = self.model_search.text().to_string();
        let around = self.around.borrow();
        let locked = view.as_ref().is_some_and(|v| v.running);
        let own = self.own_answers();
        let key = format!("{locked}|{own}|{current:?}|{effort}|{query}|{around:?}|{}|{:?}", models.len(), models.iter().map(|m| (&m.id, m.usable)).collect::<Vec<_>>());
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
        self.blocked.show(info, info.and_then(|m| around.names.get(&m.provider)).map(String::as_str));
        self.draw_default(info, &around);
        self.model_locked.set_visible(locked);
        self.model_list.set_sensitive(!locked);
        self.model_label.set_label(&name);
        self.model_button.set_visible(!name.is_empty());
        // Levels come from the server, per model; a model that does not think shows no effort.
        let levels: Vec<String> = info.filter(|_| !own).map(|m| m.thinking_levels.clone()).unwrap_or_default();
        let has_effort = !own && !effort.is_empty() && (info.is_none() || !levels.is_empty());
        self.effort_label.set_label(&api::effort_label(&effort));
        self.effort_button.set_visible(has_effort && !name.is_empty());

        while let Some(row) = self.model_list.first_child() {
            self.model_list.remove(&row);
        }
        let listed = hearth_core::models::rows(&models, &around.names, &around.recent, &query);
        for r in &listed {
            let m = match r {
                PickRow::Recent(m) | PickRow::Model(m) => m,
                PickRow::Head(title) => {
                    let head = gtk::Label::builder().label(title).xalign(0.0).ellipsize(gtk::pango::EllipsizeMode::End).build();
                    head.add_css_class("section");
                    self.model_list.append(&gtk::ListBoxRow::builder().child(&head).activatable(false).focusable(false).css_classes(["head"]).build());
                    continue;
                }
                PickRow::Blocked(name, why) => {
                    let both = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(1).build();
                    both.append(&gtk::Label::builder().label(name).xalign(0.0).build());
                    both.append(&gtk::Label::builder().label(why).xalign(0.0).wrap(true).css_classes(["small", "dim"]).build());
                    self.model_list.append(&gtk::ListBoxRow::builder().child(&both).activatable(false).sensitive(false).build());
                    continue;
                }
            };
            let text = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(1).hexpand(true).build();
            let title = gtk::Label::builder().label(m.label()).xalign(0.0).ellipsize(gtk::pango::EllipsizeMode::End).build();
            text.append(&title);
            let sub = if m.usable {
                m.description.clone()
            } else if m.reason.is_empty() {
                "Not available".to_owned()
            } else {
                m.reason.clone()
            };
            if !sub.is_empty() {
                let line = gtk::Label::builder().label(&sub).xalign(0.0).wrap(true).build();
                line.add_css_class("small");
                line.add_css_class("dim");
                text.append(&line);
            }
            let line = gtk::Box::builder().spacing(8).build();
            line.append(&text);
            if m.images {
                let mark = icons::image("image");
                mark.set_tooltip_text(Some("Takes images"));
                mark.update_property(&[gtk::accessible::Property::Label("Takes images")]);
                mark.add_css_class("dim");
                line.append(&mark);
            }
            if current.as_ref().is_some_and(|c| m.model_ref().same(c)) {
                let check = icons::image("check");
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
    pub fn send(self: &Rc<Self>) {
        // Every word that was spoken goes along.
        if self.dictate.send_after() {
            return;
        }
        let text = self.text();
        if (text.trim().is_empty() && self.pending.borrow().is_empty() && self.tray.is_empty()) || self.preparing.get() > 0 {
            return;
        }
        if self.pick.moving.get() {
            return self.show_notice("The chat is changing its project. Send again in a moment.");
        }
        // Its model cannot answer: the words stay in the box.
        if self.blocked.on() {
            return self.show_notice(super::blocked::NOT_SENT);
        }
        // A file that has not arrived cannot go: nothing is sent without it.
        if let Some(why) = self.tray.holds_up() {
            self.show_notice(&why);
            self.held.replace(Some(why));
            return;
        }
        // With something attached it is a message, whatever it starts with.
        let alone = self.pending.borrow().is_empty() && self.tray.is_empty();
        let Some(text) = (if alone { self.slash.on_send(self, text) } else { Some(text) }) else { return };
        let Some(chat) = self.chat.borrow().clone() else { return };
        // The chat is moving to another engine right now: the words stay in the box.
        let files: Vec<_> = self.tray.files().into_iter().filter_map(|f| f.sent).collect();
        if !chat.send_all(text.trim(), self.pending.borrow().clone(), files) {
            return self.show_notice("The chat is changing its model. Send again in a moment.");
        }
        self.pick.used(&self.draft_key.borrow());
        self.pending.take();
        self.tray.show(Vec::new());
        self.came_back.borrow_mut().retain(|(words, _)| words != text.trim());
        // A line about what could not be attached has had its say.
        self.own_notice.replace(None);
        self.draw_status();
        self.set_text("");
        self.draw_strip();
        self.keep_now(false);
        self.to_the_end();
    }

    /// Sends what a button in an answer says, as the person's message. False when it could not go.
    pub fn send_words(self: &Rc<Self>, text: &str) -> bool {
        let Some(chat) = self.chat.borrow().clone() else { return false };
        if !chat.send_with(text, Vec::new()) {
            self.show_notice("The chat is changing its model. Send again in a moment.");
            return false;
        }
        self.own_notice.replace(None);
        self.to_the_end();
        self.draw_status();
        true
    }

    pub fn update_send(&self) {
        let something = self.dictate.is_going() || !self.text().trim().is_empty() || !self.pending.borrow().is_empty() || !self.tray.is_empty();
        self.send_button.set_sensitive(something && self.preparing.get() == 0);
        self.pick.button.set_sensitive(self.cannot_move().is_none());
        self.queue_row.draw(self);
    }

    pub fn put_in_box(self: &Rc<Self>, was: Draft) {
        self.set_text(&was.text);
        self.pending.replace(was.pictures);
        self.tray.show(was.files);
        self.draw_strip();
        self.keep_now(false);
        self.focus();
    }

    /// How many pictures are on the next message.
    pub fn pending_pictures(&self) -> usize {
        self.pending.borrow().len()
    }

    /// The strip of picked pictures above the text, each with a way to take it off again.
    fn draw_strip(self: &Rc<Self>) {
        while let Some(child) = self.strip.first_child() {
            self.strip.remove(&child);
        }
        let pending = self.pending.borrow();
        for p in pending.iter() {
            let remove = gtk::Button::builder().child(&icons::image("close")).tooltip_text("Remove").halign(gtk::Align::End).valign(gtk::Align::Start).build();
            remove.add_css_class("thumb-remove");
            let (weak, data) = (Rc::downgrade(self), p.data.clone());
            remove.connect_clicked(move |_| {
                // Found again by its data: the positions shift as others are removed.
                if let Some(pane) = weak.upgrade() {
                    pane.pending.borrow_mut().retain(|q| !Arc::ptr_eq(&q.data, &data));
                    pane.draw_strip();
                }
            });
            let over = gtk::Overlay::builder().child(&picture::thumb(p, 56)).build();
            over.add_overlay(&remove);
            self.strip.append(&over);
        }
        self.strip.set_visible(!pending.is_empty());
        drop(pending);
        self.update_send();
        self.keep_soon();
    }

    /// Adds picked pictures to the next message, up to the limit; says so when some do not fit.
    /// Pictures that were being prepared for the chat `key`: onto the box if that chat is still
    /// the one shown, else into that chat's draft. Never onto another chat.
    fn add_pictures_for(self: &Rc<Self>, key: &str, pictures: Vec<Picture>) {
        if key.is_empty() {
            return;
        }
        // Picked just before the chat changed its project: after the rest of the box.
        let went = self.pick.carried.borrow().clone();
        let key = if went.0 == key { went.1.as_str() } else { key };
        if *self.draft_key.borrow() == key {
            return self.add_pictures(pictures);
        }
        let mut draft = self.take_draft(key);
        let room = hearth_core::pictures::picks_fitting(draft.pictures.len());
        draft.pictures.extend(pictures.into_iter().take(room));
        self.put_draft(key.to_owned(), draft);
    }

    fn add_pictures(self: &Rc<Self>, pictures: Vec<Picture>) {
        let existing = self.pending.borrow().len();
        let notice = hearth_core::pictures::pick_notice(existing, pictures.len());
        let room = hearth_core::pictures::picks_fitting(existing);
        self.pending.borrow_mut().extend(pictures.into_iter().take(room));
        if let Some(n) = notice {
            self.show_notice(&n);
        }
        self.draw_strip();
    }

    /// Gets, shrinks and adds one picture for the chat `key`, which was the one shown when it was
    /// picked. `bytes` (reading a file, say) runs off the window's thread, as the rest does.
    fn add_picture_for(self: &Rc<Self>, key: String, bytes: impl FnOnce() -> Result<Vec<u8>, String> + Send + 'static) {
        if key.is_empty() {
            return;
        }
        self.preparing.set(self.preparing.get() + 1);
        self.update_send();
        let pane = self.clone();
        glib::spawn_future_local(async move {
            let prepared = gtk::gio::spawn_blocking(move || picture::prepare(&bytes()?)).await.unwrap_or_else(|_| Err("Could not read that picture".to_owned()));
            pane.preparing.set(pane.preparing.get().saturating_sub(1));
            match prepared {
                Ok(p) => pane.add_pictures_for(&key, vec![p]),
                Err(why) => {
                    if *pane.draft_key.borrow() == key {
                        pane.show_notice(&why);
                    }
                    pane.update_send();
                }
            }
        });
    }

    /// Adds the pictures among `files`. False when no chat is open to take them.
    pub fn add_files(self: &Rc<Self>, files: &gdk::FileList) -> bool {
        if self.chat.borrow().is_none() {
            return false;
        }
        let key = self.draft_key.borrow().clone();
        self.add_paths(key, files.files().iter().filter_map(|f| f.path()).collect());
        true
    }

    /// Takes a picture, or picture files, from the clipboard. False when it holds neither (then
    /// the usual paste of text goes ahead).
    fn paste_pictures(self: &Rc<Self>) -> bool {
        let clipboard = self.input.clipboard();
        let formats = clipboard.formats();
        // The chat shown now is the one the paste is for, however long the clipboard takes.
        let key = self.draft_key.borrow().clone();
        if formats.contains_type(gdk::Texture::static_type()) {
            let pane = self.clone();
            glib::spawn_future_local(async move {
                match clipboard.read_texture_future().await {
                    Ok(Some(texture)) => pane.add_picture_for(key, move || Ok(texture.save_to_png_bytes().to_vec())),
                    _ if *pane.draft_key.borrow() == key => pane.show_notice("Could not read that picture"),
                    _ => {}
                }
            });
            return true;
        }
        if formats.contains_type(gdk::FileList::static_type()) {
            let pane = self.clone();
            glib::spawn_future_local(async move {
                if let Ok(value) = clipboard.read_value_future(gdk::FileList::static_type(), glib::Priority::DEFAULT).await {
                    if let Ok(files) = value.get::<gdk::FileList>() {
                        pane.add_paths(key, files.files().iter().filter_map(|f| f.path()).collect());
                    }
                }
            });
            return true;
        }
        false
    }

    /// Adds a picture for the chat that is shown.
    pub fn add_picture(self: &Rc<Self>, bytes: impl FnOnce() -> Result<Vec<u8>, String> + Send + 'static) {
        let key = self.draft_key.borrow().clone();
        self.add_picture_for(key, bytes);
    }

    /// Files for the chat `key`: pictures as pictures, which the model sees, the rest as files.
    pub fn add_paths(self: &Rc<Self>, key: String, paths: Vec<std::path::PathBuf>) {
        let (pictures, files): (Vec<_>, Vec<_>) = paths.into_iter().partition(|p| attach::is_picture(p));
        for path in pictures {
            self.add_picture_for(key.clone(), move || picture::read_file(&path));
        }
        if !files.is_empty() {
            self.attach_files(key, files);
        }
    }

    /// Files as files, whatever they are.
    pub fn attach_files(self: &Rc<Self>, key: String, paths: Vec<std::path::PathBuf>) {
        let pane = self.clone();
        glib::spawn_future_local(async move {
            let online = pane.view.borrow().as_ref().is_some_and(|v| v.source == Source::Server);
            let here = || *pane.draft_key.borrow() == key;
            let (away, why) = pane.tray.take(paths, online, here).await;
            if !away.is_empty() {
                // Another chat is open by now: they wait in the box of the one they were for.
                let mut draft = pane.take_draft(&key);
                draft.files.extend(away);
                pane.put_draft(key, draft);
            } else if let Some(why) = why.filter(|_| here()) {
                pane.show_notice(&why);
            }
        });
    }

    /// A file of a chat that is not shown went on.
    fn file_went_on(&self, f: &hearth_core::attach::BoxFile) {
        let mut drafts = self.drafts.borrow_mut();
        for (key, draft) in drafts.iter_mut() {
            if let Some(there) = draft.files.iter_mut().find(|b| b.upload_id == f.upload_id) {
                let settled = there.ready != f.ready || there.sent != f.sent;
                *there = f.clone();
                if let Some(store) = self.store.borrow().as_ref().filter(|_| settled) {
                    store.save(key, draft.clone());
                }
            }
        }
    }

    /// What the + offers here.
    pub fn open_add(self: &Rc<Self>) -> Option<gtk::Popover> {
        let row = |icon, name, about, act: fn(&Rc<ChatPane>)| {
            let weak = Rc::downgrade(self);
            attach::Row {
                icon,
                name,
                about,
                act: Box::new(move || {
                    if let Some(pane) = weak.upgrade() {
                        act(&pane)
                    }
                }),
            }
        };
        let mut rows = vec![row("image", "Photo", "", |p| p.pick_pictures())];
        if self.tray.offers() {
            rows.push(row("file", "File", "", |p| p.pick_files()));
        }
        if self.aside.offers(self) {
            rows.push(row("chat", hearth_core::side::ASK, "", |p| p.aside.begin(p)));
        }
        if self.on_connectors.borrow().as_ref().is_some_and(|(offers, _)| offers()) {
            let about = if self.own_answers() { hearth_core::own_models::CONNECTORS_OFF } else { "" };
            rows.push(row("cloud", "Connectors", about, |p| {
                let go = p.on_connectors.borrow().as_ref().map(|(_, go)| go.clone());
                if let Some(go) = go {
                    go();
                }
            }));
        }
        // With only photos to add it opens them at once.
        if rows.len() == 1 {
            self.pick_pictures();
            return None;
        }
        Some(attach::menu(&self.attach_button, rows))
    }

    /// The connectors of this profile: whether this chat can have them, and where they are.
    pub fn connect_connectors(&self, offers: impl Fn() -> bool + 'static, go: impl Fn() + 'static) {
        self.on_connectors.replace(Some((Box::new(offers), Rc::new(go))));
    }

    fn pick_files(self: &Rc<Self>) {
        let dialog = gtk::FileDialog::builder().title("Attach files").modal(true).build();
        let window = self.root.root().and_downcast::<gtk::Window>();
        let (pane, key) = (self.clone(), self.draft_key.borrow().clone());
        glib::spawn_future_local(async move {
            if let Ok(files) = dialog.open_multiple_future(window.as_ref()).await {
                pane.attach_files(key, files.iter::<gtk::gio::File>().flatten().filter_map(|f| f.path()).collect());
            }
        });
    }

    /// The file window, pictures only.
    fn pick_pictures(self: &Rc<Self>) {
        let filter = gtk::FileFilter::new();
        filter.set_name(Some("Pictures"));
        filter.add_pixbuf_formats();
        let filters = gtk::gio::ListStore::new::<gtk::FileFilter>();
        filters.append(&filter);
        let dialog = gtk::FileDialog::builder().title("Attach pictures").filters(&filters).modal(true).build();
        let window = self.root.root().and_downcast::<gtk::Window>();
        // They are for the chat shown now, whatever is open when the file window closes.
        let (pane, key) = (self.clone(), self.draft_key.borrow().clone());
        glib::spawn_future_local(async move {
            if let Ok(files) = dialog.open_multiple_future(window.as_ref()).await {
                for file in files.iter::<gtk::gio::File>().flatten() {
                    if let Some(path) = file.path() {
                        pane.add_picture_for(key.clone(), move || picture::read_file(&path));
                    }
                }
            }
        });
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
        self.rows.borrow_mut().drain(..).for_each(|row| take_out(&row.holder));
        self.earliest.take();
        self.hidden.set(0);
        self.anchor.take();
    }

    /// `new`: it began while the chat was open, so it comes in softly.
    fn new_row(self: &Rc<Self>, spec: RowSpec, new: bool) -> Row {
        let holder = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
        if let RowSpec::Work(w) = &spec {
            let work = WorkRow::new(self, w);
            holder.append(&work.root);
            if new {
                rich_soft::arrive(&holder);
            }
            return Row { spec, holder, answer: None, work: Some(work) };
        }
        let (widget, answer) = blocks::build(self, &spec, new);
        holder.append(&widget);
        Row { spec, holder, answer, work: None }
    }

    /// Whether a row that has to be built began just now, before the person's eyes: the chat was
    /// open and at work, and did not have it yet.
    fn is_new(&self, spec: &RowSpec) -> bool {
        let view = self.view.borrow();
        let Some(was) = view.as_ref().filter(|v| v.source == Source::Server) else { return false };
        let (key, live) = match spec {
            RowSpec::Item(i) => (&i.key, i.live),
            RowSpec::Work(w) => (&w.key, false),
            _ => return false,
        };
        (live || was.running || !was.outbox.is_empty()) && !was.items.iter().rev().any(|i| i.key == *key)
    }

    /// The frames that bring answers in end here (dev walk).
    pub fn drop_frames(&self) {
        self.rows.borrow().iter().filter_map(|r| r.answer.as_ref()).for_each(|a| a.drop_frames());
    }

    /// Words of an answer are still coming in.
    pub fn is_flowing(&self) -> bool {
        self.rows.borrow().iter().rev().take(20).any(|r| r.answer.as_ref().is_some_and(|a| a.is_moving()))
    }

    /// Follows the newest line: while an answer grows the page glides, else it is there at once.
    fn to_end(self: &Rc<Self>) {
        let a = self.scroller.vadjustment();
        let end = a.upper() - a.page_size();
        if !rich_soft::moves() || end - a.value() > a.page_size() || !(self.is_running() || self.is_flowing()) {
            a.set_value(end);
            return;
        }
        if self.gliding.replace(true) {
            return;
        }
        let (weak, last) = (Rc::downgrade(self), Cell::new(None::<i64>));
        self.root.add_tick_callback(move |_, clock| {
            let Some(pane) = weak.upgrade() else { return glib::ControlFlow::Break };
            let a = pane.scroller.vadjustment();
            let (end, now) = (a.upper() - a.page_size(), clock.frame_time());
            let dt = last.replace(Some(now)).map_or(16.0, |l| (now - l) as f64 / 1000.0);
            let left = end - a.value();
            if !pane.follow.get() || left <= 0.0 {
                pane.gliding.set(false);
                return glib::ControlFlow::Break;
            }
            // Whole pixels, so that the text stays sharp on its way.
            let by = (left * (1.0 - (-dt / GLIDE_MS).exp())).ceil().max(1.0);
            a.set_value((a.value() + by).min(end));
            glib::ControlFlow::Continue
        });
    }

    /// Opens the steps of a run of work in the panel, or closes them when they are shown.
    pub fn toggle_steps(self: &Rc<Self>, work: &Work) {
        if self.steps.shows(&work.key) {
            super::panel::get().iter().for_each(|p| p.close(super::steps::TAB));
        } else {
            self.steps.open(work);
        }
    }

    /// The same for the newest work of this chat.
    pub fn toggle_newest_steps(self: &Rc<Self>) {
        let newest = self.rows.borrow().iter().rev().find_map(|r| r.work.clone());
        if let Some(row) = newest {
            self.toggle_steps(&row.work());
        }
    }

    /// The lines of work say again whether they are open.
    pub fn mark_work(&self) {
        let rows: Vec<_> = self.rows.borrow().iter().filter_map(|r| r.work.clone()).collect();
        rows.iter().for_each(|r| r.mark());
    }

    /// The conversation itself.
    pub fn page(&self) -> &gtk::Box {
        &self.page
    }

    /// Opens chats with this many rows (measurements only: a huge number builds every row, as
    /// the app did before rows were windowed).
    pub fn set_window(&self, rows: usize) {
        self.window.set(rows.max(1));
    }

    /// The widgets of the answers, oldest first (dev checks).
    /// What else can be done with a row of the page.
    fn acts_on(self: &Rc<Self>, row: &gtk::Widget) -> Vec<super::rich_pick::Act> {
        let item = self.rows.borrow().iter().find(|r| r.holder == *row).and_then(|r| if let RowSpec::Item(i) = &r.spec { Some(i.clone()) } else { None });
        let Some(entry) = item.as_ref().and_then(super::again::entry_of) else { return Vec::new() };
        let act = |(name, change): (&'static str, bool)| -> super::rich_pick::Act {
            let (me, entry) = (Rc::downgrade(self), entry.to_owned());
            (name, Box::new(move || me.upgrade().iter().for_each(|me| me.redo.begin(me, &entry, change))))
        };
        self.redo.offers(self, entry).into_iter().map(act).collect()
    }

    /// The versions of the messages, as last heard.
    /// The chat as it was last drawn.
    pub fn latest(&self) -> Option<Arc<ChatView>> {
        self.view.borrow().clone()
    }

    pub fn latest_versions(&self) -> Arc<hearth_core::again::Versions> {
        self.drawing.borrow().clone()
    }

    /// The connection is back: what was said on the side meanwhile.
    pub fn connected(self: &Rc<Self>) {
        let me = self.clone();
        glib::idle_add_local_once(move || me.aside.read(&me));
    }

    /// Whether the page goes along with what comes at its end; while it does not, a button leads there.
    fn set_follow(&self, on: bool) {
        // Not away from a match that was gone to.
        self.follow.set(on && !self.find.holds());
        self.latest_button.set_visible(!on);
    }

    /// The page goes on at its end.
    pub fn to_the_end(&self) {
        self.find.let_go();
        self.set_follow(true);
    }

    /// What a row of the page is called in its menu, and all of its text.
    fn message_of(&self, row: &gtk::Widget) -> Option<(&'static str, String)> {
        let rows = self.rows.borrow();
        let row = rows.iter().find(|r| r.holder == *row)?;
        match (&row.answer, &row.spec) {
            (Some(answer), _) => Some(("Copy answer", answer.copied())),
            (_, RowSpec::Item(item)) => match &item.block {
                Block::User { text, .. } => Some(("Copy message", hearth_core::rich_blocks::shown_text(text))),
                _ => None,
            },
            (_, RowSpec::Out(o)) => Some(("Copy message", hearth_core::rich_blocks::shown_text(&o.text))),
            _ => None,
        }
        .filter(|m| !m.1.is_empty())
    }

    pub fn answers(&self) -> Vec<gtk::Widget> {
        self.rows.borrow().iter().filter(|r| r.answer.is_some()).filter_map(|r| r.holder.first_child()).collect()
    }

    /// Draws `view` as if the open chat had sent it (dev checks).
    pub fn show_view(self: &Rc<Self>, view: Arc<ChatView>) {
        self.draw(view);
    }

    /// The next view is drawn like that of a chat just opened (dev checks).
    pub fn forget_view(&self) {
        self.clear_rows();
        self.view.replace(None);
    }

    /// Moves the page (dev checks).
    pub fn scroll_to(&self, value: f64) {
        let a = self.scroller.vadjustment();
        a.set_value(value.min(a.upper() - a.page_size()).max(0.0));
    }

    /// The key of the first row built (dev checks).
    pub fn top_row_key(&self) -> String {
        match self.rows.borrow().first().map(|r| &r.spec) {
            Some(RowSpec::Item(i)) => i.key.clone(),
            Some(RowSpec::Work(w)) => w.key.clone(),
            _ => String::new(),
        }
    }

    /// How many rows are built, and how many older ones are not (dev checks).
    pub fn row_counts(&self) -> (usize, usize) {
        (self.rows.borrow().len(), self.hidden.get())
    }

    /// Builds the next batch of earlier rows above the ones shown. The view stays on the lines
    /// it was on.
    pub fn show_earlier(self: &Rc<Self>) {
        let hidden = self.hidden.get();
        if hidden == 0 {
            return;
        }
        self.build_from(hidden.saturating_sub(MORE));
    }

    /// The same right after this pass: the page may be in the middle of its layout.
    fn show_earlier_soon(self: &Rc<Self>) {
        if self.hidden.get() > 0 && !self.earlier_queued.replace(true) {
            let weak = Rc::downgrade(self);
            glib::idle_add_local_once(move || {
                weak.upgrade().iter().for_each(|pane| {
                    pane.earlier_queued.set(false);
                    pane.show_earlier();
                });
            });
        }
    }

    /// Builds the rows from `from` to the first one that is there.
    fn build_from(self: &Rc<Self>, from: usize) {
        let hidden = self.hidden.get();
        let Some(view) = self.view.borrow().clone() else { return };
        // The hidden rows are the oldest blocks of the conversation.
        let all = page_rows(&view);
        if hidden > all.len() {
            return;
        }
        // What is read keeps its place in the window. While a batch from a moment ago still moves
        // the page, the heights from then are the ones to go by.
        let running = self.anchor.borrow_mut().take();
        let ticks = running.is_some();
        let heights = running.map_or_else(|| self.row_heights(), |held| held.heights);
        let mut earlier: Vec<Row> = all.into_iter().take(hidden).skip(from).map(|r| self.new_row(r, false)).collect();
        // Whatever comes before a widget makes GTK work out the looks of all that follow in the
        // same box, with all that is in them. So these rows get a box of their own, in the box
        // of the rows that came before them.
        let batch = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(self.page.spacing()).build();
        batch.add_css_class(super::rich_pick::EARLIER);
        batch.add_css_class("c-blocks");
        earlier.iter().for_each(|row| batch.append(&row.holder));
        let outer = self.earliest.take().filter(|(b, deep)| *deep < DEEP && b.parent().is_some());
        match &outer {
            Some((b, _)) => b.prepend(&batch),
            None => self.page.insert_child_after(&batch, Some(&self.parts.root)),
        }
        self.earliest.replace(Some((batch, outer.map_or(0, |o| o.1 + 1))));
        let mut rows = self.rows.borrow_mut();
        earlier.append(&mut rows);
        *rows = earlier;
        mark_steps(&rows);
        self.hidden.set(from);
        drop(rows);
        self.anchor.replace(Some(Anchor { heights, frames: ANCHOR_FRAMES }));
        self.hold_anchor();
        if !ticks {
            // What is above may still change its height when it is first laid out.
            let weak = Rc::downgrade(self);
            self.root.add_tick_callback(move |_, _| match weak.upgrade() {
                Some(pane) if pane.hold_anchor() => glib::ControlFlow::Continue,
                _ => glib::ControlFlow::Break,
            });
        }
    }

    /// Every row and the room it takes. By what the rows measure: the last ones that came may not
    /// be laid out yet.
    fn row_heights(&self) -> Vec<(gtk::Box, i32)> {
        let (width, space) = (self.page.width(), self.page.spacing());
        let rows = self.rows.borrow();
        rows.iter().map(|r| (r.holder.clone(), r.holder.measure(gtk::Orientation::Vertical, width).1 + space)).collect()
    }

    /// Moves the view by what came above the row at its top since the last time. That row is
    /// looked for each time, by the heights from then: the person may have scrolled meanwhile, and
    /// what grows below the top must not move the page. Before the layout, by what the rows will
    /// measure: once it is done would be a frame too late, one with other lines in it. False when
    /// there is nothing to hold any more.
    fn hold_anchor(&self) -> bool {
        let mut anchor = self.anchor.borrow_mut();
        let Some(held) = anchor.as_mut() else { return false };
        let now = self.row_heights();
        let before = std::mem::replace(&mut held.heights, now);
        let a = self.scroller.vadjustment();
        let mut by = None;
        let mut above = 0;
        for (row, height) in &before {
            let next = above + height;
            if f64::from(next) > a.value() {
                // A row that is gone cannot be held: the next one is.
                if let Some(at) = held.heights.iter().position(|(r, _)| r == row) {
                    by = Some(held.heights[..at].iter().map(|(_, h)| h).sum::<i32>() - above);
                    break;
                }
            }
            above = next;
        }
        held.frames -= 1;
        if held.frames == 0 || by.is_none() {
            anchor.take();
        }
        drop(anchor);
        let Some(by) = by.map(f64::from) else { return false };
        if by != 0.0 && self.place.borrow().is_none() {
            a.configure(a.value() + by, a.lower(), a.upper() + by, a.step_increment(), a.page_increment(), a.page_size());
        }
        true
    }

    /// Does `swap`, which may make `part` of the page higher. That is no scroll anybody sees: at
    /// the end, and when the top of `part` is over the edge, what stands under it stays where it
    /// is, else what stands over it. Before the layout, like [`Self::hold_anchor`].
    pub fn swap_in(&self, part: &gtk::Widget, swap: impl FnOnce()) {
        self.hold_anchor();
        // Nothing before it is laid out: nobody has seen it yet.
        let height = || if part.width() == 0 { 0 } else { part.measure(gtk::Orientation::Vertical, part.width()).0 };
        let was = height();
        swap();
        if let Some(held) = self.anchor.borrow_mut().as_mut() {
            held.heights = self.row_heights();
        }
        let by = f64::from(height() - was);
        if by == 0.0 || self.place.borrow().is_some() {
            return;
        }
        let over = part.compute_point(&self.scroller, &gtk::graphene::Point::new(0.0, 0.0)).is_some_and(|p| p.y() < 0.0);
        let a = self.scroller.vadjustment();
        if over || self.follow.get() {
            a.configure(a.value() + by, a.lower(), a.upper() + by, a.step_increment(), a.page_increment(), a.page_size());
        }
    }

    /// Whether the end of the chat is on screen and stays there.
    pub fn follows(&self) -> bool {
        self.follow.get()
    }

    /// What was typed in the box of question `id` before its row was drawn again.
    pub fn answer_text(&self, id: &str) -> String {
        self.answer_texts.borrow().get(id).cloned().unwrap_or_default()
    }

    pub fn keep_answer_text(&self, id: &str, text: &str) {
        self.answer_texts.borrow_mut().insert(id.to_owned(), text.to_owned());
    }

    /// A question's buttons. They cannot be pressed for a moment after they appear, nor after
    /// they moved, so a click aimed at something else on the page does not answer it.
    pub fn hold_approval_row(self: &Rc<Self>, row: &gtk::Box) {
        row.set_sensitive(false);
        {
            let mut rows = self.approval_rows.borrow_mut();
            rows.retain(|(r, _)| r.upgrade().is_some());
            rows.push((row.downgrade(), Hold::new(Instant::now())));
        }
        self.wake_rows_later();
    }

    /// An answer is on its way: the buttons stay quiet until the question goes or it failed.
    pub fn approval_answered(&self, row: &gtk::Box) {
        for (r, hold) in self.approval_rows.borrow_mut().iter_mut() {
            if r.upgrade().as_ref() == Some(row) {
                hold.answered();
            }
        }
        self.wake_rows();
    }

    fn wake_rows(&self) {
        let now = Instant::now();
        // Out of the borrow first: what is sensitive can move the keyboard, and that calls back.
        let rows: Vec<(gtk::Box, bool)> = self.approval_rows.borrow().iter().filter_map(|(r, hold)| Some((r.upgrade()?, hold.takes_presses(now)))).collect();
        for (row, on) in rows {
            row.set_sensitive(on);
        }
    }

    fn wake_rows_later(self: &Rc<Self>) {
        let weak = Rc::downgrade(self);
        glib::timeout_add_local_once(hearth_core::approval::GUARD + std::time::Duration::from_millis(5), move || {
            if let Some(pane) = weak.upgrade() {
                pane.wake_rows();
            }
        });
    }

    /// The page moved or changed its height: once it is laid out, see whether a question's
    /// buttons now lie somewhere else.
    fn look_at_rows_soon(self: &Rc<Self>) {
        if self.approval_rows.borrow().is_empty() || self.rows_look_queued.replace(true) {
            return;
        }
        let weak = Rc::downgrade(self);
        glib::idle_add_local_once(move || {
            let Some(pane) = weak.upgrade() else { return };
            pane.rows_look_queued.set(false);
            let now = Instant::now();
            let mut moved = false;
            for (row, hold) in pane.approval_rows.borrow_mut().iter_mut() {
                let Some(row) = row.upgrade() else { continue };
                // Its height on the page, and where the page is scrolled to: the page itself is
                // laid out for a new scroll value only in the next frame.
                let zero = gtk::graphene::Point::new(0.0, 0.0);
                if let (Some(at), Some(top)) = (row.compute_point(&pane.page, &zero), pane.scroller.compute_point(&pane.root, &zero)) {
                    let y = top.y() + at.y() - pane.scroller.vadjustment().value() as f32;
                    moved |= hold.lies_at(y * scale::drawn() as f32, now);
                }
            }
            if moved {
                pane.wake_rows();
                pane.wake_rows_later();
            }
        });
    }

    /// True when the keyboard is in the conversation or the message box.
    pub fn has_focus(&self) -> bool {
        self.root.root().and_then(|r| r.focus()).is_some_and(|f| f.is_ancestor(&self.root) || f == *self.root.upcast_ref::<gtk::Widget>())
    }

    fn draw(self: &Rc<Self>, view: Arc<ChatView>) {
        let began = std::time::Instant::now();
        self.draw_view(view);
        let took = began.elapsed();
        let (n, all, longest) = self.draw_stats.get();
        self.draw_stats.set((n + 1, all + took, longest.max(took)));
    }

    fn draw_view(self: &Rc<Self>, view: Arc<ChatView>) {
        self.parts.heard(&view.items);
        if !view.items.is_empty() || !view.outbox.is_empty() || view.running {
            self.pick.used(&self.draft_key.borrow());
        }
        // An answer did not reach the server: the questions still open can be answered again.
        if view.answers_failed != self.seen_answers_failed.get() {
            self.seen_answers_failed.set(view.answers_failed);
            for (_, hold) in self.approval_rows.borrow_mut().iter_mut() {
                hold.failed();
            }
            self.wake_rows();
        }
        // A message that came back goes above anything typed since; one that arrived after all leaves again.
        for back in &view.returned {
            if back.serial > self.seen_returned.get() {
                self.seen_returned.set(back.serial);
                let before = self.in_box();
                self.set_text(&draft::merge_returned(&self.text(), &back.text));
                if !back.images.is_empty() {
                    let mut all = back.images.clone();
                    all.extend(self.pending.take());
                    all.truncate(hearth_core::pictures::MAX_PICKS);
                    self.pending.replace(all);
                    self.draw_strip();
                }
                if !back.files.is_empty() {
                    self.tray.came_back(&back.files);
                }
                if back.same {
                    self.came_back.borrow_mut().push((back.text.clone(), back.id.clone()));
                }
                self.queue_row.came_back(self, back, before);
                self.focus();
            }
        }
        if !view.returned.is_empty() {
            // They are in the box, and the box is on disk: now the chat can let go of them.
            self.keep_now(true);
            if let Some(chat) = self.chat.borrow().as_ref() {
                view.returned.iter().for_each(|back| chat.took_back(back.serial));
            }
        }
        if let Some((serial, text)) = &view.retracted {
            if *serial > self.seen_retracted.get() {
                self.seen_retracted.set(*serial);
                self.set_text(&draft::retract_returned(&self.text(), text));
                self.came_back.borrow_mut().retain(|(words, _)| words != text);
            }
        }

        self.drawing.replace(view.versions.clone());
        let mut specs: Vec<RowSpec> = page_rows(&view);
        specs.extend(view.outbox.iter().cloned().map(RowSpec::Out));
        specs.extend(view.queued_elsewhere.iter().cloned().map(RowSpec::Queued));
        specs.extend(view.approvals.iter().cloned().map(RowSpec::Approval));
        specs.extend(self.questions.borrow().iter().cloned().map(RowSpec::Question));

        self.steps.update(specs.iter().filter_map(|s| if let RowSpec::Work(w) = s { Some(w) } else { None }));

        // Only the newest rows are built. When far more arrive at once than are shown (a chat
        // opening, a long catch-up), the window starts again at the end.
        let built = self.rows.borrow().len();
        let window = self.window.get();
        if self.hidden.get() > specs.len() || specs.len().saturating_sub(self.hidden.get() + built) > if built == 0 { window } else { window.max(TOO_MANY) } {
            self.clear_rows();
            self.hidden.set(specs.len().saturating_sub(window));
        }
        let hidden = self.hidden.get();

        let mut rows = self.rows.borrow_mut();
        // Rows that are still the same row are updated in place; from the first that is another, the rest is rebuilt.
        let same = rows.iter().zip(&specs[hidden..]).take_while(|(row, spec)| row.spec.same_row(spec)).count();
        for row in rows.drain(same..) {
            take_out(&row.holder);
        }
        for (i, spec) in specs.into_iter().skip(hidden).enumerate() {
            if let Some(row) = rows.get_mut(i) {
                if row.spec != spec {
                    // An answer whose words changed keeps its widgets and changes its last block.
                    match (&spec, row.answer.as_mut()) {
                        (RowSpec::Work(w), _) if row.work.is_some() => row.work.iter().for_each(|r| r.update(w)),
                        (RowSpec::Item(item), Some(answer)) if matches!(item.block, Block::Text { .. }) => answer.update(item),
                        _ => {
                            while let Some(child) = row.holder.first_child() {
                                row.holder.remove(&child);
                            }
                            let (widget, answer) = blocks::build(self, &spec, false);
                            row.holder.append(&widget);
                            row.answer = answer;
                        }
                    }
                    row.spec = spec;
                }
            } else {
                let new = self.is_new(&spec);
                let row = self.new_row(spec, new);
                self.page.append(&row.holder);
                rows.push(row);
            }
        }
        mark_steps(&rows);
        // Each answer hears what was said after it: a question in it is then answered.
        let mut later: Vec<String> = Vec::new();
        for row in rows.iter().rev() {
            match (&row.spec, &row.answer) {
                (_, Some(answer)) if answer.ctx.is_watched() => answer.ctx.set_later(&later.iter().rev().cloned().collect::<Vec<_>>()),
                (_, Some(_)) => {}
                (RowSpec::Item(item), _) => later.extend(match &item.block {
                    Block::User { text, .. } => Some(text.clone()),
                    _ => None,
                }),
                (RowSpec::Out(o), _) => later.push(o.text.clone()),
                (RowSpec::Queued(text), _) => later.push(text.clone()),
                _ => {}
            }
        }
        // What the last run did stands under the answer it ended with.
        let mut run = view.last_run.filter(|_| !view.running);
        // A turn that goes on has no last answer yet.
        let mut open = view.running;
        for row in rows.iter().rev() {
            if let (RowSpec::Item(item), Some(answer)) = (&row.spec, &row.answer) {
                let by = view.authors.get(&item.key).filter(|_| !open);
                answer.set_author(by.map(|m| hearth_core::own_models::author_name(m, &self.models.borrow())));
            }
            open &= !matches!(&row.spec, RowSpec::Item(i) if matches!(i.block, Block::User { .. }));
            if let Some(answer) = &row.answer {
                answer.set_run(run.take());
            } else if !matches!(row.spec, RowSpec::Work(_)) {
                run = None;
            }
        }
        drop(rows);
        let arrived = view.model.as_ref().is_some_and(|m| self.pending_model.borrow().as_ref().is_some_and(|p| p.same(m)));
        if arrived {
            self.pending_model.replace(None);
        }
        // The picker is drawn again only when what it shows changed, not for every word.
        let picker_changed = arrived || self.view.borrow().as_ref().map(|old| old.model != view.model || old.own != view.own || old.effort != view.effort || old.running != view.running).unwrap_or(true);
        self.view.replace(Some(view));
        self.note_blank();
        self.redo.drawn(self);
        self.take_aim();
        self.draw_status();
        if picker_changed {
            self.draw_picker();
        }
        self.meters.draw(self);
        self.count_time();
        self.find.look(self);
    }

    /// The line above the box says how long the run goes on and how fast the model writes, twice a
    /// second while one does.
    fn count_time(self: &Rc<Self>) {
        let runs = |pane: &ChatPane| pane.view.borrow().as_ref().is_some_and(|v| v.running);
        if !runs(self) || self.counting.replace(true) {
            return;
        }
        let weak = Rc::downgrade(self);
        glib::timeout_add_local(std::time::Duration::from_millis(500), move || {
            let Some(pane) = weak.upgrade() else { return glib::ControlFlow::Break };
            if !runs(&pane) {
                pane.counting.set(false);
                return glib::ControlFlow::Break;
            }
            pane.draw_status();
            glib::ControlFlow::Continue
        });
    }

    fn notice(&self) -> Option<String> {
        self.own_notice.borrow().clone().or_else(|| self.view.borrow().as_ref().and_then(|v| v.notice.clone()))
    }

    /// The one line above the box: what went wrong, or what is going on, with Stop while a run goes.
    fn draw_status(&self) {
        let view = self.view.borrow();
        let notice = self.notice();
        let running = view.as_ref().map(|v| v.running).unwrap_or(false);
        let mut text = String::new();
        if let Some(v) = view.as_ref() {
            if let Source::SavedCopy { saved_at } = v.source {
                text = format!("Saved copy · {}", super::shell::short_time(saved_at));
            } else if v.waiting_subagents > 0 {
                text = "Waiting for subagents".to_owned();
            } else if !v.approvals.is_empty() {
                text = "Waiting for your answer".to_owned();
            } else if v.compacting {
                text = v.now.line("Compacting", super::shell::clock().0, None);
            } else if running {
                text = v.now.line("Working", super::shell::clock().0, self.chat.borrow().as_ref().and_then(Chat::speed));
            }
        }
        let is_notice = notice.is_some();
        let allowed = self.allowed.borrow().as_ref().filter(|_| !is_notice).map(Ask::always_said);
        self.dismiss_button.set_label(if allowed.is_some() { "Undo" } else { "OK" });
        self.dismiss_button.set_visible(is_notice || allowed.is_some());
        if let Some(n) = notice.or(allowed) {
            text = n;
        }
        if is_notice {
            self.status.add_css_class("error-text");
        } else {
            self.status.remove_css_class("error-text");
        }
        self.status.set_label(&text);
        self.stop_button.set_visible(running);
        self.status_row.set_visible(!text.is_empty() || running);
        drop(view);
        self.queue_row.draw(self);
    }
}
