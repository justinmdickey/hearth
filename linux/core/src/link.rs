//! One WebSocket to the server.
//!
//! [`Link::start`] spawns a task that connects, says hello, and keeps the connection up:
//! it reconnects with a growing wait, matches every request with its answer, and hands
//! everything else out as [`Push`]es. A refused token or a version mismatch stops the
//! retries until [`Link::retry`] is called.
//!
//! The token goes into the `Authorization` header of the upgrade and nowhere else. It is never
//! logged and never part of an error text.

use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;

use futures_util::{SinkExt, StreamExt};
use serde_json::Value;
use tokio::sync::{broadcast, mpsc, oneshot, watch};
use tokio::time::Instant;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::http::HeaderValue;
use tokio_tungstenite::tungstenite::protocol::WebSocketConfig;
use tokio_tungstenite::tungstenite::{Error as WsError, Message};

use crate::backoff::Backoff;
use crate::server_url::ServerUrl;
use crate::wire::{self, Incoming, Push, WireError};

/// Why the link gave up until told to try again.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StopReason {
    /// The server does not accept the token.
    Unauthorized,
    /// The server knows the client and refuses it.
    Forbidden,
    /// App and server do not speak the same protocol version.
    VersionMismatch,
}

impl StopReason {
    /// One plain line for the person.
    pub fn plain(&self) -> &'static str {
        match self {
            StopReason::Unauthorized => "The server did not accept the token",
            StopReason::Forbidden => "The server refused this device",
            StopReason::VersionMismatch => "This app is too old or too new for the server",
        }
    }
}

/// Where the connection stands.
#[derive(Clone, Debug, PartialEq)]
pub enum LinkState {
    /// Trying to connect (first time or again).
    Connecting,
    /// Connected and greeted. Carries the server's `hello.ok`.
    Online(Arc<Value>),
    /// Not connected; it will try again by itself.
    Offline,
    /// Not connected and not trying: see the reason.
    Stopped(StopReason),
}

impl LinkState {
    /// True when requests can be sent.
    pub fn is_online(&self) -> bool {
        matches!(self, LinkState::Online(_))
    }
}

/// Timings of a link. The defaults are for real use; tests shorten them.
#[derive(Clone, Debug)]
pub struct LinkOptions {
    /// Sent as `clientVersion` in hello.
    pub client_version: String,
    /// Shortest wait before a reconnect, in ms.
    pub backoff_base_ms: u64,
    /// Longest wait before a reconnect, in ms.
    pub backoff_max_ms: u64,
    /// How long a request may wait for its answer.
    pub request_timeout: Duration,
    /// How long connecting plus hello may take.
    pub connect_timeout: Duration,
    /// A ping goes out this often; a connection silent for three of these is taken for dead.
    pub ping_every: Duration,
    /// A connection that stayed up this long counts as good: only then does the wait before
    /// the next reconnect start small again. One that drops sooner keeps the waits growing.
    pub stable_after: Duration,
    /// After a lost frame is noticed, this long passes before the chats are told, so that a
    /// burst of losses is one catch-up and not one per frame.
    pub gap_settle: Duration,
}

impl Default for LinkOptions {
    fn default() -> Self {
        LinkOptions {
            client_version: env!("CARGO_PKG_VERSION").to_owned(),
            backoff_base_ms: 1_000,
            backoff_max_ms: 30_000,
            request_timeout: Duration::from_secs(20),
            connect_timeout: Duration::from_secs(15),
            ping_every: Duration::from_secs(20),
            stable_after: Duration::from_secs(10),
            gap_settle: Duration::from_millis(300),
        }
    }
}

/// Where a request's answer goes.
enum Reply {
    /// To the one who asked, alone.
    One(oneshot::Sender<Result<Value, WireError>>),
    /// Into the stream of pushes, in frame order, under a token.
    Ordered(u64, broadcast::Sender<Push>),
}

impl Reply {
    #[allow(clippy::result_unit_err)]
    fn send(self, result: Result<Value, WireError>) -> Result<(), ()> {
        match self {
            Reply::One(tx) => tx.send(result).map_err(|_| ()),
            Reply::Ordered(token, pushes) => pushes.send(Push::Answer { token, result }).map(|_| ()).map_err(|_| ()),
        }
    }
}

static TOKENS: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);

