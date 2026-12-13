use super::*;
use std::collections::HashSet;
const SIGNALS: &str = "errors messages network console navigation userActions webVitals resourceTiming longTasks routeTiming custom";
fn fields(name: &str) -> &'static str {
    match name {
        "settings" => {
            "schemaVersion enabled signals sessions replay metrics buffer triggers captures limits"
        }
        "signals" => SIGNALS,
        "sessions" => "enabled baselineSampleRate",
        "replay" => "mode sessionSampleRate maskAllInputs captureMode images",
        "metrics" => "enabled sampleRate flushSeconds",
        "buffer" => "maxBytes maxAgeSeconds replayMaxBytes persist",
        "triggers" => "id name enabled sampleRate cooldownSeconds maxPerSession steps actions",
        "steps" => "match withinSeconds count periodSeconds",
        "actions" => "type lookbackSeconds durationSeconds signals replay eventName attributes",
        "captures" => "id until lookbackSeconds signals replay",
        "event" => "type value mode",
        "match" | "any" | "all" | "not" => "event key op value values all any not",
        "attributes" => "",
        _ => "mode sampleRate minSeverity",
    }
}
// The SDK acknowledges the SHA-256 of the serialized bytes. Preserve Go field order.
pub fn render(key: &str, v: &Value) -> String {
    match v {
        Value::Array(a) => format!(
            "[{}]",
            a.iter()
                .map(|x| render(key, x))
                .collect::<Vec<_>>()
                .join(",")
        ),
        Value::Object(o) => {
            // The fields encoding/json leaves out under omitempty.
            let omitted = |k: &str, v: &Value| match v {
                Value::Null => true,
                Value::Array(a) => {
                    a.is_empty()
                        && matches!(
                            k,
                            "triggers"
                                | "captures"
                                | "steps"
                                | "actions"
                                | "values"
                                | "all"
                                | "any"
                        )
                }
                Value::Object(m) => {
                    m.is_empty() && (k == "attributes" || (key == "limits" && k == "signals"))
                }
                Value::String(s) => {
                    s.is_empty()
                        && (matches!(k, "eventName" | "key" | "op")
                            || (key == "event" && k == "mode"))
                }
                _ => false,
            };
            let mut keys = o.keys().filter(|k| !omitted(k, &o[*k])).collect::<Vec<_>>();
            keys.sort_by_key(|k| {
                fields(key)
                    .split_whitespace()
                    .position(|f| f == k.as_str())
                    .unwrap_or(usize::MAX)
            });
            format!(
                "{{{}}}",
                keys.into_iter()
                    .map(|k| format!("{}:{}", json!(k), render(k, &o[k])))
                    .collect::<Vec<_>>()
                    .join(",")
            )
        }
        Value::Number(n) if n.is_f64() => n.as_f64().unwrap().to_string(),
        _ => v
            .to_string()
            .replace('&', "\\u0026")
            .replace('<', "\\u003c")
            .replace('>', "\\u003e")
            .replace('\u{2028}', "\\u2028")
            .replace('\u{2029}', "\\u2029"),
    }
}
pub fn overlay(dst: &mut Value, src: &Value) {
    if !dst.is_object() {
        *dst = src.clone();
        return;
    }
    if let Some(obj) = src.as_object() {
        for (k, v) in obj {
            if k == "triggers" {
                if dst[k].is_null() {
                    dst[k] = json!([])
                }
                if let Some(items) = dst[k].as_array_mut() {
                    for t in array(v) {
                        if let Some(existing) = items.iter_mut().find(|x| x["id"] == t["id"]) {
                            overlay(existing, t)
                        } else {
                            items.push(t.clone())
                        }
                    }
                }
            } else {
                overlay(&mut dst[k], v)
            }
        }
    } else {
        *dst = src.clone()
    }
}
fn bad() -> Error {
    validation("Invalid SDK settings or conditions")
}
fn only(v: &Value, keys: &str) -> Result<()> {
    if v.as_object()
        .is_none_or(|o| o.keys().any(|k| !keys.split_whitespace().any(|f| f == k)))
    {
        return Err(bad());
    }
    Ok(())
}
fn number(v: &Value) -> Option<f64> {
    v.as_f64()
        .or_else(|| v.as_str()?.parse().ok())
        .filter(|n| n.is_finite())
}
fn condition(c: &Value) -> Result<()> {
    let key = text(c, "key");
    let op = text(c, "op");
    let values = array(&c["values"]);
    if key.is_empty() || key.len() > 128 || values.len() > 100 || values.iter().any(Value::is_null)
    {
        return Err(bad());
    }
    for v in values.iter().chain([&c["value"]]) {
        if v.is_object() || v.is_array() || v.as_str().is_some_and(|s| s.len() > 256) {
            return Err(bad());
        }
    }
    let valid = match op {
        "in" | "not_in" => !values.is_empty(),
        "exists" | "not_exists" => true,
        "gt" | "gte" | "lt" | "lte" => number(&c["value"]).is_some(),
        "eq" | "neq" | "contains" | "icontains" | "starts_with" | "glob" | "version" => {
            !c["value"].is_null()
        }
        _ => false,
    };
    if !valid {
        return Err(bad());
    }
    Ok(())
}
pub fn conditions(mut v: Value) -> Result<Value> {
    if v.is_null() {
        return Ok(json!({}));
    }
    only(&v, "all rollout")?;
    if let Some(conditions) = v.get_mut("all") {
        let list = conditions
            .as_array_mut()
            .filter(|a| a.len() <= 20)
            .ok_or_else(bad)?;
        for c in list.iter_mut() {
            only(c, "key op value values")?;
            condition(c)?;
            if matches!(text(c, "op"), "gt" | "gte" | "lt" | "lte") {
                c["value"] = json!(number(&c["value"]).ok_or_else(bad)?)
            }
        }
        if list.is_empty() {
            v.as_object_mut().unwrap().remove("all");
        }
    }
    if let Some(r) = v.get("rollout") {
        only(r, "by percent")?;
        if !r["percent"]
            .as_f64()
            .is_some_and(|v| (0.0..=100.0).contains(&v))
            || text(r, "by").len() > 128
        {
            return Err(bad());
        }
    }
    Ok(v)
}
fn matcher(v: &Value, depth: usize, n: &mut usize) -> Result<()> {
    *n += 1;
    if depth > 8 || *n > 50 {
        return Err(bad());
    }
    only(v, fields("match"))?;
    if ["event", "key", "all", "any", "not"]
        .iter()
        .filter(|k| !v[**k].is_null())
        .count()
        != 1
    {
        return Err(bad());
    }
    if !v["key"].is_null() {
        return condition(v);
    }
    if !v["event"].is_null() {
        only(&v["event"], fields("event"))?;
        return Ok(());
    }
    if !v["not"].is_null() {
        return matcher(&v["not"], depth + 1, n);
    }
    let items = if v["all"].is_array() {
        array(&v["all"])
    } else {
        array(&v["any"])
    };
    if items.is_empty() {
        return Err(bad());
    }
    for m in items {
        matcher(m, depth + 1, n)?
    }
    Ok(())
}
fn check(key: &str, v: &Value) -> Result<()> {
    only(v, fields(key))?;
    for (field, val) in v.as_object().unwrap() {
        let one = |list: &str| list.split_whitespace().any(|x| val == x);
        let range = |a: f64, b: f64| val.as_f64().is_some_and(|f| (a..=b).contains(&f));
        let valid = match field.as_str() {
            "schemaVersion" => val == 1,
            "enabled" | "maskAllInputs" | "persist" => val.is_boolean(),
            "mode" => one("stream buffer off"),
            "captureMode" => one("video wireframe"),
            "images" => one("off wifi always"),
            "minSeverity" => one("trace debug info warn error fatal"),
            "sampleRate" if key == "metrics" => range(0., 0.) || range(0.001, 1.),
            "baselineSampleRate" | "sampleRate" | "sessionSampleRate" => range(0., 1.),
            "flushSeconds" => val.is_i64() && range(30., 3600.),
            "maxBytes" | "replayMaxBytes" => val.is_i64() && range(1., 67108864.),
            "maxAgeSeconds" | "withinSeconds" | "periodSeconds" => range(1., 86400.),
            "maxPerSession" => val.is_u64(),
            "cooldownSeconds" => range(0., 86400.),
            "count" => val.is_u64() && range(1., 1000.),
            "steps" | "actions" | "triggers" => {
                let list = val.as_array().ok_or_else(bad)?;
                if list.len() > if field == "triggers" { 20 } else { 5 } {
                    return Err(bad());
                }
                let mut ids = HashSet::new();
                for item in list {
                    check(field, item)?;
                    if field == "triggers" {
                        let id = text(item, "id");
                        if !ids.insert(id)
                            || id.is_empty()
                            || id.len() > 64
                            || !id.bytes().all(|b| {
                                b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-' | b'_')
                            })
                            || array(&item["steps"]).is_empty()
                                != array(&item["actions"]).is_empty()
                        {
                            return Err(bad());
                        }
                    }
                    if field == "steps"
                        && (item["match"].is_null()
                            || (!item["periodSeconds"].is_null() && item["count"].is_null()))
                    {
                        return Err(bad());
                    }
                    if field == "actions" {
                        let seconds = |k: &str| {
                            item[k]
                                .as_f64()
                                .is_some_and(|n| (1.0..=86400.).contains(&n))
                        };
                        match text(item, "type") {
                            "stream" | "startReplay" if seconds("durationSeconds") => {}
                            "capture"
                                if seconds("durationSeconds")
                                    && (item["lookbackSeconds"].is_null()
                                        || seconds("lookbackSeconds")) => {}
                            "flush" if seconds("lookbackSeconds") => {}
                            "emit" if !text(item, "eventName").is_empty() => {}
                            _ => return Err(bad()),
                        }
                    }
                }
                true
            }
            "id" | "name" | "eventName" | "type" => val.is_string(),
            "match" => {
                matcher(val, 1, &mut 0)?;
                true
            }
            "signals" if key == "actions" => val.as_array().is_some_and(|a| {
                a.iter()
                    .all(|s| s == "*" || SIGNALS.split_whitespace().any(|n| s == n))
            }),
            "replay" if key == "actions" => val.is_boolean(),
            "attributes" => val.is_object(),
            "durationSeconds" | "lookbackSeconds" => range(0., 86400.),
            "captures" | "limits" => false,
            _ => {
                check(field, val)?;
                true
            }
        };
        if !valid {
            return Err(validation(&format!("Invalid {key}.{field}")));
        }
    }
    Ok(())
}
pub fn settings(mut v: Value) -> Result {
    if v.is_null() {
        v = json!({})
    }
    if !v.is_object() || v.to_string().len() > 16384 {
        return Err(bad());
    }
    if v["schemaVersion"].is_null() || v["schemaVersion"] == 0 {
        v["schemaVersion"] = json!(1)
    }
    check("settings", &v)?;
    Ok(v)
}
fn version_parts(v: &str) -> Option<Vec<i64>> {
    let v = v.trim();
    let v = v.strip_prefix('v').unwrap_or(v);
    let end = v
        .bytes()
        .position(|b| b != b'.' && !b.is_ascii_digit())
        .unwrap_or(v.len());
    if end == 0 {
        return None;
    }
    v[..end]
        .trim_matches('.')
        .split('.')
        .map(|p| p.parse::<i64>().ok())
        .collect()
}
fn compare_versions(a: &str, b: &str) -> Option<std::cmp::Ordering> {
    let (a, b) = (version_parts(a)?, version_parts(b)?);
    let at = |v: &[i64], i: usize| v.get(i).copied().unwrap_or(0);
    Some(
        (0..a.len().max(b.len()))
            .map(|i| at(&a, i).cmp(&at(&b, i)))
            .find(|o| o.is_ne())
            .unwrap_or(std::cmp::Ordering::Equal),
    )
}
/// Comparators separated by spaces or commas, all of which must hold, as sdkconfig.SatisfiesVersion reads them.
fn version(actual: &str, spec: &str) -> bool {
    let comparators: Vec<&str> = spec.split([' ', ',']).filter(|c| !c.is_empty()).collect();
    !comparators.is_empty()
        && comparators.iter().all(|c| {
            let op = [">=", "<=", "!=", "==", ">", "<", "="]
                .into_iter()
                .find(|op| c.starts_with(op))
                .unwrap_or("");
            let Some(cmp) = compare_versions(actual, &c[op.len()..]) else {
                return false;
            };
            match op {
                ">=" => cmp.is_ge(),
                "<=" => cmp.is_le(),
                ">" => cmp.is_gt(),
                "<" => cmp.is_lt(),
                "!=" => cmp.is_ne(),
                _ => cmp.is_eq(),
            }
        })
}
fn test(c: &Value, attrs: &Query) -> bool {
    let actual = get(attrs, text(c, "key"));
    let op = text(c, "op");
    if actual.is_empty() {
        return matches!(op, "neq" | "not_in" | "not_exists");
    }
    let same = |v: &Value| {
        if v.is_number() {
            actual.parse::<f64>().ok() == v.as_f64()
        } else {
            v.as_str().map_or_else(
                || {
                    matches!(
                        (v.as_bool(), actual),
                        (Some(true), "true") | (Some(false), "false")
                    )
                },
                |s| s == actual,
            )
        }
    };
    let v = &c["value"];
    let pattern = v.as_str().map_or_else(|| v.to_string(), String::from);
    match op {
        "exists" => true,
        "eq" => same(v),
        "neq" => !same(v),
        "in" | "not_in" => array(&c["values"]).iter().any(same) == (op == "in"),
        "starts_with" => actual.starts_with(&pattern),
        "contains" => actual.contains(&pattern),
        "icontains" => actual.to_lowercase().contains(&pattern.to_lowercase()),
        "glob" => regex::Regex::new(&format!(
            "(?is)^{}$",
            regex::escape(&pattern)
                .replace("\\*", ".*")
                .replace("\\?", ".")
        ))
        .is_ok_and(|r| r.is_match(actual)),
        "version" => version(actual, &pattern),
        _ => actual
            .parse::<f64>()
            .ok()
            .zip(number(v))
            .is_some_and(|(a, b)| match op {
                "gt" => a > b,
                "lt" => a < b,
                "gte" => a >= b,
                "lte" => a <= b,
                _ => false,
            }),
    }
}
pub fn matches(conditions: &Value, attrs: &Query, instance: &Uuid, salt: &str) -> bool {
    if !array(&conditions["all"]).iter().all(|c| test(c, attrs)) {
        return false;
    }
    let Some(rollout) = conditions.get("rollout") else {
        return true;
    };
    let subject: &[u8] = match text(rollout, "by") {
        "" | "instance" => instance.as_bytes(),
        k => get(attrs, k).as_bytes(),
    };
    if subject.is_empty() {
        return false;
    }
    let hash = Sha256::new()
        .chain_update(salt)
        .chain_update([0])
        .chain_update(subject)
        .finalize();
    u32::from_be_bytes(hash[..4].try_into().unwrap()) % 10000
        < (rollout["percent"].as_f64().unwrap_or_default() * 100.) as u32
}

#[cfg(test)]
mod tests {
    #[test]
    fn version_constraints() {
        for (actual, spec, want) in [
            ("2.4.1-beta", ">=2.4", true),
            ("2.5", ">=2.1,<3", true),
            ("3.0", ">=2.1, <3", false),
            ("v1.10", ">1.9", true),
            ("120.0.6099.71", ">=120 <121", true),
            ("2.4", "!=2.4", false),
            ("2.4", "!=2.5", true),
            ("beta", ">=1", false),
            ("1.2", "", false),
            ("1.2", "==1.2.0", true),
        ] {
            assert_eq!(super::version(actual, spec), want, "{actual} {spec}");
        }
    }
}
