mod stages;
use super::*;
use regex::Regex;

pub(super) struct Line {
    pub stream: Labels,
    pub labels: Labels,
    at: i64,
    body: String,
    value: f64,
    metadata: Labels,
}

fn add(labels: &mut Labels, data: String) -> Result<()> {
    let fields: Labels = serde_json::from_str(&data).map_err(internal)?;
    for (key, value) in fields {
        if !value.is_empty() {
            labels.entry(escaped(&key)).or_insert(value);
        }
    }
    Ok(())
}
pub(super) fn read(
    db: &telemetry::Connection,
    id: &str,
    start: i64,
    end: i64,
) -> Result<Vec<Line>> {
    if end < start || end - start > 63158400000 {
        return Err(err(400, "invalid range"));
    }
    let mut statement=db.prepare("SELECT timestamp,service_name,body,trace_id,span_id,scope_name,severity_text,severity_number,resource_attributes,log_attributes,scope_attributes FROM log_records WHERE project_id=? AND timestamp BETWEEN ? AND ? ORDER BY timestamp LIMIT 200001")?;
    let mut rows = statement.query(telemetry::params![id, timestamp(start)?, timestamp(end)?])?;
    let mut lines = vec![];
    let mut size = 0;
    while let Some(row) = rows.next()? {
        let at = date(&display_date(row.get(0)?))?
            .timestamp_nanos_opt()
            .ok_or_else(invalid)?;
        let service: String = row.get(1)?;
        let body: String = row.get(2)?;
        size += body.len();
        if lines.len() >= 200000 || size > 64 << 20 {
            return Err(validation("too many log lines"));
        }
        let mut stream = Labels::new();
        stream.insert(
            "service_name".into(),
            if service.is_empty() {
                "unknown_service".into()
            } else {
                service
            },
        );
        add(&mut stream, row.get(8)?)?;
        let mut labels = stream.clone();
        for (i, key) in ["trace_id", "span_id", "scope_name", "severity_text"]
            .iter()
            .enumerate()
        {
            let val: String = row.get(3 + i)?;
            if !val.is_empty() {
                labels.entry(key.to_string()).or_insert(val);
            }
        }
        let number: u8 = row.get(7)?;
        let level = match labels
            .get("severity_text")
            .map(String::as_str)
            .unwrap_or_default()
            .to_lowercase()
            .as_str()
        {
            "trace" => "trace",
            "debug" => "debug",
            "info" => "info",
            "warning" | "warn" => "warn",
            "error" => "error",
            "fatal" | "critical" => "critical",
            _ => [
                "unknown", "trace", "debug", "info", "warn", "error", "critical",
            ][number.div_ceil(4).min(6) as usize],
        };
        labels.insert("detected_level".into(), level.into());
        labels.insert("severity_number".into(), number.to_string());
        add(&mut labels, row.get(9)?)?;
        add(&mut labels, row.get(10)?)?;
        lines.push(Line {
            at,
            stream,
            labels,
            body,
            value: 1.,
            metadata: Labels::new(),
        });
    }
    Ok(lines)
}

fn split_selector(s: &str) -> Result<(&str, &str)> {
    let mut quoted = false;
    let mut escape = false;
    for (i, c) in s.char_indices() {
        if escape {
            escape = false;
            continue;
        }
        match c {
            '\\' if quoted => escape = true,
            '"' => quoted = !quoted,
            '}' if !quoted => return Ok(s.split_at(i + 1)),
            _ => {}
        }
    }
    Err(err(400, "expected closing brace"))
}