enum Cmd {
    Request { kind: String, session: Option<String>, extra: Value, timeout: Duration, reply: Reply },
    Retry,
    Shutdown,
}

/// A handle on the connection. Cheap to clone; the connection ends when [`Link::shutdown`] is
/// called or every handle is dropped.
#[derive(Clone)]
pub struct Link {
    cmd: mpsc::UnboundedSender<Cmd>,
    state: watch::Receiver<LinkState>,
    pushes: broadcast::Sender<Push>,
    request_timeout: Duration,
}

impl Link {
    /// Starts connecting to `server` with `token`, on the tokio runtime `rt`.
    pub fn start(rt: &tokio::runtime::Handle, server: ServerUrl, token: String, options: LinkOptions) -> Link {
        // One TLS provider for the whole process; a second install is refused and that is fine.
        let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
        let (cmd_tx, cmd_rx) = mpsc::unbounded_channel();
        let (state_tx, state_rx) = watch::channel(LinkState::Connecting);
        let (push_tx, _) = broadcast::channel(1024);
        let request_timeout = options.request_timeout;
        let task = Task { server, token, options, cmd_rx, state: state_tx, pushes: push_tx.clone() };
        rt.spawn(task.run());
        Link { cmd: cmd_tx, state: state_rx, pushes: push_tx, request_timeout }
    }

    /// The connection state, to read now or to wait on.
    pub fn state(&self) -> watch::Receiver<LinkState> {
        self.state.clone()
    }

    /// Everything the server sends unasked, from now on.
    pub fn subscribe(&self) -> broadcast::Receiver<Push> {
        self.pushes.subscribe()
    }

    /// Sends one request and waits for its answer. `extra` is an object whose fields join the frame.
    pub async fn request(&self, kind: &str, session: Option<&str>, extra: Value) -> Result<Value, WireError> {
        self.request_within(kind, session, extra, self.request_timeout).await
    }

    /// Like [`request`](Self::request) with its own time limit.
    pub async fn request_within(&self, kind: &str, session: Option<&str>, extra: Value, timeout: Duration) -> Result<Value, WireError> {
        let (reply, answer) = oneshot::channel();
        let cmd = Cmd::Request { kind: kind.to_owned(), session: session.map(str::to_owned), extra, timeout, reply: Reply::One(reply) };
        if self.cmd.send(cmd).is_err() {
            return Err(WireError::Offline);
        }
        answer.await.unwrap_or(Err(WireError::Offline))
    }

    /// Sends one request whose answer arrives as [`Push::Answer`] with the returned token, in
    /// its place among the pushes. For readers that must not see an answer before a push the
    /// server sent earlier, or after one it sent later. Subscribe before calling.
    pub fn request_ordered(&self, kind: &str, session: Option<&str>, extra: Value, timeout: Duration) -> u64 {
        let token = TOKENS.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let reply = Reply::Ordered(token, self.pushes.clone());
        let cmd = Cmd::Request { kind: kind.to_owned(), session: session.map(str::to_owned), extra, timeout, reply };
        if self.cmd.send(cmd).is_err() {
            let _ = self.pushes.send(Push::Answer { token, result: Err(WireError::Offline) });
        }
        token
    }

    /// The time limit of an ordinary request.
    pub fn request_timeout(&self) -> Duration {
        self.request_timeout
    }

    /// Sends a pi command to a chat and returns the command's own data (see [`wire::command_outcome`]).
    pub async fn command(&self, session: &str, command: Value, timeout: Duration) -> Result<Value, WireError> {
        let data = self.request_within("pi.command", Some(session), serde_json::json!({ "command": command }), timeout).await?;
        wire::command_outcome(&data)
    }

    /// Try to connect now: skips the current wait, and restarts a stopped link.
    pub fn retry(&self) {
        let _ = self.cmd.send(Cmd::Retry);
    }

    /// Closes the connection for good.
    pub fn shutdown(&self) {
        let _ = self.cmd.send(Cmd::Shutdown);
    }
}

struct Task {
    server: ServerUrl,
    token: String,
    options: LinkOptions,
    cmd_rx: mpsc::UnboundedReceiver<Cmd>,
    state: watch::Sender<LinkState>,
    pushes: broadcast::Sender<Push>,
}

