mod parse;
mod stages;
mod template;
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
    read_rows(db, id, timestamp(start)?, timestamp(end)?, false)
}

fn read_rows(
    db: &telemetry::Connection,
    id: &str,
    lo: String,
    hi: String,
    stream: bool,
) -> Result<Vec<Line>> {
    let range = if stream {
        "timestamp>? AND timestamp<=?"
    } else {
        "timestamp BETWEEN ? AND ?"
    };
    let mut statement=db.prepare(&format!("SELECT timestamp,service_name,body,trace_id,span_id,scope_name,severity_text,severity_number,resource_attributes,log_attributes,scope_attributes FROM log_records WHERE project_id=? AND {range} ORDER BY timestamp,id LIMIT 200001"))?;
    let mut rows = statement.query(telemetry::params![id, lo, hi])?;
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
    if s == "unpack" || s == "json" || s.starts_with("json ") {
        parse::json(
            rows,
            s.strip_prefix("json").unwrap_or_default().trim(),
            s == "unpack",
        )?;
    } else if s == "logfmt" || s.starts_with("logfmt ") {
        parse::logfmt(rows, s[6..].trim())?;
    } else if s == "decolorize" {
        let re = Regex::new(r"\x1b\[[0-9;?]*[ -/]*[@-~]").unwrap();
        for l in rows {
            l.body = re.replace_all(&l.body, "").into_owned()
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
        if !metric {
            return Err(err(400, "invalid unwrap"));
        }
        parse::unwrap(rows, label.trim())?;
    } else {
        parse::filter(rows, s)?
    }
    Ok(())
}

fn pipeline(rows: &mut Vec<Line>, s: &str, metric: bool) -> Result<()> {
    let re = Regex::new(r#"^(\|=|!=|\|~|!~|\|>|!>)\s*("(?:\\.|[^"\\])*"|`[^`]*`)"#).unwrap();
    let alternatives = Regex::new(r#"^(?:"(?:\\.|[^"\\])*"|`[^`]*`)"#).unwrap();
    let mut rest = s.trim();
    while !rest.is_empty() {
        if let Some(c) = re.captures(rest) {
            let mut tests = vec![stages::literal(&c[2])?];
            let op = c[1].to_string();
            rest = rest[c[0].len()..].trim_start();
            while let Some(more) = rest.strip_prefix("or ") {
                let cap = alternatives
                    .captures(more.trim_start())
                    .ok_or_else(invalid)?;
                tests.push(stages::literal(&cap[0])?);
                rest = more.trim_start()[cap[0].len()..].trim_start()
            }
            let include = op.starts_with('|');
            let patterns = tests
                .into_iter()
                .map(|needle| match op.as_bytes()[1] {
                    b'>' => stages::pattern(&needle, true),
                    b'~' => Regex::new(&needle).map_err(|e| err(400, &e.to_string())),
                    _ => Regex::new(&regex::escape(&needle)).map_err(|_| invalid()),
                })
                .collect::<Result<Vec<_>>>()?;
            rows.retain(|l| patterns.iter().any(|r| r.is_match(&l.body)) == include)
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

pub(super) fn nanos(raw: &str) -> Result<i64> {
    let bad = || err(400, "invalid time");
    if let Ok(n) = raw.parse::<i64>() {
        return if raw.len() <= 10 {
            n.checked_mul(1_000_000_000).ok_or_else(bad)
        } else {
            Ok(n)
        };
    }
    if raw.contains('.')
        && let Ok(n) = raw.parse::<f64>()
    {
        if !n.is_finite() {
            return Err(bad());
        }
        return (n.trunc() as i64)
            .checked_mul(1_000_000_000)
            .and_then(|secs| secs.checked_add((n.fract() * 1e9).round() as i64))
            .ok_or_else(bad);
    }
    date(raw)?.timestamp_nanos_opt().ok_or_else(bad)
}

fn stream_bound(ns: i64) -> Result<String> {
    // Go asks for (lo-1ns, hi-1ns]. Each driver truncates both parameters to its own precision.
    let scale = if cfg!(feature = "pgch") {
        1_000_000_000
    } else if cfg!(feature = "duckdb") {
        1000
    } else {
        1
    };
    let t = ns
        .checked_sub(1)
        .and_then(|x| x.div_euclid(scale).checked_mul(scale))
        .ok_or_else(invalid)?;
    Ok(stamp(DateTime::from_timestamp_nanos(t)))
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
    let forward = match get(params, "direction").to_lowercase().as_str() {
        "forward" => true,
        "backward" | "" => false,
        _ => return Err(err(400, "invalid direction")),
    };
    let ms = |t: i64| t.checked_mul(1_000_000).ok_or_else(invalid);
    let hi = get(params, "end");
    let end_ns = if hi.is_empty() { ms(end)? } else { nanos(hi)? };
    let lo = get(params, "start");
    let start_ns = if lo.is_empty() {
        end_ns.checked_sub(ms(end - start)?).ok_or_else(invalid)?
    } else {
        nanos(lo)?
    };
    if !(0..=63_158_400_000_000_000).contains(&end_ns.saturating_sub(start_ns)) {
        return Err(err(400, "invalid range"));
    }
    let mut lo = start_ns;
    let mut hi = end_ns;
    let mut window = 300_000_000_000i64;
    let mut lines = Vec::new();
    while lo < hi && lines.len() < limit {
        let (from, to) = if forward {
            (lo, hi.min(lo.saturating_add(window)))
        } else {
            (lo.max(hi.saturating_sub(window)), hi)
        };
        let mut batch = read_rows(db, id, stream_bound(from)?, stream_bound(to)?, true)?;
        batch.retain(|l| matches(&selector, &l.labels));
        if categorize {
            for line in &mut batch {
                line.metadata = line
                    .labels
                    .iter()
                    .filter(|(k, _)| !line.stream.contains_key(*k))
                    .map(|(k, v)| (k.clone(), v.clone()))
                    .collect();
            }
        }
        pipeline(&mut batch, pipe, false)?;
        if forward {
            lo = to
        } else {
            hi = from;
            batch.reverse()
        }
        lines.extend(batch.into_iter().take(limit - lines.len()));
        window = window.saturating_mul(4);
    }
    let mut streams = indexmap::IndexMap::<Labels, Vec<Value>>::new();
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

// A metric groups by streams and parsed labels. Per-record metadata is
// visible to the pipeline but only contributes to a series if the query uses it.
fn referenced_labels(expr: &Expr, names: &mut BTreeSet<String>) {
    match expr {
        Expr::Aggregate(a) => {
            if let Some(modifier) = &a.modifier {
                names.extend(modifier.labels().labels.iter().cloned());
            }
            referenced_labels(&a.expr, names);
            if let Some(param) = &a.param {
                referenced_labels(param, names);
            }
        }
        Expr::Binary(b) => {
            if let Some(modifier) = &b.modifier {
                if let Some(m) = &modifier.matching {
                    names.extend(m.labels().labels.iter().cloned());
                }
                if let Some(labels) = modifier.card.labels() {
                    names.extend(labels.labels.iter().cloned());
                }
            }
            referenced_labels(&b.lhs, names);
            referenced_labels(&b.rhs, names);
        }
        Expr::Call(f) => {
            for (i, arg) in f.args.args.iter().enumerate() {
                if let Expr::StringLiteral(lit) = arg.as_ref()
                    && ((f.func.name == "label_replace" && i == 3)
                        || (f.func.name == "label_join" && i >= 3))
                {
                    names.insert(lit.val.clone());
                }
                referenced_labels(arg, names);
            }
        }
        Expr::Paren(p) => referenced_labels(&p.expr, names),
        Expr::Unary(u) => referenced_labels(&u.expr, names),
        Expr::Subquery(s) => referenced_labels(&s.expr, names),
        _ => {}
    }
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
    let mut samples = Vec::new();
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
        for line in &mut lines {
            line.metadata = line
                .labels
                .keys()
                .filter(|k| !line.stream.contains_key(*k))
                .map(|k| (k.clone(), String::new()))
                .collect();
        }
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
            samples.push((
                line.labels,
                line.metadata,
                group == Some(true),
                (line.at / 1000000, line.value),
            ));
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
    let expression = parse_expr(&query)?;
    let mut referenced = BTreeSet::new();
    referenced_labels(&expression, &mut referenced);
    let mut series = Series::new();
    for (mut labels, metadata, grouped, sample) in samples {
        if !grouped {
            labels.retain(|name, _| !metadata.contains_key(name) || referenced.contains(name));
        }
        series.entry(labels).or_default().push(sample);
    }
    Ok((expression, series))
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
