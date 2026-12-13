use super::*;
use plan::field;
use regex::Regex;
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
fn simplify(expr: &str) -> (String, Vec<String>) {
    let mut output = String::new();
    let mut dropped = vec![];
    let mut quote = None;
    let mut escaped = false;
    let mut selector = None;
    let mut kept = vec![];
    let mut start = 0;
    let mut cursor = 0;
    for (i, c) in expr.char_indices() {
        if let Some(q) = quote {
            if escaped {
                escaped = false
            } else if c == '\\' && q != '`' {
                escaped = true
            } else if q == c {
                quote = None
            }
            continue;
        }
        if matches!(c, '"' | '\'' | '`') {
            quote = Some(c);
            continue;
        }
        if c == '{' && !expr[..i].ends_with('$') {
            output.push_str(&expr[cursor..i]);
            selector = Some((i, dropped.len()));
            kept.clear();
            start = i + 1;
        } else if let Some((pos, n)) = selector
            && matches!(c, ',' | '}')
        {
            let item = expr[start..i].trim();
            if query::unsupported_variable(item) {
                dropped.push(item.to_owned())
            } else if !item.is_empty() {
                kept.push(item)
            }
            start = i + 1;
            if c == '}' {
                if dropped.len() == n {
                    output.push_str(&expr[pos..=i])
                } else {
                    output.push('{');
                    output += &kept.join(", ");
                    output.push('}')
                }
                cursor = i + 1;
                selector = None;
            }
        } else if selector.is_none() {
            continue;
        }
    }
    if dropped.is_empty() {
        return (expr.into(), dropped);
    }
    output.push_str(&expr[cursor..]);
    (output, dropped)
}
fn fallback(expr: &str, panel: &str, warnings: &mut Vec<String>) -> Option<Value> {
    static WRAP: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"^(sum|avg|max|min|count|rate|irate|increase|delta|deriv)\s*(?:by\s*\(([^)]*)\)\s*)?\(").unwrap()
    });
    static NAME: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"^[a-zA-Z_:][a-zA-Z0-9_:.]*").unwrap());
    static LABEL: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r#"([a-zA-Z_][a-zA-Z0-9_]*)\s*(=~|!~|!=|=)\s*"((?:[^"\\]|\\.)*)""#).unwrap()
    });
    let mut rest = expr;
    let mut agg = "avg";
    let mut group = "";
    while let Some(m) = WRAP.captures(rest) {
        let func = m.get(1)?.as_str();
        if matches!(func, "rate" | "irate" | "increase" | "delta" | "deriv") {
            warnings.push(format!(
                "Approximated {func}() in {panel} with the {agg} aggregation over time buckets."
            ));
        } else {
            agg = func;
        }
        if let Some(g) = m.get(2) {
            group = g.as_str().split(',').next()?.trim()
        }
        rest = rest[m.get(0)?.end()..].trim();
    }
    let Some(name) = NAME.find(rest) else {
        warnings.push(format!(
            "Skipped a query of {panel}: could not extract a metric name from {expr:?}."
        ));
        return None;
    };
    let mut source = json!({"name":name.as_str(),"type":"metric","aggregation":agg});
    if !group.is_empty() {
        source["groupBy"] = json!(group)
    }
    for m in LABEL.captures_iter(rest) {
        if &m[2] == "=" {
            source["tagFilters"][&m[1]] = json!(&m[3]);
        } else {
            warnings.push(format!(
                "Dropped the {} matcher in {panel}: only exact matches are supported.",
                &m[0]
            ))
        }
    }
    Some(source)
}
fn panels(input: &Value, widgets: &mut Vec<Widget>, warnings: &mut Vec<String>) -> Result<()> {
    for panel in input.as_array().into_iter().flatten() {
        let title = field(panel, "title").trim();
        let label = if title.is_empty() {
            "untitled panel".into()
        } else {
            format!("panel {title:?}")
        };
        let typ = match field(panel, "type") {
            "row" => {
                panels(&panel["panels"], widgets, warnings)?;
                continue;
            }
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
                warnings.push(format!("Skipped {label}: unsupported panel type {x:?}."));
                continue;
            }
        };
        let mut sources = vec![];
        for target in panel["targets"].as_array().into_iter().flatten() {
            let expr = field(target, "expr").trim();
            if target["hide"] == true || expr.is_empty() {
                continue;
            }
            if [target, panel]
                .iter()
                .map(|t| field(&t["datasource"], "type"))
                .find(|t| !t.is_empty())
                .is_some_and(|t| t != "prometheus")
            {
                warnings.push(format!(
                    "Skipped a query of {label}: only Prometheus queries can be converted."
                ));
                continue;
            }
            let mut source = match query::validate_widget(expr) {
                Ok(()) => json!({"type":"promql","query":expr}),
                Err(e) => {
                    let (trimmed, dropped) = simplify(expr);
                    if !dropped.is_empty() && query::validate_widget(&trimmed).is_ok() {
                        warnings.push(format!("Dropped {} from a query of {label}: Traceway has no dashboard variables, so the query no longer filters on them. This can show more than the variable's All value did when it had a custom All value.",dropped.join(", ")));
                        json!({"type":"promql","query":trimmed})
                    } else {
                        warnings.push(format!(
                            "Unwrapped a query of {label} into a metric source: {}.",
                            e.1
                        ));
                        let Some(mut item) = fallback(expr, &label, warnings) else {
                            continue;
                        };
                        if matches!(typ, "single_value" | "gauge") && item["aggregation"] == "avg" {
                            item["aggregation"] = json!("last")
                        }
                        item
                    }
                }
            };
            let legend = field(target, "legendFormat").trim();
            if !matches!(legend, "" | "__auto") && !legend.contains("{{") {
                source["label"] = json!(legend)
            }
            sources.push(source);
        }
        if sources.is_empty() {
            warnings.push(format!("Skipped {label}: no convertible queries."));
            continue;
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
        let mut config = json!({"sources":sources,"colSpan":span,"size":size});
        let u = unit(field(&panel["fieldConfig"]["defaults"], "unit"));
        if !u.is_empty() {
            config["unit"] = json!(u)
        }
        widgets.push(Widget {
            title: if title.is_empty() { "Untitled" } else { title }.into(),
            widget_type: typ.into(),
            config,
            ..Default::default()
        });
        if widgets.len() > 100 {
            return Err(validation("A dashboard can have at most 100 widgets."));
        }
    }
    Ok(())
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
    let root = input
        .get("dashboard")
        .filter(|v| !v.is_null())
        .unwrap_or(input);
    if !root.is_object() || !root["panels"].is_null() && !root["panels"].is_array() {
        return Err(validation(
            "The file is not a valid Grafana dashboard export.",
        ));
    }
    let mut warnings = vec![];
    let mut def = Definition::default();
    panels(&root["panels"], &mut def.widgets, &mut warnings)?;
    if def.widgets.is_empty() {
        return Err(validation(
            "No panels could be converted from this Grafana dashboard.",
        ));
    }
    def.clean(true)?;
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
