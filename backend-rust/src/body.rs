use super::*;
use axum::body::{Body, HttpBody};
use futures_util::StreamExt;
use tokio::time::{Instant, timeout_at};

pub fn too_large() -> Error {
    err(413, "Request body too large")
}

pub async fn read(body: Body, path: &str, max: usize, ingest: bool) -> Result<Vec<u8>> {
    let (idle, total) = if path == "otel/v1/opamp" {
        (15, 15)
    } else if ingest && path.starts_with("otel/") {
        (20, 120)
    } else if ingest {
        (20, 600)
    } else {
        (30, 600)
    };
    let slow = || {
        err(
            if ingest { 503 } else { 408 },
            "Request body arrived too slowly",
        )
    };
    let declared = body.size_hint().exact();
    let mut buffer =
        Vec::with_capacity((declared.unwrap_or_default() as usize).min(max).min(65536));
    let mut frames = body.into_data_stream();
    let idle = Duration::from_secs(idle);
    // Admission and authorization are server-side waits and do not count against the sender.
    let start = Instant::now();
    let stop = start + Duration::from_secs(total);
    let mut armed = start;
    while let Some(frame) = timeout_at((armed + idle).min(stop), frames.next())
        .await
        .map_err(|_| slow())?
    {
        let data = frame.map_err(|_| invalid())?;
        if data.is_empty() {
            continue;
        }
        if data.len() > max - buffer.len() {
            if matches!(path, "metrics/query" | "metrics/exemplars") {
                // Go decodes these as the body streams in: a syntax error before the limit wins.
                buffer.extend_from_slice(&data[..max - buffer.len()]);
                if gobind::syntax(&buffer).is_some_and(|e| e != "unexpected EOF") {
                    return Err(invalid());
                }
            }
            return Err(
                if ingest && path.starts_with("otel/v1") && path != "otel/v1/opamp" {
                    err(413, "request body exceeds the size limit")
                } else {
                    too_large()
                },
            );
        }
        buffer.extend_from_slice(&data);
        if declared == Some(buffer.len() as u64) {
            break;
        }
        let now = Instant::now();
        let elapsed = now - start;
        if elapsed > Duration::from_secs(20)
            && (buffer.len() as f64) < 1024. * elapsed.as_secs_f64()
        {
            return Err(slow());
        }
        if now - armed >= idle / 4 {
            armed = now
        }
    }
    Ok(buffer)
}

struct Relay {
    rx: tokio::sync::mpsc::Receiver<std::result::Result<axum::body::Bytes, axum::Error>>,
    hint: http_body::SizeHint,
}
impl HttpBody for Relay {
    type Data = axum::body::Bytes;
    type Error = axum::Error;
    fn poll_frame(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<Option<std::result::Result<http_body::Frame<Self::Data>, Self::Error>>>
    {
        self.rx
            .poll_recv(cx)
            .map(|frame| frame.map(|r| r.map(http_body::Frame::data)))
    }
    fn size_hint(&self) -> http_body::SizeHint {
        self.hint
    }
}
/// Go's server reads up to 256 KB of a body its handler left unread, so the connection stays open
/// for the next request, where hyper would close it. The handler reads this relay, and whatever
/// it leaves is read here once it is done.
pub fn relayed(body: Body) -> Body {
    let hint = body.size_hint();
    if hint.upper() == Some(0) {
        return body;
    }
    let (tx, rx) = tokio::sync::mpsc::channel(1);
    tokio::spawn(async move {
        let mut frames = body.into_data_stream();
        let mut left = 256usize << 10;
        loop {
            let frame = if tx.is_closed() {
                match tokio::time::timeout(Duration::from_secs(30), frames.next()).await {
                    Ok(frame) => frame,
                    Err(_) => return,
                }
            } else {
                tokio::select! {
                    frame = frames.next() => frame,
                    () = tx.closed() => continue,
                }
            };
            match frame {
                None => return,
                Some(Err(e)) => {
                    let _ = tx.send(Err(e)).await;
                    return;
                }
                Some(Ok(data)) => {
                    if let Err(tokio::sync::mpsc::error::SendError(Ok(data))) =
                        tx.send(Ok(data)).await
                    {
                        if data.len() > left {
                            return;
                        }
                        left -= data.len();
                    }
                }
            }
        }
    });
    Body::new(Relay { rx, hint })
}

/// A response body that panics while streaming ends there, as Go's response ends when its
/// recovered handler returns, instead of taking the connection down.
pub struct Recovered(pub Body);
impl HttpBody for Recovered {
    type Data = axum::body::Bytes;
    type Error = axum::Error;
    fn poll_frame(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<Option<std::result::Result<http_body::Frame<Self::Data>, Self::Error>>>
    {
        let body = &mut self.0;
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            std::pin::Pin::new(&mut *body).poll_frame(cx)
        }))
        .unwrap_or_else(|_| {
            *body = Body::empty();
            std::task::Poll::Ready(None)
        })
    }
    fn size_hint(&self) -> http_body::SizeHint {
        self.0.size_hint()
    }
    fn is_end_stream(&self) -> bool {
        self.0.is_end_stream()
    }
}
