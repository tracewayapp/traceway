//! Shared dashboards: a signed link shows one dashboard of one project to anyone, until it expires.

use std::{collections::BTreeMap, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::{HeaderMap, HeaderValue, StatusCode, header},
    middleware::map_response,
    response::Response,
    routing::{get, post},
};
use chrono::{DateTime, Duration, Utc};
use hmac::{Hmac, Mac};
use jsonwebtoken::{DecodingKey, EncodingKey, Header, Validation, decode, encode};
use rusqlite::params;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::Sha256;
use uuid::Uuid;

use super::{
    access::no_dashboard,
    board::Board,
    definition::{Widget, is_query},
    widgets::no_widget,
};
use crate::{
    app::App,
    error::{Result, err, internal, validation},
    middleware::{
        endpoint::{Role, allow, public},
        extract::{QueryPairs, Raw, bearer},
    },
    models::project::Project,
    services::metric_query,
};

const AUDIENCE: &str = "traceway-dashboard-embed";
/// The days after which every link has expired, since one cannot be revoked.
const MAX_DAYS: i64 = 90;
const MAX_BODY: usize = 2048;

/// One open page reads every widget, and a dashboard holds up to a hundred.
const OPENS_PER_MINUTE: u32 = 60;
const WIDGETS_PER_MINUTE: u32 = 600;

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/dashboards/{id}/embed-token",
            post(
                allow(Role::ProjectWriter, issue)
                    .agents_read()
                    .body_limit(MAX_BODY),
            ),
        )
        .route(
            "/api/embedded-dashboards/{uuid}",
            get(public(show).per_ip(OPENS_PER_MINUTE)),
        )
        .route(
            "/api/embedded-dashboards/{uuid}/widgets/{wid}",
            get(public(widget).per_ip(WIDGETS_PER_MINUTE)),
        )
        .layer(map_response(no_store))
}

async fn no_store(mut response: Response) -> Response {
    let no_store = HeaderValue::from_static("no-store");
    response
        .headers_mut()
        .insert(header::CACHE_CONTROL, no_store);
    response
}

type Filters = BTreeMap<String, String>;

/// What a link shows, signed so that its viewer cannot change it.
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Claims {
    /// The id of the link's address, which stands for the project and the dashboard.
    sub: String,
    aud: Vec<String>,
    iat: i64,
    exp: i64,
    project_id: Uuid,
    dashboard_id: i64,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
    /// Whether the range moves along and ends when the link is opened.
    #[serde(default)]
    rolling: bool,
    #[serde(default)]
    tag_filters: Filters,
}

/// Its own key: a link must not pass as a session, nor a session as a link.
fn key(app: &App) -> Result<Vec<u8>> {
    let mut mac = Hmac::<Sha256>::new_from_slice(app.secret.as_bytes()).map_err(internal)?;
    mac.update(AUDIENCE.as_bytes());
    Ok(mac.finalize().into_bytes().to_vec())
}

impl Claims {
    /// What the link `address` allows, for as long as the project shows the dashboard.
    fn open(app: &App, headers: &HeaderMap, address: &str) -> Result<(Self, Board)> {
        let mut policy = Validation::default();
        policy.leeway = 0;
        policy.set_audience(&[AUDIENCE]);
        policy.sub = Some(address.to_owned());
        let key = DecodingKey::from_secret(&key(app)?);
        let mut claims = decode::<Self>(bearer(headers), &key, &policy)
            .map_err(|_| err(401, "Invalid or expired dashboard link"))?
            .claims;
        let board = claims.board(app, "Dashboard is no longer available")?;
        if claims.rolling {
            let now = Utc::now();
            claims.from = now - (claims.to - claims.from);
            claims.to = now;
        }
        Ok((claims, board))
    }

    fn sign(&self, app: &App) -> Result<String> {
        let key = EncodingKey::from_secret(&key(app)?);
        encode(&Header::default(), self, &key).map_err(internal)
    }

