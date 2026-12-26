//! The answers as people read them in a terminal.
mod cells;
mod detail;
mod sre;

use crate::{
    args::Command,
    commands::{
        Context, access::Tokens, dashboards, endpoints, exceptions, logs, metrics, opamp, pages,
        post_mortems, profiles, records::Sessions,
    },
};
use cells::{cell, text};
use chrono::DateTime;
use serde_json::Value;

fn rows(value: &Value) -> &[Value] {
    value.as_array().map_or(&[], Vec::as_slice)
}

struct Table(Vec<Vec<String>>);

impl Table {
    /// Takes the headers separated by `|`.
    fn new(headers: &str) -> Self {
        Self(vec![headers.split('|').map(String::from).collect()])
    }

    fn push(&mut self, row: Vec<String>) {
        self.0.push(row);
    }

    /// Adds a row for each value, with these fields of it.
    fn extend(&mut self, values: &[Value], fields: &[&str]) {
        let rows = values.iter();
        let rows = rows.map(|row| fields.iter().map(|field| cell(row, field)).collect());
        self.0.extend(rows);
    }

    fn print(self) {
        let mut widths = vec![0; self.0[0].len()];
        for row in &self.0 {
            for (width, cell) in widths.iter_mut().zip(row) {
                *width = cell.chars().count().max(*width);
            }
        }
        for row in self.0 {
            let Some((last, cells)) = row.split_last() else {
                continue;
            };
            for (cell, width) in cells.iter().zip(&widths) {
                print!("{cell:<width$}  ");
            }
            println!("{last}");
        }
    }
}

pub fn print(context: &Context, answer: &Value) {
    let (headers, fields, list) = match &context.args.command {
        Command::Version => {
            let version = text(&answer["version"]);
            return println!("{} version {version}", context.edition.binary());
        }
        Command::Projects(profiles::Projects::List) => {
            ("ID|NAME|ROLE", &["id", "name", "role"][..], answer)
        }
        Command::Profiles(profiles::Command::List) => (
            " |NAME|URL|USERNAME",
            &["current", "name", "url", "username"][..],
            &answer["data"],
        ),
        Command::Endpoints(command) => match command {
            endpoints::Command::List { .. } => (
                "ENDPOINT|COUNT|P50|P95|P99|IMPACT|LAST SEEN",
                &[
                    "endpoint",
                    "count",
                    "p50Duration",
                    "p95Duration",
                    "p99Duration",
                    "impact",
                    "lastSeen",
                ][..],
                &answer["data"],
            ),
            endpoints::Command::Requests { .. } => (
                "ID|RECORDED AT|DURATION|STATUS|TRACE ID",
                &["id", "recordedAt", "duration", "statusCode", "traceId"][..],
                &answer["data"],
            ),
            endpoints::Command::Chart { .. } => return chart(answer),
            endpoints::Command::Show { .. } => return detail::endpoint(answer),
            endpoints::Command::Slow { endpoint } => return allowance(endpoint, answer),
            endpoints::Command::MarkSlow { .. } => return other(answer),
        },
        Command::Sessions(Sessions::List(_)) => (
            "ID|STARTED AT|DURATION|APP VERSION|REPLAY|USER",
            &[
                "id",
                "startedAt",
                "duration",
                "appVersion",
                "hasRecording",
                "user",
            ][..],
            &answer["data"],
        ),
        Command::Sessions(Sessions::Show { .. }) => return detail::session(answer),
        Command::Metrics(metrics::Command::Query(_)) => return series(answer),
        Command::Exceptions(command) => match command {
            exceptions::Command::List { .. } => (
                "HASH|COUNT|LAST SEEN|FIRST SEEN|FIRST LINE",
                &[
                    "exceptionHash",
                    "count",
                    "lastSeen",
                    "firstSeen",
                    "stackTrace",
                ][..],
                &answer["data"],
            ),
            exceptions::Command::Show { .. } => return detail::issue(answer),
            exceptions::Command::Occurrence { .. } => return detail::occurrence(answer),
            exceptions::Command::Archive { hashes } => {
                return println!("archived {} exception group(s).", hashes.len());
            }
            exceptions::Command::Unarchive { hashes } => {
                return println!("unarchived {} exception group(s).", hashes.len());
            }
        },
        Command::Logs(_) => (
            "TIMESTAMP|SEVERITY|SERVICE|BODY",
            &["timestamp", "severityText", "serviceName", "body"][..],
            &answer["data"],
        ),
        Command::Pages(pages::Command::List { .. }) => (
            "ID|STATUS|URGENCY|SUBJECT|EVENTS|OPENED",
            &[
                "id",
                "status",
                "urgency",
                "subject",
                "eventCount",
                "createdAt",
            ][..],
            &answer["data"],
        ),
        Command::PostMortems(command) => match command {
            post_mortems::Command::List { .. } => (
                "ID|TITLE|TAGS|INCIDENT|UPDATED",
                &["id", "title", "tags", "incidentId", "updatedAt"][..],
                &answer["data"],
            ),
            post_mortems::Command::Create(_) => return println!("Created the post-mortem."),
            post_mortems::Command::Update { id, .. } => {
                return println!("Updated post-mortem {id}.");
            }
            post_mortems::Command::Show { .. } => return other(answer),
        },
        Command::Operation(invocation) if invocation.is_list_of("alerts") => (
            "ID|NAME|TYPE|ENABLED|SNOOZED UNTIL",
            &["id", "name", "ruleType", "enabled", "snoozedUntil"][..],
            &answer["rules"],
        ),
        Command::Operation(invocation) if invocation.is_list_of("monitors") => (
            "ID|NAME|TYPE|STATUS|INTERVAL (S)|ENABLED",
            &[
                "id",
                "name",
                "checkType",
                "currentStatus",
                "intervalSeconds",
                "enabled",
            ][..],
            &answer["checks"],
        ),
        Command::Operation(invocation) => {
            return match invocation.done() {
                Some(message) => println!("{message}"),
                None => other(answer),
            };
        }
        Command::Sre(command) => return sre::print(command, answer),
        Command::Tasks(_) => return detail::task(answer),
        Command::Traces(_) => return detail::trace(answer),
        Command::AiTraces(_) => return detail::ai_trace(answer),
        Command::Tokens(Tokens::List) => return tokens(rows(answer)),
        Command::Tokens(Tokens::Create { .. }) => {
            return println!(
                "{}\nName {}, expires {}. It is shown only once.",
                text(&answer["token"]),
                text(&answer["name"]),
                answer["expiresAt"].as_str().unwrap_or("never")
            );
        }
        Command::Setup(_) => return setup_summary(answer),
        Command::Dashboards(dashboards::Command::Import { .. }) => {
            return println!("Imported dashboards.");
        }
        Command::Dashboards(dashboards::Command::Embed { .. }) => {
            return println!(
                "{}\nExpires at {}",
                text(&answer["url"]),
                text(&answer["expiresAt"])
            );
        }
        Command::Opamp(opamp::Command::Rules(
            opamp::Rules::Create { .. } | opamp::Rules::Update { .. },
        )) => return println!("Saved the OpAMP rule."),
        _ => return other(answer),
    };
    let mut table = Table::new(headers);
    table.extend(rows(list), fields);
    table.print();
}

