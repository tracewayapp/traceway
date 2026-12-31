//! What applications upload: OpenTelemetry, and what the Traceway SDKs send besides.

pub mod ai;
mod attributes;
pub mod exceptions;
pub mod logs;
pub mod metrics;
pub mod native;
pub mod otlp;
mod registry;
pub mod schema;
mod sessions;
pub mod spans;

use std::net::IpAddr;

use crate::models::project::TokenProject;

pub use attributes::{
    Orders, are_plain, attrs, fields, float_text, json_object, now_nanos, otel_id, otel_nanos,
    received_at, stored_attrs, string_attr, text, typed_attrs,
};
pub use registry::{Names, Registry};

/// Who sent an upload.
pub struct Sender<'a> {
    pub project: &'a TokenProject,
    pub ip: IpAddr,
    pub country: &'a str,
}
