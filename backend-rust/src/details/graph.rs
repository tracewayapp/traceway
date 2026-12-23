use super::*;
use plan::field;
use telemetry::params_from_iter;

pub const COLUMNS: &str = "project_id,trace_id,span_id,parent_span_id,name,duration,recorded_at,start_time_unix_nano,service_name,scope_name,status_message,span_kind,status_code";
const MAX_ROWS: usize = 20000;
const PER_SPAN: usize = 256 << 10;
const BUDGET: usize = 32 << 20;
/// What one trace read may cost on ClickHouse (Go's otelReadSettings). Past it the read stops, and the graph
/// answers without what it could not read.
pub const LIMITS: &str = if cfg!(feature = "pgch") {
    " SETTINGS max_execution_time=10,max_rows_to_read=1000000,max_bytes_to_read=268435456,max_memory_usage=268435456,read_overflow_mode='throw',timeout_overflow_mode='throw'"
} else {
    ""
};
/// Whether the store ended a read for what it cost, or an embedded one for how long it took.
pub fn over_limit(text: &str) -> bool {
    let code = text
        .split_once("code: ")
        .and_then(|(_, t)| t.split_once(','));
    let codes = ["158", "159", "160", "241", "307", "396"];
    interrupted(text) || cfg!(feature = "pgch") && code.is_some_and(|(c, _)| codes.contains(&c))
}
pub fn limited(e: &impl std::fmt::Display) -> bool {
    let text = e.to_string();
    let hit = over_limit(&text);
    if hit && !http1::client().is_some_and(|c| c.gone()) {
        monitoring::capture_error("otel span graph read hit a limit", &text)
    }
    hit
}
/// The ten seconds the reads of one trace share where the store has no settings to end them.
#[cfg(not(feature = "pgch"))]
pub type Clock = views::Limit;
#[cfg(feature = "pgch")]
pub struct Clock;
pub fn clock(_db: &telemetry::Connection) -> Clock {
    #[cfg(not(feature = "pgch"))]
    return Clock::new(Instant::now() + Duration::from_secs(10), _db);
    #[cfg(feature = "pgch")]
    Clock
}
pub struct Graphs<'a> {
    db: &'a telemetry::Connection,
    remaining: usize,
    anchors: usize,
    _clock: Clock,
}
impl<'a> Graphs<'a> {
    pub fn new(db: &'a telemetry::Connection) -> Self {
        Self {
            db,
            remaining: BUDGET,
            anchors: 8,
            _clock: clock(db),
        }
    }
    pub fn read(&mut self, project: &str, trace: &str, root: &str, at: DateTime<Utc>) -> Result {
        let from = stamp(at - chrono::Duration::hours(24));
        let to = stamp(at + chrono::Duration::hours(24));
        let params = [project, trace, &from, &to];
        let (mut spans, truncated) = match self.subtree(params, root, None) {
            Err(e) if limited(&e) => {
                let status = json!({"state":"unavailable","reasons":["read_limit"]});
                return Ok(json!({"spanGraphStatus":status,"spans":[]}));
            }
            read => read?,
        };
        let mut reasons = vec![];
        if truncated {
            reasons.push("row_limit");
            if self.anchors > 0 {
                self.anchors -= 1;
                match self.subtree(params, root, Some(at)) {
                    Err(e) if limited(&e) => {}
                    read => {
                        let (anchored, _) = read?;
                        if anchored.len() > spans.len() {
                            spans = anchored
                        }
                    }
                }
            }
        }
        let mut omitted = 0;
        for chunk in spans.chunks_mut(4000) {
            let ids = chunk.iter().map(|s| field(s, "spanId"));
            let mut attrs = if self.remaining == 0 {
                HashMap::new()
            } else {
                match attributes(self.db, params, ids, self.remaining) {
                    Err(e) if limited(&e) => {
                        for s in chunk {
                            omit(s, "attributes_unavailable", &mut reasons, &mut omitted)
                        }
                        continue;
                    }
                    read => read?,
                }
            };
            for s in chunk {
                let Some((bytes, fields)) = attrs.remove(field(s, "spanId")) else {
                    if self.remaining == 0 {
                        omit(s, "attribute_budget", &mut reasons, &mut omitted);
                    }
                    continue;
                };
                if fields.is_empty() {
                    omit(
                        s,
                        if bytes > PER_SPAN {
                            "attribute_size"
                        } else {
                            "attribute_budget"
                        },
                        &mut reasons,
                        &mut omitted,
                    );
                } else {
                    self.remaining = self.remaining.saturating_sub(bytes);
                    if fields != "{}" && fields != "null" {
                        s["attributes"] = crate::go_json::from_str(&fields).map_err(internal)?;
                    }
                }
            }
        }
        let mut status = if reasons.is_empty() {
            json!({"state":"complete"})
        } else {
            json!({"state":"partial","reasons":reasons})
        };
        if omitted > 0 {
            status["omittedAttributes"] = json!(omitted)
        }
        Ok(json!({"spanGraphStatus":status,"spans":spans}))
    }
    fn subtree(
        &self,
        params: [&str; 4],
        root: &str,
        anchor: Option<DateTime<Utc>>,
    ) -> telemetry::Result<(Vec<Value>, bool)> {
        let mut sql = spans::winning("project_id=? AND trace_id=? AND recorded_at BETWEEN ? AND ?");
        if let Some(at) = anchor {
            let lower = at.timestamp_nanos_opt().unwrap_or_default().max(0);
            sql.push_str(&format!(" AND {}>={lower}", spans::START));
        }
        let mut stmt = self.db.prepare(&format!(
            "SELECT {COLUMNS} FROM {sql} ORDER BY {},span_id LIMIT 20001{LIMITS}",
            spans::START
        ))?;
        let mut rows = stmt.query(params_from_iter(params))?;
        let mut items = Vec::new();
        while let Some(r) = rows.next()? {
            items.push(spans::topology(r, false)?);
        }
        let truncated = items.len() > MAX_ROWS;
        items.truncate(MAX_ROWS);
        let ids = items
            .iter()
            .map(|v| field(v, "spanId"))
            .collect::<HashSet<_>>();
        let mut children = HashMap::<&str, Vec<usize>>::new();
        let mut pending = vec![root];
        let is_root = items
            .iter()
            .any(|v| field(v, "spanId") == root && field(v, "parentSpanId").is_empty());
        for (i, s) in items.iter().enumerate() {
            let parent = field(s, "parentSpanId");
            if parent.is_empty() || parent == field(s, "spanId") {
                continue;
            }
            // Only a stored root can take subtrees stranded by a dropped parent.
            if is_root && !ids.contains(parent) {
                pending.push(parent)
            }
            children.entry(parent).or_default().push(i);
        }
        let mut include = vec![false; items.len()];
        while let Some(parent) = pending.pop() {
            for i in children.remove(parent).unwrap_or_default() {
                let id = field(&items[i], "spanId");
                if id != root {
                    include[i] = true;
                    pending.push(id)
                }
            }
        }
        Ok((
            items
                .into_iter()
                .zip(include)
                .filter_map(|(v, yes)| yes.then_some(v))
                .collect(),
            truncated,
        ))
    }
}
/// The parent of every span of a trace, or of none when the read is too large.
pub fn parents(
    db: &telemetry::Connection,
    params: [&str; 4],
) -> telemetry::Result<HashMap<String, String>> {
    let _clock = clock(db);
    let sql = spans::winning("project_id=? AND trace_id=? AND recorded_at BETWEEN ? AND ?");
    let read = || {
        db.prepare(&format!(
            "SELECT span_id,parent_span_id FROM {sql} ORDER BY {},span_id LIMIT 20001{LIMITS}",
            spans::START
        ))?
        .query_map(params_from_iter(params), |r| Ok((r.get(0)?, r.get(1)?)))?
        .collect()
    };
    match read() {
        Err(e) if limited(&e) => Ok(HashMap::new()),
        read => read,
    }
}
fn omit(s: &mut Value, reason: &'static str, reasons: &mut Vec<&'static str>, omitted: &mut usize) {
    s["attributesOmitted"] = json!(true);
    *omitted += 1;
    if !reasons.contains(&reason) {
        reasons.push(reason)
    }
}
pub fn attributes<'a>(
    db: &telemetry::Connection,
    params: [&'a str; 4],
    ids: impl Iterator<Item = &'a str>,
    budget: usize,
) -> telemetry::Result<HashMap<String, (usize, String)>> {
    let args = params.into_iter().chain(ids).collect::<Vec<_>>();
    let marks = vec!["?"; args.len() - 4].join(",");
    let scope = spans::winning(&format!(
        "project_id=? AND trace_id=? AND recorded_at BETWEEN ? AND ? AND span_id IN ({marks})"
    ));
    let (encoded, bytes) = if cfg!(feature = "pgch") {
        ("toJSONString(span_attributes)", "length(encoded)")
    } else if cfg!(feature = "duckdb") {
        ("span_attributes", "octet_length(encode(encoded))")
    } else {
        ("span_attributes", "length(CAST(encoded AS BLOB))")
    };
    // Bound the bytes before they leave the database, including on a remote store.
    let query=format!("SELECT span_id,nbytes,CASE WHEN nbytes>{PER_SPAN} OR running>{budget} THEN '' ELSE encoded END
        FROM (SELECT span_id,encoded,nbytes,sum(CASE WHEN nbytes>{PER_SPAN} THEN 0 ELSE nbytes END)
        OVER (ORDER BY start_ns,span_id ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS running
        FROM (SELECT span_id,start_ns,encoded,{bytes} AS nbytes
        FROM (SELECT span_id,{} AS start_ns,{encoded} AS encoded FROM {scope}) AS fields) AS sized) AS limited{LIMITS}",spans::START);
    let mut stmt = db.prepare(&query)?;
    let mut rows = stmt.query(params_from_iter(args))?;
    let mut result = HashMap::new();
    while let Some(row) = rows.next()? {
        result.insert(row.get(0)?, (row.get(1)?, row.get(2)?));
    }
    Ok(result)
}

#[cfg(all(test, not(feature = "pgch")))]
mod tests {
    use super::*;

    #[test]
    fn a_graph_past_its_time_is_unavailable() {
        let dir = tempfile::tempdir().unwrap();
        let db = telemetry::open(dir.path().join("t.db").to_str().unwrap()).unwrap();
        let mut graphs = Graphs::new(&db);
        let mut read = || graphs.read("p", "t", "r", Utc::now()).unwrap();
        assert_eq!(read()["spans"], json!([]));
        assert!(read()["spanGraphStatus"]["state"] != "unavailable");
        let limit = Clock::new(Instant::now(), &db);
        let error = loop {
            let slow = "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<20000000) SELECT count(*) FROM n";
            if let Err(e) = db.query_row(slow, [], |r| r.get::<_, i64>(0)) {
                break e;
            }
        };
        drop(limit);
        assert!(limited(&error));
        assert!(!limited(&"no such table: spans_v2"));
    }
}