fn extract(labels: &mut Labels, name: &str, value: String) {
    let mut name = escaped(name);
    if labels.contains_key(&name) {
        name.push_str("_extracted")
    }
    labels.insert(name, value);
}
fn stage(rows: &mut Vec<Line>, s: &str, metric: bool) -> Result<()> {
    if s == "json" {
        for line in rows {
            if let Ok(Value::Object(map)) = serde_json::from_str(&line.body) {
                let mut fields: Vec<_> = map.into_iter().collect();
                while let Some((k, v)) = fields.pop() {
                    match v {
                        Value::Object(nested) => fields.extend(
                            nested
                                .into_iter()
                                .map(|(name, val)| (format!("{k}_{name}"), val)),
                        ),
                        Value::String(value) => extract(&mut line.labels, &k, value),
                        Value::Null | Value::Array(_) => {}
                        other => extract(&mut line.labels, &k, other.to_string()),
                    }
                }
            } else {
                line.labels
                    .insert("__error__".into(), "JSONParserErr".into());
            }
        }
    } else if s == "logfmt" {
        let token = Regex::new(r#"(?:^|\s)([^\s=]+)=("(?:\\.|[^"\\])*"|[^\s]*)"#).unwrap();
        for line in rows {
            for cap in token.captures_iter(&line.body) {
                let raw = &cap[2];
                let v = if raw.starts_with('"') {
                    serde_json::from_str(raw).unwrap_or_default()
                } else {
                    raw.to_owned()
                };
                extract(&mut line.labels, &cap[1], v);
            }
        }
    } else if let Some(raw) = s
        .strip_prefix("regexp ")
        .or_else(|| s.strip_prefix("pattern "))
    {
        let expr = stages::literal(raw.trim())?;
        let re = if s.starts_with("pattern ") {
            stages::pattern(&expr, false)?
        } else {
            Regex::new(&expr).map_err(|_| err(400, "invalid regexp"))?
        };
        let names: Vec<_> = re.capture_names().flatten().collect();
        if names.is_empty() {
            return Err(err(400, "regexp requires a named capture"));
        }
        for line in rows {
            if let Some(captures) = re.captures(&line.body) {
                for name in &names {
                    if let Some(hit) = captures.name(name) {
                        extract(&mut line.labels, name, hit.as_str().into());
                    }
                }
            }
        }
    } else if let Some(t) = s.strip_prefix("line_format ") {
        stages::render(rows, t.trim(), false)?;
    } else if let Some(t) = s.strip_prefix("label_format ") {
        stages::render(rows, t.trim(), true)?;
    } else if let Some(t) = s.strip_prefix("keep ").or_else(|| s.strip_prefix("drop ")) {
        stages::retain(rows, t, s.starts_with("keep "))?;
    } else if let Some(label) = s.strip_prefix("unwrap ") {
        let label = label.trim();
        if !metric || label.is_empty() || label.contains(char::is_whitespace) {
            return Err(err(400, "invalid unwrap"));
        }
        for line in rows {
            if let Some(n) = line
                .labels
                .remove(label)
                .and_then(|v| v.parse::<f64>().ok())
            {
                line.value = n;
            } else {
                line.labels
                    .insert("__error__".into(), "SampleExtractionErr".into());
            }
        }
    } else if let Some(c) =
        Regex::new(r"^([a-zA-Z_][a-zA-Z0-9_]*)\s*(>=|<=|==|!=|>|<|=)\s*(-?[0-9]+(?:\.[0-9]+)?)$")
            .unwrap()
            .captures(s)
    {
        let rhs = c[3].parse::<f64>().map_err(|_| invalid())?;
        rows.retain(|line| {
            let Some(v) = line.labels.get(&c[1]).and_then(|s| s.parse::<f64>().ok()) else {
                return false;
            };
            match &c[2] {
                ">=" => v >= rhs,
                "<=" => v <= rhs,
                ">" => v > rhs,
                "<" => v < rhs,
                "!=" => v != rhs,
                _ => v == rhs,
            }
        });
    } else {
        let filter = selector(&format!("{{{s}}}"))?;
        rows.retain(|l| matches(&filter, &l.labels));
    }
    Ok(())
}

fn pipeline(rows: &mut Vec<Line>, s: &str, metric: bool) -> Result<()> {
    let re = Regex::new(r#"^(\|=|!=|\|~|!~|\|>|!>)\s*("(?:\\.|[^"\\])*"|`[^`]*`)"#).unwrap();
    let mut rest = s.trim();
    while !rest.is_empty() {
        if let Some(c) = re.captures(rest) {
            let needle = stages::literal(&c[2])?;
            let include = c[1].starts_with('|');
            if c[1].ends_with('>') {
                let pattern = stages::pattern(&needle, true)?;
                rows.retain(|l| pattern.is_match(&l.body) == include)
            } else if c[1].ends_with('~') {
                let pattern = Regex::new(&needle).map_err(|e| err(400, &e.to_string()))?;
                rows.retain(|l| pattern.is_match(&l.body) == include)
            } else {
                rows.retain(|l| l.body.contains(&needle) == include)
            }
            rest = rest[c[0].len()..].trim_start();
        } else if let Some(r) = rest.strip_prefix('|') {
            let (command, next) = stages::split(r, '|');
            stage(rows, command.trim(), metric)?;
            rest = next.trim_start();
        } else {
            return Err(err(400, "invalid pipeline"));
        }
    }
    Ok(())
}

pub(super) fn streams(
    db: &telemetry::Connection,
    id: &str,
    q: &str,
    start: i64,
    end: i64,
    params: &Query,
    categorize: bool,
) -> Result {
    let (select, pipe) = split_selector(q.trim())?;
    let selector = selector(select)?;
    let limit = params
        .get("limit")
        .map_or(Ok(100), |v| v.parse::<usize>().map_err(|_| invalid()))?;
    if !(1..=5000).contains(&limit) {
        return Err(err(400, "invalid limit"));
    }
    let mut lines = read(db, id, start, end)?;
    lines.retain(|l| matches(&selector, &l.labels));
    if categorize {
        for line in &mut lines {
            line.metadata = line
                .labels
                .iter()
                .filter(|(k, _)| !line.stream.contains_key(*k))
                .map(|(k, v)| (k.clone(), v.clone()))
                .collect();
        }
    }
    pipeline(&mut lines, pipe, false)?;
    match get(params, "direction").to_lowercase().as_str() {
        "forward" => {}
        "backward" | "" => lines.reverse(),
        _ => return Err(err(400, "invalid direction")),
    }
    let mut streams = BTreeMap::<Labels, Vec<Value>>::new();
    for mut line in lines.into_iter().take(limit) {
        if categorize {
            line.metadata.retain(|k, _| line.labels.contains_key(k));
            line.stream.retain(|k, _| line.labels.contains_key(k));
            let mut parsed = line.labels;
            parsed.retain(|k, _| !line.stream.contains_key(k) && !line.metadata.contains_key(k));
            let mut extra = json!({});
            if !line.metadata.is_empty() {
                extra["structuredMetadata"] = json!(line.metadata)
            }
            if !parsed.is_empty() {
                extra["parsed"] = json!(parsed)
            }
            streams.entry(line.stream).or_default().push(json!([
                line.at.to_string(),
                line.body,
                extra
            ]));
        } else {
            streams
                .entry(line.labels)
                .or_default()
                .push(json!([line.at.to_string(), line.body]));
        }
    }
    let result = streams
        .into_iter()
        .map(|(stream, values)| json!({"stream":stream,"values":values}))
        .collect::<Vec<_>>();
    let mut data = json!({"resultType":"streams","result":result});
    if categorize {
        data["encodingFlags"] = json!(["categorize-labels"])
    }
    Ok(data)
}

pub(super) fn metric(
    db: &telemetry::Connection,
    id: &str,
    q: &str,
    w: &Window,
) -> Result<(Expr, Series)> {
    if q.len() > 16384 {
        return Err(err(400, "query too long"));
    }
    let mut series = Series::new();
    let mut query = String::new();
    let mut rest = q;
    let mut index = 0;
    let head = Regex::new(r"(?s)([a-z_]+)\s*\(\s*((?:[0-9.]+\s*,\s*)?)$").unwrap();
    let tail = Regex::new(
        r"(?s)^\[([^\]]+)\]\s*(?:offset\s+([0-9a-z.]+)\s*)?\)\s*(?:(by|without)\s*\(([^)]*)\))?",
    )
    .unwrap();
    let mut total = 0;
    loop {
        let (prefix, after) = stages::split(rest, '{');
        if after.is_empty() {
            query.push_str(rest);
            break;
        }
        index += 1;
        if index > 100 {
            return Err(validation("too many log selectors"));
        }
        let function = head.captures(prefix).ok_or_else(invalid)?;
        query.push_str(&prefix[..function.get(0).unwrap().start()]);
        let (select, pipe) = split_selector(after)?;
        let selector = selector(select)?;
        let (pipe, suffix) = stages::split(pipe, '[');
        let args = tail.captures(suffix).ok_or_else(invalid)?;
        rest = &suffix[args[0].len()..];
        let width = duration(&args[1])?;
        let offset = args
            .get(2)
            .map(|s| duration(s.as_str()))
            .transpose()?
            .unwrap_or(0);
        let mut lines = read(db, id, w.start - width - offset, w.end - offset)?;
        total += lines.len();
        if total > 200000 {
            return Err(validation("too many log lines"));
        }
        lines.retain(|l| matches(&selector, &l.labels));
        pipeline(&mut lines, pipe, true)?;
        if lines.iter().any(|l| l.labels.contains_key("__error__")) {
            return Err(validation("pipeline error"));
        }
        let op = match &function[1] {
            "bytes_over_time" => "sum_over_time",
            "bytes_rate" => "rate",
            other => other,
        };
        let name = format!("__logql_{index}__");
        query.push_str(&format!("{op}({}{name}[{}]", &function[2], &args[1]));
        if let Some(off) = args.get(2) {
            query.push_str(&format!(" offset {}", off.as_str()));
        }
        query.push(')');
        let group = args.get(3).map(|g| g.as_str() == "by");
        let labels = args
            .get(4)
            .map(|v| {
                v.as_str()
                    .split(',')
                    .map(str::trim)
                    .collect::<BTreeSet<_>>()
            })
            .unwrap_or_default();
        for mut line in lines {
            if let Some(keep) = group {
                line.labels
                    .retain(|k, _| labels.contains(k.as_str()) == keep);
            }
            if function[1].starts_with("bytes_") {
                line.value = line.body.len() as f64;
            }
            line.labels.insert("__name__".into(), name.clone());
            series
                .entry(line.labels)
                .or_default()
                .push((line.at / 1000000, line.value));
        }
        // Absent series inherit equality matchers, even when the pipeline discarded all rows.
        if op == "absent_over_time" {
            let values = selector
                .matchers
                .matchers
                .iter()
                .filter(|m| m.op == promql_parser::label::MatchOp::Equal)
                .map(|m| format!("{}={}", m.name, json!(m.value)))
                .collect::<Vec<_>>();
            if !values.is_empty() {
                let pos = query.rfind(&name).unwrap() + name.len();
                query.insert_str(pos, &format!("{{{}}}", values.join(",")));
            }
        }
    }
    if index == 0 {
        return Err(err(400, "expected selector"));
    }
    Ok((parse_expr(&query)?, series))
}

fn field_type(values: &BTreeSet<String>) -> &'static str {
    if values.iter().all(|v| v.parse::<i64>().is_ok()) {
        "int"
    } else if values.iter().all(|v| v.parse::<f64>().is_ok()) {
        "float"
    } else if values.iter().all(|v| {
        matches!(
            v.as_str(),
            "1" | "0"
                | "t"
                | "T"
                | "true"
                | "True"
                | "TRUE"
                | "f"
                | "F"
                | "false"
                | "False"
                | "FALSE"
        )
    }) {
        "boolean"
    } else if values
        .iter()
        .all(|v| promql_parser::util::parse_duration(v).is_ok())
    {
        "duration"
    } else {
        "string"
    }
}

pub(super) fn metadata(
    db: &telemetry::Connection,
    id: &str,
    endpoint: &str,
    selectors: &[VectorSelector],
    start: i64,
    end: i64,
) -> Result {
    let mut fields = BTreeMap::<String, BTreeSet<String>>::new();
    let mut streams = BTreeSet::new();
    let mut vals = BTreeSet::new();
    let mut sizes = [0; 8];
    let mut entries = 0;
    let mut bytes = 0;
    if end > start {
        let span = (end - start) * 1_000_000;
        for row in read(db, id, start, end)?.into_iter().rev() {
            if !selectors.is_empty() && !selectors.iter().any(|s| matches(s, &row.labels)) {
                continue;
            }
            if endpoint == "index/stats" {
                entries += 1;
                bytes += row.body.len();
                streams.insert(row.stream);
                continue;
            }
            let slice = (((end * 1_000_000 - row.at) * 8 / span) as usize).min(7);
            if sizes[slice] >= 500 {
                continue;
            }
            sizes[slice] += 1;
            match endpoint {
                "series" => {
                    streams.insert(row.stream);
                }
                "labels" | "label" => {
                    vals.extend(row.stream.into_keys());
                    vals.insert("detected_level".to_string());
                }
                "detected_fields" => {
                    for (key, value) in row.labels {
                        if !row.stream.contains_key(&key) {
                            fields.entry(key).or_default().insert(value);
                        }
                    }
                }
                _ => {
                    if let Some(value) = row
                        .labels
                        .get(endpoint.split('/').nth(1).unwrap_or_default())
                    {
                        vals.insert(value.clone());
                    }
                }
            }
        }
    }
    Ok(match endpoint {
        "index/stats" => {
            json!({"entries":entries,"streams":streams.len(),"chunks":streams.len(),"bytes":bytes})
        }
        "detected_fields" => {
            let fields=fields.into_iter().map(|(key,values)|json!({"label":key,"type":field_type(&values),"cardinality":values.len()})).collect::<Vec<_>>();
            json!({"limit":fields.len(),"fields":fields})
        }
        "series" => json!({"status":"success","data":streams}),
        _ => json!({"status":"success","data":vals}),
    })
}
