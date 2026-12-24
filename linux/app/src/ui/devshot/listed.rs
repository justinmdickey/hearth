//! `HEARTH_WALK=listed`: every list that does not come says so and reads again by "Try again"; an
//! empty one says "none" only when the server gave it.

use super::*;
use crate::ui::View;
use std::io::{Read, Write};

/// Tells the pretend server which addresses fail from now on.
fn broken(app: &App, paths: &[&str]) {
    let server = app.dev.clone().map(|d| d.0).unwrap_or_default();
    let at = server.trim_start_matches("http://").trim_end_matches('/').to_owned();
    let body = paths.join("\n");
    let told = std::net::TcpStream::connect(&at).and_then(|mut line| {
        write!(line, "POST /pretend/broken HTTP/1.1\r\nHost: {at}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len())?;
        let mut answer = String::new();
        line.read_to_string(&mut answer).map(|_| answer)
    });
    if !told.as_ref().is_ok_and(|a| a.starts_with("HTTP/1.1 204")) {
        fail(&format!("the pretend server does not break: {told:?}"));
    }
}

/// What a page says about a server that does not answer, in every place it says so.
fn troubles(page: &gtk::Widget) -> Vec<String> {
    let said = |l: &gtk::Label| ["Couldn’t", "Couldn't", "Can’t reach", "Offline"].iter().any(|w| l.text().contains(w));
    rich::all::<gtk::Label>(page).iter().filter(|l| l.is_mapped() && said(l)).map(|l| l.text().to_string()).collect()
}

/// The server fails at everything: each page says it once.
async fn once_each(app: &Rc<App>, dir: &str) {
    use crate::ui::controls::Part;
    let s = &app.shell;
    let part = |p: Part| {
        app.show_controls();
        s.controls.open(app, p);
    };
    type Page<'a> = (&'a str, &'a gtk::Widget, &'a dyn Fn());
    let pages: [Page; 7] = [
        ("files", s.files.root.upcast_ref(), &|| app.show_files()),
        ("inbox", s.inbox.root.upcast_ref(), &|| app.show_inbox()),
        ("brain", s.brain.root.upcast_ref(), &|| app.show_brain()),
        ("controls", s.controls.root.upcast_ref(), &|| part(Part::List)),
        ("approvals", s.controls.root.upcast_ref(), &|| part(Part::Approvals)),
        ("home", s.controls.root.upcast_ref(), &|| part(Part::Home)),
        ("all-projects", s.all_projects.root.upcast_ref(), &|| app.show_all_projects(false)),
    ];
    for (name, page, open) in pages {
        open();
        pause(700).await;
        shot(app, dir, &format!("out-{name}")).await;
        let said = troubles(page);
        println!("out {name}: {said:?}");
        if said.len() > 1 {
            fail(&format!("{name} says {} times that the server does not answer: {said:?}", said.len()));
        }
    }
}

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    let root: gtk::Widget = app.shell.root.clone().upcast();
    let side: gtk::Widget = app.shell.list.clone().upcast();
    let narrow = app.window.width() < 720;

    // The chats, at the first connection.
    broken(&app, &["/api/chats"]);
    app.connect_with(server, token).await;
    if narrow {
        app.shell.root.set_show_sidebar(true);
    }
    until("the chats did not come", || has_text(&side, "Couldn’t load the chats") && !has_text(&side, "No chats")).await;
    shot(&app, &dir, "chats").await;
    broken(&app, &["/api/projects"]);
    click(&side, "Try again");
    until("the chats are here, the projects are not", || !has_text(&side, "Couldn’t load the chats") && has_text(&side, "Couldn’t load the projects")).await;
    until("a chat is open", || idle(&app)).await;
    if narrow {
        app.shell.root.set_show_sidebar(true);
    }
    pause(400).await;
    shot(&app, &dir, "projects").await;

    app.show_all_projects(false);
    let page: gtk::Widget = app.shell.all_projects.root.clone().upcast();
    until("the page says it too, of both lists", || has_text(&page, "Couldn’t load the projects") && has_text(&page, "Couldn’t load the archived projects") && !has_text(&page, "No projects yet")).await;
    pause(400).await;
    shot(&app, &dir, "all-projects").await;
    broken(&app, &[]);
    click(&page, "Try again");
    until("both are here", || !has_text(&page, "Couldn’t load") && has_text(&page, "Garden planner") && !has_text(&side, "Couldn’t load")).await;

    // Projects that were here stay when a later look fails.
    broken(&app, &["/api/projects"]);
    app.retry_lists();
    pause(700).await;
    if !has_text(&page, "Garden planner") || has_text(&page, "Couldn’t load the projects") {
        fail("a look that failed took the projects away");
    }

    // The search in the messages.
    broken(&app, &["/api/chats/search"]);
    app.shell.open_search();
    if narrow {
        app.shell.root.set_show_sidebar(true);
    }
    app.shell.search.set_text("q");
    until("one letter is not searched", || has_text(&side, "Type two letters")).await;
    app.shell.search.set_text("lens");
    until("the messages were not searched, the titles were", || has_text(&side, "Couldn’t search the messages") && has_text(&side, "Camera lens research")).await;
    pause(400).await;
    shot(&app, &dir, "search").await;
    broken(&app, &[]);
    click(&side, "Try again");
    until("now they are", || has_text(&side, "MESSAGES") && !has_text(&side, "Couldn’t search")).await;
    app.shell.search.set_text("zzzz");
    until("no matches", || has_text(&side, "No matches")).await;
    app.end_search();

    // The Brain.
    broken(&app, &["/api/brain"]);
    app.show_brain();
    until("the memory did not come", || has_text(&root, "Couldn’t load the memory")).await;
    pause(400).await;
    shot(&app, &dir, "brain").await;
    broken(&app, &[]);
    click(app.shell.brain.root.upcast_ref(), "Try again");
    until("now it is", || !has_text(&root, "Couldn’t load the memory") && app.session.borrow().as_ref().is_some_and(|s| s.brain.loaded)).await;

    // Controls: the past answers alone, then the automations.
    broken(&app, &["/api/approvals/log", "/api/brain/automations"]);
    app.show_controls();
    until("the automations did not come", || has_text(&root, "Couldn’t load the automations")).await;
    pause(400).await;
    shot(&app, &dir, "controls").await;
    app.shell.controls.open(&app, crate::ui::controls::Part::Approvals);
    until("nor the past answers", || has_text(&root, "Couldn’t load the past approvals") && !has_text(&root, "Nothing yet")).await;
    shot(&app, &dir, "approvals").await;
    broken(&app, &[]);
    click(app.shell.controls.root.upcast_ref(), "Try again");
    until("they are here", || !has_text(&root, "Couldn’t load the past approvals")).await;

    // Everything fails, with the lists of some pages here from before.
    broken(&app, &["/api"]);
    once_each(&app, &dir).await;
    broken(&app, &[]);

    // An empty chat says so; one made here a moment ago does not.
    app.new_chat();
    until("a new chat", || app.shows(&View::Chat) && app.shell.pane.is_blank()).await;
    pause(900).await;
    if has_text(&root, "No messages yet") {
        fail("a new chat waits for its first message, it does not say that it is empty");
    }
    if let Some(s) = app.session.borrow_mut().as_mut() {
        s.fresh = None;
    }
    app.retry_lists();
    until("an empty chat says so", || has_text(&root, "No messages yet")).await;
    shot(&app, &dir, "empty").await;
    say(&app, "Hello");
    until("and no more once there is one", || idle(&app) && !has_text(&root, "No messages yet")).await;
    println!("walk ok: listed");
    app.end_session();
    std::process::exit(0);
}
