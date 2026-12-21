use super::*;

fn kind(value: &Value) -> &'static str {
    match value {
        Value::Bool(_) => "boolean",
        Value::Object(_) => "object",
        Value::Array(_) => "array",
        Value::String(_) => "string",
        Value::Number(n) if n.as_f64().is_some_and(|x| x.fract() == 0.) => "integer",
        Value::Number(_) => "number",
        Value::Null => "null",
    }
}

fn display(value: &Value) -> String {
    match value {
        Value::String(s) => s.clone(),
        Value::Null => "<invalid reflect.Value>".to_owned(),
        Value::Object(o) => format!(
            "map[{}]",
            std::collections::BTreeMap::from_iter(o)
                .into_iter()
                .map(|(k, v)| format!("{k}:{}", display(v)))
                .collect::<Vec<_>>()
                .join(" ")
        ),
        Value::Array(a) => format!("[{}]", a.iter().map(display).collect::<Vec<_>>().join(" ")),
        _ => value.to_string(),
    }
}

fn check(schema: &Value, value: &Value, path: &str) -> std::result::Result<(), String> {
    let actual = kind(value);
    let valid = |want: &str| want == actual || want == "number" && actual == "integer";
    match &schema["type"] {
        Value::String(want) if !valid(want) => {
            return Err(format!(
                "type: {} has type {actual:?}, want {want:?}",
                display(value)
            ));
        }
        Value::Array(types) => {
            let choices = types.iter().filter_map(Value::as_str).collect::<Vec<_>>();
            if !choices.iter().any(|k| valid(k)) {
                return Err(format!(
                    "type: {} has type {actual:?}, want one of {:?}",
                    display(value),
                    choices.join(", ")
                ));
            }
        }
        _ => {}
    }
    let visit = |child: &Value, v: &Value, group: &str| {
        let next = format!("{path}/{group}");
        check(child, v, &next).map_err(|e| format!("validating {next}: {e}"))
    };
    if let Some(fields) = value.as_object() {
        let mut unknown = vec![];
        let mut sorted: Vec<_> = fields.iter().collect();
        sorted.sort_by_key(|(k, _)| *k);
        for (k, v) in sorted {
            if let Some(property) = schema["properties"].get(k) {
                visit(property, v, &format!("properties/{k}"))?;
            } else if schema["additionalProperties"] == false {
                unknown.push(format!("{k:?}"))
            } else if schema["additionalProperties"].is_object() {
                visit(&schema["additionalProperties"], v, "additionalProperties")?;
            }
        }
        if !unknown.is_empty() {
            return Err(format!(
                "unexpected additional properties [{}]",
                unknown.join(" ")
            ));
        }
        if let Some(required) = schema["required"].as_array() {
            let missing = required
                .iter()
                .filter_map(Value::as_str)
                .filter(|k| !fields.contains_key(*k))
                .map(|k| format!("{k:?}"))
                .collect::<Vec<_>>();
            if !missing.is_empty() {
                return Err(format!(
                    "required: missing properties: [{}]",
                    missing.join(" ")
                ));
            }
        }
    }
    if let Some(items) = value.as_array()
        && let Some(s) = schema.get("items")
    {
        for item in items {
            visit(s, item, "items")?
        }
    }
    if let Some(n) = value.as_f64() {
        if let Some(lo) = schema["minimum"].as_f64()
            && n < lo
        {
            return Err(format!("minimum: {n}/1 is less than {lo:.6}"));
        }
        if let Some(hi) = schema["maximum"].as_f64()
            && n > hi
        {
            return Err(format!("maximum: {n}/1 is greater than {hi:.6}"));
        }
    }
    Ok(())
}

pub(super) fn arguments(schema: &Value, value: &Value) -> std::result::Result<(), String> {
    check(schema, value, "").map_err(|e| format!("validating \"arguments\": validating root: {e}"))
}
