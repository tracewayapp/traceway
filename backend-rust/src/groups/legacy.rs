//! How requests for lists are read where a module has no typed requests yet. New code uses
//! `http::page`.

use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    Query,
    error::{Result, invalid},
    get,
    gobind::{self, Go},
};

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Page {
    pub page: usize,
    pub page_size: usize,
}

impl Page {
    pub fn offset(&self) -> Result<usize> {
        if self.page == 0 || !(1..=100).contains(&self.page_size) {
            return Err(invalid());
        }
        (self.page - 1)
            .checked_mul(self.page_size)
            .filter(|offset| i64::try_from(*offset).is_ok())
            .ok_or_else(invalid)
    }

    /// The page a query string asks for, which is lenient: what makes no sense is the default.
    pub fn from_query(query: &Query) -> Self {
        let read = |key, default| match get(query, key).parse::<u32>() {
            Ok(0) | Err(_) => default,
            Ok(number) => number as usize,
        };
        Self {
            page: read("page", 1),
            page_size: read("pageSize", 25).min(100),
        }
    }

    pub fn go_offset(&self) -> usize {
        (self.page - 1) * self.page_size
    }

    pub fn response(&self, count: usize) -> Value {
        json!({
            "page": self.page,
            "pageSize": self.page_size,
            "total": count,
            "totalPages": count.div_ceil(self.page_size),
        })
    }
}

pub const SEARCH: gobind::Fields = &[
    ("fromDate", Go::Time),
    ("toDate", Go::Time),
    ("orderBy", Go::Text),
    ("sortDirection", Go::Text),
    ("pagination", gobind::PAGE),
    ("search", Go::Text),
    ("rootFilter", Go::Text),
    ("methodFilter", Go::Text),
];
