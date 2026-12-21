mod detail;
use super::*;

fn first(s: &str) -> &str {
    s.split(['\n', '\r']).next().unwrap_or_default()
}

fn duration(ns: i64) -> String {
    if ns == 0 {
        return "0".into();
    }
    let mut out = if ns < 0 {
        "-".to_owned()
    } else {
        String::new()
    };
    let t = ns.unsigned_abs();
    let (n, digits, unit) = match t {
        0..1000 => (t, 0, "ns"),
        1000..1_000_000 => (t, 3, "µs"),
        1_000_000..1_000_000_000 => (t, 6, "ms"),
        _ => {
            let minutes = t / 60_000_000_000;
            if minutes >= 60 {
                out.push_str(&format!("{}h", minutes / 60))
            }
            if minutes > 0 {
                out.push_str(&format!("{}m", minutes % 60))
            }
            (t % 60_000_000_000, 9, "s")
        }
    };
    let divisor = 10u64.pow(digits);
    out.push_str(&(n / divisor).to_string());
    if !n.is_multiple_of(divisor) {
        let places = digits as usize;
        out.push_str(format!(".{:0places$}", n % divisor).trim_end_matches('0'));
    }
    out.push_str(unit);
    out
}

fn text(v: &Value) -> String {
    match v {
        Value::String(s) if !s.is_empty() => s.clone(),
        Value::Null | Value::String(_) => "-".into(),
        Value::Array(values) => format!(
            "[{}]",
            values.iter().map(text).collect::<Vec<_>>().join(" ")
        ),
        Value::Number(n) if n.is_f64() => n.as_f64().unwrap().to_string(),
        _ => v.to_string(),
    }
}

// fmt's %v of a value Go decoded into `any`.
fn go_text(v: &Value) -> String {
    match v {
        Value::String(s) => s.clone(),
        Value::Null => "<nil>".into(),
        Value::Number(n) if n.is_f64() => {
            let f = n.as_f64().unwrap_or_default();
            let e = f.abs().log10().floor();
            if f != 0. && (e < -4. || e >= 21.) {
                super::goyaml::go_float_text(f)
            } else {
                f.to_string()
            }
        }
        _ => v.to_string(),
    }
}

fn log_body(row: &Value) -> String {
    let body = row["body"].as_str().unwrap_or_default();
    if !body.trim().is_empty() {
        return first(body).into();
    }
    let attrs = &row["logAttributes"];
    let mut words = vec![];
    if let Some(name) = attrs["event.name"].as_str().filter(|s| !s.is_empty()) {
        words.push(format!("[{name}]"));
    }
    let mut fields = attrs.as_object().into_iter().flatten().collect::<Vec<_>>();
    fields.sort_by_key(|(k, _)| *k);
    for (key, value) in fields {
        if key != "event.name" {
            words.push(format!(
                "{key}={}",
                first(value.as_str().unwrap_or_default())
            ))
        }
    }
    let s = words.join(" ");
    if s.is_empty() {
        "-".into()
    } else if s.chars().count() > 160 {
        s.chars().take(159).chain(['…']).collect()
    } else {
        s
    }
}

fn cell(row: &Value, key: &str) -> String {
    let v = &row[key];
    match key {
        "body" => log_body(row),
        "stackTrace" => first(v.as_str().unwrap_or_default()).into(),
        "timestamp" | "firstSeen" | "lastSeen" | "startDate" | "date" => {
            let time = if key == "startDate" {
                &row["startedAt"]
            } else if key == "date" {
                &row["recordedAt"]
            } else {
                v
            };
            chrono::DateTime::parse_from_rfc3339(time.as_str().unwrap_or_default())
                .map(|t| t.format("%Y-%m-%d %H:%M:%S").to_string())
                .unwrap_or_default()
        }
        "duration" | "p50Duration" | "p95Duration" | "p99Duration" => {
            duration(v.as_i64().unwrap_or(0))
        }
        "impact" => format!("{:.2}", v.as_f64().unwrap_or(0.)),
        "current" => if v == true { "*" } else { " " }.into(),
        "hasRecording" => if v == true { "yes" } else { "-" }.into(),
        "user" => ["userId", "user.id", "email", "user.email"]
            .into_iter()
            .find_map(|k| row["attributes"][k].as_str().filter(|s| !s.is_empty()))
            .unwrap_or("-")
            .into(),
        "startedAt" => chrono::DateTime::parse_from_rfc3339(v.as_str().unwrap_or_default())
            .map(|t| {
                t.to_utc()
                    .to_rfc3339_opts(chrono::SecondsFormat::Secs, true)
            })
            .unwrap_or_default(),
        _ => text(v),
    }
}

