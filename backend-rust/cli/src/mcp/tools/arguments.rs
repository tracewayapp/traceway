//! The arguments of a call, which the tool's schema has checked by now.
use crate::{
    error::{Result, usage},
    time::{self, Range, Time, stamp},
};
use serde_json::{Map, Value, json};

/// What says where to look, and is no part of the request itself.
const ADDRESS: [&str; 7] = [
    "id",
    "project_id",
    "page",
    "page_size",
    "since",
    "from",
    "to",
];

pub struct Arguments(Value);

impl Arguments {
    pub fn new(arguments: &Value) -> Self {
        Self(whole_numbers(arguments))
    }

    pub fn all(&self) -> &Value {
        &self.0
    }

    pub fn text(&self, key: &str) -> &str {
        self.0[key].as_str().unwrap_or_default()
    }

    pub fn needed(&self, key: &str) -> Result<&str> {
        match self.text(key) {
            "" => Err(usage(format!("{key} is required"))),
            text => Ok(text),
        }
    }

    pub fn is_true(&self, key: &str) -> bool {
        self.0[key] == true
    }

    /// A number other than 0, which stands for none.
    pub fn number(&self, key: &str) -> Option<i64> {
        self.0[key].as_i64().filter(|n| *n != 0)
    }

    pub fn id(&self, key: &str) -> Result<i64> {
        let id = self.number(key).filter(|id| *id > 0);
        id.ok_or_else(|| usage(format!("{key} must be a positive integer")))
    }

    /// The id of a record, which is not a number.
    pub fn record_id(&self) -> Result<&str> {
        let id = self.text("id");
        if id.is_empty() || !id.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-') {
            return Err(usage(format!("invalid id {id:?}")));
        }
        Ok(id)
    }

    pub fn time(&self, key: &str) -> Result<Option<Time>> {
        match self.text(key) {
            "" => Ok(None),
            text => time::parse(text)
                .map(Some)
                .map_err(|e| usage(format!("{key}: {e} such as 2026-06-23T14:30:00Z"))),
        }
    }

    pub fn page(&self) -> Result<(i64, i64)> {
        let page = self.number("page").unwrap_or(1);
        let size = self.number("page_size").unwrap_or(20);
        if page < 1 {
            return Err(usage("page must be 1 or greater"));
        }
        if !(1..=100).contains(&size) {
            return Err(usage("page_size must be between 1 and 100"));
        }
        Ok((page, size))
    }

    pub fn pagination(&self) -> Result {
        let (page, size) = self.page()?;
        Ok(json!({"page": page, "pageSize": size}))
    }

    pub fn range(&self) -> Result<(String, String)> {
        let (from, to) = Range::of_tool(&self.0)?;
        Ok((stamp(from), stamp(to)))
    }

    /// Everything that was given, as the API names it.
    pub fn body(&self) -> Map<String, Value> {
        let mut body = camel_case(&self.0);
        ADDRESS.iter().for_each(|key| {
            body.shift_remove(&camel(key));
        });
        body
    }

    /// The body of a request for a page of the records of a period.
    pub fn listing(&self) -> Result {
        let (from, to) = self.range()?;
        let mut body = self.body();
        body.insert("fromDate".into(), from.into());
        body.insert("toDate".into(), to.into());
        body.insert("pagination".into(), self.pagination()?);
        Ok(body.into())
    }
}

/// Models write whole numbers as 60.0 at times, which the API refuses.
fn whole_numbers(value: &Value) -> Value {
    match value {
        Value::Number(number) => match number.as_f64() {
            Some(n) if number.is_f64() && n.fract() == 0. && n.abs() < 2f64.powi(53) => {
                json!(n as i64)
            }
            _ => value.clone(),
        },
        Value::Array(items) => items.iter().map(whole_numbers).collect(),
        Value::Object(fields) => {
            let fields = fields.iter();
            fields
                .map(|(key, value)| (key.clone(), whole_numbers(value)))
                .collect()
        }
        _ => value.clone(),
    }
}

fn camel(key: &str) -> String {
    let mut words = key.split('_');
    let first = words.next().unwrap_or_default().to_owned();
    words.fold(first, |key, word| {
        let (initial, rest) = word.split_at(word.len().min(1));
        key + &initial.to_uppercase() + rest
    })
}

/// Renames the fields of an object, and leaves out those that are null.
pub fn camel_case(object: &Value) -> Map<String, Value> {
    let fields = object.as_object().into_iter().flatten();
    let fields = fields.filter(|(_, value)| !value.is_null());
    fields
        .map(|(key, value)| (camel(key), value.clone()))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn makes_a_body() {
        let arguments = Arguments::new(&json!({
            "project_id": "p", "id": 3, "page_size": 5, "offset_ms": 60.0, "title": null,
            "tag_filters": {"account_id": "a"}, "ratio": 0.5,
        }));
        assert_eq!(
            Value::from(arguments.body()),
            json!({"offsetMs": 60, "tagFilters": {"account_id": "a"}, "ratio": 0.5})
        );
        assert_eq!(arguments.page().unwrap(), (1, 5));
        assert_eq!(arguments.id("id").unwrap(), 3);
    }
}