/// An answer without a layout of its own.
fn other(answer: &Value) {
    match answer["message"].as_str() {
        Some(message) => println!("{message}"),
        None => println!("{answer:#}"),
    }
}

/// The lines or metric series of a LogQL query, in the order that was asked for.
pub fn log_lines(command: &Command, answer: &Value) {
    if answer["data"]["resultType"] == "matrix" {
        return loki_matrix(answer);
    }
    let mut lines = vec![];
    for stream in rows(&answer["data"]["result"]) {
        let service = stream["stream"]["service_name"]
            .as_str()
            .unwrap_or_default();
        for entry in rows(&stream["values"]) {
            let Some(time) = entry[0].as_str().and_then(|time| time.parse::<i64>().ok()) else {
                continue;
            };
            let level = &entry[2]["structuredMetadata"]["detected_level"];
            let line = entry[1].as_str().unwrap_or_default();
            lines.push((time, level.as_str().unwrap_or_default(), service, line));
        }
    }
    lines.sort_by_key(|(time, ..)| *time);
    if let Command::Logs(logs::Command::Query(query)) = command
        && query.newest_first()
    {
        lines.reverse();
    }
    println!("TIMESTAMP\tLEVEL\tSERVICE\tLINE");
    for (time, level, service, line) in lines {
        let time = DateTime::from_timestamp_nanos(time).format("%Y-%m-%d %H:%M:%S%.3f");
        println!("{time}\t{level}\t{service}\t{line}");
    }
}

