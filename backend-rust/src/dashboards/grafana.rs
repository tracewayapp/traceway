use super::*;
use plan::field;
use regex::Regex;
use std::collections::HashMap;
use std::sync::LazyLock;

fn unit(s: &str) -> &str {
    match s {
        "percent" | "percentunit" => "%",
        "bytes" | "decbytes" => "By",
        "deckbytes" => "KiBy",
        "decmbytes" => "MiBy",
        "decgbytes" => "GiBy",
        "seconds" => "s",
        "reqps" => "req/s",
        "short" | "none" => "",
        _ => s,
    }
}

const MAX_QUERY: usize = 16384;
static TEMPLATE_VARIABLE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"\$\{?[A-Za-z_]\w*|\[\[[A-Za-z_]\w*(?::[^\]]+)?\]\]").unwrap());
static VARIABLE_NAME: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"^(?:\$(\w+)|\$\{(\w+)(?::regex)?\}|\[\[(\w+)(?::regex)?\]\])$").unwrap()
});

/// Go's strconv.Quote, so a bound matcher reads as the saved selection.
pub(super) fn quote(s: &str) -> String {
    let mut out = String::from('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\x07' => out.push_str("\\a"),
            '\x08' => out.push_str("\\b"),
            '\x0c' => out.push_str("\\f"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\x0b' => out.push_str("\\v"),
            c if (c as u32) < 0x20 || c == '\x7f' => out += &format!("\\x{:02x}", c as u32),
            c => out.push(c),
        }
    }
    out.push('"');
    out
}
/// Go's regexp.QuoteMeta.
fn quote_meta(s: &str) -> String {
    let mut out = String::new();
    for c in s.chars() {
        if r"\.+*?()|[]{}^$".contains(c) {
            out.push('\\')
        }
        out.push(c)
    }
    out
}
fn reference_name(r: &str) -> String {
    VARIABLE_NAME
        .captures(r)
        .map(|m| {
            m.iter()
                .skip(1)
                .flatten()
                .map(|g| g.as_str())
                .collect::<String>()
        })
        .unwrap_or_default()
}