enum End {
    /// The connection dropped; try again after a wait.
    Dropped,
    /// The server said not to come back like this.
    Fatal(StopReason),
    /// The app asked to close.
    Shutdown,
}

/// The most one message from the server may weigh.
const MAX_MESSAGE: usize = 256 << 20;

type Socket = tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>>;

fn stop_for_code(code: u16) -> Option<StopReason> {
    match code {
        4401 => Some(StopReason::Unauthorized),
        4403 => Some(StopReason::Forbidden),
        4426 => Some(StopReason::VersionMismatch),
        _ => None,
    }
}

impl Task {
    async fn run(mut self) {
        let mut backoff = Backoff::new(self.options.backoff_base_ms, self.options.backoff_max_ms);
        loop {
            let _ = self.state.send(LinkState::Connecting);
            let end = match tokio::time::timeout(self.options.connect_timeout, self.connect()).await {
                Ok(Ok(socket)) => self.session(socket, &mut backoff).await,
                Ok(Err(end)) => end,
                Err(_) => End::Dropped,
            };
            match end {
                End::Shutdown => break,
                End::Fatal(reason) => {
                    let _ = self.state.send(LinkState::Stopped(reason));
                    if !self.wait(None).await {
                        break;
                    }
                    backoff.reset();
                }
                End::Dropped => {
                    let _ = self.state.send(LinkState::Offline);
                    if !self.wait(Some(backoff.next_delay())).await {
                        break;
                    }
                }
            }
        }
        let _ = self.state.send(LinkState::Offline);
    }

    /// Waits for `delay` (forever when `None`) or until Retry. Requests that arrive are refused
    /// at once. False means shut down.
    async fn wait(&mut self, delay: Option<Duration>) -> bool {
        let until = delay.map(|d| Instant::now() + d);
        loop {
            let sleep = async {
                match until {
                    Some(t) => tokio::time::sleep_until(t).await,
                    None => std::future::pending::<()>().await,
                }
            };
            tokio::select! {
                _ = sleep => return true,
                cmd = self.cmd_rx.recv() => match cmd {
                    Some(Cmd::Request { reply, .. }) => { let _ = reply.send(Err(WireError::Offline)); }
                    Some(Cmd::Retry) => return true,
                    Some(Cmd::Shutdown) | None => return false,
                },
            }
        }
    }

    async fn connect(&mut self) -> Result<Socket, End> {
        let mut request = self.server.ws_url().into_client_request().map_err(|_| End::Dropped)?;
        let bearer = HeaderValue::from_str(&format!("Bearer {}", self.token)).map_err(|_| End::Fatal(StopReason::Unauthorized))?;
        request.headers_mut().insert("Authorization", bearer);
        // A chat comes in one message, its pictures in it: the usual 16 MB would end the
        // connection each time such a chat is opened.
        let config = WebSocketConfig::default().max_message_size(Some(MAX_MESSAGE)).max_frame_size(Some(MAX_MESSAGE));
        match tokio_tungstenite::connect_async_with_config(request, Some(config), false).await {
            Ok((socket, _)) => Ok(socket),
            Err(WsError::Http(response)) => match response.status().as_u16() {
                401 => Err(End::Fatal(StopReason::Unauthorized)),
                403 => Err(End::Fatal(StopReason::Forbidden)),
                426 => Err(End::Fatal(StopReason::VersionMismatch)),
                _ => Err(End::Dropped),
            },
            Err(_) => Err(End::Dropped),
        }
    }

