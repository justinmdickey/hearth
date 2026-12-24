//! The walk over the sizes of the interface (`HEARTH_WALK=sizes`): the main pages at 80, 100,
//! 150 and 200%. At each one every control and text must lie inside the window (or in
//! something that scrolls to it), and the rule for Allow must hold.

use hearth_core::brain::Kind;

use super::super::controls::Part;
use super::*;
use crate::ui::{scale, LEAST};

const AT: [u32; 4] = [80, 100, 150, 200];

/// What sticks out of the window on `page`, or is out of reach under it.
pub(super) fn out_of_reach(app: &App) -> Vec<String> {
    fn look(w: &gtk::Widget, window: &gtk::Widget, scrolls: (bool, bool), found: &mut Vec<String>) {
        if !w.is_mapped() {
            return;
        }
        let mut scrolls = scrolls;
        if let Some(s) = w.downcast_ref::<gtk::ScrolledWindow>() {
            let (h, v) = s.policy();
            scrolls = (scrolls.0 || h != gtk::PolicyType::Never, scrolls.1 || v != gtk::PolicyType::Never);
        }
        if w.is::<gtk::Button>() || w.is::<gtk::Label>() || w.is::<gtk::Text>() || w.is::<gtk::TextView>() {
            if let Some(b) = w.compute_bounds(window) {
                let (right, bottom) = (window.width() as f32 + 3.0, window.height() as f32 + 3.0);
                let across = b.x() < -3.0 || b.x() + b.width() > right;
                let down = b.y() < -3.0 || b.y() + b.height() > bottom;
                if (across && !scrolls.0) || (down && !scrolls.1) {
                    let words = w.downcast_ref::<gtk::Label>().map(|l| l.label().chars().take(30).collect::<String>()).or_else(|| w.tooltip_text().map(|t| t.to_string())).unwrap_or_default();
                    found.push(format!("{} \"{words}\" at {:.0},{:.0} {:.0}x{:.0}", w.type_().name(), b.x(), b.y(), b.width(), b.height()));
                }
            }
        }
        let mut child = w.first_child();
        while let Some(c) = child {
            // A popover is a surface of its own.
            if !c.is::<gtk::Popover>() {
                look(&c, window, scrolls, found);
            }
            child = c.next_sibling();
        }
    }
    let mut found = Vec::new();
    let window: &gtk::Widget = app.window.upcast_ref();
    look(window, window, (false, false), &mut found);
    found
}

async fn page(app: &App, dir: &str, name: &str) {
    shot(app, dir, name).await;
    let out = out_of_reach(app);
    if !out.is_empty() {
        fail(&format!("{name}: outside the window: {}", out.join("; ")));
    }
    println!("check ok: {name}: everything is inside the window");
}

/// Presses a key with Ctrl held, through the window's own key handler.
pub(super) fn ctrl(app: &App, key: gtk::gdk::Key) {
    press(app, key, gtk::gdk::ModifierType::CONTROL_MASK);
}

/// The same with any key held.
pub(super) fn press(app: &App, key: gtk::gdk::Key, held: gtk::gdk::ModifierType) {
    use gtk::glib::translate::IntoGlib;
    let list = app.window.observe_controllers();
    for c in (0..list.n_items()).filter_map(|i| list.item(i)).filter_map(|c| c.downcast::<gtk::EventControllerKey>().ok()) {
        if c.propagation_phase() == gtk::PropagationPhase::Capture && c.emit_by_name::<bool>("key-pressed", &[&key.into_glib(), &0u32, &held]) {
            return;
        }
    }
    fail("no one takes the key");
}