pub(super) struct Table(Vec<Vec<String>>);
impl Table {
    pub(super) fn new(headers: &str) -> Self {
        Self(vec![headers.split('|').map(String::from).collect()])
    }
    pub(super) fn push(&mut self, row: Vec<String>) {
        self.0.push(row)
    }
    pub(super) fn print(self) {
        let mut widths = vec![0; self.0[0].len()];
        for row in &self.0 {
            for (width, cell) in widths.iter_mut().zip(row) {
                *width = (*width).max(cell.chars().count() + 2);
            }
        }
        for row in self.0 {
            let mut line = String::new();
            for (i, c) in row.iter().enumerate() {
                if i + 1 == row.len() {
                    line.push_str(c)
                } else {
                    line.push_str(&format!("{c:<w$}", w = widths[i]))
                }
            }
            println!("{line}");
        }
    }
}

fn metrics(v: &Value) {
    let mut table = Table::new("METRIC|UNIT|GROUP|POINTS|LATEST");
    for series in v["results"].as_array().into_iter().flatten() {
        let mut push = |group: String, count: String, last: String| {
            table.0.push(vec![
                text(&series["name"]),
                text(&series["unit"]),
                group,
                count,
                last,
            ])
        };
        let mut groups = series["series"]
            .as_object()
            .into_iter()
            .flatten()
            .collect::<Vec<_>>();
        if groups.is_empty() {
            push("-".into(), "0".into(), "-".into());
            continue;
        }
        groups.sort_by_key(|(k, _)| *k);
        for (name, pts) in groups {
            let pts = pts.as_array().map(Vec::as_slice).unwrap_or_default();
            push(
                name.clone(),
                pts.len().to_string(),
                pts.last()
                    .map(|p| text(&p["value"]))
                    .unwrap_or_else(|| "-".into()),
            )
        }
        if series["truncatedGroups"] == true {
            push("(more groups not shown)".into(), "-".into(), "-".into())
        }
    }
    table.print();
}

fn chart(v: &Value) {
    let mut table = Table::new("ENDPOINT|POINTS|MIN(ms)|MAX(ms)|LATEST(ms)");
    for name in v["endpoints"].as_array().into_iter().flatten() {
        let points = v["series"]
            .as_array()
            .into_iter()
            .flatten()
            .filter(|p| p["endpoint"] == *name);
        let mut row = vec![text(name), points.clone().count().to_string()];
        let values = points.clone().filter_map(|p| p["value"].as_f64());
        let latest = points
            .max_by_key(|p| p["timestamp"].as_str())
            .and_then(|p| p["value"].as_f64());
        for n in [
            values.clone().reduce(f64::min),
            values.reduce(f64::max),
            latest,
        ] {
            row.push(n.map(|n| format!("{n:.1}")).unwrap_or_else(|| "-".into()));
        }
        table.0.push(row)
    }
    table.print();
}

