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

fn split_stage(s: &str) -> (&str, &str) {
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
            '|' if !quoted => return s.split_at(i),
            _ => {}
        }
    }
    (s, "")
}
fn extract(labels: &mut Labels, name: &str, value: String) {
    let mut name = escaped(name);
    if labels.contains_key(&name) {
        name.push_str("_extracted")
    }
    labels.insert(name, value);
}
fn render(rows: &mut [Line], template: &str) -> Result<()> {
    let re = Regex::new(r"\{\{\s*(\.[A-Za-z_][A-Za-z_0-9]*|__line__)\s*\}\}").unwrap();
    let mut remaining = 64 << 20;
    for line in rows {
        let mut out = String::new();
        let mut last = 0;
        for cap in re.captures_iter(template) {
            let hit = cap.get(0).unwrap();
            let text = &template[last..hit.start()];
            if text.contains("{{") {
                return Err(err(400, "invalid template"));
            }
            let value = if &cap[1] == "__line__" {
                line.body.as_str()
            } else {
                line.labels.get(&cap[1][1..]).map_or("", String::as_str)
            };
            if out.len() + text.len() + value.len() > 65536 {
                return Err(validation("template output too long"));
            }
            out.push_str(text);
            out.push_str(value);
            last = hit.end();
        }
        if template[last..].contains("{{") {
            return Err(err(400, "invalid template"));
        }
        out.push_str(&template[last..]);
        if out.len() > 65536 || out.len() > remaining {
            return Err(validation("template output too long"));
        }
        remaining -= out.len();
        line.body = out;
    }
    Ok(())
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
    } else if let Some(raw) = s.strip_prefix("regexp ") {
        let expr: String = serde_json::from_str(raw.trim()).map_err(|_| invalid())?;
        let re = Regex::new(&expr).map_err(|_| err(400, "invalid regexp"))?;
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
        let template: String = serde_json::from_str(t.trim()).map_err(|_| invalid())?;
        render(rows, &template)?;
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
    let re = Regex::new(r#"^(\|=|!=|\|~|!~)\s*("(?:\\.|[^"\\])*")"#).unwrap();
    let mut rest = s.trim();
    while !rest.is_empty() {
        if let Some(c) = re.captures(rest) {
            let needle: String = serde_json::from_str(&c[2]).map_err(|_| invalid())?;
            let include = c[1].starts_with('|');
            if c[1].ends_with('~') {
                let pattern = Regex::new(&needle).map_err(|e| err(400, &e.to_string()))?;
                rows.retain(|l| pattern.is_match(&l.body) == include)
            } else {
                rows.retain(|l| l.body.contains(&needle) == include)
            }
            rest = rest[c[0].len()..].trim_start();
        } else if let Some(r) = rest.strip_prefix('|') {
            let (command, next) = split_stage(r);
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
    for line in lines.into_iter().take(limit) {
        if categorize {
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
    let (prefix, rest) = q.split_at(q.find('{').ok_or(err(400, "expected selector"))?);
    let (select, after) = split_selector(rest)?;
    let selector = selector(select)?;
    let (pipe, suffix) = after.split_at(after.rfind('[').ok_or(err(400, "expected range"))?);
    let span = duration(suffix[1..].split_once(']').ok_or_else(invalid)?.0)?;
    let expr = parse_expr(&format!("{prefix}{{service_name=~\".+\"}}{suffix}"))?;
    let mut lines = read(db, id, w.start - span, w.end)?;
    lines.retain(|l| matches(&selector, &l.labels));
    pipeline(&mut lines, pipe, true)?;
    if lines.iter().any(|l| l.labels.contains_key("__error__")) {
        return Err(validation("pipeline error"));
    }
    let mut series = Series::new();
    for line in lines {
        series
            .entry(line.labels)
            .or_default()
            .push((line.at / 1000000, line.value));
    }
    Ok((expr, series))
}
