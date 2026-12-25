//! The MCP server of an instance, at `/mcp` for reading and at `/mcp/write` for changes too: the
//! streamable HTTP transport around the server that `traceway mcp` runs on stdin and stdout.
//!
//! A tool call reaches the API over a local listener with the caller's own token, so that it can
//! do no more than the token allows.

mod discovery;
mod session;

use std::{borrow::Cow, convert::Infallible, net::SocketAddr, sync::Arc, time::Duration};

use axum::{
    Json, Router,
    body::Bytes,
    extract::{ConnectInfo, FromRequest, FromRequestParts, Request, State},
    http::{
        HeaderMap, HeaderName, HeaderValue, Method, StatusCode, header, request::Parts,
        uri::Authority,
    },
    response::{
        IntoResponse, Response,
        sse::{Event, KeepAlive, Sse},
    },
    routing::get,
};
use futures_util::{StreamExt, stream};
use tower_http::cors::CorsLayer;
use traceway_cli::mcp::{
    Server, VERSIONS,
    message::{self, Payload, Reply},
};

pub use session::Sessions;

use crate::{
    app::App,
    error::{Error, internal},
    middleware::cors::{any_origin, cross_origin},
    middleware::{
        auth,
        body::{self, Pace},
        extract::{BaseUrl, text},
        origin,
        scope::blocking,
    },
};

const SESSION: HeaderName = HeaderName::from_static("mcp-session-id");
const PROTOCOL: HeaderName = HeaderName::from_static("mcp-protocol-version");
const LAST_EVENT: HeaderName = HeaderName::from_static("last-event-id");

/// Has nginx pass events on as they come.
const UNBUFFERED: [(HeaderName, &str); 1] = [(HeaderName::from_static("x-accel-buffering"), "no")];

const BODY_LIMIT: usize = 4 << 20;

/// What a client that names no revision speaks.
const UNNAMED: &str = "2025-03-26";

pub fn routes() -> Router<Arc<App>> {
    let transport = || get(listen).post(send).delete(close);
    let transports = Router::new()
        .route("/mcp", transport())
        .route("/mcp/", transport())
        .route("/mcp/write", transport())
        .route("/mcp/write/", transport());
    let methods = [Method::GET, Method::POST, Method::DELETE];
    let cors = cors(methods).expose_headers([SESSION, header::WWW_AUTHENTICATE]);
    discovery::routes().merge(cross_origin(transports, cors))
}

/// Lets a client that runs in a browser connect.
pub fn cors<const M: usize>(methods: [Method; M]) -> CorsLayer {
    any_origin(methods)
        .allow_headers([
            header::AUTHORIZATION,
            header::CONTENT_TYPE,
            header::ACCEPT,
            SESSION,
            PROTOCOL,
            LAST_EVENT,
        ])
        .max_age(Duration::from_secs(600))
}

