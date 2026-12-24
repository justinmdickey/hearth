//! The bridge between the tokio runtime (network) and the GLib main loop (windows).
//!
//! Network work runs on a small tokio runtime. The side that waits for it is a
//! `glib::spawn_future_local` task, so the window never blocks and widget code stays on one thread.

use std::future::Future;
use std::sync::OnceLock;

use hearth_core::api::ApiError;
use hearth_core::secrets::KeyringProblem;
use hearth_core::update::UpdateError;
use hearth_core::wire::WireError;
use tokio::runtime::Runtime;

fn runtime() -> &'static Runtime {
    static RT: OnceLock<Runtime> = OnceLock::new();
    RT.get_or_init(|| tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().thread_name("hearth-net").build().expect("tokio runtime"))
}

/// The runtime to hand to the core.
pub fn handle() -> tokio::runtime::Handle {
    runtime().handle().clone()
}

/// What a result says when the task that was to bring it broke (a bug in it, say): an error as
/// any other, so the window lives on and can be tried again.
pub trait Lost {
    fn lost() -> Self;
}

impl Lost for () {
    fn lost() {}
}

impl<T> Lost for Option<T> {
    fn lost() -> Self {
        None
    }
}

impl<T, E: Lost> Lost for Result<T, E> {
    fn lost() -> Self {
        Err(E::lost())
    }
}

impl<A: Lost, B: Lost> Lost for (A, B) {
    fn lost() -> Self {
        (A::lost(), B::lost())
    }
}

impl Lost for ApiError {
    fn lost() -> Self {
        ApiError::NotHearth
    }
}

impl Lost for hearth_core::questions::Outcome {
    fn lost() -> Self {
        hearth_core::questions::Outcome::Failed("That wasn’t taken".to_owned())
    }
}

impl Lost for WireError {
    fn lost() -> Self {
        WireError::Timeout
    }
}

impl Lost for UpdateError {
    fn lost() -> Self {
        UpdateError::Network("the task ended".to_owned())
    }
}

impl Lost for KeyringProblem {
    fn lost() -> Self {
        KeyringProblem::Unavailable
    }
}

/// Runs `fut` on the network runtime; await the result from the GLib side.
pub async fn net<T, F>(fut: F) -> T
where
    T: Lost + Send + 'static,
    F: Future<Output = T> + Send + 'static,
{
    let (tx, rx) = tokio::sync::oneshot::channel();
    runtime().spawn(async move {
        let _ = tx.send(fut.await);
    });
    rx.await.unwrap_or_else(|_| T::lost())
}

#[cfg(test)]
mod tests {
    use hearth_core::api::ApiError;

    #[test]
    fn a_panic_in_a_network_task_is_an_error_and_not_the_end_of_the_app() {
        let got: Result<(), ApiError> = gtk::glib::MainContext::new().block_on(super::net(async { panic!("a letter in the wrong place") }));
        assert!(got.is_err());
    }
}
