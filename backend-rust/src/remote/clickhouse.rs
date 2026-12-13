use super::*;
use base64::{Engine, engine::general_purpose::STANDARD};
use opentelemetry_proto::tonic::trace::v1::{ResourceSpans, ScopeSpans, Span};
use prost::Message;
use reqwest::blocking::Client;
use serde_json::Value as Json;
use std::{cell::RefCell, collections::BTreeMap, io::Write};

pub struct Store {
    client: Client,
    url: String,
    user: String,
    password: String,
    database: String,
    batches: RefCell<Option<BTreeMap<String, Vec<u8>>>>,
}
impl Store {
    pub fn writer(&self) -> Self {
        Self {
            client: self.client.clone(),
            url: self.url.clone(),
            user: self.user.clone(),
            password: self.password.clone(),
            database: self.database.clone(),
            batches: RefCell::default(),
        }
    }

    pub fn open() -> anyhow::Result<Self> {
        let url = std::env::var("CLICKHOUSE_HTTP_URL")?;
        let db = Self {
            client: Client::builder()
                .redirect(reqwest::redirect::Policy::none())
                .build()?,
            url,
            user: setting("CLICKHOUSE_USERNAME", "default"),
            password: setting("CLICKHOUSE_PASSWORD", ""),
            database: setting("CLICKHOUSE_DATABASE", "traceway"),
            batches: RefCell::default(),
        };
        db.send("CREATE TABLE IF NOT EXISTS schema_migrations(version Int64, dirty UInt8, sequence UInt64) ENGINE=MergeTree ORDER BY sequence",vec![])?;
        let current = db.query(
            "SELECT version,dirty FROM schema_migrations ORDER BY sequence DESC LIMIT 1",
            vec![],
        )?;
        let mut applied = 0;
        if let Some(row) = current.first() {
            anyhow::ensure!(!row.get::<_, bool>(1)?, "ClickHouse migrations are dirty");
            applied = row.get(0)?;
        }
        for &(name, sql) in crate::CH {
            let version = name[..4].parse::<i64>()?;
            if version <= applied {
                continue;
            }
            for dirty in [1, 0] {
                db.send(
                    &format!(
                        "INSERT INTO schema_migrations VALUES ({version},{dirty},{})",
                        chrono::Utc::now().timestamp_nanos_opt().unwrap()
                    ),
                    vec![],
                )?;
                if dirty == 1 {
                    db.send(sql, vec![])
                        .map_err(|e| anyhow::anyhow!("{name}: {e}"))?;
                }
            }
        }
        Ok(db)
    }
    fn send(&self, sql: &str, data: Vec<u8>) -> Result<Vec<u8>> {
        self.request(sql, data, &[])
    }
    fn request(
        &self,
        sql: &str,
        mut data: Vec<u8>,
        params: &[(String, String)],
    ) -> Result<Vec<u8>> {
        let mut request = self
            .client
            .post(&self.url)
            .query(params)
            .basic_auth(&self.user, Some(&self.password))
            .query(&[
                ("database", self.database.as_str()),
                ("date_time_input_format", "best_effort"),
                ("output_format_json_quote_64bit_integers", "0"),
                ("session_timezone", "UTC"),
                ("wait_end_of_query", "1"),
            ]);
        if data.is_empty() {
            data = sql.as_bytes().to_vec()
        } else {
            request = request.query(&[("query", sql)])
        }
        let response = request.body(data).send().map_err(failure)?;
        if !response.status().is_success() {
            let msg = response.text().map_err(failure)?;
            return Err(failure(msg.chars().take(400).collect::<String>()));
        }
        Ok(response.bytes().map_err(failure)?.to_vec())
    }
    pub fn begin(&self) {
        *self.batches.borrow_mut() = Some(BTreeMap::new())
    }
    pub fn discard(&self) {
        self.batches.take();
    }
    pub fn flush(&self) -> Result<()> {
        for (sql, rows) in self.batches.take().unwrap_or_default() {
            self.send(&sql, rows)?;
        }
        Ok(())
    }
    pub fn execute(&self, sql: &str, mut args: Vec<Value>) -> Result<usize> {
        if sql.starts_with("DELETE FROM ") {
            let (sql, params) = bind(sql, &args)?;
            self.request(&sql, vec![], &params)?;
            return Ok(0);
        }
        let (table, fields) = sql
            .split_once('(')
            .ok_or_else(|| failure("missing insert columns"))?;
        let table = table.replace("INSERT OR REPLACE", "INSERT");
        let fields = fields
            .split_once(')')
            .ok_or_else(|| failure("missing columns"))?
            .0;
        let mut fields: Vec<_> = fields.split(',').map(str::trim).collect();
        if fields.last() == Some(&"otlp") {
            fields.pop();
            let Some(Value::Blob(blob)) = args.pop() else {
                return Err(failure("missing OTLP bytes"));
            };
            let mut resource = ResourceSpans::decode(&*blob).map_err(failure)?;
            let mut scope = resource
                .scope_spans
                .pop()
                .ok_or_else(|| failure("missing scope"))?;
            let span = scope.spans.pop().ok_or_else(|| failure("missing span"))?;
            fields.extend(["resource_pb", "scope_pb", "span_pb"]);
            args.extend(
                [
                    resource.encode_to_vec(),
                    scope.encode_to_vec(),
                    span.encode_to_vec(),
                ]
                .map(Value::Blob),
            );
        }
        if fields.len() != args.len() {
            return Err(failure(format!("bad column count in {table}")));
        }
        let query = format!("{table}({}) FORMAT TabSeparated", fields.join(","));
        let mut row = vec![];
        for (i, (field, v)) in fields.iter().zip(args).enumerate() {
            if i > 0 {
                row.push(b'\t')
            }
            match v {
                Value::Null => row.extend(b"\\N"),
                Value::Integer(n) if *field == "stack_hash" => write!(row, "{}", n as u64).unwrap(),
                Value::Text(s) if *field == "stack" => {
                    let values: Vec<String> = serde_json::from_str(&s).map_err(failure)?;
                    row.push(b'[');
                    for (i, v) in values.iter().enumerate() {
                        if i > 0 {
                            row.push(b',')
                        }
                        row.push(39);
                        escaped(&mut row, v.as_bytes());
                        row.push(39);
                    }
                    row.push(b']');
                }
                Value::Integer(n) => write!(row, "{n}").unwrap(),
                Value::Real(x) => write!(row, "{x}").unwrap(),
                Value::Blob(b) => escaped(&mut row, &b),
                Value::Text(s)
                    if (table.trim_end() == "INSERT INTO sessions" && *field == "attributes")
                        || matches!(
                            *field,
                            "tags"
                                | "dims"
                                | "labels"
                                | "resource_attributes"
                                | "log_attributes"
                                | "scope_attributes"
                                | "span_attributes"
                        ) =>
                {
                    let map: BTreeMap<String, String> =
                        serde_json::from_str(&s).map_err(failure)?;
                    row.push(b'{');
                    for (i, (k, v)) in map.iter().enumerate() {
                        if i > 0 {
                            row.push(b',')
                        }
                        row.push(b'\'');
                        escaped(&mut row, k.as_bytes());
                        row.extend(b"':'");
                        escaped(&mut row, v.as_bytes());
                        row.push(b'\'');
                    }
                    row.push(b'}');
                }
                Value::Text(s) => escaped(&mut row, s.as_bytes()),
            }
        }
        row.push(b'\n');
        if let Some(b) = self.batches.borrow_mut().as_mut() {
            b.entry(query).or_default().extend(row)
        } else {
            self.send(&query, row)?;
        }
        Ok(1)
    }
    pub fn query(&self, sql: &str, args: Vec<Value>) -> Result<Vec<Row>> {
        let sql=sql.replace("SELECT otlp FROM","SELECT base64Encode(resource_pb),base64Encode(scope_pb),base64Encode(span_pb) FROM")
            .replace("otlp DESC","span_version DESC").replace("instr(","position(");
        let raw = sql.starts_with("SELECT base64Encode(resource_pb)");
        let (sql, params) = bind(&sql, &args)?;
        let data = self.request(&format!("{sql} FORMAT JSONCompact"), vec![], &params)?;
        let result: Json = serde_json::from_slice(&data).map_err(failure)?;
        let meta = result["meta"]
            .as_array()
            .ok_or_else(|| failure("missing metadata"))?;
        let names = Arc::new(
            meta.iter()
                .map(|m| m["name"].as_str().unwrap_or_default().into())
                .collect::<Vec<_>>(),
        );
        result["data"]
            .as_array()
            .ok_or_else(|| failure("missing rows"))?
            .iter()
            .map(|r| {
                let values = if raw {
                    let b = |i: usize| {
                        STANDARD
                            .decode(r[i].as_str().unwrap_or_default())
                            .map_err(failure)
                    };
                    let mut resource = ResourceSpans::decode(&*b(0)?).map_err(failure)?;
                    let mut scope = ScopeSpans::decode(&*b(1)?).map_err(failure)?;
                    scope.spans.push(Span::decode(&*b(2)?).map_err(failure)?);
                    resource.scope_spans.push(scope);
                    vec![Value::Blob(resource.encode_to_vec())]
                } else {
                    r.as_array()
                        .ok_or_else(|| failure("invalid row"))?
                        .iter()
                        .map(|v| match v {
                            Json::Null => Value::Null,
                            Json::String(s) => Value::Text(s.clone()),
                            Json::Number(n) => n
                                .as_i64()
                                .map_or_else(|| Value::Real(n.as_f64().unwrap()), Value::Integer),
                            Json::Bool(v) => Value::Integer(*v as i64),
                            _ => Value::Text(v.to_string()),
                        })
                        .collect()
                };
                Ok(Row {
                    names: names.clone(),
                    values,
                })
            })
            .collect()
    }
}
fn escaped(buf: &mut Vec<u8>, s: &[u8]) {
    for &b in s {
        match b {
            0 => buf.extend(b"\\0"),
            b'\t' => buf.extend(b"\\t"),
            b'\n' => buf.extend(b"\\n"),
            b'\r' => buf.extend(b"\\r"),
            b'\\' | b'\'' => buf.extend([b'\\', b]),
            _ => buf.push(b),
        }
    }
}
type BoundQuery = (String, Vec<(String, String)>);
fn bind(sql: &str, args: &[Value]) -> Result<BoundQuery> {
    static TIME: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
        regex::Regex::new(r"(?:recorded_at|bucket_start|fired_at|timestamp|started_at|ended_at|start_time|end_time)(?:[<>]?=|[<>]| BETWEEN (?:\?[0-9]* AND )?)$").unwrap()
    });
    let mut params = BTreeMap::new();
    let mut missing = false;
    let query = placeholders(sql, |i, prefix| {
        match i.checked_sub(1).and_then(|i| args.get(i)) {
            Some(Value::Text(s)) => {
                let mut buf = vec![];
                escaped(&mut buf, s.as_bytes());
                params.insert(format!("param_p{i}"), String::from_utf8(buf).unwrap());
                if TIME.is_match(prefix) {
                    format!("parseDateTime64BestEffort({{p{i}:String}},9,'UTC')")
                } else if prefix.ends_with("LIMIT ") || prefix.ends_with("OFFSET ") {
                    format!("{{p{i}:UInt64}}")
                } else {
                    format!("{{p{i}:String}}")
                }
            }
            Some(Value::Real(n)) => n.to_string(),
            Some(Value::Integer(n)) => n.to_string(),
            Some(Value::Null) => "NULL".into(),
            _ => {
                missing = true;
                String::new()
            }
        }
    });
    if missing {
        return Err(failure("missing SQL argument"));
    }
    Ok((query, params.into_iter().collect()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn typed_parameters() {
        let s = "ü?\t\n\\";
        let (sql, args) = bind("SELECT '?',?2,?3,?4,?1,?1 FROM logs WHERE timestamp BETWEEN ?5 AND ?6 LIMIT ?7 OFFSET ?8",
            &[Value::Text(s.into()), Value::Null, Value::Integer(-9), Value::Real(0.25),
              Value::Text("2026-01-01".into()),Value::Text("2026-01-02".into()),Value::Text("3".into()),Value::Text("1".into())]).unwrap();
        assert_eq!(
            sql,
            "SELECT '?',NULL,-9,0.25,{p1:String},{p1:String} FROM logs WHERE timestamp BETWEEN parseDateTime64BestEffort({p5:String},9,'UTC') AND parseDateTime64BestEffort({p6:String},9,'UTC') LIMIT {p7:UInt64} OFFSET {p8:UInt64}"
        );
        assert_eq!(args.len(), 5);
        assert_eq!(args[0].1, "ü?\\t\\n\\\\");
        assert!(bind("SELECT ?2", &[Value::Null]).is_err());
    }
}