fn loki_matrix(answer: &Value) {
    let mut table = Table::new("LABELS|POINTS|LATEST");
    for series in rows(&answer["data"]["result"]) {
        let labels = series["metric"]
            .as_object()
            .map(|map| {
                let mut pairs: Vec<_> = map
                    .iter()
                    .map(|(k, v)| format!("{k}={}", text(v)))
                    .collect();
                pairs.sort();
                if pairs.is_empty() {
                    "{}".to_owned()
                } else {
                    format!("{{{}}}", pairs.join(", "))
                }
            })
            .unwrap_or_else(|| "{}".into());
        let values = rows(&series["values"]);
        let latest = values
            .last()
            .and_then(|pair| pair.as_array())
            .and_then(|pair| pair.get(1))
            .map_or("-".into(), text);
        table.push(vec![labels, values.len().to_string(), latest]);
    }
    table.print();
}

fn setup_summary(answer: &Value) {
    let mut table = Table::new("PROJECT|FRAMEWORK|STATUS|ENV FILE|OUTCOME");
    let mut deployments = vec![];
    for project in rows(&answer["projects"]) {
        let name = text(&project["name"]);
        let env_file = project["envFile"].as_str().unwrap_or("-");
        let outcome = project["envOutcome"].as_str().unwrap_or("-");
        table.push(vec![
            name.clone(),
            text(&project["framework"]),
            text(&project["status"]),
            env_file.into(),
            outcome.into(),
        ]);
        if let Some(platform) = project["deploymentPlatform"].as_str() {
            deployments.push((name, platform.to_owned(), text(&project["connectionUrl"])));
        }
    }
    table.print();
    if !deployments.is_empty() {
        println!("\nNext steps (deployment credentials):");
        for (name, platform, url) in deployments {
            println!("  {name} ({platform}): {url}");
        }
    }
}

fn series(answer: &Value) {
    let mut table = Table::new("METRIC|UNIT|GROUP|POINTS|LATEST");
    for metric in rows(&answer["results"]) {
        let mut push = |group: &str, points: String, latest: String| {
            let (name, unit) = (text(&metric["name"]), text(&metric["unit"]));
            table.push(vec![name, unit, group.to_owned(), points, latest]);
        };
        let groups = metric["series"].as_object();
        let mut groups: Vec<_> = groups.into_iter().flatten().collect();
        if groups.is_empty() {
            push("-", "0".into(), "-".into());
            continue;
        }
        groups.sort_by_key(|(name, _)| *name);
        for (name, points) in groups {
            let points = rows(points);
            let latest = points
                .last()
                .map_or("-".into(), |point| text(&point["value"]));
            push(name, points.len().to_string(), latest);
        }
        if metric["truncatedGroups"] == true {
            push("(more groups not shown)", "-".into(), "-".into());
        }
    }
    table.print();
}

fn chart(answer: &Value) {
    let mut table = Table::new("ENDPOINT|POINTS|MIN(ms)|MAX(ms)|LATEST(ms)");
    for name in rows(&answer["endpoints"]) {
        let points = rows(&answer["series"]).iter();
        let points: Vec<_> = points.filter(|point| point["endpoint"] == *name).collect();
        let values = || points.iter().filter_map(|point| point["value"].as_f64());
        let latest = points
            .iter()
            .max_by_key(|point| point["timestamp"].as_str());
        let mut row = vec![text(name), points.len().to_string()];
        row.extend(
            [
                values().reduce(f64::min),
                values().reduce(f64::max),
                latest.and_then(|point| point["value"].as_f64()),
            ]
            .map(|value| value.map_or("-".into(), |ms| format!("{ms:.1}"))),
        );
        table.push(row);
    }
    table.print();
}

/// The latency that is accepted of an endpoint.
fn allowance(endpoint: &str, answer: &Value) {
    println!("ENDPOINT:   {endpoint}");
    let reason = answer["reason"].as_str().unwrap_or_default();
    if answer["offsetMs"] == 0 && reason.is_empty() {
        return println!("MARKED:     no (default thresholds)");
    }
    println!("MARKED:     yes");
    println!("ALLOWANCE:  {}ms", text(&answer["offsetMs"]));
    println!("REASON:     {}", text(&answer["reason"]));
}

fn tokens(rows: &[Value]) {
    if rows.is_empty() {
        return println!("No personal access tokens.");
    }
    for row in rows {
        println!(
            "{}…\t{}\t{}\texpires {}",
            text(&row["prefix"]),
            text(&row["name"]),
            text(&row["scope"]),
            row["expiresAt"].as_str().unwrap_or("never")
        );
    }
}
