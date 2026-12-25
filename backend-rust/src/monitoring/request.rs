//! Requests as spans, reported to the instance `MONITORING_TRACEWAY_URL` names.

use std::{
    env,
    net::{IpAddr, SocketAddr},
    pin::Pin,
    sync::Arc,
    task::{Context, Poll},
};

use axum::{
    body::{Body, Bytes},
    extract::Request,
    http::{HeaderMap, Method, Version, header},
    response::Response,
};
use http_body::{Frame, SizeHint};
use opentelemetry_proto::tonic::common::v1::KeyValue;
use percent_encoding::percent_decode_str;

use super::{
    exception::{self, Exception},
    export::{self, enabled, service_name},
    ingest,
    log::log,
    runtime, settings,
    span::{Ctx, Root, failure},
    wire::{boolean, int, string},
};
use crate::{
    error::Error,
    ext,
    middleware::{endpoint::route_of, extract::text},
};

/// The self-monitoring of this server.
pub struct Reporter {
    auth: String,
}

impl Reporter {
    /// Starts it, when the environment asks for it.
    pub fn start() -> Option<Self> {
        let raw = env::var("MONITORING_TRACEWAY_URL")
            .ok()
            .filter(|raw| !raw.is_empty())?;
        let (token, base) = settings::connection(&raw)
            .inspect_err(|e| log(&format!("WARNING: self-monitoring is off: {e}")))
            .ok()?;
        let auth = format!("Bearer {token}");
        let service = export::start(format!("{base}/api/otel/v1"), auth.clone(), None);
        exception::install_panic_hook();
        runtime::start();
        log(&format!(
            "Self-monitoring enabled (service name: {service})"
        ));
        Some(Self { auth })
    }

    #[cfg(test)]
    pub fn for_test() -> Self {
        Self {
            auth: "Bearer own".into(),
        }
    }

    /// Whether a request is an upload of this server itself, whose span would cause the next one.
    pub fn own_export(&self, headers: &HeaderMap) -> bool {
        headers
            .get(header::AUTHORIZATION)
            .is_some_and(|value| value == self.auth.as_str())
    }

    /// Opens the span of a request, unless it is not worth one: polls, paths nobody serves and the
    /// files of the dashboard.
    pub fn request(&self, request: &Request, peer: SocketAddr, client: IpAddr) -> Option<Ctx> {
        let path = request.uri().path();
        let method = request.method();
        let poll = matches!(path, "/api/otel/v1/opamp" | "/api/runners/poll")
            || method == Method::GET
                && matches!(path, "/mcp" | "/mcp/" | "/mcp/write" | "/mcp/write/");
        if !enabled() || poll || self.own_export(request.headers()) {
            return None;
        }
        let route = match ext::monitored_route(method.as_str(), path) {
            Some(route) => route.to_owned(),
            None => route_of(request)?,
        };
        let caller = traceparent(text(request.headers(), "traceparent"));
        let statements = !ingest::ROUTES.contains(&route.as_str());
        let name = format!("{} {route}", known(method).unwrap_or("HTTP"));
        let attributes = attributes(request, &route, peer, client);
        Some(Ctx::root(
            Root::Request,
            &name,
            attributes,
            caller,
            statements,
        ))
    }

    /// Ends the span once the body has been sent, with how much that was.
    pub fn record(&self, ctx: Ctx, response: Response) -> Response {
        let error = response.extensions().get::<Error>();
        let cause = error.and_then(Error::cause).cloned();
        let stream = text(response.headers(), header::CONTENT_TYPE)
            .to_ascii_lowercase()
            .starts_with("text/event-stream");
        if stream {
            ctx.set(boolean("traceway.is_stream", true));
        }
        let status = response.status().as_u16();
        response.map(|inner| {
            Body::new(Counted {
                inner,
                sent: 0,
                end: End { ctx, status, cause },
            })
        })
    }
}

/// The method, if it is one that HTTP defines.
fn known(method: &Method) -> Option<&str> {
    let method = method.as_str();
    matches!(
        method,
        "GET" | "HEAD" | "POST" | "PUT" | "PATCH" | "DELETE" | "CONNECT" | "OPTIONS" | "TRACE"
    )
    .then_some(method)
}