pub(super) async fn sized(app: &Rc<App>, percent: u32) {
    app.set_size(percent);
    frames(app, 3).await;
    // The size's own note goes away before the picture.
    until("the size is drawn and its note is gone", || !app.size_note.is_visible()).await;
    let logical = f64::from(app.window.width()) / scale::drawn();
    if app.shell.roomy.get() != (logical >= f64::from(super::super::ROOMY)) {
        fail(&format!("at {percent}% the window holds {logical:.0}, but the work beside the chat is {}", app.shell.roomy.get()));
    }
}

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    // The settings file this run started with says 150: the first frame is drawn that large.
    if (scale::factor() - 1.5).abs() > 0.001 {
        fail(&format!("the saved size was not in use from the start: {}", scale::factor()));
    }
    println!("check ok: the saved size is in use from the start");
    for name in ["connect", "shell", "settings"] {
        if let Some(p) = app.stack.child_by_name(name) {
            // The least a page is ever given is `LEAST`; a page may not need more.
            // In a wide window the list stands beside the page: that is measured at the width it needs.
            let wide = p.measure(gtk::Orientation::Horizontal, -1).0;
            let least = (wide, p.measure(gtk::Orientation::Vertical, LEAST.0.max(wide)).0);
            println!("least size of {name}: {}x{}", least.0, least.1);
            if (least.0 > LEAST.0 && app.window.width() < 720) || least.1 > LEAST.1 {
                fail("a page needs more than the smallest window has");
            }
        }
    }
    for z in AT {
        sized(&app, z).await;
        page(&app, &dir, &format!("connect-{z}")).await;
    }

    // The keys, and what is shown for a moment.
    app.set_size(scale::DEFAULT);
    let note = |words: &str| app.size_note.is_visible() && app.size_note.label().starts_with(words);
    for (key, words) in [(gtk::gdk::Key::plus, "120%"), (gtk::gdk::Key::equal, "130%"), (gtk::gdk::Key::KP_Add, "140%"), (gtk::gdk::Key::minus, "130%"), (gtk::gdk::Key::KP_Subtract, "120%"), (gtk::gdk::Key::_0, "110%")] {
        ctrl(&app, key);
        if !note(words) {
            fail(&format!("the key does not give {words} but {}", app.size_note.label()));
        }
    }
    println!("check ok: Ctrl with +, =, \u{2212} and 0 changes the size and shows it");

    app.connect.fill(&server, &token);
    app.connect_with(server.clone(), token.clone()).await;
    until("the newest chat opens", || idle(&app) && last_answer(&app).is_some()).await;
    app.open_settings();
    let root: &gtk::Widget = app.window.upcast_ref();
    click(root, "+");
    until("the row in Settings follows", || app.settings.size_text() == "120%").await;
    click(root, "\u{2212}");
    until("and back", || app.settings.size_text() == "110%").await;
    for z in AT {
        sized(&app, z).await;
        page(&app, &dir, &format!("settings-{z}")).await;
    }
    if pressable(root, "+") {
        fail("there is nothing above 200%");
    }
    app.close_settings();

    // The line at the top of a long page stays there, through every size.
    app.set_size(scale::DEFAULT);
    say(&app, "Write me an essay");
    // It streams for longer than one wait.
    for _ in 0..120 {
        if last_answer(&app).is_some_and(|(t, _, _)| t.contains("Part 60")) {
            break;
        }
        pause(500).await;
    }
    until("a long page", || idle(&app) && last_answer(&app).is_some_and(|(t, e, _)| e == Ending::End && t.contains("Part 60"))).await;
    frames(&app, 3).await;
    pause(700).await;
    let (_, view, all) = app.shell.pane.scroll_position();
    app.shell.pane.scroll_to((all - view) * 0.6);
    pause(300).await;
    let Some(before) = app.shell.pane.top_line() else { fail("no text at the top of the page") };
    for z in [120, 150, 200, 80, 110] {
        sized(&app, z).await;
        until("the page has settled", || !app.shell.pane.holds_place()).await;
        match app.shell.pane.strayed(&before) {
            Some(off) if off.abs() <= 4.0 => println!("check ok: at {z}% the page is still at its line ({off:.1} off)"),
            off => fail(&format!("at {z}% the page left its line: {off:?}")),
        }
    }
    app.open_settings();
    pause(300).await;
    sized(&app, 160).await;
    app.close_settings();
    until("the page has settled", || !app.shell.pane.holds_place()).await;
    match app.shell.pane.strayed(&before) {
        Some(off) if off.abs() <= 4.0 => println!("check ok: nor does it move when the size changes in Settings"),
        off => fail(&format!("after Settings the page left its line: {off:?}")),
    }
    // At its end it stays at its end.
    let (_, view, all) = app.shell.pane.scroll_position();
    app.shell.pane.scroll_to(all - view);
    for z in [200, 80] {
        sized(&app, z).await;
        until("a page at its end stays at its end", || at_end(&app)).await;
    }

    // A long command: at every size Allow works and the text says that it goes on.
    say(&app, "delete everything old");
    until("the long question is on the page", || app.shell.pane.current().is_some_and(|v| v.approvals.len() == 1)).await;
    for z in AT {
        sized(&app, z).await;
        until("Deny is awake", || pressable(root, "Deny")).await;
        if !pressable(root, "Allow") || !text_of(root, "approval-more").is_some_and(|t| t.ends_with(" more lines")) {
            fail(&format!("at {z}% Allow waits, or the text does not say that it goes on"));
        }
        page(&app, &dir, &format!("approval-{z}")).await;
    }
    println!("check ok: at every size Allow works at once");
    let Some(area) = find(root, &|w| w.has_css_class("approval-box")).and_then(|w| w.downcast::<gtk::ScrolledWindow>().ok()) else { fail("no scroll area for the text") };
    let adj = area.vadjustment();
    adj.set_value(adj.upper() - adj.page_size());
    until("Allow still works at the end", || pressable(root, "Allow")).await;
    until("the page shows the buttons", || at_end(&app)).await;
    page(&app, &dir, "approval-end-200").await;
    until("the buttons are awake where they now lie", || pressable(root, "Allow") && pressable(root, "Deny")).await;
    // The pretend server fails the first answer; the second counts.
    click(root, "Deny");
    until("the failed answer can be given again", || app.shell.pane.current().is_some_and(|v| v.answers_failed == 1) && pressable(root, "Deny")).await;
    click(root, "Deny");
    until("Deny lets the run finish", || idle(&app)).await;

    for z in AT {
        app.open_chat("chat-lens", true);
        sized(&app, z).await;
        until("the chat is open", || idle(&app) && last_answer(&app).is_some()).await;
        page(&app, &dir, &format!("chat-{z}")).await;
        app.shell.pane.open_picker();
        pause(400).await;
        if let Some(p) = app.shell.pane.picker_widget() {
            if !save_widget(&app, &p, &dir, &format!("models-{z}")) {
                fail("no picture of the models");
            }
            println!("models at {z}%: {}x{} in a window of {}x{}", p.width(), p.height(), app.window.width(), app.window.height());
        }
        app.shell.pane.close_picker();
        if app.shell.pane.menu_button.is_visible() {
            app.shell.root.set_show_sidebar(true);
            pause(300).await;
            page(&app, &dir, &format!("list-{z}")).await;
            app.shell.close_drawer();
        }
        app.show_all_projects(false);
        page(&app, &dir, &format!("projects-{z}")).await;
        app.open_project("proj-recipes");
        let work = &app.shell.project_page.work;
        until("the project is open", || text_of(root, "changes-total").is_some()).await;
        page(&app, &dir, &format!("project-{z}")).await;
        let auto = &app.shell.project_page.auto;
        auto.switch.emit_activate();
        until("auto ship asks", || has_text(root, "Turn on auto ship?")).await;
        page(&app, &dir, &format!("project-auto-{z}")).await;
        click(root, "Cancel");
        for tab in ["Checks", "Ship"] {
            work.show_tab(tab);
            page(&app, &dir, &format!("project-{}-{z}", tab.to_lowercase())).await;
        }
        work.show_tab("Changes");
        app.open_agents("proj-recipes");
        until("AGENTS.md is open", || !app.shell.agents.edit().text.is_empty()).await;
        page(&app, &dir, &format!("agents-{z}")).await;
        app.open_add_repo();
        let add: gtk::Widget = app.shell.add_repo.root.clone().upcast();
        until("the repos are listed", || has_text(&add, "weather-wall")).await;
        page(&app, &dir, &format!("add-repo-{z}")).await;
        making::press_row(&add, "weather-wall");
        page(&app, &dir, &format!("add-repo-confirm-{z}")).await;
        click(&add, "Back");
        app.open_make_project();
        let make: gtk::Widget = app.shell.make_project.root.clone().upcast();
        until("the draft is there", || pressable(&make, "Create project")).await;
        page(&app, &dir, &format!("make-project-{z}")).await;
    }
    say(&app, "fill the inbox");
    until("the Inbox is filled", || idle(&app)).await;
    for z in AT {
        sized(&app, z).await;
        app.show_inbox();
        until("the Inbox is listed", || app.shell.inbox.drawn().len() >= 7).await;
        until("a short text has Allow, a long one Open", || {
            let rows = app.shell.inbox.drawn();
            let of = |id: &str| rows.iter().find(|(k, _)| k.ends_with(id)).and_then(|r| r.1);
            of("inb-1") == Some(false) && of("inb-2") == Some(true)
        })
        .await;
        page(&app, &dir, &format!("inbox-{z}")).await;
        app.open_chat("chat-lens", true);
    }
    for z in AT {
        sized(&app, z).await;
        app.show_files();
        until("the files are listed", || app.shell.files.drawn().len() == 8).await;
        page(&app, &dir, &format!("files-{z}")).await;
        app.shell.files.open_named("labels.pdf");
        page(&app, &dir, &format!("file-{z}")).await;
        app.show_brain();
        until("the memories are listed", || app.shell.brain.drawn().len() == 5).await;
        page(&app, &dir, &format!("brain-{z}")).await;
        let first = app.shell.brain.drawn().remove(0);
        app.shell.brain.open_item(&app, Kind::Memory, &first);
        page(&app, &dir, &format!("memory-{z}")).await;
        let controls = &app.shell.controls;
        app.show_controls();
        until("the automations are listed", || has_text(controls.root.upcast_ref(), "Seed stock")).await;
        page(&app, &dir, &format!("controls-{z}")).await;
        for (name, part) in [("home", Part::Home), ("approvals", Part::Approvals), ("automation", Part::Automation("seed-stock".into()))] {
            controls.open(&app, part);
            page(&app, &dir, &format!("{name}-{z}")).await;
        }
    }
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}