pub(super) fn print<const WRITE: bool>(cmd: &Cmd, result: &Value) {
    let (wrapper, headers, keys) = match cmd {
        Cmd::Version => {
            return println!(
                "{} version {}",
                if WRITE { "traceway-write" } else { "traceway" },
                text(&result["version"])
            );
        }
        Cmd::Projects {
            action: Choose::List,
        } => ("data", "ID|NAME|ROLE", "id name role"),
        Cmd::Profiles {
            action: Choose::List,
        } => ("data", " |NAME|URL|USERNAME", "current name url username"),
        Cmd::Endpoints {
            action: EndpointCmd::List { .. },
        } => (
            "data",
            "ENDPOINT|COUNT|P50|P95|P99|IMPACT|LAST SEEN",
            "endpoint count p50Duration p95Duration p99Duration impact lastSeen",
        ),
        Cmd::Endpoints {
            action: EndpointCmd::Requests { .. },
        } => (
            "data",
            "ID|RECORDED AT|DURATION|STATUS|TRACE ID",
            "id recordedAt duration statusCode traceId",
        ),
        Cmd::Endpoints {
            action: EndpointCmd::Chart { .. },
        } => return chart(result),
        Cmd::Sessions {
            action: SessionCmd::List(_),
        } => (
            "data",
            "ID|STARTED AT|DURATION|APP VERSION|REPLAY|USER",
            "id startedAt duration appVersion hasRecording user",
        ),
        Cmd::Metrics {
            action: MetricCmd::Query(_),
        } => return metrics(result),
        Cmd::Exceptions {
            action: ExceptionCmd::List { .. },
        } => (
            "data",
            "HASH|COUNT|LAST SEEN|FIRST SEEN|FIRST LINE",
            "exceptionHash count lastSeen firstSeen stackTrace",
        ),
        Cmd::Logs { .. } => (
            "data",
            "TIMESTAMP|SEVERITY|SERVICE|BODY",
            "timestamp severityText serviceName body",
        ),
        Cmd::Pages {
            action: PageCmd::List { .. },
        } => (
            "data",
            "ID|STATUS|URGENCY|SUBJECT|EVENTS|OPENED",
            "id status urgency subject eventCount createdAt",
        ),
        Cmd::PostMortems {
            action: documents::PostMortems::List { .. },
        } => (
            "data",
            "ID|TITLE|TAGS|INCIDENT|UPDATED",
            "id title tags incidentId updatedAt",
        ),
        Cmd::Operation(op) if op.is_list("alerts") => (
            "rules",
            "ID|NAME|TYPE|ENABLED|SNOOZED UNTIL",
            "id name ruleType enabled snoozedUntil",
        ),
        Cmd::Operation(op) if op.is_list("monitors") => (
            "checks",
            "ID|NAME|TYPE|STATUS|INTERVAL (S)|ENABLED",
            "id name checkType currentStatus intervalSeconds enabled",
        ),
        Cmd::Endpoints {
            action: EndpointCmd::Show { .. },
        } => return detail::run(result, false),
        Cmd::Endpoints {
            action: EndpointCmd::Slow { endpoint },
        } => {
            println!("ENDPOINT:   {endpoint}");
            if result["offsetMs"] == 0 && result["reason"].as_str().unwrap_or_default().is_empty() {
                return println!("MARKED:     no (default thresholds)");
            }
            return println!(
                "MARKED:     yes\nALLOWANCE:  {}ms\nREASON:     {}",
                text(&result["offsetMs"]),
                text(&result["reason"])
            );
        }
        Cmd::Sre { action } => return action.print(result),
        Cmd::Tasks { .. } => return detail::run(result, true),
        Cmd::Traces { .. } => return detail::trace(result),
        Cmd::AiTraces { .. } => return detail::ai(result),
        Cmd::Sessions {
            action: SessionCmd::Show { .. },
        } => return detail::session(result),
        Cmd::Exceptions {
            action: ExceptionCmd::Show { .. },
        } => return detail::issue(result),
        Cmd::Exceptions {
            action: ExceptionCmd::Occurrence { .. },
        } => return detail::occurrence(result),
        Cmd::Tokens {
            action: TokenCmd::List,
        } => {
            let rows = result.as_array().map(Vec::as_slice).unwrap_or_default();
            if rows.is_empty() {
                return println!("No personal access tokens.");
            }
            for row in rows {
                println!(
                    "{}…\t{}\t{}\texpires {}",
                    cell(row, "prefix"),
                    cell(row, "name"),
                    cell(row, "scope"),
                    row["expiresAt"].as_str().unwrap_or("never")
                );
            }
            return;
        }
        Cmd::Tokens {
            action: TokenCmd::Create { .. },
        } => {
            return println!(
                "{}\nName {}, expires {}. It is shown only once.",
                go_text(&result["token"]),
                go_text(&result["name"]),
                result["expiresAt"].as_str().unwrap_or("never")
            );
        }
        Cmd::Operation(op) if op.table_message().is_some() => {
            return println!("{}", op.table_message().unwrap_or_default());
        }
        Cmd::PostMortems {
            action: documents::PostMortems::Create(_),
        } => return println!("Created the post-mortem."),
        Cmd::PostMortems {
            action: documents::PostMortems::Update { id, .. },
        } => {
            return println!(
                "Updated post-mortem {}.",
                id.trim().parse::<i64>().unwrap_or_default()
            );
        }
        Cmd::Dashboards {
            action: documents::Dashboards::Import { .. },
        } => return println!("Imported dashboards."),
        Cmd::Dashboards {
            action: documents::Dashboards::Embed { .. },
        } => {
            return println!(
                "{}\nExpires at {}",
                go_text(&result["url"]),
                go_text(&result["expiresAt"])
            );
        }
        Cmd::Opamp {
            action:
                sdk::Command::Rules {
                    action: sdk::Rules::Create { .. } | sdk::Rules::Update { .. },
                },
        } => return println!("Saved the OpAMP rule."),
        Cmd::Exceptions {
            action: ExceptionCmd::Archive { hashes } | ExceptionCmd::Unarchive { hashes },
        } => {
            let verb = if matches!(
                cmd,
                Cmd::Exceptions {
                    action: ExceptionCmd::Archive { .. }
                }
            ) {
                "archive"
            } else {
                "unarchive"
            };
            return println!("{verb}d {} exception group(s).", hashes.len());
        }
        _ => {
            if let Some(message) = result["message"].as_str() {
                println!("{message}")
            } else {
                println!("{}", serde_json::to_string_pretty(result).unwrap())
            }
            return;
        }
    };
    let rows = if result.is_array() {
        result
    } else {
        &result[wrapper]
    };
    let mut table = Table::new(headers);
    for row in rows.as_array().into_iter().flatten() {
        table.0.push(
            keys.split_ascii_whitespace()
                .map(|k| cell(row, k))
                .collect(),
        )
    }
    table.print()
}
