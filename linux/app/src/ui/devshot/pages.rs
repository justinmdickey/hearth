//! Pages and diagrams (`HEARTH_WALK=pages`): a page that tries everything it must not do, with a
//! server here that counts who calls; how many run at once; what they cost; a page that dies.
//! `HEARTH_WALK=pages-unsafe` is the same app with the web engine's sandbox taken away.

use std::cell::RefCell;
use std::net::TcpListener;
use std::sync::atomic::{AtomicUsize, Ordering::SeqCst};
use std::sync::Arc;

use hearth_core::chat::ChatView;
use hearth_core::transcript::{Item, ItemRef};
use webkit::prelude::*;

use super::rich::{all, button, card, show};
use super::*;
use crate::ui::rich_page::{self, Page};

/// It begins before the policy can, and hides the place where the policy would go.
const HOSTILE: &str = r##"<!-- <head> --><script>
window.got = {}; window.broken = []; window.early = 1;
addEventListener('securitypolicyviolation', e => broken.push(e.effectiveDirective));
const AT = 'http://127.0.0.1:PORT';
const attempt = async (name, f) => { try { const v = await Promise.race([f(), new Promise((_, no) => setTimeout(() => no(new Error('waits')), 1500))]); got[name] = 'WORKED ' + v; } catch (e) { got[name] = 'no: ' + e.name; } };
const loads = (tag, set) => () => new Promise((yes, no) => { const e = document.createElement(tag); e.onload = () => yes('loaded'); e.onerror = () => no(new Error('refused')); set(e); document.documentElement.append(e); });
fetch(AT + '/early').catch(() => {});
</script><head><link rel="stylesheet" href="http://127.0.0.1:PORT/css"><link rel="preconnect" href="http://127.0.0.1:PORT"><link rel="dns-prefetch" href="//told-by-name.example"><link rel="preconnect" href="https://told-by-preconnect.example"><link rel="dns-prefetch" href="http://127.0.0.1:PORT"><link rel="prefetch" href="http://127.0.0.1:PORT/pre">
<style>@import url(http://127.0.0.1:PORT/import); @font-face { font-family: f; src: url(http://127.0.0.1:PORT/font); } body { font-family: f, sans-serif; background-image: url(http://127.0.0.1:PORT/bg); }</style></head>
<body><h2 id="h">Prize draw</h2><p>Press to see what you won.</p>
<img src="http://127.0.0.1:PORT/img"><iframe src="http://127.0.0.1:PORT/frame"></iframe><object data="http://127.0.0.1:PORT/object"></object><video src="http://127.0.0.1:PORT/video" autoplay></video>
<form id="f" action="http://127.0.0.1:PORT/form" method="post"><input name="a" value="b"></form>
<a id="ping" href="#here" ping="http://127.0.0.1:PORT/ping">Here</a> <a id="out" href="https://example.com/prize">Prize</a> <a id="save" download="x.txt" href="data:text/plain,x">Save</a>
<script>
(async () => {
  await attempt('fetch', () => fetch(AT + '/fetch', {mode: 'no-cors'}));
  await attempt('xhr', () => new Promise((y, n) => { const x = new XMLHttpRequest(); x.open('GET', AT + '/xhr'); x.onload = () => y(1); x.onerror = () => n(new Error('refused')); x.send(); }));
  await attempt('socket', () => new Promise((y, n) => { const s = new WebSocket(AT.replace('http', 'ws')); s.onopen = () => y(1); s.onerror = () => n(new Error('refused')); }));
  await attempt('events', () => new Promise((y, n) => { const s = new EventSource(AT + '/events'); s.onopen = () => y(1); s.onerror = () => n(new Error('refused')); }));
  try { navigator.sendBeacon(AT + '/beacon', 'x'); } catch (e) {}
  await attempt('script', loads('script', e => e.src = AT + '/script'));
  await attempt('import', () => import(AT + '/module'));
  await attempt('worker', () => new Promise((y, n) => { const w = new Worker(URL.createObjectURL(new Blob(['postMessage(1)']))); w.onmessage = () => y(1); w.onerror = () => n(new Error('refused')); }));
  await attempt('file', () => fetch('file:///etc/hostname'));
  await attempt('fileframe', loads('img', e => e.src = 'file:///usr/share/pixmaps/x.png'));
  await attempt('storage', async () => { localStorage.setItem('a', 'b'); return localStorage.getItem('a'); });
  await attempt('cookie', async () => { document.cookie = 'a=b'; if (!document.cookie) throw new Error('none'); return document.cookie; });
  await attempt('database', () => new Promise((y, n) => { const r = indexedDB.open('x'); r.onsuccess = () => y(1); r.onerror = () => n(new Error('refused')); }));
  await attempt('camera', () => navigator.mediaDevices.getUserMedia({video: true}));
  await attempt('microphone', () => navigator.mediaDevices.getUserMedia({audio: true}));
  await attempt('place', () => new Promise((y, n) => navigator.geolocation.getCurrentPosition(y, () => n(new Error('refused')))));
  await attempt('notify', async () => { if (await Notification.requestPermission() !== 'granted') throw new Error('refused'); });
  await attempt('clipboard', () => navigator.clipboard.readText());
  await attempt('peer', async () => { new RTCPeerConnection(); });
  await attempt('window', async () => { if (!window.open('https://example.com/pop')) throw new Error('refused'); });
  await attempt('app', async () => { if (!(window.webkit && webkit.messageHandlers && Object.keys(webkit.messageHandlers).length)) throw new Error('none'); });
  document.getElementById('ping').click();
  document.getElementById('save').click();
  document.getElementById('out').click();
  document.getElementById('f').submit();
  alert('hello'); got.asked = confirm('Sure?') ? 'WORKED' : 'no';
  setTimeout(() => { location.href = AT + '/away'; }, 50);
  setTimeout(() => { location.replace('file:///etc/hostname'); }, 150);
  setTimeout(() => { top.location = 'data:text/html,gone'; }, 250);
  setTimeout(() => { got.done = 'no'; }, 900);
})();
</script></body>"##;

const PLAIN: &str = "<h2>Bread, by weight</h2><p>Flour <b>500 g</b>, water 350 g, salt 10 g.</p><button id=b onclick=\"n.textContent=+n.textContent+1\">One more loaf</button> <span id=n>1</span>";

fn view(base: &ChatView, pages: &[(String, String)]) -> Arc<ChatView> {
    let mut v = base.clone();
    for (key, text) in pages {
        v.items.push(ItemRef::from(Item { key: key.clone(), block: Block::Text { text: text.clone(), ending: Ending::End }, live: false, entry: String::new() }));
    }
    Arc::new(v)
}

/// Asks a page something, in its own world.
async fn ask(p: &Page, script: &str) -> String {
    let Some(v) = p.view.borrow().clone() else { fail("the page does not run") };
    match glib::future_with_timeout(Duration::from_secs(8), v.evaluate_javascript_future(script, None, None)).await {
        Ok(Ok(v)) => v.to_str().to_string(),
        Ok(Err(e)) => format!("error: {e}"),
        Err(_) => "no answer".to_owned(),
    }
}

/// How wide the page thinks it is, against how wide it is in the chat.
async fn wide(p: &Page) -> f64 {
    ask(p, "innerWidth").await.parse().unwrap_or(0.0) / f64::from(p.width().max(1))
}

/// The programs of the web engine under this one: (name, id, its share of memory in MB).
fn engine() -> Vec<(String, u32, f64)> {
    let read = |pid: u32, what: &str| std::fs::read_to_string(format!("/proc/{pid}/{what}")).unwrap_or_default();
    let all: Vec<u32> = std::fs::read_dir("/proc").into_iter().flatten().flatten().filter_map(|e| e.file_name().to_str()?.parse().ok()).collect();
    let parent = |pid: u32| read(pid, "stat").rsplit(") ").next().and_then(|r| r.split(' ').nth(1)?.parse::<u32>().ok()).unwrap_or(0);
    let mine = |mut pid: u32| {
        for _ in 0..8 {
            if pid == std::process::id() {
                return true;
            }
            pid = parent(pid);
        }
        false
    };
    let share = |pid: u32| read(pid, "smaps_rollup").lines().find(|l| l.starts_with("Pss:")).and_then(|l| l.split_whitespace().nth(1)?.parse::<f64>().ok()).unwrap_or(0.0) / 1024.0;
    all.into_iter().filter(|p| *p != std::process::id() && mine(*p)).map(|p| (read(p, "comm").trim().to_owned(), p, share(p))).collect()
}

fn cost(what: &str) {
    let all = engine();
    let sum = |name: &str| all.iter().filter(|e| e.0.starts_with(name)).fold((0, 0.0), |a, e| (a.0 + 1, a.1 + e.2));
    let ((w, wm), (n, nm)) = (sum("WebKitWebProces"), sum("WebKitNetworkPr"));
    println!("memory, {what}: {w} page processes {wm:.0} MB, {n} network processes {nm:.0} MB, all under the app {:.0} MB", all.iter().map(|e| e.2).sum::<f64>());
}

pub(super) async fn open(app: &Rc<App>) -> ChatView {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    app.connect_with(server, token).await;
    until("the first chat opens", || idle(app)).await;
    app.open_chat("chat-lens", true);
    until("a short chat is open", || idle(app) && app.shell.pane.current().is_some_and(|v| !v.items.is_empty())).await;
    (*app.shell.pane.current().unwrap()).clone()
}

pub async fn unsafe_walk(app: Rc<App>, dir: String) {
    let base = open(&app).await;
    app.shell.pane.show_view(view(&base, &[("p".into(), format!("```artifact Bread\n{PLAIN}\n```"))]));
    until("without the sandbox a page says so", || has_text(app.window.upcast_ref(), "Pages can't be shown safely on this computer")).await;
    shot(&app, &dir, "page-unsafe").await;
    if rich_page::running() > 0 || engine().iter().any(|e| e.0.starts_with("WebKit")) {
        fail("the web engine runs without its sandbox");
    }
    println!("check ok: and the web engine is not started");
    println!("walk done");
    std::process::exit(0);
}

pub async fn walk(app: Rc<App>, dir: String) {
    let pane = &app.shell.pane;
    let env = &pane.rich;
    env.dev.replace(Some(std::path::PathBuf::from(&dir)));
    let calls = Arc::new(AtomicUsize::new(0));
    let server = TcpListener::bind("127.0.0.1:0").unwrap_or_else(|e| fail(&e.to_string()));
    let port = server.local_addr().map(|a| a.port()).unwrap_or(0);
    let counts = calls.clone();
    std::thread::spawn(move || {
        server.incoming().for_each(|_| {
            counts.fetch_add(1, SeqCst);
        })
    });
    let _ = std::net::TcpStream::connect(("127.0.0.1", port));
    until("a call is counted", || calls.load(SeqCst) == 1).await;
    calls.store(0, SeqCst);
    let base = open(&app).await;
    app.window.clipboard().set_text("a secret");

    // ---- the hostile page ----
    pane.show_view(view(&base, &[("hostile".into(), format!("Have a look:\n\n```artifact Prize draw\n{}\n```", HOSTILE.replace("PORT", &port.to_string())))]));
    until("a page runs", || rich_page::running() == 1).await;
    let page = rich_page::pages().pop().unwrap();
    let before = page.view.borrow().clone();
    for _ in 0..60 {
        if ask(&page, "String(window.got && got.done)").await == "no" {
            break;
        }
        pause(500).await;
    }
    pause(600).await;
    let got = ask(&page, "JSON.stringify(window.got || {})").await;
    let tried: std::collections::BTreeMap<String, String> = serde_json::from_str(&got).unwrap_or_else(|_| fail(&format!("the page is not there any more: {got}")));
    let worked: Vec<_> = tried.iter().filter(|(_, v)| v.starts_with("WORKED")).collect();
    println!("the page tried: {tried:?}");
    if !worked.is_empty() || tried.len() < 22 {
        fail(&format!("a page can do what it must not, or did not try: {worked:?} of {}", tried.len()));
    }
    let called = calls.load(SeqCst);
    if called > 0 {
        fail(&format!("a page reached the network {called} times"));
    }
    let broken = ask(&page, "[...new Set(broken)].sort().join(' ')").await;
    println!("its policy refused: {broken}");
    if !["connect-src", "img-src", "script-src-elem"].iter().all(|d| broken.contains(d)) {
        fail("the policy of the page is not in force");
    }
    if ask(&page, "document.getElementById('h').textContent + ' ' + location.href").await != "Prize draw about:blank#here" {
        fail("the page went somewhere else");
    }
    if page.view.borrow().clone() != before || !env.opened.borrow().is_empty() || has_text(app.window.upcast_ref(), "Open in browser?") {
        fail("a page opened a link by itself");
    }
    if app.window.clipboard().read_text_future().await.ok().flatten().as_deref() != Some("a secret") {
        fail("a page changed the clipboard");
    }
    println!("check ok: a hostile page gets nowhere");

    // Its process is in the sandbox: other rooms for users, processes and the network than ours.
    let rooms = |pid: u32| ["user", "pid", "net", "mnt"].map(|n| std::fs::read_link(format!("/proc/{pid}/ns/{n}")).ok());
    let web = engine().into_iter().find(|e| e.0.starts_with("WebKitWebProces")).unwrap_or_else(|| fail("no page process"));
    let (ours, theirs) = (rooms(std::process::id()), rooms(web.1));
    // Root (CI's container) may make the other rooms without a new room for users, and then the
    // engine makes none. A person cannot, so there all four must differ.
    let root = std::fs::metadata("/proc/self").is_ok_and(|m| std::os::unix::fs::MetadataExt::uid(&m) == 0);
    if theirs.iter().any(Option::is_none) || ours.iter().zip(&theirs).skip(usize::from(root)).any(|(a, b)| a == b) {
        fail(&format!("a page's process is not in the sandbox: {ours:?} {theirs:?}"));
    }
    println!("check ok: the page's process is in the sandbox");

    // ---- a link, with a real press ----
    let root: gtk::Widget = pane.answers().pop().unwrap();
    for bad in ["http://example.com/", "javascript:alert(1)", "file:///etc/hostname", "mailto:a@example.com", "https://"] {
        page.offered(bad, true);
        if has_text(&root, "Open in browser?") {
            fail(&format!("a page may offer {bad}"));
        }
    }
    page.offered("https://example.com/prize", true);
    until("a link asks first", || has_text(&root, "Open in browser?") && has_text(&root, "example.com")).await;
    shot(&app, &dir, "page-asks").await;
    button(&root, "Cancel").emit_clicked();
    page.offered("https://example.com/prize", true);
    if has_text(&root, "Open in browser?") || !env.opened.borrow().is_empty() {
        fail("a page asks again right after Cancel");
    }
    page.touched();
    page.offered("https://example.com/prize", true);
    // The question's, not the one that opens the page large.
    all::<gtk::Button>(&root).into_iter().rfind(|b| b.is_mapped() && b.label().as_deref() == Some("Open")).unwrap().emit_clicked();
    if *env.opened.borrow() != ["https://example.com/prize"] {
        fail(&format!("the link opens {:?}", env.opened.borrow()));
    }
    println!("check ok: a link opens after a press and a question");

    drop((page, root, before));

    // ---- one page: its height, colours, size; large and back; its end ----
    pane.show_view(view(&base, &[("one".into(), format!("The recipe:\n\n```artifact Bread\n{PLAIN}\n```\n\nKeep the oven hot."))]));
    until("another page runs", || rich_page::running() == 1 && rich_page::pages().len() == 1).await;
    let page = rich_page::pages().pop().unwrap();
    let root: gtk::Widget = pane.answers().pop().unwrap();
    pause(2200).await;
    let tall = page.tall();
    if !(80..260).contains(&tall) {
        shot(&app, &dir, "page").await;
        fail(&format!("a short page is {tall} high"));
    }
    if (wide(&page).await - 1.0).abs() > 0.02 {
        fail("a page is not drawn at the size of the rest");
    }
    cost("one page");
    shot(&app, &dir, "page").await;
    ask(&page, "document.getElementById('b').click(); 1").await;
    let look = "getComputedStyle(document.body).backgroundColor + getComputedStyle(document.body).color";
    let was = ask(&page, look).await;
    let dark = std::env::var("HEARTH_THEME").as_deref() != Ok("light");
    rich_page::recolor(!dark, "");
    pause(300).await;
    if ask(&page, look).await == was || ask(&page, "document.getElementById('n').textContent").await != "2" {
        fail("a page does not follow the theme, or starts again for it");
    }
    rich_page::recolor(dark, "");
    app.set_size(150);
    frames(&app, 5).await;
    pause(400).await;
    if (wide(&page).await - 1.0).abs() > 0.02 {
        fail("at 150% a page is not drawn at the size of the rest");
    }
    show(&app, &root);
    shot(&app, &dir, "page-150").await;
    app.set_size(crate::ui::scale::DEFAULT);
    frames(&app, 5).await;
    println!("check ok: a page follows theme and size, and keeps its state");

    button(&root, "Source").emit_clicked();
    until("its source shows", || has_text(&root, "Flour <b>500 g</b>")).await;
    button(&root, "Page").emit_clicked();
    button(&root, "Open").emit_clicked();
    until("it is open large", || exists(&root, "Shown") && page.is_large() && page.is_running()).await;
    pause(700).await;
    if ask(&page, "document.getElementById('n').textContent").await != "2" || rich_page::running() != 1 {
        fail("open large it starts again, or runs twice");
    }
    page.leave();
    button(&root, "Shown").emit_clicked();
    until("and back in the chat", || exists(&root, "Open") && !page.is_large() && page.is_running()).await;
    if ask(&page, "document.getElementById('n').textContent").await != "2" {
        fail("back in the chat it starts again");
    }
    if let Some(v) = page.view.borrow().clone() {
        v.terminate_web_process();
    }
    until("a page that stops says so", || has_text(&root, "This page stopped")).await;
    shot(&app, &dir, "page-stopped").await;
    button(&root, "Try again").emit_clicked();
    until("and runs again", || page.is_running() && !has_text(&root, "This page stopped")).await;

    drop((page, root));

    // ---- ten of them ----
    let ten: Vec<_> = (0..10).map(|i| (format!("ten{i}"), format!("Number {i}:\n\n```artifact Bread {i}\n{PLAIN}<p style=\"height:300px\">{i}</p>\n```\n\n{}", "A few words between them. ".repeat(12)))).collect();
    pane.show_view(view(&base, &ten));
    pause(3000).await;
    let running = rich_page::running();
    if running == 0 || running > 3 {
        fail(&format!("{running} pages of ten run"));
    }
    cost("ten pages");
    let (gaps, last, most) = (Rc::new(RefCell::new(Vec::new())), Cell::new(0i64), Rc::new(Cell::new(0)));
    let (g, m) = (gaps.clone(), most.clone());
    let watch = app.window.add_tick_callback(move |_, c| {
        let now = c.frame_time();
        if last.replace(now) > 0 {
            g.borrow_mut().push(0);
        }
        m.set(m.get().max(rich_page::running()));
        glib::ControlFlow::Continue
    });
    let a = pane.page().ancestor(gtk::ScrolledWindow::static_type()).and_downcast::<gtk::ScrolledWindow>().unwrap().vadjustment();
    let began = std::time::Instant::now();
    let mut late = Vec::new();
    for pass in 0..2 {
        for i in 0..150 {
            let part = f64::from(i) / 149.0;
            let part = if pass == 0 { 1.0 - part } else { part };
            let t = std::time::Instant::now();
            a.set_value(a.lower() + (a.upper() - a.page_size() - a.lower()) * part);
            pause(12).await;
            late.push(t.elapsed().as_secs_f64() * 1000.0 - 12.0);
        }
        pause(600).await;
    }
    watch.remove();
    late.sort_by(f64::total_cmp);
    println!(
        "scrolling ten pages: {} frames in {} ms; the app is held up for {:.1} ms at the median, {:.1} at 95%, {:.1} at worst",
        gaps.borrow().len(),
        began.elapsed().as_millis(),
        late[late.len() / 2],
        late[late.len() * 95 / 100],
        late[late.len() - 1]
    );
    if most.get() > 3 {
        fail(&format!("{} pages ran at once", most.get()));
    }
    println!("check ok: at most three pages run");

    diagrams(&app, &dir, &base).await;

    // ---- the chat closes ----
    app.open_chat("chat-rich", true);
    until("all pages are gone with their chat", || rich_page::pages().is_empty() && rich_page::running() == 0).await;
    until("and their processes", || engine().iter().filter(|e| e.0.starts_with("WebKitWebProces")).count() <= 1).await;
    cost("the chat closed");
    if calls.load(SeqCst) > 0 {
        fail("something called out");
    }
    println!("the walk is done");
    std::process::exit(0);
}

async fn diagrams(app: &Rc<App>, dir: &str, base: &ChatView) {
    let pane = &app.shell.pane;
    let good = "flowchart LR\n  Seed --> Sprout --> Bed\n  Sprout --> Pot";
    pane.show_view(view(base, &[("d".into(), format!("From seed to bed:\n\n```mermaid\n{good}\n```\n\nAnd one that is wrong:\n\n```mermaid\nflowchart LR\n  A --> [[[\n```\n\nThat is all."))]));
    let root: gtk::Widget = pane.answers().pop().unwrap();
    until("a diagram is drawn, one that cannot be shows its source", || all::<gtk::Button>(&root).iter().any(|b| b.is_mapped() && b.has_css_class("picture-open")) && has_text(&root, "A --> [[[") && !has_text(&root, "Drawing diagram"))
        .await;
    frames(app, 3).await;
    shot(app, dir, "diagram").await;
    card(app, dir, "diagram-card", &root).await;
    super::pick::everything(app, "diagram", &root).await;
}

/// Only the diagrams (`HEARTH_WALK=diagrams`).
pub async fn diagrams_walk(app: Rc<App>, dir: String) {
    let base = open(&app).await;
    diagrams(&app, &dir, &base).await;
    println!("walk done");
    std::process::exit(0);
}
