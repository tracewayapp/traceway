use super::*;
use clap::Subcommand;
use operations::read_file;

#[derive(Subcommand)]
pub enum Dashboards {
    List,
    Library,
    Export {
        id: i64,
    },
    Validate {
        #[arg(long)]
        file: String,
    },
    Import {
        #[arg(long)]
        file: String,
        #[arg(long, default_value = "create")]
        mode: String,
    },
    Embed {
        id: i64,
        #[arg(long)]
        timeframe: Option<String>,
        #[arg(long)]
        theme: Option<String>,
        #[arg(long)]
        tag: Vec<String>,
        #[arg(long)]
        from: Option<String>,
        #[arg(long)]
        to: Option<String>,
        #[arg(long)]
        expires_at: Option<String>,
        #[arg(long)]
        expires_in_days: Option<i64>,
    },
}
pub fn validate(path: &str, mode: &str) -> Result {
    if !matches!(mode, "create" | "upsert") {
        return Err(usage("mode must be create or upsert"));
    }
    let body = read_file(path)?;
    if body.len() > 5 << 20 {
        return Err(usage("dashboard data exceeds 5 MiB"));
    }
    let data: Value = serde_json::from_str(&body).map_err(|e| usage(e.to_string()))?;
    validate_import(&data, mode)?;
    Ok(data)
}
pub(super) fn validate_import(data: &Value, mode: &str) -> Result<()> {
    if !matches!(mode, "create" | "upsert") {
        return Err(usage("mode must be create or upsert"));
    }
    let docs = if let Some(bundle) = data.get("dashboards") {
        if data["schemaVersion"] != 1 {
            return Err(usage("bundle schemaVersion must be 1"));
        }
        bundle
            .as_array()
            .filter(|a| !a.is_empty())
            .ok_or_else(|| usage("dashboards must be a nonempty array"))?
            .as_slice()
    } else {
        std::slice::from_ref(data)
    };
    if !data.is_object() {
        return Err(usage("dashboard data must be a JSON object"));
    }
    for (d, doc) in docs.iter().enumerate() {
        validate_dashboard(doc).map_err(|e| usage(format!("dashboard {}: {e}", d + 1)))?;
    }
    Ok(())
}
fn validate_dashboard(doc: &Value) -> std::result::Result<(), String> {
    let text = |v: &Value| v.as_str().is_some_and(|s| !s.trim().is_empty());
    let string = |v: &Value| v.is_null() || v.is_string();
    let widgets_typed = match &doc["widgets"] {
        Value::Null => true,
        Value::Array(a) => a.iter().all(|w| {
            w.is_null()
                || w.as_object()
                    .is_some_and(|_| ["id", "title", "widgetType"].iter().all(|k| string(&w[*k])))
        }),
        _ => false,
    };
    if !(doc.is_null() || doc.is_object())
        || !string(&doc["name"])
        || !string(&doc["description"])
        || !(doc["schemaVersion"].is_null() || doc["schemaVersion"].is_i64())
        || !widgets_typed
    {
        return Err("invalid document".into());
    }
    let version = doc["schemaVersion"].as_i64().unwrap_or_default();
    if version != 0 && version != 1 {
        return Err(format!("unsupported schemaVersion {version}"));
    }
    let name = doc["name"].as_str().unwrap_or_default().trim();
    if name.is_empty() || name.chars().count() > 100 {
        return Err("name must contain 1 to 100 characters".into());
    }
    let widgets = doc["widgets"]
        .as_array()
        .filter(|a| a.len() <= 100)
        .ok_or("widgets must be an array of at most 100 widgets (use [] for an empty dashboard)")?;
    for (i, w) in widgets.iter().enumerate() {
        let i = i + 1;
        let kind = w["widgetType"].as_str().unwrap_or_default();
        if !text(&w["title"]) {
            return Err(format!("widget {i} needs a title"));
        }
        if !matches!(
            kind,
            "line_chart"
                | "area_chart"
                | "stacked_area"
                | "bar_chart"
                | "single_value"
                | "gauge"
                | "table"
                | "rating_bar"
                | "breakdown_table"
        ) {
            return Err(format!(
                "widget {i} has unsupported widgetType {}",
                serde_json::to_string(kind).unwrap_or_default()
            ));
        }
        if w["config"].to_string().len() > 32 * 1024 {
            return Err(format!("widget {i} config exceeds 32 KiB"));
        }
        let config = &w["config"];
        let sources = match config {
            Value::Object(_) => match &config["sources"] {
                Value::Array(a) if a.iter().all(typed_source) => a.as_slice(),
                _ => &[],
            },
            _ => &[],
        };
        if sources.is_empty() {
            return Err(format!(
                "widget {i} needs config.sources with at least one metric"
            ));
        }
        for (j, s) in sources.iter().enumerate() {
            let j = j + 1;
            let typ = s["type"].as_str().unwrap_or_default();
            if matches!(typ, "promql" | "logql" | "traceql") {
                if matches!(kind, "rating_bar" | "breakdown_table") {
                    return Err(format!(
                        "widget {i} source {j}: {kind} widgets take metric sources only"
                    ));
                }
                if !text(&s["query"]) {
                    return Err(format!(
                        "widget {i} source {j}: a {typ} source needs a query"
                    ));
                }
                continue;
            }
            if typ != "metric" || !text(&s["name"]) {
                return Err(format!(
                    "widget {i} source {j} needs type metric and a name, or type promql, logql or traceql and a query"
                ));
            }
            let aggregation = s["aggregation"].as_str().unwrap_or_default();
            if !aggregation.is_empty() && !AGGREGATIONS.contains(&aggregation) {
                return Err(format!(
                    "widget {i} source {j}: unsupported aggregation {}; use one of {}",
                    serde_json::to_string(aggregation).unwrap_or_default(),
                    AGGREGATIONS.join(", ")
                ));
            }
        }
    }
    Ok(())
}
const AGGREGATIONS: [&str; 13] = [
    "avg",
    "sum",
    "count",
    "min",
    "max",
    "rate",
    "last",
    "p50",
    "p75",
    "p90",
    "p95",
    "p99",
    "good_ratio",
];
/// Whether a source decodes into the fields Go's client reads from it.
fn typed_source(s: &Value) -> bool {
    let Some(fields) = s.as_object() else {
        return s.is_null();
    };
    fields.iter().all(|(k, v)| match k.as_str() {
        "type" | "name" | "query" | "aggregation" | "groupBy" => v.is_null() || v.is_string(),
        "instant" | "complement" => v.is_null() || v.is_boolean(),
        "tagFilters" => {
            v.is_null()
                || v.as_object()
                    .is_some_and(|m| m.values().all(|t| t.is_null() || t.is_string()))
        }
        _ => true,
    })
}
fn timestamp(s: &str) -> Result<chrono::DateTime<Utc>> {
    s.parse()
        .map_err(|_| usage("expected an RFC 3339 timestamp"))
}
impl Dashboards {
    pub fn run<const WRITE: bool>(
        &self,
        session: &mut Session,
        args: &Args,
        project: &str,
    ) -> Result {
        let mut params = vec![("projectId", project)];
        match self {
            Self::List => session.request("dashboards", &params, None),
            Self::Library => session.request("dashboards/library", &[], None),
            Self::Export { id } if *id > 0 => {
                session.request(&format!("dashboards/{id}/export"), &params, None)
            }
            Self::Import { file, mode } if WRITE => {
                let data = validate(file, mode)?;
                confirm(args, format!("Import dashboards in {mode} mode?"))?;
                session.request(
                    "dashboards/import",
                    &params,
                    Some(json!({"mode":mode,"data":data})),
                )
            }
            Self::Embed {
                id,
                timeframe,
                theme,
                tag,
                from,
                to,
                expires_at,
                expires_in_days,
            } if WRITE && *id > 0 => {
                let mut body = json!({});
                let mut tags = json!({});
                for pair in tag {
                    let (key, value) = pair
                        .split_once('=')
                        .filter(|(k, v)| !k.is_empty() && !v.is_empty() && *k != "__name__")
                        .ok_or_else(|| usage("expected a nonempty --tag key=value"))?;
                    tags[key] = json!(value);
                }
                if tags.as_object().unwrap().len() > 20 {
                    return Err(usage("at most 20 tags"));
                }
                body["tagFilters"] = tags;
                if let Some(t) = theme {
                    if !matches!(t.as_str(), "light" | "dark") {
                        return Err(usage("theme must be light or dark"));
                    }
                    params.push(("theme", t));
                }
                if let Some(t) = timeframe {
                    let raw = t.strip_prefix("last").unwrap_or(t);
                    let factor = match raw.as_bytes().last() {
                        Some(b'm') => 1,
                        Some(b'h') => 60,
                        Some(b'd') => 1440,
                        _ => return Err(usage("invalid timeframe")),
                    };
                    if !raw[..raw.len() - 1]
                        .parse::<i64>()
                        .is_ok_and(|n| (1..=731 * 1440 / factor).contains(&n))
                    {
                        return Err(usage("invalid timeframe"));
                    }
                    params.push(("timeframe", t));
                }
                match (from, to) {
                    (Some(a), Some(b)) if timeframe.is_none() => {
                        let range = timestamp(b)? - timestamp(a)?;
                        if range < chrono::Duration::zero() || range > chrono::Duration::days(731) {
                            return Err(usage("invalid range"));
                        }
                        body["from"] = json!(a);
                        body["to"] = json!(b);
                    }
                    (None, None) => {}
                    _ => return Err(usage("use --from and --to together or --timeframe")),
                }
                match (expires_at, expires_in_days) {
                    (Some(s), None)
                        if timestamp(s)? > Utc::now()
                            && timestamp(s)? <= Utc::now() + chrono::Duration::days(90) =>
                    {
                        body["expiresAt"] = json!(s)
                    }
                    (None, Some(days @ 1..=90)) => body["expiresInDays"] = json!(days),
                    (None, None) => {}
                    _ => return Err(usage("choose one future expiration within 90 days")),
                }
                confirm(
                    args,
                    format!(
                        "Anyone with this link can view dashboard {id} until it expires. Issue link?"
                    ),
                )?;
                let mut v = session.request(
                    &format!("dashboards/{id}/embed-token"),
                    &params,
                    Some(body),
                )?;
                let link = v["embedPath"]
                    .as_str()
                    .ok_or_else(|| fail(7, "server_error", "Missing embed path"))?;
                v["url"] = json!(format!("{}{link}", session.url().trim_end_matches('/')));
                Ok(v)
            }
            _ => Err(usage("invalid dashboard command or id")),
        }
    }
}
#[derive(clap::Args)]
pub struct Fields {
    #[arg(long)]
    pub(super) title: Option<String>,
    #[arg(long)]
    content_file: Option<String>,
    #[arg(long, value_delimiter = ',')]
    tag: Vec<String>,
    #[arg(long)]
    incident: Option<i64>,
}
#[derive(Subcommand)]
pub enum PostMortems {
    List {
        #[command(flatten)]
        pagination: Pagination,
        #[arg(long)]
        search: Option<String>,
        #[arg(long, value_delimiter = ',')]
        tag: Vec<String>,
    },
    Show {
        id: i64,
    },
    Create(Fields),
    Update {
        id: i64,
        #[command(flatten)]
        fields: Fields,
        #[arg(long)]
        expected_updated_at: Option<String>,
        #[arg(long)]
        unlink_incident: bool,
    },
}
impl PostMortems {
    pub fn run<const WRITE: bool>(
        &self,
        session: &mut Session,
        args: &Args,
        project: &str,
    ) -> Result {
        let mut params = vec![("projectId", project)];
        let (fields, path, mut body, method) = match self {
            Self::List {
                pagination,
                search,
                tag,
            } => {
                let page = pagination.body()?;
                let n = page["page"].to_string();
                let size = page["pageSize"].to_string();
                params.extend([("page", n.as_str()), ("pageSize", size.as_str())]);
                if let Some(q) = search {
                    params.push(("search", q))
                }
                params.extend(tag.iter().map(|t| ("tag", t.as_str())));
                return session.request("post-mortems", &params, None);
            }
            Self::Show { id } if *id > 0 => {
                return session.request(&format!("post-mortems/{id}"), &params, None);
            }
            Self::Create(fields) if WRITE => (fields, "post-mortems".into(), json!({}), "POST"),
            Self::Update {
                id,
                fields,
                expected_updated_at,
                unlink_incident,
            } if WRITE && *id > 0 => {
                if fields.incident.is_some() && *unlink_incident {
                    return Err(usage("conflicting incident options"));
                }
                if fields.content_file.is_some() && expected_updated_at.is_none() {
                    return Err(usage(
                        "--expected-updated-at is required when replacing the body",
                    ));
                }
                if fields.content_file.is_none()
                    && fields.title.is_none()
                    && fields.tag.is_empty()
                    && fields.incident.is_none()
                    && !*unlink_incident
                {
                    return Err(usage("nothing to update"));
                }
                if let Some(v) = expected_updated_at {
                    timestamp(v)?;
                }
                let path = format!("post-mortems/{id}");
                let mut b = session.request(&path, &params, None)?;
                b["expectedUpdatedAt"] = expected_updated_at
                    .as_ref()
                    .map_or_else(|| b["updatedAt"].clone(), |v| json!(v));
                select(
                    &mut b,
                    &[
                        "title",
                        "contentMd",
                        "tags",
                        "incidentId",
                        "expectedUpdatedAt",
                    ],
                );
                if *unlink_incident {
                    b["incidentId"] = Value::Null
                }
                (fields, path, b, "PUT")
            }
            _ => return Err(usage("invalid post-mortem command or id")),
        };
        if let Some(v) = &fields.title {
            body["title"] = json!(v)
        }
        if !fields.tag.is_empty() {
            body["tags"] = json!(fields.tag)
        }
        if let Some(v) = fields.incident {
            body["incidentId"] = json!(v)
        }
        if let Some(path) = &fields.content_file {
            body["contentMd"] = json!(read_file(path)?)
        }
        confirm(args, "Save this post-mortem?".into())?;
        session.method(method, &path, &params, Some(body))
    }
}
