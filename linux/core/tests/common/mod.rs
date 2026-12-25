//! Shared helpers for the tests that run against the pretend server.
#![allow(dead_code)]

use std::sync::Arc;
use std::time::Duration;

use hearth_core::chat::{Chat, ChatOptions, ChatView};
use hearth_core::link::{Link, LinkOptions, LinkState};
use hearth_core::transcript::Block;
use hearth_core::ServerUrl;
use hearth_fakehost::FakeHost;
use tokio::sync::watch;

pub const WAIT: Duration = Duration::from_secs(10);

pub fn fast() -> LinkOptions {
    LinkOptions {
        client_version: "test".into(),
        backoff_base_ms: 20,
        backoff_max_ms: 100,
        request_timeout: Duration::from_secs(5),
        connect_timeout: Duration::from_secs(5),
        ping_every: Duration::from_secs(20),
        stable_after: Duration::ZERO,
        gap_settle: Duration::from_millis(60),
    }
}

pub fn link_to(host: &FakeHost, token: &str) -> Link {
    let server = ServerUrl::normalize(&host.url()).unwrap();
    Link::start(&tokio::runtime::Handle::current(), server, token.to_owned(), fast())
}

pub fn open(link: &Link, host: &FakeHost, chat: &str, cache: Option<hearth_core::cache::Cache>) -> Chat {
    open_with(link, host, chat, cache, ChatOptions { send_timeout: Duration::from_secs(5), ..ChatOptions::default() })
}

pub fn open_with(link: &Link, host: &FakeHost, chat: &str, cache: Option<hearth_core::cache::Cache>, options: ChatOptions) -> Chat {
    Chat::open(&tokio::runtime::Handle::current(), link.clone(), &host.url(), &host.session_of(chat), cache, options)
}

/// The chats of a connection, as the app holds them.
pub fn hub(link: &Link, host: &FakeHost, cache: &hearth_core::cache::Cache) -> hearth_core::hub::Hub {
    let options = ChatOptions { send_timeout: Duration::from_millis(600), ..ChatOptions::default() };
    hearth_core::hub::Hub::new(&tokio::runtime::Handle::current(), link.clone(), &host.url(), Some(cache.clone()), options)
}

/// Waits until `done` holds, or panics saying what was waited for.
pub async fn eventually(what: &str, done: impl Fn() -> bool) {
    let end = tokio::time::Instant::now() + WAIT;
    while !done() {
        assert!(tokio::time::Instant::now() < end, "timed out waiting for: {what}");
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
}

/// Waits until the link state satisfies `want`, or panics with what it was.
pub async fn link_until(link: &Link, what: &str, want: impl Fn(&LinkState) -> bool) -> LinkState {
    let mut rx = link.state();
    let found = tokio::time::timeout(WAIT, async {
        loop {
            {
                let now = rx.borrow_and_update().clone();
                if want(&now) {
                    return now;
                }
            }
            if rx.changed().await.is_err() {
                panic!("the link ended while waiting for: {what}");
            }
        }
    })
    .await;
    match found {
        Ok(s) => s,
        Err(_) => panic!("timed out waiting for: {what}; the link is {:?}", *link.state().borrow()),
    }
}

/// Waits until the chat view satisfies `want`, or panics with what it showed.
pub async fn until(rx: &mut watch::Receiver<Arc<ChatView>>, what: &str, want: impl Fn(&ChatView) -> bool) -> Arc<ChatView> {
    let found = tokio::time::timeout(WAIT, async {
        loop {
            {
                let now = rx.borrow_and_update().clone();
                if want(&now) {
                    return now;
                }
            }
            if rx.changed().await.is_err() {
                panic!("the chat ended while waiting for: {what}");
            }
        }
    })
    .await;
    match found {
        Ok(v) => v,
        Err(_) => {
            let v = rx.borrow().clone();
            panic!("timed out waiting for: {what}\nlines: {:#?}\noutbox: {:?}\nsource: {:?} status: {:?} notice: {:?}", lines(&v), v.outbox, v.source, v.status, v.notice)
        }
    }
}

/// The conversation as short lines: `U:` the person, `A:` the assistant, `S:` a step, `N:` a note.
pub fn lines(v: &ChatView) -> Vec<String> {
    v.items
        .iter()
        .map(|i| match &i.block {
            Block::User { text, .. } => format!("U:{text}"),
            Block::Text { text, .. } => format!("A:{text}"),
            Block::Step(s) => format!("S:{}:{:?}", s.name, s.state),
            Block::Subagent(s) => format!("S:{}:{:?}", s.description, s.state),
            Block::Note(n) => format!("N:{n}"),
            Block::Layout(c) => format!("L:{}", c.note),
            Block::Compacted { before, .. } => format!("C:{before}"),
            Block::Automation(name) => format!("R:{name}"),
            Block::LiveCard(made) => format!("L:{}", made.id),
        })
        .collect()
}

pub fn count(v: &ChatView, line: &str) -> usize {
    lines(v).iter().filter(|l| l.as_str() == line).count()
}