struct Selection {
    exact: String,
    pattern: String,
}
#[derive(Default)]
struct Variables {
    sources: HashMap<String, String>,
    values: HashMap<String, Selection>,
}
impl Variables {
    fn new(root: &Value) -> Self {
        let mut v = Variables::default();
        for input in root["__inputs"].as_array().into_iter().flatten() {
            if field(input, "type") == "datasource" {
                v.sources
                    .insert(field(input, "name").into(), field(input, "pluginId").into());
            }
        }
        for variable in root["templating"]["list"].as_array().into_iter().flatten() {
            let name = field(variable, "name");
            if field(variable, "type") == "datasource" {
                if let Some(plugin) = variable["query"].as_str() {
                    v.sources.insert(name.into(), plugin.into());
                }
                continue;
            }
            let current = &variable["current"]["value"];
            let mut values: Vec<String> = match current {
                Value::String(s) => vec![s.clone()],
                Value::Array(_) => match serde_json::from_value(current.clone()) {
                    Ok(list) => list,
                    Err(_) => continue,
                },
                _ => continue,
            };
            if name.is_empty() || name.starts_with("__") || values.is_empty() {
                continue;
            }
            let exact = if values.len() == 1 {
                quote(&values[0])
            } else {
                String::new()
            };
            if values
                .iter()
                .any(|s| s.is_empty() || s == "$__all" || TEMPLATE_VARIABLE.is_match(s))
            {
                continue;
            }
            for s in &mut values {
                *s = quote_meta(s)
            }
            v.values.insert(
                name.into(),
                Selection {
                    exact,
                    pattern: quote(&values.join("|")),
                },
            );
        }
        v
    }
    /// Prefers the target's data source in mixed panels. Classic exports refer to
    /// an external input or a data source variable instead of a plugin type.
    fn datasource(&self, target: &Value, panel: &Value) -> String {
        for ds in [&target["datasource"], &panel["datasource"]] {
            let (kind, uid) = match ds {
                Value::String(s) => ("", s.as_str()),
                Value::Object(_) => (field(ds, "type"), field(ds, "uid")),
                _ => ("", ""),
            };
            if !kind.is_empty() {
                return kind.to_lowercase();
            }
            if let Some(plugin) = self
                .sources
                .get(&reference_name(uid))
                .filter(|p| !p.is_empty())
            {
                return plugin.to_lowercase();
            }
            let uid = uid.to_lowercase();
            if matches!(uid.as_str(), "loki" | "prometheus" | "tempo") {
                return uid;
            }
        }
        String::new()
    }
    // Only bind whole matcher operands. Formatting arbitrary query text would
    // also change template code, regex captures and Grafana's built-in macros.
    fn bind(&self, m: &str) -> Option<String> {
        let i = m.find(['"', '`', '\''])?;
        let b = m.as_bytes();
        if i == 0 || quoted_end(m, i) != m.len() || b[m.len() - 1] != b[i] || m.len() - i < 3 {
            return None;
        }
        let selected = self.values.get(&reference_name(&m[i + 1..m.len() - 1]))?;
        let prefix = m[..i].trim();
        if prefix.ends_with("=~") || prefix.ends_with("!~") {
            return Some(format!("{prefix}{}", selected.pattern));
        }
        if !selected.exact.is_empty() && prefix.ends_with('=') {
            return Some(format!("{prefix}{}", selected.exact));
        }
        None
    }
    fn split(&self, body: &str) -> Option<(Vec<String>, Vec<String>, Vec<String>)> {
        let (mut kept, mut removed, mut pinned) = (vec![], vec![], vec![]);
        let mut size = 0;
        let mut add = |m: &str| {
            let m = m.trim();
            if m.is_empty() {
            } else if uses_template_variable(m) {
                if let Some(bound) = self.bind(m) {
                    size += bound.len();
                    kept.push(bound);
                    pinned.push(m.to_string());
                } else {
                    removed.push(m.to_string())
                }
            } else {
                kept.push(m.to_string())
            }
            size
        };
        let b = body.as_bytes();
        let (mut start, mut j) = (0, 0);
        while j < b.len() {
            match b[j] {
                b'"' | b'\'' | b'`' => j = quoted_end(body, j),
                b',' => {
                    if add(&body[start..j]) > MAX_QUERY {
                        return None;
                    }
                    j += 1;
                    start = j;
                }
                _ => j += 1,
            }
        }
        if add(&body[start..]) > MAX_QUERY {
            return None;
        }
        Some((kept, removed, pinned))
    }
    fn rewrite(&self, expr: &str) -> (String, Vec<String>, Vec<String>) {
        let mut out = String::new();
        let (mut dropped, mut pinned) = (vec![], vec![]);
        let b = expr.as_bytes();
        let mut i = 0;
        while i < b.len() {
            if out.len() > MAX_QUERY {
                return (expr.into(), vec![], vec![]);
            }
            match b[i] {
                b'"' | b'\'' | b'`' => {
                    let end = quoted_end(expr, i);
                    out += &expr[i..end];
                    i = end;
                }
                b'$' if b.get(i + 1) == Some(&b'{') => {
                    let Some(end) = expr[i..].find('}') else {
                        out += &expr[i..];
                        return (out, dropped, pinned);
                    };
                    out += &expr[i..=i + end];
                    i += end + 1;
                }
                b'{' => {
                    let Some((body, end)) = selector_body(expr, i) else {
                        out += &expr[i..];
                        return (out, dropped, pinned);
                    };
                    let Some((kept, removed, bound)) = self.split(body) else {
                        return (expr.into(), vec![], vec![]);
                    };
                    if removed.is_empty() && bound.is_empty() {
                        out += &expr[i..=end];
                    } else {
                        out += &format!("{{{}}}", kept.join(", "));
                        dropped.extend(removed);
                        pinned.extend(bound);
                    }
                    i = end + 1;
                }
                _ => {
                    let len = expr[i..].chars().next().map_or(1, char::len_utf8);
                    out += &expr[i..i + len];
                    i += len;
                }
            }
        }
        (out, dropped, pinned)
    }
}
/// The index just past the string literal starting at i, or the end of s when it
/// is not closed. Backquoted strings have no escapes.
fn quoted_end(s: &str, i: usize) -> usize {
    let b = s.as_bytes();
    let q = b[i];
    let mut j = i + 1;
    while j < b.len() {
        if b[j] == b'\\' && q != b'`' {
            j += 1;
        } else if b[j] == q {
            return j + 1;
        }
        j += 1;
    }
    s.len()
}
fn selector_body(s: &str, open: usize) -> Option<(&str, usize)> {
    let b = s.as_bytes();
    let mut j = open + 1;
    while j < b.len() {
        match b[j] {
            b'"' | b'\'' | b'`' => j = quoted_end(s, j),
            b'}' => return Some((&s[open + 1..j], j)),
            _ => j += 1,
        }
    }
    None
}
/// Whether a matcher's value names a variable other than the dashboard's own.
fn uses_template_variable(m: &str) -> bool {
    let b = m.as_bytes();
    let mut j = 0;
    while j < b.len() {
        if matches!(b[j], b'"' | b'\'' | b'`') {
            if j == 0 {
                j = quoted_end(m, j);
                continue;
            }
            return TEMPLATE_VARIABLE
                .find_iter(&m[j..quoted_end(m, j)])
                .any(|v| {
                    !matches!(
                        v.as_str().trim_start_matches(['$', '{']),
                        "__interval"
                            | "__interval_ms"
                            | "__rate_interval"
                            | "__rate_interval_ms"
                            | "__range"
                            | "__range_ms"
                            | "__range_s"
                            | "__auto"
                    )
                });
        }
        j += 1;
    }
    false
}

