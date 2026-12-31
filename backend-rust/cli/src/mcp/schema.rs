//! Checks the arguments of a tool against its schema. The schemas use a small part of JSON Schema:
//! types, properties, required and additional properties, items, and bounds.
use serde_json::Value;

/// Says in the words of the caller what is wrong with the arguments.
pub fn check(schema: &Value, arguments: &Value) -> Result<(), String> {
    visit(schema, arguments, "")
}

fn visit(schema: &Value, value: &Value, path: &str) -> Result<(), String> {
    let name = if path.is_empty() { "arguments" } else { path };
    let types: Vec<&str> = match &schema["type"] {
        Value::Array(types) => types.iter().filter_map(Value::as_str).collect(),
        one => one.as_str().into_iter().collect(),
    };
    if !types.is_empty() && !types.iter().any(|wanted| is(value, wanted)) {
        return Err(format!(
            "{name} must be of type {}, not {value}",
            types.join(" or ")
        ));
    }
    let at = |key: &str| match path {
        "" => key.to_owned(),
        path => format!("{path}.{key}"),
    };
    if let Value::Object(fields) = value {
        for (key, value) in fields {
            match schema["properties"]
                .get(key)
                .unwrap_or(&schema["additionalProperties"])
            {
                Value::Bool(false) => return Err(format!("{} is not an argument", at(key))),
                schema => visit(schema, value, &at(key))?,
            }
        }
        let required = schema["required"].as_array().into_iter().flatten();
        for key in required.filter_map(Value::as_str) {
            if !fields.contains_key(key) {
                return Err(format!("{} is required", at(key)));
            }
        }
    }
    if let Value::Array(items) = value {
        for (n, item) in items.iter().enumerate() {
            visit(&schema["items"], item, &format!("{path}[{n}]"))?;
        }
    }
    if let Some(number) = value.as_f64() {
        if let Some(least) = schema["minimum"].as_f64().filter(|least| number < *least) {
            return Err(format!("{name} must be at least {least}"));
        }
        if let Some(most) = schema["maximum"].as_f64().filter(|most| number > *most) {
            return Err(format!("{name} must be at most {most}"));
        }
    }
    Ok(())
}

fn is(value: &Value, wanted: &str) -> bool {
    match wanted {
        "null" => value.is_null(),
        "boolean" => value.is_boolean(),
        "integer" => value.is_i64(),
        "number" => value.is_number(),
        "string" => value.is_string(),
        "array" => value.is_array(),
        "object" => value.is_object(),
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn names_the_argument() {
        let schema = json!({
            "type": "object",
            "additionalProperties": false,
            "required": ["id"],
            "properties": {
                "id": {"type": "integer", "minimum": 1, "maximum": 9},
                "tags": {"type": ["null", "array"], "items": {"type": "string"}},
                "labels": {"type": "object", "additionalProperties": {"type": "string"}},
            },
        });
        let refusal = |arguments| check(&schema, &arguments).unwrap_err();
        assert_eq!(check(&schema, &json!({"id": 3, "tags": null})), Ok(()));
        assert_eq!(
            refusal(json!([])),
            "arguments must be of type object, not []"
        );
        assert_eq!(refusal(json!({})), "id is required");
        assert_eq!(refusal(json!({"id": 1, "x": 1})), "x is not an argument");
        assert_eq!(
            refusal(json!({"id": 1.0})),
            "id must be of type integer, not 1.0"
        );
        assert_eq!(refusal(json!({"id": 0})), "id must be at least 1");
        assert_eq!(refusal(json!({"id": 10})), "id must be at most 9");
        assert_eq!(
            refusal(json!({"id": 1, "tags": ["a", 2]})),
            "tags[1] must be of type string, not 2"
        );
        assert_eq!(
            refusal(json!({"id": 1, "labels": {"room": true}})),
            "labels.room must be of type string, not true"
        );
    }
}
