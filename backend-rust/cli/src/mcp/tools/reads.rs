//! The tools that only look.
use super::{
    Answer, Scoped,
    arguments::{Arguments, camel_case},
};
use crate::{
    answers,
    commands::{exceptions::column, records},
    error::{Result, usage},
};
use serde_json::{Value, json};

pub fn run(name: &str, arguments: &Arguments, project: &mut Scoped) -> Answer {
    let answer = match name {
        "list_checks" => project.get("synthetics/checks", &[])?,
        "get_check" => numbered(project, "synthetics/checks", arguments)?,
        "list_notification_rules" => project.get("notification-rules", &[])?,
        "list_dashboards" => project.get("dashboards", &[])?,
        "export_dashboard" => {
            let id = arguments.id("id")?;
            project.get(&format!("dashboards/{id}/export"), &[])?
        }
        "list_sdk_config_rules" => project.get("sdk-config/rules", &[])?,
        "preview_sdk_config" => project.post("sdk-config/preview", arguments.body().into())?,
        "list_pages" => {
            let status = match arguments.text("status") {
                "" => "active",
                status => status,
            };
            let body = json!({"status": status, "pagination": arguments.pagination()?});
            project.post("pages", body)?
        }
        "get_page" => numbered(project, "pages", arguments)?,
        "list_post_mortems" => post_mortems(arguments, project)?,
        "get_post_mortem" => numbered(project, "post-mortems", arguments)?,
        "list_endpoints" => {
            let mut page = project.post("endpoints/grouped", arguments.listing()?)?;
            answers::endpoints(&mut page);
            page
        }
        "list_endpoint_requests" => {
            let endpoint = arguments.needed("endpoint")?;
            records::requests(project, endpoint, arguments.listing()?)?
        }
        "endpoints_chart" => project.post("endpoints/chart", arguments.listing()?)?,
        "get_slow_endpoint_config" => {
            let endpoint = arguments.needed("endpoint")?;
            project.get("endpoints/slow", &[("endpoint", endpoint)])?
        }
        "get_endpoint_request" => recorded(project, "endpoints", arguments)?,
        "get_task" => recorded(project, "tasks", arguments)?,
        "get_ai_trace" => {
            let mut answer = recorded(project, "ai-traces", arguments)?;
            answers::ai_trace(&mut answer);
            answer
        }
        "list_sessions" => project.post("sessions", arguments.listing()?)?,
        "get_session" => session(arguments, project)?,
        "list_exceptions" => {
            let mut body = arguments.listing()?;
            let order = match arguments.text("order_by") {
                "" => "last_seen",
                asked => {
                    column(asked).ok_or_else(|| usage(format!("invalid order_by {asked:?}")))?
                }
            };
            body["orderBy"] = json!(order);
            project.post("exception-stack-traces", body)?
        }
        "get_exception" => exception(arguments, project)?,
        "get_exception_occurrence" => {
            let mut answer = recorded(project, "exception-stack-traces/by-id", arguments)?;
            answers::occurrence(&mut answer["exception"]);
            answer
        }
        "query_logs" => {
            let mut page = project.post("logs", arguments.listing()?)?;
            answers::logs(&mut page);
            page
        }
        "query_metrics" => project.post("metrics/query", metrics(arguments)?)?,
        "discover_metrics" => discover(arguments, project)?,
        _ => return Ok(None),
    };
    Ok(Some(answer))
}

fn numbered(project: &mut Scoped, resource: &str, arguments: &Arguments) -> Result {
    let id = arguments.id("id")?;
    project.get(&format!("{resource}/{id}"), &[])
}

/// The body that names the time of a record, by which it is found.
pub fn recorded_at(arguments: &Arguments) -> Result {
    let text = arguments.needed("recorded_at")?;
    arguments.time("recorded_at")?;
    Ok(json!({"recordedAt": text}))
}

fn recorded(project: &mut Scoped, resource: &str, arguments: &Arguments) -> Result {
    let id = arguments.record_id()?;
    project.post(&format!("{resource}/{id}"), recorded_at(arguments)?)
}

fn session(arguments: &Arguments, project: &mut Scoped) -> Result {
    let id = arguments.record_id()?;
    let start = match arguments.text("started_at").trim() {
        "" => records::session_start(project, id)?.ok_or_else(|| {
            usage(format!(
                "no session {id} started in the last 30 days: pass started_at for an older session, or check project_id"
            ))
        })?,
        start => {
            arguments.time("started_at")?;
            json!(start)
        }
    };
    project.post(&format!("sessions/{id}"), json!({"startedAt": start}))
}

fn exception(arguments: &Arguments, project: &mut Scoped) -> Result {
    let hash = arguments.text("hash");
    if hash.len() != 16 || !hash.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')) {
        return Err(usage(format!("invalid exception hash {hash:?}")));
    }
    let body = json!({"pagination": arguments.pagination()?});
    let mut answer = project.post(&format!("exception-stack-traces/{hash}"), body)?;
    answers::exception(&mut answer);
    Ok(answer)
}

fn post_mortems(arguments: &Arguments, project: &mut Scoped) -> Result {
    let (page, size) = arguments.page()?;
    let (page, size) = (page.to_string(), size.to_string());
    let mut query = vec![("page", page.as_str()), ("pageSize", &size)];
    query.push(("search", arguments.text("search")));
    let tags = arguments.all()["tags"].as_array().into_iter().flatten();
    query.extend(tags.filter_map(Value::as_str).map(|tag| ("tag", tag)));
    project.get("post-mortems", &query)
}

fn metrics(arguments: &Arguments) -> Result {
    let (from, to) = arguments.range()?;
    if arguments.number("interval_minutes").is_some_and(|n| n < 0) {
        return Err(usage("interval_minutes must be 0 or greater"));
    }
    let queries = arguments.all()["queries"].as_array();
    let queries = queries.ok_or_else(|| usage("queries is required"))?;
    if queries.is_empty() {
        return Err(usage("queries must not be empty"));
    }
    let queries = queries.iter().map(|query| {
        match query["promql"]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            Some(promql) => {
                json!({"type": "promql", "query": promql, "tagFilters": query["tag_filters"]})
            }
            None => camel_case(query).into(),
        }
    });
    let queries = queries.collect::<Vec<Value>>();
    let mut body = arguments.body();
    body.insert("from".into(), from.into());
    body.insert("to".into(), to.into());
    body.insert("queries".into(), queries.into());
    Ok(body.into())
}

/// Lists the metrics, or the values of a tag of one of them.
fn discover(arguments: &Arguments, project: &mut Scoped) -> Result {
    let (from, to) = arguments.range()?;
    let mut query = vec![("from", from.as_str()), ("to", &to)];
    let path = match (arguments.text("name"), arguments.text("key")) {
        ("", "") => "metrics/discover",
        ("", _) | (_, "") => {
            return Err(usage("supply both name and key for tag-value discovery"));
        }
        (name, key) => {
            query.extend([("name", name), ("key", key)]);
            "metrics/discover/tags"
        }
    };
    project.get(path, &query)
}