fn first_label(list: &str) -> &str {
    list.split(',')
        .map(str::trim)
        .find(|l| !l.is_empty())
        .unwrap_or_default()
}
fn fallback(expr: &str, legend: &str, panel: &str, warnings: &mut Vec<String>) -> Option<Value> {
    static PREFIX: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"^(sum|avg|max|min|count)\s*(by\s*\(([^)]*)\)\s*)?\(").unwrap()
    });
    static BY: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"\)\s*by\s*\(([^)]*)\)\s*$").unwrap());
    static RATE: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"^(rate|irate|increase|delta|deriv)\s*\(").unwrap());
    static NAME: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"^([a-zA-Z_:][a-zA-Z0-9_:.]*)").unwrap());
    static LABEL: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r#"([a-zA-Z_][a-zA-Z0-9_]*)\s*(=~|!~|!=|=)\s*"((?:[^"\\]|\\.)*)""#).unwrap()
    });
    let mut rest = expr.to_string();
    let mut agg = "avg".to_string();
    let mut group = String::new();
    loop {
        if let Some(m) = PREFIX.captures(&rest) {
            agg = m[1].to_string();
            if let Some(g) = m.get(3).filter(|g| !g.as_str().is_empty()) {
                group = first_label(g.as_str()).into()
            }
            let next = rest[m[0].len()..].trim();
            rest = next.strip_suffix(')').unwrap_or(next).to_string();
            if group.is_empty()
                && let Some(b) = BY.captures(expr)
            {
                group = first_label(&b[1]).into()
            }
            continue;
        }
        if let Some(m) = RATE.captures(&rest) {
            warnings.push(format!(
                "Approximated {}() in {panel} with the {agg} aggregation over time buckets.",
                &m[1]
            ));
            let next = rest[m[0].len()..].trim();
            let mut next = next.strip_suffix(')').unwrap_or(next);
            if let Some(i) = next.rfind('[') {
                next = &next[..i]
            }
            rest = next.to_string();
            continue;
        }
        break;
    }
    let rest = rest.trim();
    let Some(name) = NAME.find(rest) else {
        warnings.push(format!(
            "Skipped a query of {panel}: could not extract a metric name from {}.",
            quote(expr)
        ));
        return None;
    };
    let mut source = json!({"type":"metric","name":name.as_str(),"aggregation":agg});
    if let Some(start) = rest.find('{')
        && let Some(end) = rest[start..].find('}').filter(|e| *e > 0)
    {
        for m in LABEL.captures_iter(&rest[start..=start + end]) {
            if &m[2] != "=" {
                warnings.push(format!(
                    "Dropped the {}{}\"{}\" matcher in {panel}: only exact matches are supported.",
                    &m[1], &m[2], &m[3]
                ));
                continue;
            }
            source["tagFilters"][&m[1]] = json!(&m[3]);
        }
    }
    if !group.is_empty() {
        source["groupBy"] = json!(group)
    }
    let legend = legend.trim();
    if !legend.is_empty() && !legend.contains("{{") {
        source["label"] = json!(legend)
    }
    Some(source)
}
impl Variables {
    /// Keeps a Tempo panel's TraceQL metrics query as a traceql source. A
    /// search, or a query builder target, finds traces, which a widget cannot
    /// draw.
    fn tempo(&self, target: &Value, panel: &str) -> (Option<Value>, String) {
        let skipped = |why: &str| (None, format!("Skipped a Tempo query of {panel}: {why}."));
        let text = |k: &str| match &target[k] {
            Value::Null => Some(String::new()),
            Value::String(s) => Some(s.clone()),
            _ => None,
        };
        let (Some(query_type), Some(query)) = (text("queryType"), text("query")) else {
            return skipped("only TraceQL queries written as text can be converted");
        };
        if !query_type.is_empty() && query_type != "traceql" {
            return skipped("only TraceQL queries written as text can be converted");
        }
        let mode = match text("metricsQueryType") {
            Some(m) if matches!(m.as_str(), "" | "range" | "instant") => m,
            _ => return skipped("expected range or instant mode"),
        };
        let query = query.trim();
        if query.is_empty() {
            return skipped("no TraceQL text");
        }
        let too_long = format!("the query exceeds {MAX_QUERY} bytes");
        if query.len() > MAX_QUERY {
            return skipped(&too_long);
        }
        let (b, mut out, mut pinned) = (query.as_bytes(), Vec::new(), Vec::new());
        let mut i = 0;
        while i < b.len() {
            if b[i] != b'"' && b[i] != b'`' {
                if out.len() == MAX_QUERY {
                    return skipped(&too_long);
                }
                out.push(b[i]);
                i += 1;
                continue;
            }
            let end = quoted_end(query, i);
            let mut operand = &query[i..end];
            if operand.len() < 2 || operand.as_bytes()[operand.len() - 1] != b[i] {
                return skipped("unterminated string");
            }
            if TEMPLATE_VARIABLE.is_match(operand) {
                let reference = &operand[1..operand.len() - 1];
                let prefix = query[..i].trim();
                let selected = self.values.get(&reference_name(reference));
                operand = match selected {
                    Some(s) if prefix.ends_with("=~") || prefix.ends_with("!~") => &s.pattern,
                    Some(s) if !s.exact.is_empty() && prefix.ends_with('=') => &s.exact,
                    _ => {
                        return skipped(
                            "it uses an embedded variable or a variable without a saved selection. Traceway has no dashboard variables",
                        );
                    }
                };
                pinned.push(reference.to_string());
            }
            if operand.len() > MAX_QUERY - out.len() {
                return skipped(&too_long);
            }
            out.extend_from_slice(operand.as_bytes());
            i = end;
        }
        let query = String::from_utf8(out).unwrap_or_default();
        if TEMPLATE_VARIABLE.is_match(&query) {
            return skipped("unresolved dashboard variable");
        }
        match query::traceql_metrics(&query) {
            Err(e) => return skipped(&e),
            Ok(false) => {
                return skipped(
                    "it searches traces, and a widget charts TraceQL metrics queries only",
                );
            }
            Ok(true) => {}
        }
        let mut source = json!({"type":"traceql","query":query});
        if mode == "instant" {
            source["instant"] = json!(true);
        }
        let legend = field(target, "legendFormat").trim();
        if !matches!(legend, "" | "__auto") && !legend.contains("{{") {
            source["label"] = json!(legend)
        }
        if pinned.is_empty() {
            return (Some(source), String::new());
        }
        (
            Some(source),
            format!(
                "Fixed {} at the saved selection in {panel}. Traceway has no dashboard variables.",
                pinned.join(", ")
            ),
        )
    }
}
fn flatten<'a>(input: &'a Value, out: &mut Vec<&'a Value>) {
    for panel in input.as_array().into_iter().flatten() {
        if field(panel, "type") == "row" {
            flatten(&panel["panels"], out)
        } else {
            out.push(panel)
        }
    }
}
fn convert_panel(
    panel: &Value,
    vars: &Variables,
    warnings: &mut Vec<String>,
) -> Result<Option<Widget>> {
    let title = field(panel, "title").trim();
    let label = if title.is_empty() {
        "untitled panel".into()
    } else {
        format!("panel {}", quote(title))
    };
    let typ = match field(panel, "type") {
        "timeseries" | "graph" | "state-timeline" => "line_chart",
        "stat" | "singlestat" => "single_value",
        "gauge" | "bargauge" => "gauge",
        "barchart" | "bar chart" => "bar_chart",
        "table" | "table-old" => "table",
        "piechart" => {
            warnings.push(format!(
                "Converted {label} from a pie chart to a bar chart."
            ));
            "bar_chart"
        }
        x => {
            warnings.push(format!(
                "Skipped {label}: unsupported panel type {}.",
                quote(x)
            ));
            return Ok(None);
        }
    };
    let mut sources = vec![];
    for target in panel["targets"].as_array().into_iter().flatten() {
        if target["hide"] == true {
            continue;
        }
        let ds = vars.datasource(target, panel);
        if ds == "tempo" || matches!(ds.as_str(), "" | "mixed") && target["queryType"] == "traceql"
        {
            let (source, warning) = vars.tempo(target, &label);
            if !warning.is_empty() {
                warnings.push(warning);
            }
            if let Some(source) = source {
                if source["instant"] != true
                    && let Value::String(step) = &target["step"]
                    && !step.trim().is_empty()
                {
                    warnings.push(format!(
                        "The TraceQL query in {label} uses the dashboard interval instead of Grafana's step {}.",
                        quote(step)
                    ));
                }
                sources.push(source);
            }
            continue;
        }
        let mut expr = field(target, "expr").trim().to_string();
        if expr.is_empty() {
            continue;
        }
        if !matches!(ds.as_str(), "" | "prometheus" | "loki") {
            warnings.push(format!(
                "Skipped a query of {label}: only Prometheus, Loki and Tempo queries can be converted."
            ));
            continue;
        }
        let log = ds == "loki";
        let problem = |q: &str| -> Result<()> {
            let (checked, prefix) = if log {
                (query::validate_logql_widget(q), "LogQL: ")
            } else {
                (query::validate_widget(q), "PromQL: ")
            };
            checked.map_err(|e| {
                err(
                    e.status(),
                    e.message().strip_prefix(prefix).unwrap_or(&e.message()),
                )
            })
        };
        let mut result = problem(&expr);
        if result.as_ref().is_err_and(|e| e.status() < 500) && expr.len() <= MAX_QUERY {
            let (trimmed, dropped, pinned) = vars.rewrite(&expr);
            if (!dropped.is_empty() || !pinned.is_empty())
                && trimmed.len() <= MAX_QUERY
                && problem(&trimmed).is_ok()
            {
                if !pinned.is_empty() {
                    warnings.push(format!("Fixed {} at the saved selection in {label}. Traceway has no dashboard variables.", pinned.join(", ")));
                }
                if !dropped.is_empty() {
                    warnings.push(format!("Dropped {} from a query of {label}: the query no longer filters on those variables and may show more data.", dropped.join(", ")));
                }
                expr = trimmed;
                result = Ok(());
            }
        }
        let problem = match result {
            Ok(()) => {
                let mut source = json!({"type":if log {"logql"} else {"promql"},"query":expr});
                let legend = field(target, "legendFormat").trim();
                if !matches!(legend, "" | "__auto") && !legend.contains("{{") {
                    source["label"] = json!(legend)
                }
                sources.push(source);
                continue;
            }
            Err(e) if e.status() >= 500 => return Err(e),
            Err(e) => e.message().to_owned(),
        };
        if log {
            warnings.push(format!("Skipped a Loki query of {label}: {problem}."));
            continue;
        }
        warnings.push(format!(
            "Unwrapped a query of {label} into a metric source: {problem}."
        ));
        if let Some(source) = fallback(&expr, field(target, "legendFormat"), &label, warnings) {
            sources.push(source)
        }
    }
    if sources.is_empty() {
        warnings.push(format!("Skipped {label}: no convertible queries."));
        return Ok(None);
    }
    if matches!(typ, "single_value" | "gauge") {
        for s in &mut sources {
            if s["aggregation"] == "avg" {
                s["aggregation"] = json!("last")
            }
        }
    }
    let grid = &panel["gridPos"];
    let span = match grid["w"].as_i64().unwrap_or_default() {
        16.. => 3,
        10.. => 2,
        _ => 1,
    };
    let size = match grid["h"].as_i64().unwrap_or_default() {
        12.. => "lg",
        8.. => "md",
        _ => "sm",
    };
    let mut config = json!({"colSpan":span,"size":size,"sources":sources});
    let u = unit(field(&panel["fieldConfig"]["defaults"], "unit"));
    if !u.is_empty() {
        config["unit"] = json!(u)
    }
    Ok(Some(Widget {
        title: if title.is_empty() { "Untitled" } else { title }.into(),
        widget_type: typ.into(),
        config,
        ..Default::default()
    }))
}
pub(super) fn convert(
    db: &Connection,
    user: i64,
    org: i64,
    ids: &[String],
    input: &Value,
) -> Result {
    if input.is_null() {
        return Err(invalid());
    }
    if !matches!(input["kind"], Value::Null | Value::String(_))
        || !matches!(input["spec"], Value::Null | Value::Object(_))
    {
        return Err(validation(
            "The file is not a valid Grafana dashboard export.",
        ));
    }
    let root = match input.get("dashboard").filter(|v| !v.is_null()) {
        Some(d) => d,
        None if input["kind"] == "Dashboard" && input["spec"].is_object() => &input["spec"],
        None => input,
    };
    if !root.is_object() || !root["panels"].is_null() && !root["panels"].is_array() {
        return Err(validation(
            "The file is not a valid Grafana dashboard export.",
        ));
    }
    let vars = Variables::new(root);
    let mut warnings = vec![];
    let mut def = Definition::default();
    let mut panels = vec![];
    flatten(&root["panels"], &mut panels);
    if panels.is_empty() {
        warnings
            .push("No panels found. Export the dashboard in Grafana’s Classic JSON format.".into());
    }
    for panel in panels {
        if let Some(w) = convert_panel(panel, &vars, &mut warnings)? {
            def.widgets.push(w);
        }
    }
    let refused = |message: &str| {
        Error::json(
            StatusCode::UNPROCESSABLE_ENTITY,
            json!({"error": message, "warnings": warnings}),
        )
    };
    if def.widgets.is_empty() {
        return Err(refused(
            "No panels could be converted from this Grafana dashboard.",
        ));
    }
    def.clean(true).map_err(|e| {
        if e.status() == 422 {
            refused(&e.message())
        } else {
            e
        }
    })?;
    let mut name = field(root, "title")
        .trim()
        .chars()
        .take(100)
        .collect::<String>();
    if name.is_empty() {
        name = "Imported dashboard".into()
    }
    while taken(db, org, &name, 0)? {
        name += " (imported)";
        if name.len() > 100 {
            return Err(validation("A dashboard with this name already exists."));
        }
    }
    let mut b = Board {
        id: 0,
        org,
        name,
        description: field(root, "description").trim().into(),
        def,
        key: None,
        created: String::new(),
        updated: String::new(),
    };
    b.save(db, user)?;
    b.apply(db, user, ids, false)?;
    Ok(json!({"dashboard":b.summary(),"warnings":warnings}))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn vars(doc: Value) -> Variables {
        Variables::new(&doc)
    }

    #[test]
    fn binds_saved_selections() {
        let v = vars(json!({"templating":{"list":[
            {"type":"query","name":"svc","current":{"value":"checkout"}},
            {"type":"query","name":"env","current":{"value":["a.b","c"]}},
            {"type":"query","name":"all","current":{"value":"$__all"}}
        ]}}));
        let (q, dropped, pinned) =
            v.rewrite(r#"up{service="$svc", env=~"${env}", zone="$all", job="api"}"#);
        assert_eq!(q, r#"up{service="checkout", env=~"a\\.b|c", job="api"}"#);
        assert_eq!(dropped, [r#"zone="$all""#]);
        assert_eq!(pinned, [r#"service="$svc""#, r#"env=~"${env}""#]);
        let (q, dropped, pinned) = v.rewrite(r#"up{env="$env"}"#);
        assert_eq!((q.as_str(), dropped.len(), pinned.len()), ("up{}", 1, 0));
        let (q, ..) = v.rewrite(r#"rate(up{job="api"}[$__interval])"#);
        assert_eq!(q, r#"rate(up{job="api"}[$__interval])"#);
    }

    #[test]
    fn resolves_target_before_panel() {
        let v = vars(
            json!({"__inputs":[{"type":"datasource","name":"DS_LOG","pluginId":"loki"}],
            "templating":{"list":[{"type":"datasource","name":"prom","query":"prometheus"}]}}),
        );
        let panel = json!({"datasource":{"type":"mixed"}});
        assert_eq!(
            v.datasource(&json!({"datasource":"${DS_LOG}"}), &panel),
            "loki"
        );
        assert_eq!(
            v.datasource(&json!({"datasource":{"uid":"$prom"}}), &panel),
            "prometheus"
        );
        assert_eq!(
            v.datasource(&json!({}), &json!({"datasource":"Loki"})),
            "loki"
        );
        assert_eq!(v.datasource(&json!({}), &panel), "mixed");
    }

    #[test]
    fn falls_back_to_a_named_metric() {
        let mut warnings = vec![];
        let source = fallback(
            r#"sum by (job) (rate(http_requests_total{code="200",path=~"/a"}[5m]))"#,
            "Requests",
            "panel",
            &mut warnings,
        )
        .unwrap();
        assert_eq!(
            source,
            json!({"type":"metric","name":"http_requests_total","aggregation":"sum","groupBy":"job","tagFilters":{"code":"200"},"label":"Requests"})
        );
        assert_eq!(warnings.len(), 2);
    }
}