/// Why a message is not looked at.
#[derive(Debug)]
enum Refusal {
    Transport(StatusCode, Cow<'static, str>),
    /// No token that opens this mount. The header says where to get one.
    Challenge(StatusCode, &'static str, HeaderValue),
    Message(Box<Reply>),
    Server(Error),
}

impl Refusal {
    fn bad(reason: impl Into<Cow<'static, str>>) -> Self {
        Self::Transport(StatusCode::BAD_REQUEST, reason.into())
    }
}

impl From<Error> for Refusal {
    fn from(error: Error) -> Self {
        Self::Server(error)
    }
}

impl IntoResponse for Refusal {
    fn into_response(self) -> Response {
        match self {
            Self::Transport(status, reason) => (status, format!("{reason}\n")).into_response(),
            Self::Challenge(status, reason, challenge) => {
                let headers = [(header::WWW_AUTHENTICATE, challenge)];
                (status, headers, format!("{reason}\n")).into_response()
            }
            Self::Message(reply) => (StatusCode::BAD_REQUEST, Json(reply)).into_response(),
            Self::Server(error) => error.into_response(),
        }
    }
}

/// Who calls, and which of the two servers.
struct Caller {
    user: i64,
    token: String,
    write: bool,
}

impl FromRequestParts<Arc<App>> for Caller {
    type Rejection = Refusal;
    async fn from_request_parts(parts: &mut Parts, app: &Arc<App>) -> Result<Self, Refusal> {
        let write = parts.uri.path().starts_with("/mcp/write");
        let challenge = |status, error: Option<&str>, reason| {
            let base = origin::issuer(&app.url, &parts.headers);
            let mount = if write { "/mcp/write" } else { "/mcp" };
            let mut challenge = "Bearer ".to_owned();
            if let Some(error) = error {
                challenge += &format!("error=\"{error}\", ");
            }
            challenge += &format!(
                "resource_metadata=\"{base}{}{mount}\"",
                discovery::PROTECTED_RESOURCE
            );
            if write {
                challenge += ", scope=\"traceway:write\"";
            }
            match HeaderValue::try_from(challenge) {
                Ok(challenge) => Refusal::Challenge(status, reason, challenge),
                Err(e) => Refusal::Server(internal(e)),
            }
        };
        let Some(token) = bearer(&parts.headers).map(str::to_owned) else {
            return Err(challenge(StatusCode::UNAUTHORIZED, None, "no bearer token"));
        };
        let known = {
            let (app, token) = (app.clone(), token.clone());
            blocking(move || auth::identity(&app, &token)).await?
        };
        let user = known.map_err(|error| match error.status() {
            401 => challenge(
                StatusCode::UNAUTHORIZED,
                Some("invalid_token"),
                "invalid token",
            ),
            _ => Refusal::Server(error),
        })?;
        // A dashboard session would write past Agent Access and its log.
        if write && (user.kind == "session" || user.scope != "traceway:write") {
            return Err(challenge(
                StatusCode::FORBIDDEN,
                Some("insufficient_scope"),
                "insufficient scope",
            ));
        }
        if rebound(parts) {
            let reason = "Forbidden: this Host does not name a local server";
            return Err(Refusal::Transport(StatusCode::FORBIDDEN, reason.into()));
        }
        Ok(Self {
            user: user.id,
            token,
            write,
        })
    }
}

fn bearer(headers: &HeaderMap) -> Option<&str> {
    let (scheme, token) = text(headers, header::AUTHORIZATION).split_once(' ')?;
    let token = token.trim();
    (scheme.eq_ignore_ascii_case("bearer") && !token.is_empty() && !token.contains(' '))
        .then_some(token)
}

/// Whether a page reached a server on its visitor's own machine through a domain that it pointed
/// there (DNS rebinding).
fn rebound(parts: &Parts) -> bool {
    let peer = parts.extensions.get::<ConnectInfo<SocketAddr>>();
    let local = peer.is_some_and(|peer| peer.0.ip().to_canonical().is_loopback());
    let host = text(&parts.headers, header::HOST).parse::<Authority>().ok();
    let host = host.as_ref().or(parts.uri.authority());
    local && !host.is_some_and(|host| is_loopback(host.host()))
}

fn is_loopback(host: &str) -> bool {
    let address = host.trim_start_matches('[').trim_end_matches(']');
    host.eq_ignore_ascii_case("localhost")
        || address
            .parse::<std::net::IpAddr>()
            .is_ok_and(|address| address.is_loopback())
}

fn accepts(headers: &HeaderMap, wanted: &str) -> bool {
    let family = wanted.split('/').next().unwrap_or_default();
    headers
        .get_all(header::ACCEPT)
        .iter()
        .filter_map(|value| value.to_str().ok())
        .flat_map(|value| value.split(','))
        .map(essence)
        .any(|range| range == "*/*" || range == wanted || range.strip_suffix("/*") == Some(family))
}

/// A media type without its parameters.
fn essence(media: &str) -> String {
    let media = media.split(';').next().unwrap_or_default();
    media.trim().to_ascii_lowercase()
}

/// The session a request belongs to, once it is known to be the caller's.
fn session<'h>(
    app: &App,
    caller: &Caller,
    headers: &'h HeaderMap,
) -> Result<Option<&'h str>, Refusal> {
    let id = text(headers, SESSION);
    if id.is_empty() {
        return Ok(None);
    }
    app.mcp.check(id, caller.user, caller.write)?;
    Ok(Some(id))
}

fn known_version(headers: &HeaderMap) -> Result<(), Refusal> {
    let version = text(headers, PROTOCOL);
    if version.is_empty() || VERSIONS.contains(&version) {
        return Ok(());
    }
    Err(Refusal::bad(format!(
        "Bad Request: Unsupported protocol version (supported versions: {})",
        VERSIONS.join(",")
    )))
}

/// Holds the stream open on which a server may speak first. This one never does.
async fn listen(
    State(app): State<Arc<App>>,
    caller: Caller,
    headers: HeaderMap,
) -> Result<Response, Refusal> {
    if !accepts(&headers, "text/event-stream") {
        return Err(Refusal::bad(
            "Accept must contain 'text/event-stream' for GET requests",
        ));
    }
    let Some(id) = session(&app, &caller, &headers)? else {
        return Err(Refusal::bad(
            "Bad Request: GET requires an Mcp-Session-Id header",
        ));
    };
    known_version(&headers)?;
    if headers.contains_key(LAST_EVENT) {
        return Err(Refusal::bad("stream replay unsupported"));
    }
    let closed = app.mcp.listen(id)?;
    let hello = stream::once(async { Ok::<_, Infallible>(Event::default().comment("ok")) });
    let quiet = stream::once(closed.wait()).filter_map(async |()| None);
    let events = Sse::new(hello.chain(quiet)).keep_alive(KeepAlive::default());
    Ok((UNBUFFERED, events).into_response())
}

