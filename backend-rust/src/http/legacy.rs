//! Routes whose handlers still dispatch on the method and path themselves.

use std::{net::IpAddr, sync::Arc, time::Duration};

use axum::{
    Router,
    extract::{FromRequest, FromRequestParts, Request, State},
    http::{Method, header},
    middleware::{from_fn, map_response},
    response::Response,
    routing::{MethodFilter, on},
};

use super::{
    endpoint::{Agent, Role, allow, public},
    extract::{BaseUrl, ClientIp, Raw, bearer, text},
};
use crate::query::protocol::{basic_auth, loki_errors, prometheus_errors};

include!("legacy_call.rs");

impl FromRequest<Arc<App>> for Call {
    type Rejection = Error;
    async fn from_request(request: Request, app: &Arc<App>) -> Result<Self> {
        let (mut parts, body) = request.into_parts();
        let ClientIp(ip) = ClientIp::from_request_parts(&mut parts, app).await?;
        let BaseUrl(base) = BaseUrl::from_request_parts(&mut parts, app).await?;
        let raw = parts.uri.query().unwrap_or_default().to_owned();
        let query: Vec<(String, String)> = url::form_urlencoded::parse(raw.as_bytes())
            .into_owned()
            .collect();
        let all = |name: &str| {
            let named = query.iter().filter(|(key, _)| key == name);
            named.map(|(_, value)| value.clone()).collect::<Vec<_>>()
        };
        let cookies: Vec<&str> = text(&parts.headers, header::COOKIE)
            .split(';')
            .map(str::trim)
            .collect();
        let sso_cookie = cookies
            .iter()
            .find_map(|cookie| cookie.strip_prefix(sso::COOKIE)?.strip_prefix('='))
            .unwrap_or_default()
            .to_owned();
        let kept = cookies
            .into_iter()
            .filter(|cookie| cookie.split('=').next() != Some(sso::COOKIE));
        let path = parts.uri.path().strip_prefix("/api/").unwrap_or_default();
        let call = Self {
            project: parts.extensions.get().cloned(),
            user: parts.extensions.get().cloned(),
            sso_cookie,
            cookies: kept.collect::<Vec<_>>().join("; "),
            host: text(&parts.headers, header::HOST).to_owned(),
            base,
            ip,
            method: parts.method.to_string(),
            path: percent_encoding::percent_decode_str(path)
                .decode_utf8_lossy()
                .into_owned(),
            timeframes: all("timeframe").len(),
            tags: all("tag"),
            visitor_filters: all("filter"),
            query: query.iter().rev().cloned().collect(),
            raw,
            token: bearer(&parts.headers).to_owned(),
            form: text(&parts.headers, header::CONTENT_TYPE)
                .starts_with("application/x-www-form-urlencoded"),
            categorize: text(&parts.headers, "x-loki-response-encoding-flags")
                .split(',')
                .any(|flag| flag.trim() == "categorize-labels"),
            no_store: Default::default(),
            body: Vec::new(),
        };
        let Raw(body) = Raw::from_request(Request::from_parts(parts, body), app).await?;
        Ok(Self {
            body: body.to_vec(),
            ..call
        })
    }
}

fn run(State(app): State<Arc<App>>, call: Call) -> Response {
    use axum::response::IntoResponse;
    let result = call.run(&app);
    let mut response = result.into_response();
    let no_store = call.no_store.into_inner();
    if no_store > 0 {
        let headers = response.headers_mut();
        headers.insert(
            header::CACHE_CONTROL,
            header::HeaderValue::from_static("no-store"),
        );
        if no_store == 2 {
            headers.insert(header::PRAGMA, header::HeaderValue::from_static("no-cache"));
        }
    }
    response
}

fn method(name: &str) -> MethodFilter {
    MethodFilter::try_from(name.parse::<axum::http::Method>().unwrap()).unwrap()
}

pub fn routes() -> Router<Arc<App>> {
    let mut router = Router::new();
    let mut oauth = Router::new();
    let mut prometheus = Router::new();
    let mut loki = Router::new();
    let pattern = |path: &str| {
        let segments = path
            .split('/')
            .map(|segment| match segment.strip_prefix(':') {
                Some(name) => format!("{{{name}}}"),
                None => segment.to_owned(),
            });
        segments.collect::<Vec<_>>().join("/")
    };
    for line in include_str!("../app_routes.txt").lines() {
        let mut words = line.split([' ', '/']);
        let agent = match words.next().unwrap() {
            "Read" => Agent::Read,
            "Write" => Agent::Write,
            _ => Agent::Forbidden,
        };
        let role = match words.next().unwrap() {
            "User" => Role::User,
            "Organization" => Role::Member,
            "Admin" => Role::Admin,
            "Project" => Role::Project,
            _ => Role::ProjectWriter,
        };
        let verb = words.next().unwrap();
        let path = line.rsplit(' ').next().unwrap();
        let mut endpoint = allow(role, run).agents(agent);
        if let Some((max, seconds)) = user_limit(verb, &path[4..]) {
            endpoint = endpoint.per_user(max, Duration::from_secs(seconds));
        }
        if matches!(path, "/api/metrics/query" | "/api/metrics/exemplars") {
            endpoint = endpoint.body_limit(256 << 10);
        }
        let group = match path.split('/').nth(2) {
            Some("prometheus") => &mut prometheus,
            Some("loki") => &mut loki,
            _ => &mut router,
        };
        *group = std::mem::take(group).route(&pattern(path), on(method(verb), endpoint));
    }
    for line in include_str!("../public_routes.txt").lines() {
        let (verb, path) = line.split_once(' ').unwrap();
        let mut endpoint = public(run);
        if let Some(max) = ip_limit(verb, &path[4..]) {
            endpoint = endpoint.per_ip(max);
        }
        if verb == "POST" {
            endpoint = endpoint.body_limit(64 << 10);
        }
        // The endpoints an MCP client that runs in a browser signs in through.
        let group = match path {
            "/api/auth/device/authorize"
            | "/api/auth/device/token"
            | "/api/auth/token"
            | "/api/auth/logout"
            | "/api/oauth/register" => &mut oauth,
            _ => &mut router,
        };
        *group = std::mem::take(group).route(&pattern(path), on(method(verb), endpoint));
    }
    router
        .merge(super::cross_origin(oauth, mcp::cors([Method::POST])))
        .merge(
            prometheus
                .layer(from_fn(basic_auth))
                .layer(map_response(prometheus_errors)),
        )
        .merge(
            loki.layer(from_fn(basic_auth))
                .layer(map_response(loki_errors)),
        )
}
