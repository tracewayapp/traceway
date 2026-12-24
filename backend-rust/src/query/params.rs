//! The parameters of the Prometheus and Loki APIs.

use std::sync::Arc;

use axum::{
    extract::{FromRequest, Request},
    http::{Method, header},
};
use chrono::DateTime;
use url::form_urlencoded;

use crate::{
    app::App,
    error::{Error, Result, err},
    http::extract::{Raw, text},
    query::units,
};

/// The parameters of a query, which clients send in the query string or, when a query is long, in
/// a form. Those of the form come first.
pub struct Form(Vec<(String, String)>);

impl Form {
    /// The first value of the parameter, or an empty string when it is missing.
    pub fn get(&self, key: &str) -> &str {
        self.all(key).next().unwrap_or_default()
    }

    pub fn all<'a, 'k>(&'a self, key: &'k str) -> impl Iterator<Item = &'a str> + use<'a, 'k> {
        let named = self.0.iter().filter(move |(name, _)| name == key);
        named.map(|(_, value)| value.as_str())
    }
}

impl FromRequest<Arc<App>> for Form {
    type Rejection = Error;
    async fn from_request(request: Request, app: &Arc<App>) -> Result<Self> {
        let parse = |pairs: &[u8]| {
            form_urlencoded::parse(pairs)
                .into_owned()
                .collect::<Vec<_>>()
        };
        let query = parse(request.uri().query().unwrap_or_default().as_bytes());
        let mut pairs = vec![];
        if request.method() == Method::POST
            && text(request.headers(), header::CONTENT_TYPE)
                .starts_with("application/x-www-form-urlencoded")
        {
            let Raw(body) = Raw::from_request(request, app).await?;
            pairs = parse(&body);
        }
        pairs.extend(query);
        Ok(Self(pairs))
    }
}

/// A time as Prometheus clients send one, seconds since 1970 or RFC 3339, in milliseconds.
pub fn timestamp(value: &str) -> Result<i64> {
    if let Ok(seconds) = value.parse::<f64>()
        && seconds.is_finite()
    {
        return Ok((seconds * 1000.).round() as i64);
    }
    DateTime::parse_from_rfc3339(value)
        .map(|time| time.timestamp_millis())
        .map_err(|_| err(400, &format!("cannot parse {value:?} to a valid timestamp")))
}

/// A duration as Prometheus clients send one, seconds or `5m`, in nanoseconds.
pub fn duration(value: &str) -> Result<i64> {
    let nanoseconds = match value.parse::<f64>() {
        Ok(seconds) => Some(seconds * 1e9)
            .filter(|ns| ns.abs() < i64::MAX as f64)
            .map(|ns| ns as i64),
        Err(_) => units::duration(value),
    };
    nanoseconds.ok_or_else(|| err(400, &format!("cannot parse {value:?} to a valid duration")))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_times_and_durations() {
        assert_eq!(timestamp("1700000000.5").unwrap(), 1_700_000_000_500);
        assert_eq!(
            timestamp("2023-11-14T22:13:20Z").unwrap(),
            1_700_000_000_000
        );
        assert!(timestamp("inf").is_err() && timestamp("yesterday").is_err());
        assert_eq!(duration("0.5").unwrap(), 500_000_000);
        assert_eq!(duration("1h30m").unwrap(), 5_400_000_000_000);
        assert_eq!(duration("5ms").unwrap(), 5_000_000);
        for refused in ["", "nan", "1e300", "300y"] {
            assert!(duration(refused).is_err(), "{refused}");
        }
    }
}