async fn close(
    State(app): State<Arc<App>>,
    caller: Caller,
    headers: HeaderMap,
) -> Result<StatusCode, Refusal> {
    let Some(id) = session(&app, &caller, &headers)? else {
        return Err(Refusal::bad(
            "Bad Request: DELETE requires an Mcp-Session-Id header",
        ));
    };
    known_version(&headers)?;
    app.mcp.close(id);
    Ok(StatusCode::NO_CONTENT)
}

/// The body of a message, which is read only after everything in front of it is right.
struct Posted(Bytes);

impl FromRequest<Arc<App>> for Posted {
    type Rejection = Refusal;
    async fn from_request(request: Request, _: &Arc<App>) -> Result<Self, Refusal> {
        let headers = request.headers();
        if essence(text(headers, header::CONTENT_TYPE)) != "application/json" {
            return Err(Refusal::Transport(
                StatusCode::UNSUPPORTED_MEDIA_TYPE,
                "Content-Type must be 'application/json'".into(),
            ));
        }
        if !accepts(headers, "application/json") || !accepts(headers, "text/event-stream") {
            return Err(Refusal::bad(
                "Accept must contain both 'application/json' and 'text/event-stream'",
            ));
        }
        let body = body::read(request.into_body(), BODY_LIMIT, Pace::DASHBOARD).await;
        body.map(Self).map_err(|error| match error.status() {
            413 => Refusal::Transport(
                StatusCode::PAYLOAD_TOO_LARGE,
                format!("request body exceeds {BODY_LIMIT} bytes").into(),
            ),
            _ => Refusal::Server(error),
        })
    }
}

async fn send(
    State(app): State<Arc<App>>,
    caller: Caller,
    BaseUrl(base): BaseUrl,
    headers: HeaderMap,
    Posted(body): Posted,
) -> Result<Response, Refusal> {
    let known = session(&app, &caller, &headers)?.map(str::to_owned);
    let payload = Payload::read(&body)
        .map_err(|error| Refusal::Message(Reply::refusal(None, error).into()))?;
    supported(&payload, text(&headers, PROTOCOL))?;
    if payload.messages().iter().all(|m| m.request().is_none()) {
        return Ok(StatusCode::ACCEPTED.into_response());
    }

    let _busy = known.as_deref().map(|id| app.mcp.busy(id));
    let Caller { user, token, write } = caller;
    let local = app.local.clone();
    let resumed = known.is_some();
    let (replies, initialized) = blocking(move || {
        let mut server = Server::bearer(local, base, token, String::new(), write)
            .map_err(internal)?
            .reporting(crate::VERSION);
        if resumed {
            server = server.resumed();
        }
        let messages = payload.messages().iter();
        let replies: Vec<Reply> = messages.filter_map(|m| server.answer(m)).collect();
        Ok::<_, Error>((replies, server.is_initialized()))
    })
    .await??;

    let events = replies.into_iter().map(|reply| {
        let event = Event::default().event("message");
        Ok::<_, Infallible>(event.data(reply.to_string()))
    });
    let mut response = (UNBUFFERED, Sse::new(stream::iter(events))).into_response();
    if initialized && !resumed {
        let id = app.mcp.open(user, write);
        let id = HeaderValue::try_from(id).map_err(internal)?;
        response.headers_mut().insert(SESSION, id);
    }
    Ok(response)
}

/// Refuses a payload of another revision of MCP. A client of a later one learns from the answer
/// which revisions it can fall back to.
fn supported(payload: &Payload, version: &str) -> Result<(), Refusal> {
    let version = if version.is_empty() { UNNAMED } else { version };
    let first = payload.messages().iter().find_map(|m| m.request());
    let (id, method) = first.unzip();
    let refuse = |error| Err(Refusal::Message(Reply::refusal(id.cloned(), error).into()));
    // Asked by clients of later revisions to find out whether this is a server of theirs.
    if method == Some("server/discover") {
        return Ok(());
    }
    if !VERSIONS.contains(&version) {
        return refuse(message::Error::version(version));
    }
    if matches!(payload, Payload::Batch(_)) && !message::has_batches(version) {
        return refuse(message::Error::new(
            message::Error::INVALID_REQUEST,
            format!("revision {version} of MCP has no batches"),
        ));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn matches_media_ranges() {
        let accept = |value: &'static str| {
            HeaderMap::from_iter([(header::ACCEPT, HeaderValue::from_static(value))])
        };
        let stream = "text/event-stream";
        assert!(accepts(
            &accept("application/json, Text/Event-Stream;q=1"),
            stream
        ));
        assert!(accepts(&accept("text/*"), stream) && accepts(&accept("*/*"), stream));
        assert!(!accepts(&accept("application/*"), stream) && !accepts(&HeaderMap::new(), stream));
    }

    #[test]
    fn knows_local_hosts() {
        let local = |host: &str| is_loopback(host.parse::<Authority>().unwrap().host());
        assert!(local("localhost:80") && local("127.0.0.1") && local("[::1]:8082"));
        assert!(!local("example.com") && !local("10.0.0.1:80"));
    }
}
