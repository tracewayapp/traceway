//! What the log events of SDKs tell about sessions.

use std::{collections::BTreeMap, net::IpAddr};

use chrono::{DateTime, Duration, Utc};
use uuid::Uuid;

use super::exceptions::source::client_resource;
use crate::{
    db::telemetry,
    error::Result,
    repositories::telemetry::sessions::{self, NewSession},
};

type Time = DateTime<Utc>;
type Attributes = BTreeMap<String, String>;

/// The sessions that the log events of one request tell about.
#[derive(Default)]
pub struct Batch(BTreeMap<String, NewSession>);

impl Batch {
    pub fn record(
        &mut self,
        event: &str,
        ts: u64,
        fields: &Attributes,
        res: &Attributes,
        scope: &str,
        scope_version: &str,
    ) {
        if !matches!(
            event,
            "session.start" | "session.end" | "traceway.session.update"
        ) {
            return;
        }
        let Some(id) = [fields, res]
            .into_iter()
            .find_map(|from| from.get("session.id").filter(|id| !id.is_empty()))
            .and_then(|id| Uuid::parse_str(id).ok())
            .filter(|id| !id.is_nil())
            .map(|id| id.to_string())
        else {
            return;
        };
        // Past what the stores can hold, the clock of the device is no use.
        let at = if ts == 0 || ts > u64::from(u32::MAX) * 1_000_000_000 {
            Utc::now()
        } else {
            DateTime::from_timestamp_nanos(ts as i64)
        };
        let start = match started_at(fields, at) {
            Some(start) => start,
            None if event == "session.start" => at,
            None => return,
        };
        let end = if event == "session.end" {
            Some(at)
        } else {
            self.0.get(&id).and_then(|known| known.end)
        };
        let duration = end
            .and_then(|end| (end - start).num_nanoseconds())
            .unwrap_or_default()
            .max(0);
        let session = NewSession {
            id: id.clone(),
            start,
            end,
            duration,
            attrs: attributes(fields, res, scope, scope_version),
            version: res.get("service.version").cloned().unwrap_or_default(),
            server: res.get("service.name").cloned().unwrap_or_default(),
        };
        self.0.insert(id, session);
    }

    pub fn write(self, db: &telemetry::Connection, project: &str, ip: IpAddr) -> Result<()> {
        let ip = ip.to_string();
        let mut sessions: Vec<_> = self.0.into_values().collect();
        for session in &mut sessions {
            session.attrs.insert("client.ip".into(), ip.clone());
        }
        sessions::save(db, project, sessions, &ip)
    }
}

/// The start an event names, in milliseconds or RFC 3339, if it can be that of a session in which
/// something happened `at` this time.
fn started_at(fields: &Attributes, at: Time) -> Option<Time> {
    let named = fields.get("traceway.session.started_at")?;
    let start = match named.parse() {
        Ok(millis) => DateTime::from_timestamp_millis(millis)?,
        Err(_) => named.parse().ok()?,
    };
    (at - Duration::days(1)..=at + Duration::minutes(5))
        .contains(&start)
        .then_some(start)
}

fn attributes(
    fields: &Attributes,
    resource: &Attributes,
    scope: &str,
    scope_version: &str,
) -> Attributes {
    let mut attributes = client_resource(resource);
    attributes.extend(fields.clone());
    attributes.retain(|key, _| {
        !key.starts_with("traceway.session.")
            && !matches!(key.as_str(), "session.id" | "event.name")
    });
    let ours = matches!(
        scope,
        "@tracewayapp/frontend"
            | "@tracewayapp/react-native"
            | "traceway-flutter"
            | "traceway-ios"
            | "traceway-android"
    );
    if ours && !scope_version.is_empty() {
        attributes.insert("traceway.sdk.name".into(), scope.into());
        attributes.insert("traceway.sdk.version".into(), scope_version.into());
    }
    attributes
}
