use super::*;
use hmac::{Hmac, Mac};
use jsonwebtoken::{DecodingKey, EncodingKey, Header, Validation, decode, encode};
const AUD: &str = "traceway-dashboard-embed";
#[derive(Default, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct Options {
    from: Option<DateTime<Utc>>,
    to: Option<DateTime<Utc>>,
    tag_filters: Option<Query>,
    expires_at: Option<DateTime<Utc>>,
    expires_in_days: Option<i64>,
}
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Claims {
    sub: String,
    aud: Vec<String>,
    iat: i64,
    exp: i64,
    project_id: Uuid,
    dashboard_id: i64,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
    #[serde(default)]
    rolling: bool,
    #[serde(default)]
    tag_filters: Query,
}
fn key(app: &App) -> Result<Vec<u8>> {
    let mut mac = Hmac::<Sha256>::new_from_slice(app.secret.as_bytes()).map_err(internal)?;
    mac.update(AUD.as_bytes());
    Ok(mac.finalize().into_bytes().to_vec())
}
impl Claims {
    fn sign(&self, app: &App) -> Result<String> {
        encode(
            &Header::default(),
            self,
            &EncodingKey::from_secret(&key(app)?),
        )
        .map_err(internal)
    }
    fn expiry(&self) -> Value {
        json!({"expiresAt":DateTime::from_timestamp(self.exp,0),"expiresInSeconds":self.exp-Utc::now().timestamp()})
    }
    fn board(&self, app: &App, gone: &str) -> Result<Board> {
        let db = app.read()?;
        if !db
            .prepare("SELECT 1 FROM project_dashboards WHERE dashboard_id=? AND project_id=?")?
            .exists(params![self.dashboard_id, self.project_id.to_string()])?
        {
            return Err(err(404, gone));
        }
        load(&db, self.dashboard_id)
    }
}
fn window(c: &Call) -> Result<chrono::Duration> {
    let Some(s) = c.query.get("timeframe") else {
        return Ok(chrono::Duration::hours(42));
    };
    let s = s.strip_prefix("last").unwrap_or(s);
    let factor = match s.as_bytes().last() {
        Some(b'm') => 1,
        Some(b'h') => 60,
        Some(b'd') => 1440,
        _ => 0,
    };
    let n = &s[..s.len().saturating_sub(1)];
    if factor == 0 || n.is_empty() || !n.bytes().all(|b| b.is_ascii_digit()) {
        return Err(validation(
            "timeframe must be a positive duration such as 30m, 42h or 7d",
        ));
    }
    let count = n
        .parse::<i64>()
        .ok()
        .filter(|v| (1..=731 * 1440 / factor).contains(v))
        .ok_or_else(|| validation("timeframe must be positive and at most 731 days"))?;
    Ok(chrono::Duration::minutes(count * factor))
}
fn options(body: &[u8]) -> Result<Options> {
    let mut values = crate::go_json::reader(body)
        .map_err(|_| err(400, "Invalid embed options"))?
        .into_iter::<Value>();
    let Some(first) = values.next() else {
        return Ok(Options::default());
    };
    let first = first.map_err(|_| err(400, "Invalid embed options"))?;
    let opts = if first.is_null() {
        None
    } else {
        Some(
            crate::go_json::from_value::<Options>(first)
                .map_err(|_| err(400, "Invalid embed options"))?,
        )
    };
    if values.next().is_some() {
        return Err(err(400, "Expected a single embed options object"));
    }
    opts.ok_or_else(|| err(400, "Expected an embed options object"))
}
pub fn issue(app: &App, c: &Call, p: &Project, id: &str) -> Result {
    if p.readonly {
        return Err(denied());
    }
    c.no_store(false);
    let dashboard_id = id
        .parse::<i64>()
        .map_err(|_| err(400, "Invalid dashboard id"))?;
    let theme = match get(&c.query, "theme") {
        "" => "".into(),
        s @ ("light" | "dark") => format!("&theme={s}"),
        _ => return Err(validation("theme must be light or dark")),
    };
    if c.body.len() > 2048 {
        // Go's decoder reads the 2 KB it may: a syntax error inside them is its answer.
        return Err(match gobind::syntax(&c.body[..2048]) {
            Some(e) if e != "unexpected EOF" => err(400, "Invalid embed options"),
            _ => err(413, "Request body too large"),
        });
    }
    let opts = options(&c.body)?;
    let now = Utc::now();
    let rolling =
        opts.from.is_none() && (opts.expires_at.is_some() || opts.expires_in_days.is_some());
    let expires = match (opts.expires_at, opts.expires_in_days) {
        (None, None) => now + chrono::Duration::minutes(5),
        (Some(_), Some(_)) => {
            return Err(validation("Send expiresAt or expiresInDays, not both"));
        }
        (Some(t), None) => {
            let t = DateTime::from_timestamp(t.timestamp(), 0).unwrap_or(t);
            if t <= now || t > now + chrono::Duration::days(90) {
                return Err(validation(
                    "expiresAt must be a future RFC 3339 timestamp at most 90 days away",
                ));
            }
            t
        }
        (None, Some(days @ 1..=90)) => now + chrono::Duration::days(days),
        (None, Some(_)) => return Err(validation("expiresInDays must be between 1 and 90")),
    };
    if c.timeframes > 0 && (c.timeframes != 1 || opts.from.is_some() || opts.to.is_some()) {
        return Err(validation(
            "Send one timeframe or an explicit from and to range",
        ));
    }
    let window = window(c)?;
    let (from, to) = match (opts.from, opts.to) {
        (None, None) => (now - window, now),
        (Some(a), Some(b)) => (a, b),
        _ => {
            return Err(validation(
                "Send both from and to, or neither for a relative timeframe",
            ));
        }
    };
    metrics::validate(from, to)?;
    let tag_filters = opts.tag_filters.unwrap_or_default();
    if tag_filters.len() > 20 {
        return Err(validation("a maximum of 20 tag filters can be applied"));
    }
    for (k, v) in &tag_filters {
        if k.is_empty() || v.is_empty() {
            return Err(validation("tag filters need a non-empty tag and value"));
        }
        if k == "__name__" {
            return Err(validation("__name__ cannot be a tag filter"));
        }
    }
    let project_id = Uuid::parse_str(&p.id).map_err(internal)?;
    let sub = Uuid::new_v5(&project_id, dashboard_id.to_string().as_bytes()).to_string();
    let claims = Claims {
        sub,
        aud: vec![AUD.to_string()],
        iat: now.timestamp(),
        exp: expires.timestamp(),
        project_id,
        dashboard_id,
        from,
        to,
        rolling,
        tag_filters,
    };
    claims.board(app, "Dashboard is not applied to this project")?;
    let token = claims.sign(app)?;
    let mut result = claims.expiry();
    result["dashboardUuid"] = json!(claims.sub);
    result["token"] = json!(token);
    result["embedPath"] = json!(format!(
        "/embed/dashboard?dashboard={}{theme}#token={token}",
        claims.sub
    ));
    Ok(crate::go_json::sorted(result))
}
pub fn read(app: &App, c: &Call) -> Result {
    let parts = c.path.split('/').collect::<Vec<_>>();
    let ["embedded-dashboards", subject, tail @ ..] = parts.as_slice() else {
        return Err(missing());
    };
    let widget = match tail {
        [] => None,
        ["widgets", id] => Some(*id),
        _ => return Err(missing()),
    };
    c.no_store(false);
    let mut policy = Validation::default();
    policy.leeway = 0;
    policy.set_audience(&[AUD]);
    policy.sub = Some(subject.to_string());
    let mut claims = decode::<Claims>(&c.token, &DecodingKey::from_secret(&key(app)?), &policy)
        .map_err(|_| err(401, "Invalid or expired dashboard link"))?
        .claims;
    let mut b = claims.board(app, "Dashboard is no longer available")?;
    if claims.rolling {
        let width = claims.to - claims.from;
        claims.to = Utc::now();
        claims.from = claims.to - width;
    }
    if let Some(id) = widget {
        let w = b
            .def
            .widgets
            .iter()
            .find(|w| w.id == id)
            .ok_or(err(404, "Widget not found"))?;
        let mut sources = w.config["sources"].as_array().cloned().unwrap_or_default();
        if sources.is_empty() {
            return Ok(json!({"results":[]}));
        }
        for s in &mut sources {
            if !s.is_object() {
                return Err(validation("Invalid widget sources"));
            }
            let mut filters = if widgets::is_query(s) || s["tagFilters"].is_null() {
                Query::new()
            } else {
                serde_json::from_value(s["tagFilters"].clone())
                    .map_err(|_| validation("Invalid widget sources"))?
            };
            filters.extend(claims.tag_filters.clone());
            s["tagFilters"] = json!(filters);
        }
        let whole = match w.widget_type.as_str() {
            "rating_bar" => true,
            "single_value" | "gauge" => matches!(
                sources[0]["aggregation"].as_str(),
                Some("p50" | "p75" | "p90" | "p95" | "p99" | "good_ratio")
            ),
            "breakdown_table" => {
                sources.truncate(1);
                if !matches!(sources[0]["aggregation"].as_str(), Some("count" | "sum")) {
                    let mut count = sources[0].clone();
                    count["aggregation"] = json!("count");
                    sources.push(count);
                }
                true
            }
            _ => false,
        };
        let request =
            json!({"queries":sources,"from":claims.from,"to":claims.to,"wholeRange":whole});
        return metrics::execute(
            app,
            &claims.project_id.to_string(),
            request.to_string().as_bytes(),
            true,
        );
    }
    for w in &mut b.def.widgets {
        if let Some(sources) = w.config["sources"].as_array_mut() {
            for s in sources {
                let Some(obj) = s.as_object_mut() else {
                    return Err(validation("Invalid widget sources"));
                };
                obj.retain(|k, v| match k.as_str() {
                    "type" | "aggregation" | "groupBy" | "label" => {
                        v.as_str().is_some_and(|s| !s.is_empty())
                    }
                    "complement" => v == true,
                    _ => false,
                });
                let mut source = Value::Object(std::mem::take(obj));
                crate::go_json::order(
                    &mut source,
                    &["type", "aggregation", "groupBy", "label", "complement"],
                );
                *s = source;
            }
        }
        if w.config.get("sources").is_some() {
            w.config = crate::go_json::sorted(std::mem::take(&mut w.config))
        }
    }
    let mut result = claims.expiry();
    result["from"] = json!(claims.from);
    result["name"] = json!(b.name);
    result["to"] = json!(claims.to);
    if claims.rolling {
        claims.rolling = false;
        result["widgetToken"] = json!(claims.sign(app)?)
    }
    result["widgets"] = json!(b.def.widgets);
    Ok(result)
}