    fn board(&self, app: &App, gone: &str) -> Result<Board> {
        let db = app.read()?;
        let applied = db
            .prepare("SELECT 1 FROM project_dashboards WHERE dashboard_id=? AND project_id=?")?
            .exists(params![self.dashboard_id, self.project_id.to_string()])?;
        if !applied {
            return Err(err(404, gone));
        }
        Board::find(&db, self.dashboard_id)?.ok_or_else(no_dashboard)
    }

    fn expiry(&self) -> Expiry {
        Expiry {
            expires_at: DateTime::from_timestamp(self.exp, 0),
            expires_in_seconds: self.exp - Utc::now().timestamp(),
        }
    }
}

/// When a link expires, also counted from now: the clock of its viewer may be wrong.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Expiry {
    expires_at: Option<DateTime<Utc>>,
    expires_in_seconds: i64,
}

/// Unknown fields are refused: a filter that is misspelled would show more than it should.
#[derive(Default, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct Options {
    from: Option<DateTime<Utc>>,
    to: Option<DateTime<Utc>>,
    tag_filters: Option<Filters>,
    expires_at: Option<DateTime<Utc>>,
    expires_in_days: Option<i64>,
}

impl Options {
    fn read(body: &[u8]) -> Result<Self> {
        if body.trim_ascii().is_empty() {
            return Ok(Self::default());
        }
        serde_json::from_slice(body).map_err(|_| err(400, "Invalid embed options"))
    }

    fn expiry(&self, now: DateTime<Utc>) -> Result<DateTime<Utc>> {
        match (self.expires_at, self.expires_in_days) {
            (None, None) => Ok(now + Duration::minutes(5)),
            (Some(_), Some(_)) => Err(validation("Send expiresAt or expiresInDays, not both")),
            (Some(at), None)
                if at.timestamp() <= now.timestamp() || at > now + Duration::days(MAX_DAYS) =>
            {
                Err(validation(
                    "expiresAt must be a future RFC 3339 timestamp at most 90 days away",
                ))
            }
            (Some(at), None) => Ok(at),
            (None, Some(days @ 1..=MAX_DAYS)) => Ok(now + Duration::days(days)),
            (None, Some(_)) => Err(validation("expiresInDays must be between 1 and 90")),
        }
    }

    /// The time range the link shows.
    fn range(
        &self,
        now: DateTime<Utc>,
        timeframes: &[&str],
    ) -> Result<(DateTime<Utc>, DateTime<Utc>)> {
        let range = match (self.from, self.to, timeframes) {
            (None, None, []) => (now - Duration::hours(42), now),
            (None, None, [timeframe]) => (now - parse_timeframe(timeframe)?, now),
            (Some(from), Some(to), []) => (from, to),
            (_, _, [_, ..]) => {
                return Err(validation(
                    "Send one timeframe or an explicit from and to range",
                ));
            }
            _ => {
                return Err(validation(
                    "Send both from and to, or neither for a relative timeframe",
                ));
            }
        };
        metric_query::validate(range.0, range.1)?;
        Ok(range)
    }

    /// Refuses filters that would not restrict: a host that failed to find out whom a link is for
    /// sends an empty value, and PromQL reads `__name__` as the name of the metric.
    fn filters(self) -> Result<Filters> {
        let filters = self.tag_filters.unwrap_or_default();
        if filters.len() > 20 {
            return Err(validation("a maximum of 20 tag filters can be applied"));
        }
        if filters
            .iter()
            .any(|(tag, value)| tag.is_empty() || value.is_empty())
        {
            return Err(validation("tag filters need a non-empty tag and value"));
        }
        if filters.contains_key("__name__") {
            return Err(validation("__name__ cannot be a tag filter"));
        }
        Ok(filters)
    }
}

