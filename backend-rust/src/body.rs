use super::*;
use axum::body::{Body, HttpBody};
use futures_util::StreamExt;
use tokio::time::{Instant, timeout_at};

pub fn too_large() -> Error {
    err(413, "Request body too large")
}

pub async fn read(body: Body, path: &str, max: usize, ingest: bool) -> Result<Vec<u8>> {
    match read_cut(body, path, max, ingest).await? {
        (data, None) => Ok(data),
        _ => Err(invalid()),
    }
}

/// The body, or what arrived of it and the error Go's body reader returned after it.
pub async fn read_cut(
    body: Body,
    path: &str,
    max: usize,
    ingest: bool,
) -> Result<(Vec<u8>, Option<String>)> {
    let (idle, total) = if path == "otel/v1/opamp" {
        (5, 15)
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
    // An oversized report is read to its end, so that the client gets the 200 that makes it let go
    // of the batch, but only as much of it is kept as shows that it is oversized.
    let keep = if path == "report" { max / 2 + 1 } else { max };
    let declared = body.size_hint().exact();
    let mut buffer =
        Vec::with_capacity((declared.unwrap_or_default() as usize).min(max).min(65536));
    let mut received = 0;
    let mut frames = body.into_data_stream();
    let idle = Duration::from_secs(idle);
    // Admission and authorization are server-side waits and do not count against the sender.
    let start = Instant::now();
    let stop = start + Duration::from_secs(total);
    let mut armed = start;
    http1::set_read_deadline(Some((armed + idle).min(stop)));
    while let Some(frame) = timeout_at((armed + idle).min(stop), frames.next())
        .await
        .map_err(|_| slow())?
    {
        let data = match frame {
            Ok(data) => data,
            Err(e) if http1::timed_out(&e) => return Err(slow()),
            Err(e) => {
                http1::set_read_deadline(None);
                return Ok((buffer, Some(http1::reason(&e))));
            }
        };
        if data.is_empty() {
            continue;
        }
        if data.len() > max - received {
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
        received += data.len();
        buffer.extend_from_slice(&data[..data.len().min(keep - buffer.len())]);
        if declared == Some(received as u64) {
            http1::set_read_deadline(None);
            break;
        }
        let now = Instant::now();
        let elapsed = now - start;
        if elapsed > Duration::from_secs(20) && (received as f64) < 1024. * elapsed.as_secs_f64() {
            return Err(slow());
        }
        if now - armed >= idle / 4 {
            armed = now;
            http1::set_read_deadline(Some((armed + idle).min(stop)));
        }
    }
    http1::set_read_deadline(None);
    Ok((buffer, None))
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

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn an_oversized_report_is_not_kept() {
        let body = |parts: usize| {
            Body::from_stream(futures_util::stream::iter(
                (0..parts).map(|_| Ok::<_, std::io::Error>(vec![b'x'; 1000])),
            ))
        };
        for (path, parts, kept) in [
            ("report", 5, Some(5000)),
            ("report", 6, Some(5001)),
            ("report", 10, Some(5001)),
            ("report", 11, None),
            ("recordings", 10, Some(10000)),
            ("recordings", 11, None),
        ] {
            let read = read(body(parts), path, 10000, true).await;
            assert_eq!(read.ok().map(|data| data.len()), kept, "{path} {parts}");
        }
    }
}
