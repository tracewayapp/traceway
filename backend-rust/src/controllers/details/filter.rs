//! Filters on the attributes stored with a record.

use serde::Deserialize;

#[derive(Default, Deserialize)]
#[serde(default)]
pub struct Filter {
    pub key: String,
    pub value: String,
    pub exclude: bool,
    pub contains: bool,
}

const VALUE: &str = if cfg!(feature = "duckdb") {
    "json_extract_string(attr.value,'$')"
} else {
    "attr.value"
};

/// Whether any value of `map`, a JSON column or a ClickHouse Map, contains the text it binds.
pub fn any_value(map: &str) -> String {
    if cfg!(feature = "pgch") {
        format!("arrayExists(v -> positionCaseInsensitiveUTF8(v,?)>0,mapValues({map}))")
    } else {
        format!(
            "EXISTS (SELECT 1 FROM json_each({map}) AS attr WHERE instr(lower({VALUE}),lower(?))>0)"
        )
    }
}

impl Filter {
    /// The test of `map` this filter makes, and what the test binds.
    pub fn test(&self, map: &str) -> (String, Vec<String>) {
        let not = if self.exclude { "NOT " } else { "" };
        let (key, value) = (self.key.clone(), self.value.clone());
        if cfg!(feature = "pgch") {
            let matches = if self.contains {
                format!("positionCaseInsensitiveUTF8({map}[?],?)>0")
            } else {
                format!("{map}[?]=?")
            };
            let test = format!("{not}(mapContains({map},?) AND {matches})");
            return (test, vec![key.clone(), key, value]);
        }
        let matches = if self.contains {
            format!("instr(lower({VALUE}),lower(?))>0")
        } else {
            format!("{VALUE}=?")
        };
        let test = format!(
            "{not}EXISTS (SELECT 1 FROM json_each({map}) AS attr WHERE attr.key=? AND {matches})"
        );
        (test, vec![key, value])
    }
}
