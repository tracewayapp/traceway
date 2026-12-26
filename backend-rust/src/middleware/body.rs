//! Reading request bodies without letting a slow or oversized one hold on to the server.

use std::{
    future::poll_fn,
    pin::Pin,
    sync::{Arc, Mutex},
    task::{Context, Poll},
    time::Duration,
};

use axum::{
    body::{Body, Bytes, HttpBody},
    extract::Request,
    http::{HeaderMap, header},
    middleware::Next,
    response::Response,
};
use futures_util::StreamExt;
use tokio::time::{Instant, timeout_at};

use crate::{
    error::{Error, Result, err},
    unwind::Lock,
};

/// How patiently a body is read.
#[derive(Clone, Copy)]
pub struct Pace {
    /// The longest pause between two parts of the body.
    pub idle: Duration,
    /// The longest the whole body may take.
    pub total: Duration,
    /// What a sender that is too slow is answered.
    pub slow: fn() -> Error,
}

impl Pace {
    pub const DASHBOARD: Self = Self::new(30, 600, || err(408, TOO_SLOW));
    pub const POLL: Self = Self::new(5, 15, || err(408, TOO_SLOW));
    // OTLP exporters retry a 503 and take a 408 for final.
    pub const OTLP: Self = Self::new(20, 120, || err(503, TOO_SLOW).retry_after(2));
    pub const REPORT: Self = Self::new(20, 600, || err(503, TOO_SLOW).retry_after(2));
    pub const UPLOAD: Self = Self::new(30, 1800, || err(408, TOO_SLOW));

    const fn new(idle: u64, total: u64, slow: fn() -> Error) -> Self {
        Self {
            idle: Duration::from_secs(idle),
            total: Duration::from_secs(total),
            slow,
        }
    }
}

const TOO_SLOW: &str = "Request body arrived too slowly";
/// A sender gets this long before its rate counts.
const GRACE: Duration = Duration::from_secs(20);
const MIN_BYTES_PER_SECOND: f64 = 1024.;

pub fn too_large() -> Error {
    err(413, "Request body too large")
}

/// The parts of a body as they arrive, or the error that ends it.
pub struct Parts {
    stream: axum::body::BodyDataStream,
    pace: Pace,
    started: Instant,
    received: usize,
}

impl Parts {
    pub fn new(body: Body, pace: Pace) -> Self {
        Self {
            stream: body.into_data_stream(),
            pace,
            started: Instant::now(),
            received: 0,
        }
    }

    pub async fn next(&mut self) -> Result<Option<Bytes>> {
        let now = Instant::now();
        let elapsed = now - self.started;
        if elapsed > GRACE && (self.received as f64) < MIN_BYTES_PER_SECOND * elapsed.as_secs_f64()
        {
            return Err((self.pace.slow)());
        }
        let deadline = (now + self.pace.idle).min(self.started + self.pace.total);
        let part = timeout_at(deadline, self.stream.next())
            .await
            .map_err(|_| (self.pace.slow)())?;
        match part {
            None => Ok(None),
            Some(Ok(part)) => {
                self.received += part.len();
                Ok(Some(part))
            }
            Some(Err(_)) => Err(err(400, "Could not read request body")),
        }
    }
}

const INITIAL_CAPACITY_CAP: usize = 64 << 10;

/// The whole body, refused with a 413 past `limit`.
pub async fn read(body: Body, limit: usize, pace: Pace) -> Result<Bytes> {
    let hint = body.size_hint();
    if hint.lower() > limit as u64 {
        return Err(too_large());
    }
    let exact = hint.exact();
    let mut parts = Parts::new(body, pace);
    let Some(first) = parts.next().await? else {
        return Ok(Bytes::new());
    };
    if first.len() > limit {
        return Err(too_large());
    }
    if exact == Some(first.len() as u64) {
        return Ok(first);
    }
    let capacity = (hint.lower() as usize)
        .min(INITIAL_CAPACITY_CAP)
        .max(first.len());
    let mut whole = Vec::with_capacity(capacity);
    let mut next = Some(first);
    while let Some(part) = next {
        if part.len() > limit - whole.len() {
            return Err(too_large());
        }
        whole.extend_from_slice(&part);
        next = parts.next().await?;
    }
    Ok(whole.into())
}

const MAX_DRAINED: usize = 256 << 10;
const DRAIN_TIME: Duration = Duration::from_millis(500);

/// Reads what a handler left of a request body, within bounds. Closing a connection that still has
/// unread data resets it, and a client that is still sending would then never see why it was refused.
pub async fn drain_unread(request: Request, next: Next) -> Response {
    if request.body().is_end_stream() || expects_continue(request.headers()) {
        return next.run(request).await;
    }
    let (parts, body) = request.into_parts();
    let body = Shared(Arc::new(Mutex::new(body)));
    let request = Request::from_parts(parts, Body::new(body.clone()));
    let response = next.run(request).await;
    let _ = tokio::time::timeout(DRAIN_TIME, body.drain()).await;
    response
}

/// Such a client sends its body only once it is asked to.
fn expects_continue(headers: &HeaderMap) -> bool {
    headers.contains_key(header::EXPECT)
}

#[derive(Clone)]
struct Shared(Arc<Mutex<Body>>);

impl Shared {
    async fn drain(mut self) {
        let mut left = MAX_DRAINED;
        while !self.is_end_stream() {
            let frame = poll_fn(|cx| Pin::new(&mut self).poll_frame(cx)).await;
            let Some(Ok(frame)) = frame else { return };
            let size = frame.data_ref().map_or(0, Bytes::len);
            if size > left {
                return;
            }
            left -= size;
        }
    }
}

impl HttpBody for Shared {
    type Data = Bytes;
    type Error = axum::Error;

    fn poll_frame(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
    ) -> Poll<Option<std::result::Result<http_body::Frame<Bytes>, axum::Error>>> {
        Pin::new(&mut *self.0.guard()).poll_frame(cx)
    }

    fn is_end_stream(&self) -> bool {
        self.0.guard().is_end_stream()
    }

    fn size_hint(&self) -> http_body::SizeHint {
        self.0.guard().size_hint()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn body(parts: usize) -> Body {
        let parts = (0..parts).map(|_| Ok::<_, std::io::Error>(vec![b'x'; 1000]));
        Body::from_stream(futures_util::stream::iter(parts))
    }

    #[tokio::test]
    async fn a_body_is_read_up_to_its_limit() {
        let read = |parts| read(body(parts), 3000, Pace::DASHBOARD);
        assert_eq!(read(0).await.unwrap().len(), 0);
        assert_eq!(read(3).await.unwrap().len(), 3000);
        assert_eq!(read(4).await.unwrap_err().status(), 413);
    }

    #[tokio::test(start_paused = true)]
    async fn a_body_that_stalls_is_given_up() {
        let stalled = Body::from_stream(futures_util::stream::pending::<Result<Bytes>>());
        let otlp = read(stalled, 3000, Pace::OTLP).await.unwrap_err();
        assert_eq!((otlp.status(), otlp.is_transient()), (503, true));
    }

    #[tokio::test(start_paused = true)]
    async fn a_body_that_trickles_is_given_up() {
        let drops = futures_util::stream::unfold((), |()| async {
            tokio::time::sleep(Duration::from_secs(5)).await;
            Some((Ok::<_, std::io::Error>("drop"), ()))
        });
        let started = Instant::now();
        let slow = read(Body::from_stream(Box::pin(drops)), 3000, Pace::DASHBOARD).await;
        assert_eq!(slow.unwrap_err().status(), 408);
        assert!(started.elapsed() < Duration::from_secs(30));
    }
}
