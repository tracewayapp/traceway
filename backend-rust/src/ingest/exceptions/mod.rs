pub mod source;
pub mod stack;
pub mod stacks;

use std::collections::BTreeMap;

const TYPE: &str = "exception.type";
const MESSAGE: &str = "exception.message";
pub const STACK: &str = "exception.stacktrace";
const ID: &str = "traceway.exception.id";

fn field<'a>(fields: &'a BTreeMap<String, String>, key: &str) -> &'a str {
    fields.get(key).map(String::as_str).unwrap_or_default()
}