/// The attributes of OpenTelemetry's HTTP server spans.
fn attributes(request: &Request, route: &str, peer: SocketAddr, client: IpAddr) -> Vec<KeyValue> {
    let path = if route.contains(":token") {
        route.into()
    } else {
        percent_decode_str(request.uri().path()).decode_utf8_lossy()
    };
    let version = match request.version() {
        Version::HTTP_10 => "1.0",
        Version::HTTP_2 => "2",
        _ => "1.1",
    };
    let method = known(request.method());
    let mut attributes = vec![
        string("server.address", service_name()),
        string("http.request.method", method.unwrap_or("_OTHER")),
        string("http.route", route),
        string("url.scheme", "http"),
        string("url.path", path),
        string("network.protocol.version", version),
        string("network.peer.address", peer.ip().to_canonical().to_string()),
        int("network.peer.port", peer.port().into()),
        string("client.address", client.to_string()),
    ];
    if method.is_none() {
        attributes.push(string(
            "http.request.method_original",
            request.method().as_str(),
        ));
    }
    let port = text(request.headers(), header::HOST)
        .rsplit_once(':')
        .and_then(|(_, port)| port.parse::<u16>().ok());
    if let Some(port) = port {
        attributes.push(int("server.port", port.into()));
    }
    let agent = text(request.headers(), header::USER_AGENT);
    if !agent.is_empty() {
        attributes.push(string("user_agent.original", agent));
    }
    attributes
}

/// The trace and span a W3C `traceparent` header names: `00-<trace>-<span>-<flags>`.
fn traceparent(value: &str) -> Option<([u8; 16], [u8; 8])> {
    let mut fields = value.trim().split('-');
    let mut field = |length| {
        fields.next().filter(|field| {
            field.len() == length
                && field
                    .bytes()
                    .all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
        })
    };
    let (version, trace, span, _flags) = (field(2)?, field(32)?, field(16)?, field(2)?);
    if version == "ff" || version == "00" && fields.next().is_some() {
        return None;
    }
    let mut ids = ([0; 16], [0; 8]);
    hex::decode_to_slice(trace, &mut ids.0).ok()?;
    hex::decode_to_slice(span, &mut ids.1).ok()?;
    (ids.0 != [0; 16] && ids.1 != [0; 8]).then_some(ids)
}

/// A body that counts what is sent of it.
struct Counted {
    inner: Body,
    sent: u64,
    end: End,
}

struct End {
    ctx: Ctx,
    status: u16,
    cause: Option<Arc<Exception>>,
}

impl End {
    fn now(&self, sent: u64) {
        let ctx = &self.ctx;
        ctx.set(int("http.response.status_code", self.status.into()));
        if sent > 0 {
            ctx.set(int("http.response.body.size", sent as i64));
        }
        // The panic is on the span already, and it is what the request failed of.
        if self.status >= 500 && !ctx.has_panicked() {
            match &self.cause {
                Some(cause) => {
                    ctx.fail(cause);
                    ctx.set(string("error.type", "Error"));
                }
                None => ctx.update(|span| span.status = Some(failure(""))),
            }
        }
        ctx.end();
    }
}

impl http_body::Body for Counted {
    type Data = Bytes;
    type Error = axum::Error;

    fn poll_frame(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
    ) -> Poll<Option<Result<Frame<Bytes>, axum::Error>>> {
        let polled = Pin::new(&mut self.inner).poll_frame(cx);
        if let Poll::Ready(Some(Ok(frame))) = &polled {
            self.sent += frame.data_ref().map_or(0, |data| data.len() as u64);
        }
        polled
    }

    fn is_end_stream(&self) -> bool {
        self.inner.is_end_stream()
    }

    fn size_hint(&self) -> SizeHint {
        self.inner.size_hint()
    }
}

impl Drop for Counted {
    fn drop(&mut self) {
        self.end.now(self.sent);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_caller_is_only_followed_when_its_header_is_valid() {
        let trace = "0af7651916cd43dd8448eb211c80319c";
        let span = "b7ad6b7169203331";
        assert!(traceparent(&format!("00-{trace}-{span}-01")).is_some());
        assert!(traceparent(&format!("01-{trace}-{span}-01-more")).is_some());
        for invalid in [
            String::new(),
            format!("00-{trace}-{span}"),
            format!("00-{trace}-{span}-01-more"),
            format!("ff-{trace}-{span}-01"),
            format!("00-{}-{span}-01", trace.to_uppercase()),
            format!("00-{}-{span}-01", "0".repeat(32)),
            format!("00-{trace}-{}-01", "0".repeat(16)),
        ] {
            assert!(traceparent(&invalid).is_none(), "{invalid}");
        }
    }
}