    /// Runs one connection from hello to its end.
    async fn session(&mut self, socket: Socket, backoff: &mut Backoff) -> End {
        let (mut sink, mut stream) = socket.split();
        let mut seq_out: u64 = 1;
        let mut next_id: u64 = 1;
        let mut seq_in: u64 = 0;
        let mut greeted = false;
        let mut pending: HashMap<String, (Reply, Instant)> = HashMap::new();
        let hello_deadline = Instant::now() + self.options.connect_timeout;
        let mut last_heard = Instant::now();
        let mut ticker = tokio::time::interval(self.options.ping_every.min(Duration::from_millis(250)).max(Duration::from_millis(20)));
        let mut last_ping = Instant::now();
        let mut greeted_at: Option<Instant> = None;
        let mut lost_due: Option<Instant> = None;

        if sink.send(Message::text(wire::hello(seq_out, "hello", &self.options.client_version))).await.is_err() {
            return End::Dropped;
        }

        let end = loop {
            tokio::select! {
                msg = stream.next() => {
                    let msg = match msg {
                        Some(Ok(m)) => m,
                        Some(Err(_)) | None => break End::Dropped,
                    };
                    last_heard = Instant::now();
                    match msg {
                        Message::Text(text) => {
                            let Some((seq, incoming)) = wire::parse(text.as_str()) else { continue };
                            // A gap means frames were lost: open chats must attach again.
                            if seq > 0 {
                                if seq_in > 0 && seq != seq_in + 1 {
                                    lost_due.get_or_insert(Instant::now() + self.options.gap_settle);
                                }
                                seq_in = seq;
                            }
                            match incoming {
                                Incoming::HelloOk { body, .. } => {
                                    greeted = true;
                                    greeted_at = Some(Instant::now());
                                    let _ = self.state.send(LinkState::Online(Arc::new(body)));
                                }
                                Incoming::Result { id, outcome } => {
                                    if let Some((reply, _)) = pending.remove(&id) {
                                        let _ = reply.send(outcome);
                                    } else if !greeted {
                                        // hello itself was refused.
                                        if let Err(WireError::Refused { code, .. }) = &outcome {
                                            match code.as_str() {
                                                "unauthorized" => break End::Fatal(StopReason::Unauthorized),
                                                "forbidden" => break End::Fatal(StopReason::Forbidden),
                                                "version_mismatch" => break End::Fatal(StopReason::VersionMismatch),
                                                _ => break End::Dropped,
                                            }
                                        }
                                    }
                                }
                                Incoming::Push(push) => { let _ = self.pushes.send(push); }
                            }
                        }
                        Message::Close(frame) => {
                            let code = frame.map(|f| u16::from(f.code)).unwrap_or(1005);
                            break stop_for_code(code).map(End::Fatal).unwrap_or(End::Dropped);
                        }
                        // Binary frames are not part of the protocol; pings are answered by the library.
                        _ => {}
                    }
                }
                cmd = self.cmd_rx.recv() => match cmd {
                    Some(Cmd::Request { kind, session, extra, timeout, reply }) => {
                        if !greeted {
                            let _ = reply.send(Err(WireError::Offline));
                            continue;
                        }
                        seq_out += 1;
                        let id = format!("r{next_id}");
                        next_id += 1;
                        let text = wire::frame(seq_out, &id, &kind, session.as_deref(), &extra);
                        if sink.send(Message::text(text)).await.is_err() {
                            let _ = reply.send(Err(WireError::Offline));
                            break End::Dropped;
                        }
                        pending.insert(id, (reply, Instant::now() + timeout));
                    }
                    Some(Cmd::Retry) => {}
                    Some(Cmd::Shutdown) | None => {
                        let _ = sink.send(Message::Close(None)).await;
                        break End::Shutdown;
                    }
                },
                _ = ticker.tick() => {
                    let now = Instant::now();
                    if !greeted && now >= hello_deadline {
                        break End::Dropped;
                    }
                    if lost_due.is_some_and(|due| due <= now) {
                        lost_due = None;
                        let _ = self.pushes.send(Push::Lost);
                    }
                    let late: Vec<String> = pending.iter().filter(|(_, (_, due))| *due <= now).map(|(id, _)| id.clone()).collect();
                    for id in late {
                        if let Some((reply, _)) = pending.remove(&id) {
                            let _ = reply.send(Err(WireError::Timeout));
                        }
                    }
                    if now.duration_since(last_heard) >= self.options.ping_every * 3 {
                        break End::Dropped;
                    }
                    if now.duration_since(last_ping) >= self.options.ping_every {
                        last_ping = now;
                        if sink.send(Message::Ping(Vec::<u8>::new().into())).await.is_err() {
                            break End::Dropped;
                        }
                    }
                }
            }
        };
        // Only a connection that lasted counts as good; one that drops right after hello
        // (a server restarting in a loop) keeps the waits growing.
        if greeted_at.is_some_and(|at| at.elapsed() >= self.options.stable_after) {
            backoff.reset();
        }
        for (_, (reply, _)) in pending.drain() {
            let _ = reply.send(Err(WireError::Offline));
        }
        end
    }
}