/// Reads `30m`, `42h` or `7d`, which `last` may precede.
fn parse_timeframe(text: &str) -> Result<Duration> {
    let text = text.strip_prefix("last").unwrap_or(text);
    let minutes = |unit| match unit {
        'm' => Some(1),
        'h' => Some(60),
        'd' => Some(24 * 60),
        _ => None,
    };
    let (count, unit) = text
        .char_indices()
        .last()
        .and_then(|(at, unit)| Some((&text[..at], minutes(unit)?)))
        .filter(|(count, _)| !count.is_empty() && count.bytes().all(|b| b.is_ascii_digit()))
        .ok_or_else(|| {
            validation("timeframe must be a positive duration such as 30m, 42h or 7d")
        })?;
    let longest = 731 * 24 * 60 / unit;
    match count.parse::<i64>() {
        Ok(count) if (1..=longest).contains(&count) => Ok(Duration::minutes(count * unit)),
        _ => Err(validation(
            "timeframe must be positive and at most 731 days",
        )),
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Link {
    #[serde(flatten)]
    expiry: Expiry,
    dashboard_uuid: String,
    embed_path: String,
    token: String,
}

fn issue(
    State(app): State<Arc<App>>,
    project: Project,
    query: QueryPairs,
    Path(dashboard_id): Path<i64>,
    Raw(body): Raw,
) -> Result<(StatusCode, Json<Link>)> {
    let theme = match query.all("theme").next().unwrap_or_default() {
        "" => String::new(),
        theme @ ("light" | "dark") => format!("&theme={theme}"),
        _ => return Err(validation("theme must be light or dark")),
    };
    let options = Options::read(&body)?;
    let now = Utc::now();
    let expires = options.expiry(now)?;
    let (from, to) = options.range(now, &query.all("timeframe").collect::<Vec<_>>())?;
    let lasting = options.expires_at.is_some() || options.expires_in_days.is_some();
    let rolling = options.from.is_none() && lasting;
    let project_id = Uuid::parse_str(&project.id).map_err(internal)?;
    let address = Uuid::new_v5(&project_id, dashboard_id.to_string().as_bytes()).to_string();
    let claims = Claims {
        sub: address.clone(),
        aud: vec![AUDIENCE.to_owned()],
        iat: now.timestamp(),
        exp: expires.timestamp(),
        project_id,
        dashboard_id,
        from,
        to,
        rolling,
        tag_filters: options.filters()?,
    };
    claims.board(&app, "Dashboard is not applied to this project")?;
    let token = claims.sign(&app)?;
    let link = Link {
        expiry: claims.expiry(),
        embed_path: format!("/embed/dashboard?dashboard={address}{theme}#token={token}"),
        dashboard_uuid: address,
        token,
    };
    Ok((StatusCode::CREATED, Json(link)))
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Shared {
    #[serde(flatten)]
    expiry: Expiry,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
    name: String,
    /// For the widgets of a range that moves along, which must all show the same one.
    #[serde(skip_serializing_if = "Option::is_none")]
    widget_token: Option<String>,
    widgets: Vec<Widget>,
}

fn show(
    State(app): State<Arc<App>>,
    Path(address): Path<String>,
    headers: HeaderMap,
) -> Result<Json<Shared>> {
    let (mut claims, board) = Claims::open(&app, &headers, &address)?;
    let widget_token = if claims.rolling {
        claims.rolling = false;
        Some(claims.sign(&app)?)
    } else {
        None
    };
    let mut widgets = board.definition.widgets;
    for widget in &mut widgets {
        if let Some(sources) = widget.config["sources"].as_array_mut() {
            sources.iter_mut().try_for_each(hide_query)?;
        }
    }
    Ok(Json(Shared {
        expiry: claims.expiry(),
        from: claims.from,
        to: claims.to,
        name: board.name,
        widget_token,
        widgets,
    }))
}

/// Leaves of a source what its chart is drawn with. The viewer must not see what it queries.
fn hide_query(source: &mut Value) -> Result<()> {
    let source = source
        .as_object_mut()
        .ok_or_else(|| validation("Invalid widget sources"))?;
    source.retain(|key, value| match key.as_str() {
        "type" | "aggregation" | "groupBy" | "label" => {
            value.as_str().is_some_and(|text| !text.is_empty())
        }
        "complement" => *value == true,
        _ => false,
    });
    Ok(())
}

fn widget(
    State(app): State<Arc<App>>,
    Path((address, widget)): Path<(String, String)>,
    headers: HeaderMap,
) -> Result<Json<Value>> {
    let (claims, board) = Claims::open(&app, &headers, &address)?;
    let widget = board
        .definition
        .widgets
        .iter()
        .find(|w| w.id == widget)
        .ok_or_else(no_widget)?;
    let (queries, whole_range) = queries(widget, &claims.tag_filters)?;
    if queries.is_empty() {
        return Ok(Json(json!({"results": []})));
    }
    let request = json!({
        "queries": queries,
        "from": claims.from,
        "to": claims.to,
        "wholeRange": whole_range,
    });
    let project = claims.project_id.to_string();
    metric_query::execute(&app, &project, request.to_string().as_bytes(), true).map(Json)
}

/// What the dashboard page would ask for to draw the widget, and whether as one value for the
/// whole range. The link's filters win over those of a source.
fn queries(widget: &Widget, filters: &Filters) -> Result<(Vec<Value>, bool)> {
    let broken = || validation("Invalid widget sources");
    let sources = widget.config["sources"].as_array();
    let mut queries = sources.cloned().unwrap_or_default();
    for source in &mut queries {
        let source = source.as_object_mut().ok_or_else(broken)?;
        let kind = source.get("type").and_then(Value::as_str);
        let own = source.get("tagFilters").filter(|f| !f.is_null());
        let mut applied = match own {
            Some(own) if !is_query(kind.unwrap_or_default()) => {
                Filters::deserialize(own).map_err(|_| broken())?
            }
            _ => Filters::new(),
        };
        applied.extend(filters.clone());
        source.insert("tagFilters".into(), json!(applied));
    }
    if widget.widget_type == "breakdown_table" {
        queries.truncate(1);
    }
    let Some(first) = queries.first() else {
        return Ok((queries, false));
    };
    let aggregation = first["aggregation"].as_str().unwrap_or_default();
    let whole_range = match widget.widget_type.as_str() {
        "rating_bar" | "breakdown_table" => true,
        "single_value" | "gauge" => matches!(
            aggregation,
            "p50" | "p75" | "p90" | "p95" | "p99" | "good_ratio"
        ),
        _ => false,
    };
    let counts = matches!(aggregation, "count" | "sum");
    if widget.widget_type == "breakdown_table" && !counts {
        let mut count = first.clone();
        count["aggregation"] = json!("count");
        queries.push(count);
    }
    Ok((queries, whole_range))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_timeframe_is_a_count_of_minutes_hours_or_days() {
        let minutes = |text| parse_timeframe(text).map(|d| d.num_minutes()).ok();
        assert_eq!(minutes("30m"), Some(30));
        assert_eq!(minutes("last42h"), Some(2520));
        assert_eq!(minutes("731d"), Some(731 * 1440));
        for wrong in [
            "",
            "h",
            "0m",
            "732d",
            "-1h",
            "1.5h",
            "7w",
            "7é",
            "99999999999999999999m",
        ] {
            assert_eq!(minutes(wrong), None, "{wrong}");
        }
    }

    #[test]
    fn a_link_queries_what_the_dashboard_would() {
        let widget = |widget_type: &str, sources: Value| Widget {
            widget_type: widget_type.into(),
            config: json!({"sources": sources}),
            ..Widget::default()
        };
        let link = Filters::from([("tenant".into(), "acme".into())]);
        let source =
            json!({"name": "a", "aggregation": "p75", "tagFilters": {"tenant": "x", "b": "c"}});
        let table = widget("breakdown_table", json!([source, source]));
        let (asked, whole) = queries(&table, &link).unwrap();
        assert!(whole);
        assert_eq!(asked.len(), 2);
        assert_eq!(asked[0]["tagFilters"], json!({"b": "c", "tenant": "acme"}));
        assert_eq!(asked[1]["aggregation"], "count");
        let promql = json!([{"type": "promql", "query": "up", "tagFilters": {"b": "c"}}]);
        let (asked, whole) = queries(&widget("line_chart", promql), &link).unwrap();
        assert!(!whole);
        assert_eq!(asked[0]["tagFilters"], json!({"tenant": "acme"}));
        assert!(queries(&widget("gauge", json!([5])), &link).is_err());
    }
}
