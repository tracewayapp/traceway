use super::*;
use gobind::Go;
use plan::field as text;
use std::collections::{BTreeMap, BTreeSet};

pub mod ingest;
fn array(v: &Value) -> &[Value] {
    v.as_array().map(Vec::as_slice).unwrap_or_default()
}
fn list(items: impl IntoIterator<Item = String>) -> Value {
    let values = items
        .into_iter()
        .filter(|s| !s.is_empty())
        .collect::<BTreeSet<_>>();
    if values.is_empty() {
        Value::Null
    } else {
        json!(values)
    }
}
pub fn row(r: &telemetry::Row) -> telemetry::Result<Value> {
    let s = |k: &str| r.get::<_, String>(k);
    let n = |k: &str| r.get::<_, i64>(k);
    let f = |k: &str| r.get::<_, f64>(k);
    let attrs = r
        .get::<_, crate::go_json::Column>("attributes")
        .map(|c| c.0)?;
    let mut result = json!({"id":s("id")?,"projectId":s("project_id")?,
 "recordedAt":display_date(s("recorded_at")?),"duration":n("duration")?,"statusCode":n("status_code")?,
 "model":s("model")?,"responseModel":s("response_model")?,"provider":s("provider")?,"operation":s("operation")?,
 "inputTokens":n("input_tokens")?,"outputTokens":n("output_tokens")?,"totalTokens":n("total_tokens")?,"cachedTokens":n("cached_tokens")?,"reasoningTokens":n("reasoning_tokens")?,
 "inputCost":f("input_cost")?,"outputCost":f("output_cost")?,"totalCost":f("total_cost")?,"traceName":s("trace_name")?,"userId":s("user_id")?,
 "finishReason":s("finish_reason")?,"serverName":s("server_name")?,"appVersion":s("app_version")?,"storageKey":s("storage_key")?,
 "attributes":if attrs.as_object().is_some_and(|o| !o.is_empty()) { attrs } else { Value::Null },
 "traceId":s("trace_id")?,"spanId":s("span_id")?});
    let parent = s("parent_span_id")?;
    if !parent.is_empty() {
        result["parentSpanId"] = json!(parent)
    }
    let rest = json!({"isRoot":r.get::<_,bool>("is_root")?,"conversationId":s("conversation_id")?,"toolCallCount":n("tool_call_count")?,
 "toolNames":list(s("tool_names")?.split(',').map(String::from)),"flagged":r.get::<_,bool>("flagged")?,"flaggedTerms":list(s("flagged_terms")?.split(',').map(String::from))});
    if let (Some(row), Value::Object(rest)) = (result.as_object_mut(), rest) {
        row.extend(rest)
    }
    Ok(result)
}
fn payload(v: &Value) -> Option<Value> {
    let project = Uuid::parse_str(text(v, "projectId")).ok()?;
    let id = Uuid::parse_str(text(v, "id")).ok()?;
    let data = storage::read(format!("ai-traces/{project}/{id}.json")).ok()?;
    crate::go_json::from_slice(&data).ok()
}
fn one(app: &App, p: &str, c: &Call) -> Result {
    let id = Uuid::parse_str(&gobind::unescape(&c.path[10..]))
        .map_err(|_| err(400, "Invalid traceId"))?
        .to_string();
    let db = app.store()?;
    let mut stmt = db.prepare(&format!(
        "SELECT * FROM ai_traces_v2 WHERE project_id=? AND id=? {} LIMIT 1",
        details::bounds(c).unwrap_or_default()
    ))?;
    let mut rows = stmt.query(telemetry::params![p, id])?;
    let call = row(rows.next()?.ok_or(err(404, "AI trace not found"))?)?;
    let graph = details::detail(&db, call.clone(), false, false)?;
    drop(rows);
    drop(stmt);
    drop(db);
    let mut response = json!({"spanGraphStatus":graph["spanGraphStatus"]});
    if graph["hasSpans"] == true {
        response["spans"] = graph["spans"].clone()
    }
    response["aiTrace"] = call.clone();
    if let Some(data) = payload(&call) {
        response["conversation"] = data
    }
    Ok(response)
}
fn num(v: &Value, k: &str) -> f64 {
    v[k].as_f64().unwrap_or_default()
}
fn sum(rows: &[Value], k: &str) -> f64 {
    rows.iter().map(|r| num(r, k)).sum()
}
fn percentile(rows: &[Value], k: &str, f: f64) -> f64 {
    if rows.is_empty() {
        return 0.;
    }
    let mut vals = rows.iter().map(|v| num(v, k)).collect::<Vec<_>>();
    vals.sort_unstable_by(f64::total_cmp);
    let pos = (vals.len() - 1) as f64 * f;
    vals[pos.floor() as usize] * (1. - pos.fract()) + vals[pos.ceil() as usize] * pos.fract()
}
fn stats(rows: &[Value], minutes: f64, group: bool) -> Value {
    let n = rows.len().max(1) as f64;
    let scale = if group { 1. } else { 1e6 };
    let median = percentile(rows, "duration", 0.5) / scale;
    let (avg, p95) = (
        sum(rows, "duration") / n / scale,
        percentile(rows, "duration", 0.95) / scale,
    );
    let (tokens, cost) = (sum(rows, "totalTokens"), sum(rows, "totalCost"));
    let (input, output) = (sum(rows, "inputTokens") / n, sum(rows, "outputTokens") / n);
    if group {
        return json!({"traceName":rows[0]["traceName"],"count":rows.len(),"p50Duration":median,"p95Duration":p95,"avgDuration":avg,
            "totalTokens":tokens,"totalCost":cost,"avgInputTokens":input,"avgOutputTokens":output,"lastSeen":rows.last().unwrap()["recordedAt"],
            "hasRoot":rows.iter().any(|r| r["isRoot"] == true),"hasNonRoot":rows.iter().any(|r| r["isRoot"] == false)});
    }
    let s = json!({"count":rows.len(),"avgDuration":avg,"medianDuration":median,"p95Duration":p95,"totalTokens":tokens,"totalCost":cost,
        "avgInputTokens":input,"avgOutputTokens":output,"throughput":rows.len() as f64 / minutes.max(1.)});
    s
}
fn collect(rows: &[Value], k: &str) -> Value {
    list(
        rows.iter()
            .flat_map(|x| array(&x[k]))
            .filter_map(Value::as_str)
            .map(String::from),
    )
}
fn conversation(rows: &[Value], detail: bool) -> Value {
    let user = rows
        .iter()
        .map(|x| text(x, "userId"))
        .find(|s| !s.is_empty())
        .unwrap_or_default();
    let (tokens, cost, tools) = (
        sum(rows, "totalTokens"),
        sum(rows, "totalCost"),
        sum(rows, "toolCallCount"),
    );
    let models = list(rows.iter().map(|x| text(x, "model").into()));
    let flagged = rows.iter().any(|r| r["flagged"] == true);
    let (first, last) = (&rows[0]["recordedAt"], &rows.last().unwrap()["recordedAt"]);
    if detail {
        json!({"turns":rows.len(),"totalTokens":tokens,"totalCost":cost,"toolCallCount":tools,
            "avgDuration":sum(rows, "duration") / rows.len() as f64 / 1e6,"models":models,"flagged":flagged,
            "flaggedTerms":collect(rows,"flaggedTerms"),"userId":user,"firstSeen":first,"lastSeen":last})
    } else {
        json!({"conversationId":rows[0]["conversationId"],"userId":user,"turns":rows.len(),"totalTokens":tokens,
            "totalCost":cost,"toolCallCount":tools,"toolNames":collect(rows,"toolNames"),"models":models,"flagged":flagged,
            "flaggedTerms":collect(rows,"flaggedTerms"),"firstSeen":first,"lastSeen":last})
    }
}
fn grouped(rows: Vec<Value>, k: &str) -> BTreeMap<String, Vec<Value>> {
    let mut m = BTreeMap::<String, Vec<Value>>::new();
    for row in rows {
        let name = text(&row, k);
        if !name.is_empty() {
            m.entry(name.into()).or_default().push(row)
        }
    }
    m
}
fn users(conversations: Vec<Value>) -> Vec<Value> {
    grouped(conversations,"userId").into_iter().map(|(user,rows)|{
 let n=rows.len()as f64;
 let turns=sum(&rows,"turns");
 let cost=sum(&rows,"totalCost");
 json!({"userId":user,"conversationCount":rows.len(),"totalCalls":turns,"avgTurns":turns/n,
 "minTurns":percentile(&rows,"turns",0.),"medianTurns":percentile(&rows,"turns",0.5),"avgCostPerConversation":cost/n,"totalCost":cost,
 "flaggedConversationCount":rows.iter().filter(|v|v["flagged"]==true).count(),"totalTokens":sum(&rows,"totalTokens"),
 "lastSeen":rows.iter().map(|r|text(r,"lastSeen")).max()})
 }).collect()
}
fn matches(v: &Value, q: &Value) -> bool {
    let search = text(q, "search").to_lowercase();
    let has =
        |k: &str, value: &str| value.is_empty() || array(&v[k]).iter().any(|item| item == value);
    (search.is_empty()
        || [
            "userId",
            "conversationId",
            "models",
            "toolNames",
            "flaggedTerms",
        ]
        .iter()
        .any(|k| v[k].to_string().to_lowercase().contains(&search)))
        && (text(q, "userId").is_empty() || v["userId"] == q["userId"])
        && has("models", text(q, "model"))
        && has("toolNames", text(q, "toolName"))
        && (q["flaggedOnly"] != true || v["flagged"] == true)
}
const CONVERSATIONS: gobind::Fields = &[
    ("conversationId", Go::Text),
    ("fromDate", Go::Time),
    ("toDate", Go::Time),
    ("orderBy", Go::Text),
    ("sortDirection", Go::Text),
    ("pagination", gobind::PAGE),
    ("search", Go::Text),
    ("userId", Go::Text),
    ("model", Go::Text),
    ("toolName", Go::Text),
    ("flaggedOnly", Go::Flag),
];
pub fn read(c: &Call) -> bool {
    c.method == "POST"
        && (matches!(
            c.path.as_str(),
            "ai-traces/grouped"
                | "ai-traces/trace"
                | "ai-conversations/grouped"
                | "ai-conversations/conversation"
                | "ai-users/grouped"
        ) || c
            .path
            .strip_prefix("ai-traces/")
            .is_some_and(|s| !s.is_empty() && !s.contains('/')))
}
pub fn handle(app: &App, c: &Call, p: &str) -> Result {
    let path = c.path.as_str();
    if path.starts_with("ai-traces/") && !matches!(path, "ai-traces/trace" | "ai-traces/grouped") {
        return one(app, p, c);
    }
    let name = &gobind::unescape(get(&c.query, "traceName"));
    if path == "ai-traces/trace" && name.is_empty() {
        return Err(err(400, "traceName is required"));
    }
    let (kind, fields) = match path {
        "ai-traces/trace" => ("AiTraceInstancesRequest", details::INSTANCES),
        "ai-traces/grouped" => ("AiTraceSearchRequest", &groups::SEARCH[..7]),
        "ai-conversations/conversation" => ("AiConversationDetailRequest", &CONVERSATIONS[..3]),
        "ai-users/grouped" => ("AiUserSearchRequest", &groups::SEARCH[..6]),
        _ => ("AiConversationSearchRequest", &CONVERSATIONS[1..]),
    };
    let req = gobind::bind(&c.body, kind, fields)?;
    let q: details::Search = serde_json::from_value(req.clone()).map_err(|_| invalid())?;
    let (from, to) = q.times()?;
    let minutes = (to - from).num_seconds() as f64 / 60.;
    let conversation_id = text(&req, "conversationId");
    let mut args = vec![p.to_string(), stamp(from), stamp(to)];
    let mut sql = String::from(
        "SELECT * FROM ai_traces_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ?",
    );
    if path == "ai-traces/trace" {
        sql.push_str(" AND trace_name=?");
        args.push(name.into());
    } else if path == "ai-conversations/conversation" {
        if conversation_id.is_empty() {
            return Err(err(400, "conversationId is required"));
        }
        sql.push_str(" AND conversation_id=?");
        args.push(conversation_id.into());
    }
    sql.push_str(" ORDER BY recorded_at,id");
    let mut rows = app
        .store()?
        .prepare(&sql)?
        .query_map(telemetry::params_from_iter(args.iter()), row)?
        .collect::<telemetry::Result<Vec<_>>>()?;
    if path == "ai-conversations/conversation" {
        if rows.is_empty() {
            return Err(err(404, "Conversation not found"));
        }
        let stats = conversation(&rows, true);
        for (i, turn) in rows.iter_mut().enumerate() {
            let data = if i < 200 {
                payload(turn).unwrap_or_default()
            } else {
                Value::Null
            };
            turn["input"] = json!(text(&data, "input"));
            turn["output"] = json!(text(&data, "output"));
        }
        return Ok(json!({"data":rows,"stats":stats}));
    }
    let mut result = json!({});
    let offset = q.pagination.offset()?;
    let fallback = match path {
        "ai-traces/trace" => {
            result["stats"] = stats(&rows, minutes, false);
            "recordedAt"
        }
        "ai-traces/grouped" => {
            rows = grouped(rows, "traceName")
                .into_values()
                .map(|v| stats(&v, minutes, true))
                .filter(|v| {
                    q.matching(v, &["traceName"])
                        && match text(&req, "rootFilter") {
                            "root" => v["hasRoot"] == true,
                            "non_root" => v["hasNonRoot"] == true,
                            _ => true,
                        }
                })
                .collect();
            "count"
        }
        _ => {
            rows = grouped(rows, "conversationId")
                .into_values()
                .map(|v| conversation(&v, false))
                .collect();
            if path == "ai-users/grouped" {
                rows = users(rows);
                rows.retain(|v| q.matching(v, &["userId"]));
            } else {
                result["thresholds"] = json!({"p95Cost":percentile(&rows,"totalCost",0.95),"p95Turns":percentile(&rows,"turns",0.95)});
                let models = collect(&rows, "models");
                let models = if models.is_null() {
                    go_list(vec![])
                } else {
                    models
                };
                result["facets"] = json!({"models":models,"tools":collect(&rows,"toolNames")});
                rows.retain(|v| matches(v, &req))
            }
            "lastSeen"
        }
    };
    let key = q
        .order_by
        .split('_')
        .enumerate()
        .fold(String::new(), |mut s, (i, part)| {
            let mut chars = part.chars();
            if let Some(ch) = chars.next() {
                s.push(if i > 0 { ch.to_ascii_uppercase() } else { ch });
                s.extend(chars)
            }
            s
        });
    let field = if rows.first().and_then(|v| v.get(&key)).is_some() {
        &key
    } else {
        fallback
    };
    rows.sort_by(|x, y| {
        let ord = if x[field].is_number() {
            num(x, field).total_cmp(&num(y, field))
        } else {
            text(x, field).cmp(text(y, field))
        };
        if q.sort_direction.eq_ignore_ascii_case("asc") {
            ord
        } else {
            ord.reverse()
        }
    });
    result["pagination"] = q.pagination.response(rows.len());
    // Go's grouped trace list, and every list read from ClickHouse, is a nil slice when nothing
    // is left past the offset.
    let past_end = offset > rows.len() || rows.is_empty();
    let page_empty = offset >= rows.len();
    result["data"] =
        if (path == "ai-traces/grouped" && past_end) || (cfg!(feature = "pgch") && page_empty) {
            Value::Null
        } else {
            json!(
                rows.into_iter()
                    .skip(offset)
                    .take(q.pagination.page_size)
                    .collect::<Vec<_>>()
            )
        };
    crate::go_json::order(
        &mut result,
        &["data", "stats", "pagination", "thresholds", "facets"],
    );
    Ok(result)
}
