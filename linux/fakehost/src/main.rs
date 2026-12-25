//! Runs the pretend server on this machine: `hearth-fakehost [port] [ms between words]`
//! (defaults 18787 and 60). `hearth-fakehost key` prints the key its pretend releases are signed with.

#[tokio::main(flavor = "current_thread")]
async fn main() {
    if std::env::args().nth(1).as_deref() == Some("key") {
        println!("{}", hearth_fakehost::release_key());
        return;
    }
    let port: u16 = std::env::args().nth(1).and_then(|p| p.parse().ok()).unwrap_or(18787);
    let host = hearth_fakehost::FakeHost::start_on(port).await;
    host.set_chunk_ms(std::env::args().nth(2).and_then(|p| p.parse().ok()).unwrap_or(60));
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(0);
    host.spread_over_days(now);
    // A message with these words is refused, to see a message come back into the box.
    host.refuse_prompts_containing("refuse this");
    // And one with these makes the server go away for a few seconds, to see a message wait.
    host.drop_on_prompts_containing("drop the line", 4000);
    // The first answer to a question fails, to see its buttons come back.
    host.fail_next_answers(1);
    // `HEARTH_FAKE_LONG=2000` adds a chat with that many stored messages, for measuring.
    if let Some(n) = std::env::var("HEARTH_FAKE_LONG").ok().and_then(|n| n.parse().ok()) {
        host.add_long_chat(n);
    }
    // `HEARTH_FAKE_MIXED=500` adds one with cards, code and pictures among them.
    if let Some(n) = std::env::var("HEARTH_FAKE_MIXED").ok().and_then(|n| n.parse().ok()) {
        host.add_mixed_chat(n);
    }
    // `HEARTH_FAKE_MANY=10`: that many copies of it, to open one after another.
    if let Some(n) = std::env::var("HEARTH_FAKE_MANY").ok().and_then(|n| n.parse().ok()) {
        host.copy_long_chat(n);
    }
    // `HEARTH_FAKE_DELAY=40`: every request takes that many ms longer, as one over a network does.
    if let Some(ms) = std::env::var("HEARTH_FAKE_DELAY").ok().and_then(|n| n.parse().ok()) {
        host.answer_after(ms);
    }
    // `HEARTH_FAKE_RICH=1` adds a chat with a reply of every kind of card.
    if std::env::var("HEARTH_FAKE_RICH").is_ok_and(|v| !v.is_empty()) {
        host.add_rich_chat();
    }
    // `HEARTH_FAKE_PIECES=1` adds a chat whose replies set values, draw and count down.
    if std::env::var("HEARTH_FAKE_PIECES").is_ok_and(|v| !v.is_empty()) {
        host.add_pieces_chat();
    }
    // `HEARTH_FAKE_ACTS=1` adds a chat whose replies are answered in place.
    if std::env::var("HEARTH_FAKE_ACTS").is_ok_and(|v| !v.is_empty()) {
        host.add_acts_chat();
    }
    // `HEARTH_FAKE_FIND=120`: a chat with that many messages, some of them about garlic, to search in.
    if let Some(n) = std::env::var("HEARTH_FAKE_FIND").ok().and_then(|n| n.parse().ok()) {
        host.add_garden_chat(n);
    }
    // `HEARTH_FAKE_PARTS=1`: a chat that changes engine keeps its earlier part and gets a handoff.
    if std::env::var("HEARTH_FAKE_PARTS").is_ok_and(|v| !v.is_empty()) {
        host.split_chats();
    }
    // `HEARTH_FAKE_OWN=1`: a chat on Kindle Code can answer with the Ember models and go back.
    if std::env::var("HEARTH_FAKE_OWN").is_ok_and(|v| !v.is_empty()) {
        host.own_models();
    }
    // `HEARTH_FAKE_LIVE=1`: it has live cards; "lay out live cards" puts them on Home, "lay out this page" on the page of the chat's project,
    // "show a live card", "show a live graph" and "make a live card" in the chat.
    if std::env::var("HEARTH_FAKE_LIVE").is_ok_and(|v| !v.is_empty()) {
        host.live_cards();
    }
    // `HEARTH_FAKE_OFF=ember-large`: that model is switched off for the profile.
    if let Some(model) = std::env::var("HEARTH_FAKE_OFF").ok().filter(|v| !v.is_empty()) {
        host.switch_off(&model);
    }
    println!("Pretend Hearth server on {} (token: {})", host.url(), hearth_fakehost::TOKEN);
    std::future::pending::<()>().await;
}
