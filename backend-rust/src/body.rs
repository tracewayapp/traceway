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
    let declared = body.size_hint().exact();
    let mut buffer =
        Vec::with_capacity((declared.unwrap_or_default() as usize).min(max).min(65536));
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
        if data.len() > max - buffer.len() {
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
            http1::set_read_deadline(None);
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
            armed = now;
            http1::set_read_deadline(Some((armed + idle).min(stop)));
        }
    }
    http1::set_read_deadline(None);
    Ok((buffer, None))
}
