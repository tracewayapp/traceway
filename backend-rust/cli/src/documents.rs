use super::*;
use clap::Subcommand;
use operations::read_file;

#[derive(Subcommand)]
pub enum Dashboards {
    List,
    Library,
    Export {
        id: String,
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
        id: String,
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
pub(super) struct Embed {
    pub timeframe: String,
    pub theme: String,
    pub tags: serde_json::Map<String, Value>,
    pub from: Option<chrono::DateTime<Utc>>,
    pub to: Option<chrono::DateTime<Utc>>,
    pub expires_at: Option<chrono::DateTime<Utc>>,
    pub days: i64,
}
impl Embed {
    pub fn check(&self) -> Result {
        let fixed = self.from.is_some() || self.to.is_some();
        let shape = |t: &str| {
            let t = t.strip_prefix("last").unwrap_or(t);
            t.len() >= 2
                && t.ends_with(['m', 'h', 'd'])
                && t.as_bytes()[0] != b'0'
                && t[..t.len() - 1].bytes().all(|b| b.is_ascii_digit())
        };
        let problem = if !self.timeframe.is_empty() && fixed {
            "use a relative timeframe or an explicit from and to range, not both"
        } else if !self.timeframe.is_empty() && !shape(&self.timeframe) {
            "timeframe must be a positive whole number followed by m, h or d, such as 30m, 42h or 7d"
        } else if self.from.is_some() != self.to.is_some() {
            "a fixed range needs both from and to"
        } else if fixed && self.to < self.from {
            "to must not be before from"
        } else if self.days != 0 && self.expires_at.is_some() {
            "use an expiry in days or an expiry timestamp, not both"
        } else if !(0..=90).contains(&self.days) {
            "the expiry must be between 1 and 90 days"
        } else if !matches!(self.theme.as_str(), "" | "light" | "dark") {
            "theme must be light or dark"
        } else if self.tags.len() > 20 {
            "at most 20 tag filters can be applied"
        } else if self
            .tags
            .iter()
            .any(|(k, v)| k.trim().is_empty() || v.as_str().is_some_and(str::is_empty))
        {
            "a tag filter needs a non-empty tag and value"
        } else if self.tags.contains_key("__name__") {
            "__name__ cannot be a tag filter"
        } else {
            ""
        };
        if !problem.is_empty() {
            return Err(usage(problem));
        }
        let mut body = json!({});
        if let (Some(a), Some(b)) = (self.from, self.to) {
            let stamp =
                |t: chrono::DateTime<Utc>| t.to_rfc3339_opts(chrono::SecondsFormat::AutoSi, true);
            body["from"] = json!(stamp(a));
            body["to"] = json!(stamp(b));
        }
        if !self.tags.is_empty() {
            body["tagFilters"] = Value::Object(self.tags.clone());
        }
        if self.days != 0 {
            body["expiresInDays"] = json!(self.days);
        }
        if let Some(t) = self.expires_at {
            body["expiresAt"] = json!(t.to_rfc3339_opts(chrono::SecondsFormat::Secs, true));
        }
        Ok(body)
    }
    pub fn query(&self) -> Vec<(&'static str, &str)> {
        let mut q = vec![];
        if !self.theme.is_empty() {
            q.push(("theme", self.theme.as_str()))
        }
        if !self.timeframe.is_empty() {
            q.push(("timeframe", self.timeframe.as_str()))
        }
        q
    }
    pub fn validity(&self) -> String {
        match (self.days, self.expires_at) {
            (1, _) => "for 1 day".to_owned(),
            (d, _) if d > 1 => format!("for {d} days"),
            (_, Some(t)) => format!(
                "until {}",
                t.to_rfc3339_opts(chrono::SecondsFormat::Secs, true)
            ),
            _ => "for five minutes".to_owned(),
        }
    }
}
pub fn validate(path: &str, mode: &str) -> Result<(Value, String)> {
    let body = read_file(path)?;
    let data = gojson::document(body.as_bytes()).map_err(usage)?;
    let raw = body.trim_matches([' ', '\t', '\n', '\r']).to_owned();
    if !matches!(mode, "create" | "upsert") {
        return Err(usage("mode must be create or upsert"));
    }
    if !data.is_object() {
        return Err(usage("dashboard data must be a JSON object"));
    }
    if raw.len() > 5 << 20 {
        return Err(usage("dashboard data exceeds 5 MiB"));
    }
    validate_import(&data, mode)?;
    Ok((data, raw))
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
            Self::Export { id } => {
                let id = int_arg(id, "dashboard id")?;
                session.request(&format!("dashboards/{id}/export"), &params, None)
            }
            Self::Import { file, mode } if WRITE => {
                let (data, raw) = validate(file, mode)?;
                let mut summary = "Import dashboards into the selected project's organization and apply them to this project.".to_owned();
                if mode == "upsert" {
                    summary += " Matching names (case-insensitive) replace the entire dashboard in EVERY project using it; there is no concurrent-edit check.";
                }
                confirm(args, &[summary, raw])?;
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
            } if WRITE => {
                let id = int_arg(id, "dashboard id")?;
                if expires_in_days.is_some_and(|d| d < 1) {
                    return Err(usage("--expires-in-days must be between 1 and 90"));
                }
                let mut stamps = vec![];
                for (flag, value) in [("from", from), ("to", to), ("expires-at", expires_at)] {
                    let parsed = match value.as_deref().filter(|v| !v.is_empty()) {
                        None => None,
                        Some(v) => Some(go_time(v).ok_or_else(|| {
                            usage(format!(
                                "--{flag} must be an RFC 3339 timestamp such as 2026-06-23T14:30:00Z"
                            ))
                        })?),
                    };
                    stamps.push(parsed);
                }
                let mut tags = serde_json::Map::new();
                for pair in tag {
                    let (key, value) = pair
                        .split_once('=')
                        .ok_or_else(|| usage(format!("--tag {} must be key=value", quote(pair))))?;
                    tags.insert(key.into(), json!(value));
                }
                let embed = Embed {
                    timeframe: timeframe.clone().unwrap_or_default(),
                    theme: theme.clone().unwrap_or_default(),
                    tags,
                    from: stamps[0],
                    to: stamps[1],
                    expires_at: stamps[2],
                    days: expires_in_days.unwrap_or_default(),
                };
                let body = embed.check()?;
                params.extend(embed.query());
                let validity = embed.validity();
                confirm(
                    args,
                    &[format!(
                        "About to issue a read-only link to dashboard {id} of the selected project, valid {validity}. Anyone holding it can view the dashboard without a Traceway account, and it cannot be revoked on its own."
                    )],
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
    #[arg(long, value_parser = csv_flag)]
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
        #[arg(long, value_parser = csv_flag)]
        tag: Vec<String>,
    },
    Show {
        id: String,
    },
    Create(Fields),
    Update {
        id: String,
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
        match self {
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
                let tag = csv_values(tag);
                params.extend(tag.iter().map(|t| ("tag", t.as_str())));
                session.request("post-mortems", &params, None)
            }
            Self::Show { id } => {
                let id = int_arg(id, "post-mortem id")?;
                session.request(&format!("post-mortems/{id}"), &params, None)
            }
            Self::Create(fields) if WRITE => {
                let title = fields.title.clone().unwrap_or_default();
                let mut body = json!({"title":title});
                let tags = csv_values(&fields.tag);
                if !tags.is_empty() {
                    body["tags"] = json!(tags)
                }
                if let Some(v) = fields.incident {
                    body["incidentId"] = json!(v)
                }
                if let Some(path) = &fields.content_file {
                    body["contentMd"] = json!(content(path)?)
                }
                confirm(
                    args,
                    &[format!("About to create post-mortem {}.", quote(&title))],
                )?;
                session.method("POST", "post-mortems", &params, Some(body))
            }
            Self::Update {
                id,
                fields,
                expected_updated_at,
                unlink_incident,
            } if WRITE => {
                let id = int_arg(id, "post-mortem id")?;
                let binary = "traceway-write";
                let text = fields.content_file.as_deref().map(content).transpose()?;
                let incident = fields.incident.filter(|n| *n > 0);
                let expected = expected_updated_at.as_deref().unwrap_or_default();
                if incident.is_some() && *unlink_incident {
                    return Err(bare(
                        2,
                        "usage_error",
                        "pass --incident or --unlink-incident, not both",
                    ));
                }
                if text.is_some() && expected.is_empty() {
                    return Err(usage_hint(
                        "--content-file replaces the whole body, so --expected-updated-at is required",
                        format!(
                            "pass the updatedAt from the '{binary} post-mortems show <id>' your revision is based on"
                        ),
                    ));
                }
                if fields.title.is_none()
                    && text.is_none()
                    && fields.tag.is_empty()
                    && incident.is_none()
                    && !*unlink_incident
                {
                    return Err(usage_hint(
                        "nothing to update",
                        format!(
                            "{binary} post-mortems update <id> --title <title> | --content-file <file> --expected-updated-at <t> | --tag <tag> | --incident <id> | --unlink-incident"
                        ),
                    ));
                }
                confirm(args, &[format!("About to update post-mortem {id}.")])?;
                let path = format!("post-mortems/{id}");
                let mut b = session.request(&path, &params, None)?;
                post_mortem(&b)?;
                b["expectedUpdatedAt"] = if expected.is_empty() {
                    b["updatedAt"].clone()
                } else {
                    json!(expected)
                };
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
                if let Some(v) = &fields.title {
                    b["title"] = json!(v)
                }
                if !fields.tag.is_empty() {
                    b["tags"] = json!(csv_values(&fields.tag))
                }
                if let Some(v) = incident {
                    b["incidentId"] = json!(v)
                }
                if let Some(v) = text {
                    b["contentMd"] = json!(v)
                }
                session.method("PUT", &path, &params, Some(b))
            }
            _ => Err(usage("invalid post-mortem command or id")),
        }
    }
}
fn content(path: &str) -> Result<String> {
    read_file(path).map_err(|e| {
        bare(
            2,
            "usage_error",
            format!("reading --content-file: {}", e.message),
        )
    })
}
