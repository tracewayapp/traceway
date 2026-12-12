use super::*;
use regex::Regex;

pub(super) struct Line {
    pub stream: Labels,
    pub labels: Labels,
    at: i64,
    body: String,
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

fn pipeline(rows: &mut Vec<Line>, s: &str) -> Result<()> {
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
            let (stage, next) = r.split_at(r.find('|').unwrap_or(r.len()));
            if stage.trim() == "json" {
                for line in rows.iter_mut() {
                    if let Ok(Value::Object(map)) = serde_json::from_str(&line.body) {
                        for (k, v) in map {
                            let mut k = escaped(&k);
                            if line.labels.contains_key(&k) {
                                k.push_str("_extracted")
                            }
                            line.labels.insert(
                                k,
                                v.as_str()
                                    .map(String::from)
                                    .unwrap_or_else(|| v.to_string()),
                            );
                        }
                    } else {
                        line.labels
                            .insert("__error__".into(), "JSONParserErr".into());
                    }
                }
            } else {
                let filter = selector(&format!("{{{stage}}}"))?;
                rows.retain(|l| matches(&filter, &l.labels));
            }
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
    pipeline(&mut lines, pipe)?;
    match get(params, "direction").to_lowercase().as_str() {
        "forward" => {}
        "backward" | "" => lines.reverse(),
        _ => return Err(err(400, "invalid direction")),
    }
    let mut streams = BTreeMap::<Labels, Vec<Value>>::new();
    for line in lines.into_iter().take(limit) {
        streams
            .entry(line.labels)
            .or_default()
            .push(json!([line.at.to_string(), line.body]));
    }
    let result = streams
        .into_iter()
        .map(|(stream, values)| json!({"stream":stream,"values":values}))
        .collect::<Vec<_>>();
    Ok(json!({"resultType":"streams","result":result}))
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
    pipeline(&mut lines, pipe)?;
    let mut series = Series::new();
    for line in lines {
        series
            .entry(line.labels)
            .or_default()
            .push((line.at / 1000000, 1.));
    }
    Ok((expr, series))
}
