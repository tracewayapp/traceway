use super::*;
const SIGNALS: &str = "errors messages network console navigation userActions webVitals resourceTiming longTasks routeTiming custom";
fn fields(name: &str) -> &'static str {
    match name {
        "settings" => {
            "schemaVersion enabled signals sessions replay metrics buffer triggers captures limits"
        }
        "signals" => SIGNALS,
        "limits" => "signals replay metrics",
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
/// Go's ApplyPermission: switches off what the plan would drop at ingest anyway. The same goes into
/// `limits`, so that a capture cannot bring it back.
pub fn limit(settings: &mut Value, allowed: companion::Permission) {
    if !allowed.replay {
        settings["replay"]["mode"] = json!("off");
        settings["limits"]["replay"] = json!("off");
    }
    if !allowed.data {
        settings["metrics"]["enabled"] = json!(false);
        settings["limits"]["metrics"] = json!("off");
    }
    for name in SIGNALS.split(' ') {
        let kept = if matches!(name, "errors" | "messages") {
            allowed.exceptions
        } else {
            allowed.data
        };
        if !kept {
            settings["signals"][name]["mode"] = json!("off");
            settings["limits"]["signals"][name] = json!("off");
        }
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
                let known = fields(key).split_whitespace().position(|f| f == k.as_str());
                (known.unwrap_or(usize::MAX), *k)
            });
            format!(
                "{{{}}}",
                keys.into_iter()
                    .map(|k| {
                        // A map in Go, which writes its keys sorted.
                        let of = if key == "limits" { "limited" } else { k };
                        format!("{}:{}", json!(k), render(of, &o[k]))
                    })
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
                if dst[k].is_null() && !array(v).is_empty() {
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
fn number(v: &Value) -> Option<f64> {
    doc::number_value(v)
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
pub fn compare_versions(a: &str, b: &str) -> Option<std::cmp::Ordering> {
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
            doc::parse_float(actual.trim()).is_some_and(|a| Some(a) == v.as_f64())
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
        _ => doc::parse_float(actual.trim())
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
