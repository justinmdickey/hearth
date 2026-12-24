//! Connections that end with the host. `axum::serve` gives every connection a task of its own,
//! which outlives the one that listens: a kept-alive connection would still be answered.

use std::future::Future;
use std::io;
use std::net::SocketAddr;
use std::pin::Pin;
use std::task::{Context, Poll};

use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{mpsc, watch};

/// Listens, and hands out connections that know when the host ends.
pub struct Lines {
    pub listener: TcpListener,
    pub ends: watch::Receiver<bool>,
    /// Each connection holds one: when all are gone, nothing can answer any more.
    pub open: mpsc::Sender<()>,
}

impl axum::serve::Listener for Lines {
    type Io = Line;
    type Addr = SocketAddr;

    async fn accept(&mut self) -> (Line, SocketAddr) {
        let (io, addr) = axum::serve::Listener::accept(&mut self.listener).await;
        let mut ends = self.ends.clone();
        let end = Box::pin(async move {
            // An error: the host is gone, which is an end as well.
            let _ = ends.wait_for(|e| *e).await;
        });
        (Line { io, end, over: false, _open: self.open.clone() }, addr)
    }

    fn local_addr(&self) -> io::Result<SocketAddr> {
        self.listener.local_addr()
    }
}

/// One connection. After the end it reads as closed and takes nothing more.
pub struct Line {
    io: TcpStream,
    end: Pin<Box<dyn Future<Output = ()> + Send>>,
    over: bool,
    _open: mpsc::Sender<()>,
}

impl Line {
    fn is_over(&mut self, cx: &mut Context<'_>) -> bool {
        self.over = self.over || self.end.as_mut().poll(cx).is_ready();
        self.over
    }
}

impl AsyncRead for Line {
    fn poll_read(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &mut ReadBuf<'_>) -> Poll<io::Result<()>> {
        if self.is_over(cx) {
            return Poll::Ready(Ok(()));
        }
        Pin::new(&mut self.io).poll_read(cx, buf)
    }
}

impl AsyncWrite for Line {
    fn poll_write(mut self: Pin<&mut Self>, cx: &mut Context<'_>, data: &[u8]) -> Poll<io::Result<usize>> {
        if self.is_over(cx) {
            return Poll::Ready(Err(io::ErrorKind::BrokenPipe.into()));
        }
        Pin::new(&mut self.io).poll_write(cx, data)
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.io).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.io).poll_shutdown(cx)
    }
}
