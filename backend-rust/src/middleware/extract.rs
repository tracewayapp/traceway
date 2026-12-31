//! The extractors handlers share.

use std::{collections::HashMap, net::IpAddr, ops::Deref, sync::Arc};

use axum::{
    body::Bytes,
    extract::{FromRequest, FromRequestParts, Request},
    http::{HeaderMap, header, request::Parts},
};
use serde::de::DeserializeOwned;
use serde_json::{Map, Value};

use super::body::{self, Pace};
use crate::{
    app::App,
    error::{Error, Result, err, internal},
    middleware::auth::Identity,
    models::project::Project,
    services::origin,
};

/// The address of the client, behind trusted proxies too.
#[derive(Clone, Copy, Debug)]
pub struct ClientIp(pub IpAddr);

/// The address the client reached this server at.
#[derive(Clone, Debug)]
pub struct BaseUrl(pub String);

#[derive(Clone, Copy)]
pub struct BodyLimit(pub usize);

impl Default for BodyLimit {
    fn default() -> Self {
        Self(8 << 20)
    }
}

/// A JSON object, whatever its content type says.
pub struct Body<T>(pub T);

/// The body as it came.
pub struct Raw(pub Bytes);

/// The query string, for the few handlers whose parameters a struct cannot describe. Of a repeated
/// parameter it holds the first.
#[derive(Debug, Default)]
pub struct Query(HashMap<String, String>);

impl Query {
    pub fn of(parts: &Parts) -> Self {
        let query = parts.uri.query().unwrap_or_default().as_bytes();
        let mut found = HashMap::new();
        for (key, value) in url::form_urlencoded::parse(query) {
            found
                .entry(key.into_owned())
                .or_insert_with(|| value.into_owned());
        }
        Self(found)
    }

    pub fn into_inner(self) -> HashMap<String, String> {
        self.0
    }

    pub fn remove(&mut self, key: &str) -> Option<String> {
        self.0.remove(key)
    }

    /// The parameter, or an empty string when it is missing.
    pub fn text(&self, key: &str) -> &str {
        self.0.get(key).map(String::as_str).unwrap_or_default()
    }
}

impl Deref for Query {
    type Target = HashMap<String, String>;
    fn deref(&self) -> &Self::Target {
        &self.0
    }
}

/// The query string with every value of a repeated parameter.
pub struct QueryPairs(Vec<(String, String)>);

impl QueryPairs {
    pub fn all<'a>(&'a self, key: &'a str) -> impl Iterator<Item = &'a str> {
        let named = self.0.iter().filter(move |(name, _)| name == key);
        named.map(|(_, value)| value.as_str())
    }
}

pub fn bearer(headers: &HeaderMap) -> &str {
    text(headers, header::AUTHORIZATION)
        .strip_prefix("Bearer ")
        .unwrap_or_default()
}

/// A header's value, or an empty string when it is missing or not text.
pub fn text(headers: &HeaderMap, name: impl header::AsHeaderName) -> &str {
    headers
        .get(name)
        .and_then(|value| value.to_str().ok())
        .unwrap_or_default()
}

/// A request's JSON object, in which a `null` member is one the client left out.
pub fn json<T: DeserializeOwned>(body: &[u8]) -> Result<T> {
    let object = serde_json::from_slice(body).and_then(|mut members: Map<String, Value>| {
        members.retain(|_, value| !value.is_null());
        serde_json::from_value(Value::Object(members))
    });
    object.map_err(|error| err(400, &format!("Invalid request body: {error}")))
}

impl<T: DeserializeOwned> FromRequest<Arc<App>> for Body<T> {
    type Rejection = Error;
    async fn from_request(request: Request, app: &Arc<App>) -> Result<Self> {
        let Raw(body) = Raw::from_request(request, app).await?;
        json(&body).map(Self)
    }
}

impl FromRequest<Arc<App>> for Raw {
    type Rejection = Error;
    async fn from_request(request: Request, _: &Arc<App>) -> Result<Self> {
        let limit = request.extensions().get::<BodyLimit>().copied();
        let BodyLimit(limit) = limit.unwrap_or_default();
        body::read(request.into_body(), limit, Pace::DASHBOARD)
            .await
            .map(Self)
    }
}

impl FromRequestParts<Arc<App>> for Query {
    type Rejection = Error;
    async fn from_request_parts(parts: &mut Parts, _: &Arc<App>) -> Result<Self> {
        Ok(Self::of(parts))
    }
}

impl FromRequestParts<Arc<App>> for QueryPairs {
    type Rejection = Error;
    async fn from_request_parts(parts: &mut Parts, _: &Arc<App>) -> Result<Self> {
        let query = parts.uri.query().unwrap_or_default().as_bytes();
        let pairs = url::form_urlencoded::parse(query).into_owned().collect();
        Ok(Self(pairs))
    }
}

impl FromRequestParts<Arc<App>> for BaseUrl {
    type Rejection = Error;
    async fn from_request_parts(parts: &mut Parts, app: &Arc<App>) -> Result<Self> {
        let peer = parts
            .extensions
            .get::<axum::extract::ConnectInfo<std::net::SocketAddr>>()
            .map_or(std::net::IpAddr::from([127, 0, 0, 1]), |peer| {
                peer.0.ip().to_canonical()
            });
        let trusted = app.proxies.trusts(peer);
        Ok(Self(origin::issuer_for(&app.url, &parts.headers, trusted)))
    }
}

/// Extracts what a layer or `Endpoint` left in the request.
macro_rules! from_extensions {
    ($($type:ty),*) => {$(
        impl FromRequestParts<Arc<App>> for $type {
            type Rejection = Error;
            async fn from_request_parts(parts: &mut Parts, _: &Arc<App>) -> Result<Self> {
                parts.extensions.get::<Self>().cloned().ok_or_else(|| {
                    internal(concat!("the route does not provide a ", stringify!($type)))
                })
            }
        }
    )*};
}
from_extensions!(ClientIp, Identity, Project);
