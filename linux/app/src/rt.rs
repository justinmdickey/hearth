//! The bridge between the tokio runtime (network) and the GLib main loop (windows).
//!
//! Network work runs on a small tokio runtime. The side that waits for it is a
//! `glib::spawn_future_local` task, so the window never blocks and widget code stays on one thread.

use std::future::Future;
use std::sync::OnceLock;

use tokio::runtime::Runtime;

fn runtime() -> &'static Runtime {
    static RT: OnceLock<Runtime> = OnceLock::new();
    RT.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().thread_name("hearth-net").build().expect("tokio runtime")
    })
}

/// The runtime to hand to the core.
pub fn handle() -> tokio::runtime::Handle {
    runtime().handle().clone()
}

/// Runs `fut` on the network runtime; await the result from the GLib side.
pub async fn net<T, F>(fut: F) -> T
where
    T: Send + 'static,
    F: Future<Output = T> + Send + 'static,
{
    let (tx, rx) = tokio::sync::oneshot::channel();
    runtime().spawn(async move {
        let _ = tx.send(fut.await);
    });
    rx.await.expect("network task dropped")
}
