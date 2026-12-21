use super::*;
use gobind::Go;
use plan::field as text;
use std::collections::{BTreeMap, BTreeSet, HashMap};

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
fn split(names: String) -> Value {
    let names = names
        .split(',')
        .filter(|s| !s.is_empty())
        .collect::<Vec<_>>();
    if names.is_empty() {
        Value::Null
    } else {
        json!(names)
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
 "toolNames":split(s("tool_names")?),"flagged":r.get::<_,bool>("flagged")?,"flaggedTerms":split(s("flagged_terms")?)});
    if let (Some(row), Value::Object(rest)) = (result.as_object_mut(), rest) {
        row.extend(rest)
    }
    Ok(result)
}
fn payload(v: &Value) -> Option<Value> {
    let key = Some(text(v, "storageKey")).filter(|key| !key.is_empty())?;
    crate::go_json::from_slice(&storage::read(key).ok()?).ok()
}
fn one(app: &App, p: &str, c: &Call) -> Result {
    let id = Uuid::parse_str(&gobind::unescape(&c.path[10..]))
        .map_err(|_| err(400, "Invalid traceId"))?
        .to_string();
    let db = app.view(None)?;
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
fn collect(rows: &[Value], k: &str) -> Value {
    list(
        rows.iter()
            .flat_map(|x| array(&x[k]))
            .filter_map(Value::as_str)
            .map(String::from),
    )
}
fn conversation(rows: &[Value]) -> Value {
    let models = list(rows.iter().map(|x| text(x, "model").into()));
    let user = rows
        .iter()
        .map(|x| text(x, "userId"))
        .rfind(|s| !s.is_empty())
        .unwrap_or_default();
    json!({"turns":rows.len(),"totalTokens":sum(rows, "totalTokens"),"totalCost":sum(rows, "totalCost"),"toolCallCount":sum(rows, "toolCallCount"),
        "avgDuration":sum(rows, "duration") / rows.len() as f64 / 1e6,"models":models,"flagged":rows.iter().any(|r| r["flagged"] == true),
        "flaggedTerms":collect(rows,"flaggedTerms"),"userId":user,"firstSeen":rows[0]["recordedAt"],"lastSeen":rows[rows.len()-1]["recordedAt"]})
}
/// The columns of a grouped list: what `orderBy` calls each, how it reads, and its SQL.
type Column = (&'static str, Kind, String);
#[derive(Clone, Copy)]
enum Kind {
    Text,
    Time,
    Int,
    Real,
    Flag,
    Csv,
}
fn field(token: &str) -> String {
    if token == "avg_conversation_cost" {
        return "avgCostPerConversation".into();
    }
    let mut words = token.split('_');
    let first = words.next().unwrap_or_default().to_owned();
    words.fold(first, |s, w| s + &w[..1].to_uppercase() + &w[1..])
}
fn names(column: &str) -> String {
    if cfg!(feature = "pgch") {
        format!("arrayStringConcat(groupUniqArray({column}),',')")
    } else if cfg!(feature = "duckdb") {
        format!("string_agg(DISTINCT {column},',')")
    } else {
        format!("group_concat(DISTINCT {column})")
    }
}
fn whole(column: &str) -> String {
    format!("CAST(sum({column}) AS BIGINT)")
}
fn select(columns: &[Column]) -> String {
    let columns = columns
        .iter()
        .map(|(token, _, sql)| format!("{sql} AS {token}"))
        .collect::<Vec<_>>();
    format!("SELECT {}", columns.join(","))
}
fn load(
    db: &telemetry::Connection,
    columns: &[Column],
    sql: &str,
    args: &[String],
) -> Result<Vec<Value>> {
    let read = |r: &telemetry::Row| {
        let mut item = serde_json::Map::new();
        for (i, (token, kind, _)) in columns.iter().enumerate() {
            let number = || r.get::<_, Option<f64>>(i).map(Option::unwrap_or_default);
            let value = match kind {
                Kind::Text => json!(r.get::<_, String>(i)?),
                Kind::Time => json!(display_date(r.get(i)?)),
                Kind::Int => json!(number()? as i64),
                Kind::Real => json!(number()?),
                Kind::Flag => json!(number()? != 0.),
                Kind::Csv => list(r.get::<_, String>(i)?.split(',').map(String::from)),
            };
            item.insert(field(token), value);
        }
        Ok(Value::Object(item))
    };
    let mut stmt = db.prepare(sql)?;
    let rows = stmt.query_map(telemetry::params_from_iter(args.iter()), read)?;
    Ok(rows.collect::<telemetry::Result<_>>()?)
}
struct Grouped<'a> {
    columns: Vec<Column>,
    // Everything after the columns: FROM, WHERE, GROUP BY and HAVING.
    from: String,
    args: &'a [String],
    fallback: &'static str,
}
impl Grouped<'_> {
    /// One page of the groups, in ClickHouse's order there and sorted here on the embedded stores,
    /// which have no quantiles of every group otherwise. `all` sees every group before the cut.
    fn page(
        &self,
        db: &telemetry::Connection,
        q: &details::Search,
        all: impl FnOnce(&mut Vec<Value>) -> Result<()>,
    ) -> Result<(Vec<Value>, usize)> {
        let (offset, size) = (q.pagination.offset()?, q.pagination.page_size);
        let order = self
            .columns
            .iter()
            .map(|(token, ..)| *token)
            .find(|token| *token == q.order_by && ORDERS.contains(token))
            .unwrap_or(self.fallback);
        let ascending = q.sort_direction == "asc";
        let mut sql = format!("{} {}", select(&self.columns), self.from);
        if cfg!(feature = "pgch") {
            let direction = if ascending { "ASC" } else { "DESC" };
            sql += &format!(" ORDER BY {order} {direction} LIMIT {size} OFFSET {offset}");
            return Ok((load(db, &self.columns, &sql, self.args)?, 0));
        }
        let mut rows = load(db, &self.columns, &sql, self.args)?;
        all(&mut rows)?;
        let key = field(order);
        let time = order.ends_with("_seen");
        let rank = |v: &Value| match &v[&key] {
            Value::String(s) if time => date(s).map_or(0., |t| t.timestamp_micros() as f64),
            v => v.as_f64().unwrap_or_default(),
        };
        rows.sort_by(|x, y| {
            let order = rank(x)
                .total_cmp(&rank(y))
                .then_with(|| x[&key].as_str().cmp(&y[&key].as_str()));
            if ascending { order } else { order.reverse() }
        });
        let count = rows.len();
        Ok((rows.into_iter().skip(offset).take(size).collect(), count))
    }
}
const ORDERS: &[&str] = &[
    "count",
    "p50_duration",
    "p95_duration",
    "avg_duration",
    "total_tokens",
    "total_cost",
    "last_seen",
    "first_seen",
    "turns",
    "tool_call_count",
    "user_id",
    "conversation_count",
    "total_calls",
    "avg_turns",
    "min_turns",
    "median_turns",
    "avg_conversation_cost",
    "flagged_conversation_count",
];
/// Fills in the quantiles SQLite cannot compute: `sql` selects (0, name, value) rows.
fn quantiles(
    db: &telemetry::Connection,
    rows: &mut [Value],
    name: &str,
    sql: &str,
    args: &[String],
    fields: &[(&str, f64)],
) -> Result<()> {
    if groups::QUANTILES {
        return Ok(());
    }
    let mut found = HashMap::new();
    groups::runs(db, sql, args, |_, key, sorted| {
        let values = fields.iter().map(|(_, q)| groups::percentile(sorted, *q));
        found.insert(key, values.collect::<Vec<_>>());
    })?;
    for row in rows {
        let values = found.remove(text(row, name)).unwrap_or_default();
        for ((field, _), value) in fields.iter().zip(values) {
            row[*field] = if field.ends_with("Duration") {
                json!(value as i64)
            } else {
                json!(value)
            }
        }
    }
    Ok(())
}
fn traces(
    db: &telemetry::Connection,
    mut scope: groups::Scope,
    q: &details::Search,
    root: &str,
) -> Result<(Vec<Value>, usize)> {
    use Kind::*;
    scope.filter("e.trace_name", &q.search, root, "");
    let grouped = Grouped {
        columns: vec![
            ("trace_name", Text, "e.trace_name".into()),
            ("count", Int, "count(*)".into()),
            ("p50_duration", Int, groups::quantile("e.duration", 0.5)),
            ("p95_duration", Int, groups::quantile("e.duration", 0.95)),
            ("avg_duration", Int, "avg(e.duration)".into()),
            ("total_tokens", Int, whole("e.total_tokens")),
            ("total_cost", Real, "sum(e.total_cost)".into()),
            ("avg_input_tokens", Real, "avg(e.input_tokens)".into()),
            ("avg_output_tokens", Real, "avg(e.output_tokens)".into()),
            ("last_seen", Time, "max(e.recorded_at)".into()),
            ("has_root", Flag, "max(e.is_root)".into()),
            (
                "has_non_root",
                Flag,
                "max(CASE WHEN e.is_root=0 THEN 1 ELSE 0 END)".into(),
            ),
        ],
        from: format!("{} GROUP BY e.trace_name", scope.from),
        args: &scope.args,
        fallback: "total_cost",
    };
    let (rows, count) = grouped.page(db, q, |rows| {
        let sql = format!("SELECT 0,e.trace_name,e.duration {}", scope.from);
        let fields = [("p50Duration", 0.5), ("p95Duration", 0.95)];
        quantiles(db, rows, "traceName", &sql, &scope.args, &fields)
    })?;
    if cfg!(feature = "pgch") {
        return Ok((rows, scope.count(db, "uniq(e.trace_name)")?));
    }
    Ok((rows, count))
}
fn users(
    db: &telemetry::Connection,
    mut scope: groups::Scope,
    q: &details::Search,
) -> Result<(Vec<Value>, usize)> {
    use Kind::*;
    scope.and("e.user_id!='' AND e.conversation_id!=''", []);
    scope.filter("e.user_id", &q.search, "", "");
    let inner = "GROUP BY e.user_id,e.conversation_id";
    let grouped = Grouped {
        columns: vec![
            ("user_id", Text, "u.person".into()),
            ("conversation_count", Int, "count(*)".into()),
            ("total_calls", Int, whole("u.calls")),
            ("avg_turns", Real, "avg(u.calls)".into()),
            ("min_turns", Int, "min(u.calls)".into()),
            ("median_turns", Real, groups::quantile("u.calls", 0.5)),
            ("avg_conversation_cost", Real, "avg(u.cost)".into()),
            ("total_cost", Real, "sum(u.cost)".into()),
            ("flagged_conversation_count", Int, whole("u.flag")),
            ("total_tokens", Int, whole("u.tokens")),
            ("last_seen", Time, "max(u.seen)".into()),
        ],
        from: format!(
            "FROM (SELECT e.user_id AS person,count(*) AS calls,sum(e.total_cost) AS cost,{} AS tokens,\
             max(e.flagged) AS flag,max(e.recorded_at) AS seen {} {inner}) u GROUP BY u.person",
            whole("e.total_tokens"),
            scope.from
        ),
        args: &scope.args,
        fallback: "total_cost",
    };
    let (rows, count) = grouped.page(db, q, |rows| {
        let sql = format!("SELECT 0,e.user_id,count(*) {} {inner}", scope.from);
        let fields = [("medianTurns", 0.5)];
        quantiles(db, rows, "userId", &sql, &scope.args, &fields)
    })?;
    if cfg!(feature = "pgch") {
        return Ok((rows, scope.count(db, "uniq(e.user_id)")?));
    }
    Ok((rows, count))
}
/// Returns the page, the number of conversations, and the outlier thresholds of all of them.
fn conversations(
    db: &telemetry::Connection,
    mut scope: groups::Scope,
    q: &details::Search,
    req: &Value,
) -> Result<(Vec<Value>, usize, Value)> {
    use Kind::*;
    scope.and("e.conversation_id!=''", []);
    // A conversation matches when one of its turns meets every filter, and still counts all of its turns.
    let mut tests = vec![];
    let mut values = scope.args.clone();
    if !q.search.is_empty() {
        let columns = [
            "conversation_id",
            "user_id",
            "model",
            "tool_names",
            "flagged_terms",
        ];
        tests.push(format!("({})", columns.map(groups::contains).join(" OR ")));
        values.extend(columns.map(|_| q.search.clone()));
    }
    for (key, test) in [
        ("userId", "user_id=?"),
        ("model", "model=?"),
        ("toolName", "instr(','||tool_names||',',','||?||',')>0"),
    ] {
        if !text(req, key).is_empty() {
            tests.push(test.into());
            values.push(text(req, key).into());
        }
    }
    if !tests.is_empty() {
        let test = format!(
            "e.conversation_id IN (SELECT conversation_id FROM ai_traces_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ? \
             AND conversation_id!='' AND {})",
            tests.join(" AND ")
        );
        scope.and(&test, values)
    }
    let having = if req["flaggedOnly"] == true {
        " HAVING max(e.flagged)=1"
    } else {
        ""
    };
    let grouped = Grouped {
        columns: vec![
            ("conversation_id", Text, "e.conversation_id".into()),
            ("user_id", Text, "max(e.user_id)".into()),
            ("turns", Int, "count(*)".into()),
            ("total_tokens", Int, whole("e.total_tokens")),
            ("total_cost", Real, "sum(e.total_cost)".into()),
            ("tool_call_count", Int, whole("e.tool_call_count")),
            ("tool_names", Csv, names("e.tool_names")),
            ("models", Csv, names("e.model")),
            ("flagged", Flag, "max(e.flagged)".into()),
            ("flagged_terms", Csv, names("e.flagged_terms")),
            ("first_seen", Time, "min(e.recorded_at)".into()),
            ("last_seen", Time, "max(e.recorded_at)".into()),
        ],
        from: format!("{} GROUP BY e.conversation_id{having}", scope.from),
        args: &scope.args,
        fallback: "last_seen",
    };
    let mut thresholds = Value::Null;
    let limits = |cost: f64, turns: f64| json!({"p95Cost":cost,"p95Turns":turns});
    let (rows, mut count) = grouped.page(db, q, |rows| {
        thresholds = limits(
            percentile(rows, "totalCost", 0.95),
            percentile(rows, "turns", 0.95),
        );
        Ok(())
    })?;
    if cfg!(feature = "pgch") {
        let sql = format!(
            "SELECT count(*),quantile(0.95)(total_cost),quantile(0.95)(turns) FROM ({} {})",
            select(&grouped.columns),
            grouped.from
        );
        let args = telemetry::params_from_iter(scope.args.iter());
        (count, thresholds) = db.prepare(&sql)?.query_row(args, |r| {
            let limit = |i| r.get::<_, Option<f64>>(i).map(Option::unwrap_or_default);
            Ok((r.get(0)?, limits(limit(1)?, limit(2)?)))
        })?;
    }
    Ok((rows, count, thresholds))
}
fn facets(db: &telemetry::Connection, scope: &groups::Scope) -> Result {
    let values = |column: &str, tail: &str| {
        let sql = format!(
            "SELECT DISTINCT e.{column} {} AND e.{column}!='' {tail}",
            scope.from
        );
        let mut stmt = db.prepare(&sql)?;
        let args = telemetry::params_from_iter(scope.args.iter());
        let rows = stmt.query_map(args, |r| r.get::<_, String>(0))?;
        rows.collect::<telemetry::Result<Vec<_>>>()
    };
    let models = values("model", "ORDER BY e.model LIMIT 200")?;
    let tools = values("tool_names", "LIMIT 500")?;
    Ok(json!({
        "models": go_list(models.into_iter().map(Value::from).collect()),
        "tools": list(tools.iter().flat_map(|t| t.split(',')).map(String::from)),
    }))
}
fn summary(db: &telemetry::Connection, scope: &groups::Scope, minutes: f64) -> Result {
    let [p50, p95] = [0.5, 0.95].map(|q| groups::quantile("e.duration", q));
    let sql = format!(
        "SELECT count(*),avg(e.duration),{p50},{p95},sum(e.total_tokens),sum(e.total_cost),avg(e.input_tokens),avg(e.output_tokens) {}",
        scope.from
    );
    let args = telemetry::params_from_iter(scope.args.iter());
    let mut v = db.prepare(&sql)?.query_row(args, |r| {
        (0..8)
            .map(|i| r.get::<_, Option<f64>>(i).map(Option::unwrap_or_default))
            .collect::<telemetry::Result<Vec<_>>>()
    })?;
    if !groups::QUANTILES {
        let sql = format!("SELECT 0,'',e.duration {}", scope.from);
        groups::runs(db, &sql, &scope.args, |_, _, sorted| {
            v[2] = groups::percentile(sorted, 0.5);
            v[3] = groups::percentile(sorted, 0.95);
        })?;
    }
    Ok(
        json!({"count":v[0] as i64,"avgDuration":v[1] / 1e6,"medianDuration":v[2] / 1e6,"p95Duration":v[3] / 1e6,"totalTokens":v[4] as i64,
        "totalCost":v[5],"avgInputTokens":v[6],"avgOutputTokens":v[7],"throughput":v[0] / minutes.max(1.)}),
    )
}
/// One conversation: a missing bound leaves its side of the range open.
fn turns(app: &App, p: &str, id: &str, q: &details::Search) -> Result {
    if id.is_empty() {
        return Err(err(400, "conversationId is required"));
    }
    let _failing = monitoring::error_context("error loading ai conversation");
    let mut sql =
        String::from("SELECT * FROM ai_traces_v2 WHERE project_id=? AND conversation_id=?");
    let mut args = vec![p.to_string(), id.to_string()];
    for (at, test) in [(q.from_date, ">="), (q.to_date, "<=")] {
        if let Some(at) = at.filter(|at| !gobind::zero(at)) {
            sql += &format!(" AND recorded_at{test}?");
            args.push(stamp(at))
        }
    }
    sql += " ORDER BY recorded_at LIMIT 1000";
    let mut rows = app
        .view(None)?
        .prepare(&sql)?
        .query_map(telemetry::params_from_iter(args.iter()), row)?
        .collect::<telemetry::Result<Vec<_>>>()?;
    if rows.is_empty() {
        return Err(err(404, "Conversation not found"));
    }
    let stats = conversation(&rows);
    for (i, turn) in rows.iter_mut().enumerate() {
        let data = if i < 200 { payload(turn) } else { None };
        let data = data.unwrap_or_default();
        turn["input"] = json!(text(&data, "input"));
        turn["output"] = json!(text(&data, "output"));
    }
    Ok(json!({"data":rows,"stats":stats}))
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
    if path == "ai-conversations/conversation" {
        return turns(app, p, text(&req, "conversationId"), &q);
    }
    let _failing = monitoring::error_context(match path {
        "ai-traces/trace" => "error loading ai traces",
        "ai-traces/grouped" => "error loading ai trace stats",
        "ai-users/grouped" => "error loading ai user stats",
        _ => "error loading ai conversations",
    });
    let (from, to) = q.times()?;
    let mut scope = groups::Scope::new("ai_traces_v2", p, from, to);
    let offset = q.pagination.offset()?;
    let db = app.view(None)?;
    if path == "ai-traces/trace" {
        scope.and("e.trace_name=?", [name.clone()]);
        let orders = [
            "duration",
            "total_tokens",
            "total_cost",
            "input_tokens",
            "output_tokens",
        ];
        let mut result = q.page(&db, &scope, &orders, row)?;
        let minutes = (to - from).num_milliseconds() as f64 / 60000.;
        result["stats"] = summary(&db, &scope, minutes)?;
        crate::go_json::order(&mut result, &["data", "stats"]);
        return Ok(result);
    }
    let mut result = json!({"data":null,"pagination":null});
    let (rows, count) = match path {
        "ai-traces/grouped" => traces(&db, scope, &q, text(&req, "rootFilter"))?,
        "ai-users/grouped" => users(&db, scope, &q)?,
        _ => {
            let facets = facets(&db, &scope)?;
            let (rows, count, thresholds) = conversations(&db, scope, &q, &req)?;
            result["thresholds"] = thresholds;
            result["facets"] = facets;
            (rows, count)
        }
    };
    result["pagination"] = q.pagination.response(count);
    // Go's grouped trace list, a page past the end, and every list read from ClickHouse is a nil
    // slice when nothing is in it.
    let null = offset > count
        || (rows.is_empty()
            && (count == 0 && path == "ai-traces/grouped" || cfg!(feature = "pgch")));
    if !null {
        result["data"] = json!(rows)
    }
    Ok(result)
}
