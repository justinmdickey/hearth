//! Runs the pretend server on this machine: `hearth-fakehost [port]` (default 18787).

#[tokio::main(flavor = "current_thread")]
async fn main() {
    let port: u16 = std::env::args().nth(1).and_then(|p| p.parse().ok()).unwrap_or(18787);
    let host = hearth_fakehost::FakeHost::start_on(port).await;
    host.set_chunk_ms(60);
    println!("Pretend Hearth server on {} (token: {})", host.url(), hearth_fakehost::TOKEN);
    std::future::pending::<()>().await;
}
