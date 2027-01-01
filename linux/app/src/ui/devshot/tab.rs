//! `HEARTH_WALK=tab`: Tab stops at one row of a list and then leaves it, the arrow keys go from row
//! to row. GTK is asked to do what those keys do; that needs an active window, so a display with a
//! seat (`weston --fake-seat`).

use super::*;

fn focused(app: &App) -> Option<gtk::Widget> {
    gtk::prelude::RootExt::focus(&app.window)
}

fn one_stop(app: &Rc<App>, what: &str, list: &gtk::ListBox) {
    let row = || focused(app).filter(|w| w.is_ancestor(list)).and_then(|w| w.ancestor(gtk::ListBoxRow::static_type()));
    if !list.child_focus(gtk::DirectionType::TabForward) {
        fail(&format!("{what}: Tab does not come into the list"));
    }
    let first = row();
    let desc2 = |w: &Option<gtk::Widget>| {
        w.as_ref()
            .map(|x| format!("{} class={:?} focusable={} can_focus={}", x.type_(), x.css_classes(), x.is_focusable(), x.can_focus()))
            .unwrap_or_else(|| "none".into())
    };
    let where_ = |w: &Option<gtk::Widget>| {
        w.as_ref().and_then(|r| {
            let mut i = 0;
            let mut c = list.first_child();
            while let Some(x) = c {
                if x == *r {
                    return Some(i);
                }
                i += 1;
                c = x.next_sibling();
            }
            None
        })
    };
    let mut total = 0;
    let mut c = list.first_child();
    while let Some(x) = c {
        total += 1;
        c = x.next_sibling();
    }
    println!(
        "tab trace {what}: after Tab focused={} row_index={:?} total={total}",
        desc2(&focused(app)),
        where_(&row())
    );
    // Tab comes to the row that was last in use, which can be the end of the list.
    for by in [1, -1] {
        if row() == first {
            list.emit_move_cursor(gtk::MovementStep::DisplayLines, by, false, false);
            println!("tab trace {what}: after move {by} focused={}", desc2(&focused(app)));
        }
    }
    let second = row();
    if first.is_none() || second.is_none() || first == second {
        println!(
            "tab debug {what}: first={} second={} focused={}",
            desc2(&first),
            desc2(&second),
            desc2(&focused(app))
        );
        fail(&format!("{what}: the arrow keys do not go from row to row"));
    }
    for (way, name) in [(gtk::DirectionType::TabForward, "Tab"), (gtk::DirectionType::TabBackward, "Shift+Tab")] {
        second.iter().for_each(|r| _ = r.grab_focus());
        // What is in the row comes first.
        for n in 0.. {
            app.window.child_focus(way);
            match row() {
                None => break,
                now if now != second => fail(&format!("{what}: {name} stops at another row")),
                _ if n == 20 => fail(&format!("{what}: {name} does not leave the list")),
                _ => {}
            }
        }
    }
    println!("check ok: {what}: one stop");
}

pub async fn walk(app: Rc<App>, _: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    until("the window is active", || app.window.is_active()).await;
    let side = app.shell.list_widget();
    let Some(list) = side.downcast_ref::<gtk::ListBox>() else { fail("the side list is another widget now") };
    if !list.has_property("tab-behavior") {
        println!("check ok: this GTK stops at every row");
    } else {
        app.shell.root.set_show_sidebar(true);
        until("the side list is shown", || list.is_mapped()).await;
        pause(400).await;
        one_stop(&app, "the side list", list);
        app.shell.close_drawer();
        app.show_all_projects(false);
        let page: gtk::Widget = app.shell.all_projects.root.clone().upcast();
        let rows = || find(&page, &|w| w.is::<gtk::ListBox>() && w.is_mapped() && w.first_child().is_some()).and_downcast::<gtk::ListBox>();
        until("the projects are listed", || rows().is_some()).await;
        pause(400).await;
        rows().iter().for_each(|l| one_stop(&app, "all projects", l));
    }
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}
